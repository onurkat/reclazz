/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.platform.PlatformContext;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.util.Reflect;
import de.hybris.platform.commercewebservices.core.request.mapping.handler.CommerceHandlerMapping;
import de.hybris.platform.commerceservices.request.mapping.annotation.RequestMappingOverride;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;

/** Genuine SDK mapping; synthetic configuration boundary, no tenant or application startup. */
public class OccRequestMappingSdkProbe {
    private static Instrumentation instrumentation;
    private static int assertions;
    private static Path variants;
    private static Class<?> high, low, base, other;

    public static void premain(String arguments, Instrumentation value) { instrumentation = value; }

    public static class Mapping extends CommerceHandlerMapping {
        boolean failAfterInit;
        CountDownLatch entered, release;
        public Mapping() { super("v2"); }
        @Override protected Integer getMethodPriorityValue(Method method) {
            // The actual priority selection/annotation classes remain SAP's. Only
            // property lookup is replaced: no claim of SAP property-file reload.
            var annotation = method.getAnnotation(RequestMappingOverride.class);
            return annotation == null ? null : Integer.valueOf(annotation.priorityProperty());
        }
        @Override protected void initHandlerMethods() {
            if (entered != null) {
                entered.countDown();
                try { if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("rebuild not released"); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
            }
            super.initHandlerMethods();
            if (failAfterInit) { failAfterInit = false; throw new IllegalStateException("synthetic registration failure"); }
        }
    }
    public static class MissingLock extends Mapping {
        @SuppressWarnings("unused") private final Object mappingRegistry = new Object();
    }
    public static class InspectionFailure extends Mapping {
        boolean fail;
        @Override public Map<org.springframework.web.servlet.mvc.method.RequestMappingInfo, HandlerMethod> getHandlerMethods() {
            if (fail) throw new IllegalStateException("synthetic inspection failure");
            return super.getHandlerMethods();
        }
    }
    private static void require(boolean value, String reason) {
        assertions++;
        if (!value) throw new AssertionError(reason);
    }
    private static void redefine(Class<?> type, String variant) throws Exception {
        instrumentation.redefineClasses(new ClassDefinition(type,
                Files.readAllBytes(variants.resolve(variant + "/com/example/" + type.getSimpleName() + ".class"))));
        org.springframework.util.ReflectionUtils.clearCache();
        org.springframework.core.annotation.AnnotationUtils.clearCache();
    }
    private static GenericApplicationContext context() {
        var context = new GenericApplicationContext();
        context.registerBean("base", base); context.registerBean("low", low);
        context.registerBean("high", high); context.registerBean("other", other);
        context.refresh();
        return context;
    }
    private static <T extends RequestMappingHandlerMapping> T initialize(T mapping, GenericApplicationContext context) {
        mapping.setApplicationContext(context); mapping.afterPropertiesSet(); return mapping;
    }
    private static String selected(RequestMappingHandlerMapping mapping, String path) throws Exception {
        // Real Spring request lookup, rather than trusting registry entry counts.
        var chain = mapping.getHandler(new MockHttpServletRequest("GET", path));
        return chain == null ? "none" : ((HandlerMethod) chain.getHandler()).getBeanType().getSimpleName();
    }
    private static void winner(RequestMappingHandlerMapping mapping, String path, String expected) throws Exception {
        require(selected(mapping, path).equals(expected), path + " expected " + expected + " got " + selected(mapping, path));
    }
    private static PlatformContext platform(List<GenericApplicationContext> contexts) {
        return (PlatformContext) Proxy.newProxyInstance(OccRequestMappingSdkProbe.class.getClassLoader(),
                new Class<?>[]{PlatformContext.class}, (p, m, a) -> switch (m.getName()) {
                    case "getAllApplicationContexts" -> contexts;
                    case "getApplicationContext" -> contexts.get(0);
                    default -> null;
                });
    }
    private static SpringMvcReloader reloader(List<GenericApplicationContext> contexts) {
        return new SpringMvcReloader(platform(contexts));
    }
    private static byte[] bytes(String variant) throws Exception {
        return Files.readAllBytes(variants.resolve(variant + "/com/example/High.class"));
    }
    private static void standIn(RequestMappingHandlerMapping mapping, String path) throws Exception {
        require(selected(mapping, path).startsWith("High$$ReclazzEndpoints$v"), path + " expected the added endpoint got " + selected(mapping, path));
    }
    private static final StringBuilder OUTPUT = new StringBuilder();
    private static void unchanged(Map<?, ?> before, Mapping mapping) {
        require(before.equals(mapping.getHandlerMethods()), "previous mappings changed on refusal/rollback");
    }
    public static void main(String[] args) throws Exception {
        var console = System.out;
        System.setOut(new java.io.PrintStream(new java.io.OutputStream() {
            @Override public void write(int b) { console.write(b); synchronized (OUTPUT) { OUTPUT.append((char) b); } }
            @Override public void write(byte[] b, int off, int len) {
                console.write(b, off, len); synchronized (OUTPUT) { OUTPUT.append(new String(b, off, len, java.nio.charset.StandardCharsets.UTF_8)); }
            }
        }, true));
        variants = Path.of(args[0]); high = Class.forName("com.example.High");
        low = Class.forName("com.example.Low"); base = Class.forName("com.example.Base");
        other = Class.forName("com.example.Other");
        for (String scenario : List.of("unchanged", "removed", "moved", "priority", "added", "noOverride", "apiVersion", "baseFallback")) {
            redefine(low, "initial"); redefine(high, scenario.equals("added") ? "other" : "initial");
            try (var context = context()) {
                Mapping mapping = initialize(new Mapping(), context);
                context.getBeanFactory().registerSingleton("mapping", mapping);
                winner(mapping, "/item", scenario.equals("added") ? "Low" : "High");
                String variant = scenario.equals("unchanged") || scenario.equals("added") ? "initial"
                        : scenario.equals("baseFallback") ? "removed" : scenario;
                redefine(high, variant);
                if (scenario.equals("baseFallback")) redefine(low, "removed");
                for (int repeat = 0; repeat < 3; repeat++) {
                    RestartLedger.clear();
                    require(reloader(List.of(context)).reloadMappings(high), "rebuild refused: " + scenario);
                    var fresh = initialize(new Mapping(), context);
                    winner(mapping, "/item", selected(fresh, "/item"));
                    winner(mapping, "/moved", selected(fresh, "/moved"));
                    winner(mapping, "/other", "Other");
                    require(mapping.getOverriddenRequestMapping().equals(fresh.getOverriddenRequestMapping()), "stale priority table");
                    require(RestartLedger.size() == 0, "unexpected restart: " + scenario);
                }
            }
        }
        redefine(low, "initial"); redefine(high, "initial");
        try (var context = context()) {
            Mapping mapping = initialize(new Mapping(), context);
            var before = Map.copyOf(mapping.getHandlerMethods());
            var priorities = Map.copyOf(mapping.getOverriddenRequestMapping());
            for (boolean ambiguous : List.of(true, false)) {
                redefine(high, ambiguous ? "tie" : "moved");
                mapping.failAfterInit = !ambiguous;
                require(!new SpringMvcReloader(null).rescan(mapping, "high", high), "failed rebuild reported success");
                unchanged(before, mapping);
                require(priorities.equals(mapping.getOverriddenRequestMapping()), "priority rollback failed");
                winner(mapping, "/item", "High"); winner(mapping, "/other", "Other");
                require(RestartLedger.digest().stream().anyMatch(s -> s.contains("SAP Commerce OCC mappings need a restart")), "missing failure diagnostic");
                redefine(high, "initial");
                require(new SpringMvcReloader(null).rescan(mapping, "high", high), "recovery failed");
                require(RestartLedger.size() == 0, "recovered registry concern not cleared");
            }
        }
        try (var context = context()) {
            for (Mapping mapping : List.of(initialize(new MissingLock(), context), initialize(new InspectionFailure(), context))) {
                var before = Map.copyOf(mapping.getHandlerMethods());
                if (mapping instanceof InspectionFailure broken) broken.fail = true;
                require(!new SpringMvcReloader(null).rescan(mapping, "high", high), "unsafe inspection/lock accepted");
                if (mapping instanceof InspectionFailure broken) broken.fail = false;
                unchanged(before, mapping);
            }
        }
        String added = "added:()Ljava/lang/String;";
        // An added endpoint is mapped through the registry's own filter, survives a priority
        // rebuild, and leaves with a rebuild for a save of its controller (mapped again only
        // when the saved class still has it).
        try (var context = context()) {
            Mapping mapping = initialize(new Mapping(), context);
            context.getBeanFactory().registerSingleton("mapping", mapping);
            RestartLedger.clear();
            require(reloader(List.of(context)).registerAddedEndpoints(high, Set.of(added), bytes("addOne")), "added endpoint refused");
            standIn(mapping, "/added"); winner(mapping, "/item", "High"); winner(mapping, "/other", "Other");
            require(SapCommerceMappings.rescan(mapping, high, false), "priority rebuild refused with an added endpoint");
            standIn(mapping, "/added"); winner(mapping, "/item", "High");
            require(new SpringMvcReloader(null).rescan(mapping, "high", high), "controller rebuild refused with an added endpoint");
            winner(mapping, "/added", "none"); winner(mapping, "/item", "High");
            require(RestartLedger.size() == 0, "added endpoint noted a restart: " + RestartLedger.digest());
        }
        // The production coordinator across five saves: add, edit, remove, add again, remove.
        try (var context = context()) {
            Mapping mapping = initialize(new Mapping(), context);
            context.getBeanFactory().registerSingleton("mapping", mapping);
            RestartLedger.clear();
            var coordinator = new SpringReloadOrchestrator(platform(List.of(context)));
            String[][] stages = {{"addOne", added}, {"addTwo", added}, {"initial", null}, {"addOne", added}, {"initial", null}};
            for (String[] stage : stages) {
                coordinator.onClassReloaded(high.getName(), high, true, true, stage[1] != null,
                        stage[1] == null ? Set.of() : Set.of(stage[1]), bytes(stage[0]));
                if (stage[1] != null) standIn(mapping, "/added"); else winner(mapping, "/added", "none");
                winner(mapping, "/item", "High"); winner(mapping, "/other", "Other");
                require(mapping.getHandlerMethods().values().stream().filter(h -> h.getBeanType().getName().contains("$$Reclazz")).count()
                        == (stage[1] == null ? 0 : 1), "stand-ins left behind at stage " + stage[0]);
            }
            require(RestartLedger.digest().stream().noneMatch(s -> s.contains("OCC mappings need a restart")),
                    "coordinator noted a restart: " + RestartLedger.digest());
        }
        // Refused by name, nothing of the added class left registered, startup winners kept:
        // an added method on an override's mapping (dropped by the filter, as at startup, but
        // then never findable again), an added override, and a duplicate of a plain mapping.
        for (String[] refusal : new String[][]{{"addCollide", "has the mapping of an OCC @RequestMappingOverride handler"},
                {"addOverride", "added @RequestMappingOverride endpoint"}, {"addDuplicate", "added endpoints not mapped"}}) {
            try (var context = context()) {
                Mapping mapping = initialize(new Mapping(), context);
                context.getBeanFactory().registerSingleton("mapping", mapping);
                var before = Map.copyOf(mapping.getHandlerMethods());
                RestartLedger.clear(); synchronized (OUTPUT) { OUTPUT.setLength(0); }
                var signatures = refusal[0].equals("addDuplicate") ? Set.of(added, "added2:()Ljava/lang/String;") : Set.of(added);
                require(!reloader(List.of(context)).registerAddedEndpoints(high, signatures, bytes(refusal[0])), refusal[0] + " accepted");
                unchanged(before, mapping);
                winner(mapping, "/item", "High"); winner(mapping, "/fresh", "none"); winner(mapping, "/other", "Other");
                require(RestartLedger.size() == 1, refusal[0] + " not noted");
                require(OUTPUT.toString().contains(refusal[1]), refusal[0] + " reason missing: " + refusal[1]);
            }
        }
        // A controller this registry does not handle (another API version) gets no mapping, as at startup.
        redefine(high, "apiVersion");
        try (var context = context()) {
            Mapping mapping = initialize(new Mapping(), context);
            context.getBeanFactory().registerSingleton("mapping", mapping);
            RestartLedger.clear();
            require(reloader(List.of(context)).registerAddedEndpoints(high, Set.of(added), bytes("addOne")), "other API version refused");
            winner(mapping, "/added", "none");
            require(RestartLedger.size() == 0, "other API version noted a restart");
        }
        redefine(high, "initial");
        // Request lookups cannot observe the unregistered interval during the complete rebuild.
        try (var context = context()) {
            Mapping mapping = initialize(new Mapping(), context);
            mapping.entered = new CountDownLatch(1); mapping.release = new CountDownLatch(1);
            var pool = Executors.newFixedThreadPool(2);
            try {
                Future<Boolean> rebuild = pool.submit(() -> new SpringMvcReloader(null).rescan(mapping, "high", high));
                require(mapping.entered.await(5, TimeUnit.SECONDS), "rebuild did not start");
                CountDownLatch reading = new CountDownLatch(1);
                Future<String> read = pool.submit(() -> { reading.countDown(); return selected(mapping, "/item"); });
                require(reading.await(5, TimeUnit.SECONDS), "reader did not start");
                boolean waited = false;
                try { read.get(100, TimeUnit.MILLISECONDS); } catch (TimeoutException expected) { waited = true; }
                require(waited, "request observed partial mapping registry");
                mapping.release.countDown();
                require(rebuild.get(5, TimeUnit.SECONDS), "concurrent rebuild failed");
                require(read.get(5, TimeUnit.SECONDS).equals("High"), "request lost handler");
            } finally { mapping.release.countDown(); pool.shutdownNow(); }
        }
        // The ordinary Spring implementation keeps the existing single-controller path.
        try (var context = new GenericApplicationContext()) {
            context.registerBean("other", other); context.refresh();
            var mapping = initialize(new RequestMappingHandlerMapping(), context);
            require(new SpringMvcReloader(null).rescan(mapping, "other", other), "generic MVC rescan failed");
            winner(mapping, "/other", "Other");
        }
        System.out.println("PASS: " + assertions + " OCC request mapping assertions; Spring " + org.springframework.core.SpringVersion.getVersion());
    }
}
