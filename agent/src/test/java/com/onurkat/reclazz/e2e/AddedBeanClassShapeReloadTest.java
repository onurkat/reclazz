/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e;

import com.onurkat.reclazz.e2e.harness.WatchedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An added {@code @Bean} on the common configuration shapes: extra class annotations Spring already evaluated,
 * an implemented library interface, and parameterized results told apart by their type arguments. A class
 * annotation changed in the save keeps a named restart.
 */
class AddedBeanClassShapeReloadTest {
    @TempDir Path tmp;

    @Test
    void anEnableSchedulingConfigurationRegistersAnAddedFactory() throws Exception {
        String header = "@Configuration @EnableScheduling public class Config";
        try (var app = app(WatchedApp.springClasspath(), config(header, 0, "")).start()) {
            app.awaitOrFail("READY", "Spring did not start");
            app.awaitWatcherReady();
            probe(app, 0, "missing");
            reload(app, config(header, 1, ADDED), 1);
            probe(app, 1, "1/1:singleton");
            assertNoRestart(app);
        }
    }

    @Test
    void aWebMvcConfigurerConfigurationRegistersAnAddedFactory() throws Exception {
        String servlet = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(p -> Path.of(p).getFileName().toString().startsWith("javax.servlet-api-"))
                .collect(Collectors.joining(File.pathSeparator));
        String header = "@Configuration public class Config implements org.springframework.web.servlet.config.annotation.WebMvcConfigurer";
        String interceptors = "@Override public void addInterceptors(org.springframework.web.servlet.config.annotation.InterceptorRegistry r) { }\n";
        try (var app = app(WatchedApp.springClasspath() + File.pathSeparator + servlet,
                config(header, 0, interceptors)).start()) {
            app.awaitOrFail("READY", "Spring did not start");
            app.awaitWatcherReady();
            probe(app, 0, "missing");
            reload(app, config(header, 1, interceptors + ADDED), 1);
            probe(app, 1, "1/1:singleton");
            assertNoRestart(app);
        }
    }

    @Test
    void aLiteWebMvcConfigurerConfigurationRegistersAnAddedFactory() throws Exception {
        String header = "@Configuration(proxyBeanMethods = false) public class Config "
                + "implements org.springframework.web.servlet.config.annotation.WebMvcConfigurer";
        String interceptors = "@Override public void addInterceptors(org.springframework.web.servlet.config.annotation.InterceptorRegistry r) { }\n";
        try (var app = app(WatchedApp.springClasspath() + File.pathSeparator + servlet(),
                config(header, 0, interceptors)).start()) {
            app.awaitOrFail("READY", "Spring did not start");
            app.awaitWatcherReady();
            probe(app, 0, "missing");
            reload(app, config(header, 1, interceptors + ADDED), 1);
            probe(app, 1, "1/1:singleton");
            assertNoRestart(app);
        }
    }

    private static final String CONFIGURER = "@Configuration public class Config "
            + "implements org.springframework.web.servlet.config.annotation.WebMvcConfigurer";
    private static final String PRODUCT_FACTORY = "@Bean public Product product() { return new Product(7); }\n";
    private static String interceptors(String body) {
        return "@Override public void addInterceptors(org.springframework.web.servlet.config.annotation.InterceptorRegistry r) {"
                + body + " }\n";
    }

    @Test
    void anInterceptorFactoryAddedAndRegisteredInOneSaveIsTheManagedSingleton() throws Exception {
        mvc(PRODUCT_FACTORY + interceptors(""), "0:-:-:ok",
                PRODUCT_FACTORY + interceptors(" r.addInterceptor(myInterceptor());")
                        + "@Bean public MyInterceptor myInterceptor() { return new MyInterceptor(); }\n",
                "1:managed:injected:ok");
    }

    // Adding any method used to re-create the MVC configuration with no configurers, dropping these interceptors.
    @Test
    void aConfigurerSaveThatAddsAMethodKeepsItsInterceptors() throws Exception {
        String registered = interceptors(" r.addInterceptor(new MyInterceptor());");
        mvc(PRODUCT_FACTORY + registered, "1:unmanaged:not-injected:ok",
                PRODUCT_FACTORY + registered + "private int helper() { return 1; }\n", "1:unmanaged:not-injected:ok");
    }

    private void mvc(String startBody, String before, String savedBody, String after) throws Exception {
        try (var app = WatchedApp.in(tmp).classpath(WatchedApp.springClasspath() + File.pathSeparator + servlet())
                .agentArgs("startupDelaySec=1,debounceMs=100").jvmArgs("-Dtest.dir=" + tmp)
                .with("App", MVC_APP).with("Config", config(CONFIGURER, 0, startBody)).with("Product", PRODUCT)
                .with("MyInterceptor", INTERCEPTOR).with("Api", API).with("MvcSetup", MVC_SETUP).start()) {
            app.awaitOrFail("READY", "Spring MVC did not start");
            app.awaitWatcherReady();
            probe(app, 0, before);
            reload(app, config(CONFIGURER, 1, savedBody), 1);
            probe(app, 1, after);
            assertNoRestart(app);
        }
    }

