package com.onurkat.reclazztest.batch;

import de.hybris.platform.commerceservices.order.CommerceCartModification;
import de.hybris.platform.commerceservices.service.data.CommerceCartParameter;
import de.hybris.platform.commerceservices.strategies.impl.DefaultCartValidationStrategy;
import java.util.ArrayList;
import java.util.List;

public class CartValidationProbe extends DefaultCartValidationStrategy {
    @Override
    public List<CommerceCartModification> validateCart(CommerceCartParameter parameter) {
        var changes = new ArrayList<>(super.validateCart(parameter));
        var cart = parameter.getCart();
        String run = System.getenv("RECLAZZ_CART_STUDY_RUN");
        if (run != null && ("reclazz-cart-" + run + "-target").equals(cart.getCode()) && cart.getEntries().isEmpty()) {
            var warning = new CommerceCartModification();
            warning.setStatusCode("empty-basket-A");
            changes.add(warning);
        }
        return changes;
    }
}
