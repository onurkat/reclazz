package com.onurkat.reclazztest.controllers;

import de.hybris.platform.commerceservices.order.CommerceCartModification;
import de.hybris.platform.commerceservices.order.CommerceCartService;
import de.hybris.platform.commerceservices.service.data.CommerceCartParameter;
import de.hybris.platform.core.PK;
import de.hybris.platform.servicelayer.config.ConfigurationService;
import de.hybris.platform.core.model.order.CartModel;
import de.hybris.platform.servicelayer.exceptions.ModelLoadingException;
import de.hybris.platform.servicelayer.i18n.CommonI18NService;
import de.hybris.platform.servicelayer.model.ModelService;
import de.hybris.platform.servicelayer.search.FlexibleSearchQuery;
import de.hybris.platform.servicelayer.search.FlexibleSearchService;
import de.hybris.platform.servicelayer.user.UserService;
import jakarta.servlet.http.HttpServletRequest;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Date;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/test/batch/cart-validation")
public class CartValidationStudyController {
    @Autowired @Qualifier("modelService") private ModelService models;
    @Autowired @Qualifier("userService") private UserService users;
    @Autowired @Qualifier("commonI18NService") private CommonI18NService i18n;
    @Autowired @Qualifier("flexibleSearchService") private FlexibleSearchService search;
    @Autowired @Qualifier("reclazzCartValidationService") private CommerceCartService targetService;
    @Autowired @Qualifier("defaultCommerceCartService") private CommerceCartService controlService;

    @Autowired @Qualifier("configurationService") private ConfigurationService config;

    @PostMapping("/preflight")
    public Map<String, Boolean> preflight() {
        return Map.of("legacyMode", config.getConfiguration().getBoolean("promotions.legacy.mode", false));
    }

    @ModelAttribute
    public void requireFixture(HttpServletRequest request) {
        String expected = System.getenv("RECLAZZ_CART_STUDY_TOKEN");
        String actual = request.getHeader("X-Cart-Study");
        String run = System.getenv("RECLAZZ_CART_STUDY_RUN");
        if (!request.isSecure() || run == null || !run.matches("[a-f0-9]{32}") ||
                expected == null || !expected.matches("[a-f0-9]{64}") || actual == null ||
                !MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), actual.getBytes(StandardCharsets.US_ASCII))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }

    private String code(String role) {
        return "reclazz-cart-" + System.getenv("RECLAZZ_CART_STUDY_RUN") + "-" + role;
    }

    private List<CartModel> matching(String role) {
        var query = new FlexibleSearchQuery("SELECT {pk} FROM {Cart} WHERE {code}=?ownedCode");
        query.addQueryParameter("ownedCode", code(role));
        return search.<CartModel>search(query).getResult();
    }

    private void populate(CartModel cart, String role) {
        cart.setCode(code(role));
        cart.setGuid(code(role));
        cart.setUser(users.getCurrentUser());
        cart.setCurrency(i18n.getCurrentCurrency());
        cart.setDate(new Date());
        models.save(cart);
    }

    @PostMapping("/begin")
    public synchronized Map<String,Object> begin() {
        if (targetService == controlService || !matching("target").isEmpty() || !matching("control").isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        CartModel target = models.create(CartModel.class);
        CartModel control = models.create(CartModel.class);
        try {
            populate(target, "target");
            populate(control, "control");
            return Map.of("target", target.getPk().toString(), "control", control.getPk().toString());
        } catch (RuntimeException error) {
            for (var cart : List.of(target, control)) {
                if (!models.isNew(cart) && !models.isRemoved(cart)) models.remove(cart);
            }
            throw error;
        }
    }

    private CartModel owned(String role, String expectedPk) {
        var found = matching(role);
        if (found.size() != 1 || !found.get(0).getPk().toString().equals(expectedPk)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        var cart = found.get(0);
        PK pk = cart.getPk();
        models.detach(cart);
        cart = models.get(pk);
        models.refresh(cart);
        if (!code(role).equals(cart.getCode()) || !cart.getEntries().isEmpty()) {
            throw new IllegalStateException("Unexpected owned cart state");
        }
        return cart;
    }

    private Map<String,Object> validate(String role, String pk, CommerceCartService service) throws Exception {
        var parameter = new CommerceCartParameter();
        parameter.setCart(owned(role, pk));
        boolean wasCalculated = Boolean.TRUE.equals(parameter.getCart().getCalculated());
        var warnings = service.validateCart(parameter).stream().map(CommerceCartModification::getStatusCode).toList();
        var cart = owned(role, pk);
        return Map.of("pk", pk, "code", cart.getCode(), "owner", cart.getUser().getPk().toString(),
                "currency", cart.getCurrency().getIsocode(), "entries", cart.getEntries().size(),
                "service", System.identityHashCode(service), "warnings", warnings,
                "beforeCalculated", wasCalculated, "afterCalculated", Boolean.TRUE.equals(cart.getCalculated()));
    }

    @PostMapping("/validate")
    public synchronized Map<String,Object> read(@RequestParam("target") String target, @RequestParam("control") String control) throws Exception {
        return Map.of("start", ManagementFactory.getRuntimeMXBean().getStartTime(),
                "control", validate("control", control, controlService), "target", validate("target", target, targetService));
    }

    @PostMapping("/cleanup")
    public synchronized Map<String,Object> cleanup(@RequestParam("target") String target, @RequestParam("control") String control) {
        var one = owned("target", target);
        var two = owned("control", control);
        var pks = List.of(one.getPk(), two.getPk());
        models.removeAll(List.of(one, two));
        for (PK pk : pks) {
            try {
                CartModel cart = models.get(pk);
                models.refresh(cart);
                throw new IllegalStateException("Owned PK remained");
            } catch (ModelLoadingException gone) {
                // The removed cart can no longer be loaded by PK.
            }
        }
        if (!matching("target").isEmpty() || !matching("control").isEmpty()) throw new IllegalStateException("Owned code remained");
        return Map.of("removed", pks.size());
    }
}