    private static String servlet() {
        return Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(p -> { String n = Path.of(p).getFileName().toString();
                    return n.startsWith("javax.servlet-api-") || n.startsWith("tomcat-embed-core-"); })
                .collect(Collectors.joining(File.pathSeparator));
    }

    private static final String INTERCEPTOR = """
            package app;
            public class MyInterceptor implements org.springframework.web.servlet.HandlerInterceptor {
                @org.springframework.beans.factory.annotation.Autowired public Product product;
            }
            """;

    // MVC is enabled elsewhere, as Boot's auto-configuration does: the configurer only contributes.
    private static final String MVC_SETUP = """
            package app;
            @org.springframework.context.annotation.Configuration
            @org.springframework.web.servlet.config.annotation.EnableWebMvc
            public class MvcSetup { }
            """;

    private static final String API = """
            package app;
            @org.springframework.web.bind.annotation.RestController
            public class Api {
                @org.springframework.web.bind.annotation.GetMapping("/value") public String value() { return "ok"; }
            }
            """;

    // Requests go through MockMvc's dispatcher, the route Reclazz keeps current when MVC singletons are re-created.
    private static final String MVC_APP = """
            package app;
            import java.nio.file.*;
            public class App {
                public static void main(String[] args) throws Exception {
                    var web = new org.springframework.web.context.support.AnnotationConfigWebApplicationContext();
                    web.setServletContext(new org.springframework.mock.web.MockServletContext());
                    web.register(MvcSetup.class, Config.class, Api.class);
                    web.refresh();
                    var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(web).build();
                    Path dir = Path.of(System.getProperty("test.dir"));
                    System.out.println("READY");
                    for (int stage = 0; ; stage++) {
                        while (!Files.exists(dir.resolve("probe" + stage))) Thread.sleep(10);
                        var result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/value")).andReturn();
                        var mine = java.util.Arrays.stream(result.getInterceptors())
                                .filter(i -> i instanceof MyInterceptor).map(MyInterceptor.class::cast).toList();
                        String identity = "-", injected = "-";
                        if (!mine.isEmpty()) {
                            Object bean = web.containsBean("myInterceptor") ? web.getBean("myInterceptor") : null;
                            identity = mine.get(0) == bean ? "managed" : "unmanaged";
                            injected = mine.get(0).product != null ? "injected" : "not-injected";
                        }
                        System.out.println("PROBE" + stage + "=" + mine.size() + ":" + identity + ":" + injected
                                + ":" + result.getResponse().getContentAsString());
                    }
                }
            }
            """;
    @Test
    void parameterizedFactoriesAreSelectedByTheirTypeArguments() throws Exception {
        String header = "@Configuration public class Config";
        String startup = "@Bean public Holder<Long> longHolder() { return new Holder<>(\"long\"); }\n";
        String added = startup
                + "@Bean public Holder<String> textHolder() { return new Holder<>(\"text\"); }\n"
                + "@Bean public Holder<Integer> numberHolder() { return new Holder<>(\"number\"); }\n";
        try (var app = app(WatchedApp.springClasspath(), config(header, 0, startup)).start()) {
            app.awaitOrFail("READY", "Spring did not start");
            app.awaitWatcherReady();
            generics(app, 0, "missing/missing/long|missing/missing/long/missing");
            reload(app, config(header, 1, added), 1);
            generics(app, 1, "text/number/long|text/number/long/number");
            assertNoRestart(app);
        }
    }

    @Test
    void aClassAnnotationChangedInTheSaveStillNeedsANamedRestart() throws Exception {
        String header = "@Configuration @EnableScheduling public class Config";
        String changed = "@Configuration @EnableScheduling @Lazy public class Config";
        try (var app = app(WatchedApp.springClasspath(), config(header, 0, "")).start()) {
            app.awaitOrFail("READY", "Spring did not start");
            app.awaitWatcherReady();
            reload(app, config(changed, 1, ADDED), 1);
            assertTrue(app.awaits("Added @Bean on app.Config needs a restart: added()Lapp/Product;: "
                    + "the class-level annotations changed since startup", 20), app.tail());
            probe(app, 0, "missing");
            // The next save keeps the changed annotation: Spring still has not evaluated it.
            reload(app, config(changed, 2, ADDED + "@Bean public Product other() { return new Product(2); }\n"), 2);
            assertTrue(app.awaits("Added @Bean on app.Config needs a restart: other()Lapp/Product;: "
                    + "the class-level annotations changed since startup", 20), app.tail());
            probe(app, 1, "missing");
        }
    }

    private WatchedApp.Builder app(String classpath, String config) {
        return WatchedApp.in(tmp).classpath(classpath)
                .agentArgs("startupDelaySec=1,debounceMs=100").jvmArgs("-Dtest.dir=" + tmp)
                .with("App", APP).with("Config", config).with("Product", PRODUCT).with("Holder", HOLDER)
                .with("Consumer", CONSUMER);
    }

    private static final String ADDED = "@Bean public Product added() { return new Product(version()); }\n";

    private static String config(String header, int version, String body) {
        return """
                package app;
                import org.springframework.context.annotation.*;
                import org.springframework.scheduling.annotation.EnableScheduling;
                %s {
                    public int version() { return %d; }
                    %s
                }
                """.formatted(header, version, body);
    }

    private void reload(WatchedApp app, String source, int expected) throws Exception {
        app.rewrite("Config", source);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline && reloads(app) < expected) Thread.sleep(25);
        assertEquals(expected, reloads(app), app.tail());
    }

    private static long reloads(WatchedApp app) {
        return app.output().stream().filter(s -> s.contains("Reloaded app.Config")
                || s.contains("Structural reload: app.Config")).count();
    }

    private static void assertNoRestart(WatchedApp app) {
        assertFalse(app.output().stream().anyMatch(s -> s.contains("needs a restart")), app.tail());
    }

    private void probe(WatchedApp app, int stage, String expected) throws Exception {
        Files.createFile(tmp.resolve("probe" + stage));
        app.awaitOrFail("PROBE" + stage + "=", "probe did not run");
        String actual = app.latest("PROBE" + stage + "=");
        System.out.println("[added-bean-shape] " + actual);
        assertEquals("PROBE" + stage + "=" + expected, actual, app.tail());
    }

    private void generics(WatchedApp app, int stage, String expected) throws Exception {
        Files.createFile(tmp.resolve("generic" + stage));
        app.awaitOrFail("GENERIC" + stage + "=", "generic probe did not run");
        String actual = app.latest("GENERIC" + stage + "=");
        System.out.println("[added-bean-shape] " + actual);
        assertEquals("GENERIC" + stage + "=" + expected, actual, app.tail());
    }

    private static final String PRODUCT = """
            package app;
            public class Product {
                public final int value;
                public Product(int value) { this.value = value; }
            }
            """;

    private static final String HOLDER = """
            package app;
            public class Holder<T> {
                public final String label;
                public Holder(String label) { this.label = label; }
            }
            """;

    // Field names differ from the bean names, so a by-name fallback cannot hide a raw registration.
    private static final String CONSUMER = """
            package app;
            import org.springframework.beans.factory.ObjectProvider;
            import org.springframework.beans.factory.annotation.Autowired;
            public class Consumer {
                @Autowired(required = false) Holder<String> a;
                @Autowired(required = false) Holder<Integer> b;
                @Autowired(required = false) Holder<Long> c;
                @Autowired ObjectProvider<Holder<Integer>> d;
                String describe() {
                    Holder<Integer> provided = d.getIfAvailable();
                    return label(a) + "/" + label(b) + "/" + label(c) + "/" + label(provided);
                }
                static String label(Holder<?> holder) { return holder == null ? "missing" : holder.label; }
            }
            """;

    private static final String APP = """
            package app;
            import java.nio.file.*;
            import org.springframework.context.annotation.*;
            import org.springframework.core.ResolvableType;
            public class App {
                public static void main(String[] args) throws Exception {
                    var context = new AnnotationConfigApplicationContext(Config.class);
                    Path dir = Path.of(System.getProperty("test.dir"));
                    System.out.println("READY");
                    int probe = 0, generic = 0;
                    while (true) {
                        if (Files.exists(dir.resolve("probe" + probe))) {
                            Product product = context.getBeanProvider(Product.class).getIfAvailable();
                            String value = "missing";
                            if (product != null) {
                                Product named = (Product) context.getBean("added");
                                value = product.value + "/" + named.value
                                        + (product == context.getBean(Product.class) ? ":singleton" : ":duplicate");
                            }
                            System.out.println("PROBE" + probe++ + "=" + value);
                        }
                        if (Files.exists(dir.resolve("generic" + generic))) {
                            String byType = String.join("/", lookup(context, String.class), lookup(context, Integer.class),
                                    lookup(context, Long.class));
                            Consumer consumer = context.getAutowireCapableBeanFactory().createBean(Consumer.class);
                            System.out.println("GENERIC" + generic++ + "=" + byType + "|" + consumer.describe());
                        }
                        Thread.sleep(10);
                    }
                }
                static String lookup(AnnotationConfigApplicationContext context, Class<?> argument) {
                    Object holder = context.getBeanProvider(ResolvableType.forClassWithGenerics(Holder.class, argument)).getIfAvailable();
                    return holder == null ? "missing" : ((Holder<?>) holder).label;
                }
            }
            """;
}
