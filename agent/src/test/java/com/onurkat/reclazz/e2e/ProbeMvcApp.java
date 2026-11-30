/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e;

import com.onurkat.reclazz.e2e.harness.WatchedApp;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A Boot-shaped Spring MVC app on embedded Tomcat for the fact-finding probes:
 * a shared ObjectMapper bean behind the Jackson converter, a
 * LocalValidatorFactoryBean, a MethodValidationPostProcessor, and CGLIB
 * transaction proxies, the way Spring Boot wires them by default.
 */
final class ProbeMvcApp {
    private ProbeMvcApp() { }

    static final String APP = """
            package app;
            import java.nio.file.*;
            import org.springframework.context.annotation.*;
            import org.springframework.web.servlet.config.annotation.*;
            import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
            import org.springframework.web.servlet.DispatcherServlet;
            @Configuration @EnableWebMvc @ComponentScan("app")
            @org.springframework.transaction.annotation.EnableTransactionManagement(proxyTargetClass = true)
            public class App implements WebMvcConfigurer {
                @Bean public String nonce() { return java.util.UUID.randomUUID().toString(); }
                @Bean public com.fasterxml.jackson.databind.ObjectMapper objectMapper() {
                    // Spring Boot's default: unknown JSON properties are ignored, not rejected.
                    return new com.fasterxml.jackson.databind.ObjectMapper()
                            .disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
                }
                @Bean public org.springframework.validation.beanvalidation.LocalValidatorFactoryBean validator() {
                    return new org.springframework.validation.beanvalidation.LocalValidatorFactoryBean();
                }
                @Bean public static org.springframework.validation.beanvalidation.MethodValidationPostProcessor methodValidation() {
                    var processor = new org.springframework.validation.beanvalidation.MethodValidationPostProcessor();
                    processor.setProxyTargetClass(true);
                    return processor;
                }
                @Bean public org.springframework.transaction.PlatformTransactionManager transactionManager() {
                    return new org.springframework.transaction.support.AbstractPlatformTransactionManager() {
                        protected Object doGetTransaction() { return new Object(); }
                        protected void doBegin(Object tx, org.springframework.transaction.TransactionDefinition d) { }
                        protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus s) { }
                        protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus s) { }
                    };
                }
                @Override public org.springframework.validation.Validator getValidator() { return validator(); }
                @Override public void configureMessageConverters(java.util.List<org.springframework.http.converter.HttpMessageConverter<?>> converters) {
                    converters.add(new org.springframework.http.converter.StringHttpMessageConverter());
                    converters.add(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(objectMapper()));
                }
                public static void main(String[] args) throws Exception {
                    Path base = Files.createDirectories(Path.of(System.getProperty("probe.dir"), "tomcat"));
                    var tomcat = new org.apache.catalina.startup.Tomcat(); tomcat.setBaseDir(base.toString()); tomcat.setPort(0);
                    tomcat.getConnector().setProperty("address", "127.0.0.1");
                    var context = tomcat.addContext("", base.toString()); context.setParentClassLoader(App.class.getClassLoader());
                    var spring = new AnnotationConfigWebApplicationContext(); spring.setClassLoader(App.class.getClassLoader()); spring.register(App.class);
                    var servlet = org.apache.catalina.startup.Tomcat.addServlet(context, "mvc", new DispatcherServlet(spring));
                    servlet.setLoadOnStartup(1); context.addServletMappingDecoded("/", "mvc");
                    tomcat.start(); System.out.println("PORT=" + tomcat.getConnector().getLocalPort());
                    Runtime.getRuntime().addShutdownHook(new Thread(() -> { try { tomcat.stop(); tomcat.destroy(); } catch (Exception ignored) { } }));
                    Thread.sleep(180000);
                }
            }
            """;

    static WatchedApp.Builder builder(java.nio.file.Path tmp) {
        return builder(tmp, "", APP);
    }

    /** The same app with extra jars and an edited App source (for example another {@code @Enable...}). */
    static WatchedApp.Builder builder(java.nio.file.Path tmp, String extraClasspath, String app) {
        String cp = ValidationConstraintReloadTest.nativeClasspath()
                + (extraClasspath.isEmpty() ? "" : java.io.File.pathSeparator + extraClasspath);
        return WatchedApp.in(tmp).classpath(cp)
                .agentArgs("startupDelaySec=1,debounceMs=100,verbose=true")
                .jvmArgs("-Dprobe.dir=" + tmp).with("App", app);
    }

    static String jar(String prefix) {
        return java.util.Arrays.stream(System.getProperty("java.class.path").split(java.io.File.pathSeparator))
                .filter(p -> java.nio.file.Path.of(p).getFileName().toString().startsWith(prefix)).findFirst().orElseThrow();
    }

    static int port(WatchedApp app) {
        app.awaitOrFail("PORT=", "servlet app did not start");
        app.awaitWatcherReady();
        return Integer.parseInt(app.latest("PORT=").substring(5));
    }

    static HttpResponse<String> get(int port, String path) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    static HttpResponse<String> postJson(int port, String path, String json) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    static long reloads(WatchedApp app, String simpleName) {
        return app.output().stream().filter(s -> s.contains("Reloaded app." + simpleName + " ")
                || s.contains("Reloaded app." + simpleName + ":")
                || s.contains("Structural reload: app." + simpleName + " ")).count();
    }

    static void awaitReload(WatchedApp app, String simpleName, int count) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        while (reloads(app, simpleName) < count && System.nanoTime() < until) Thread.sleep(25);
        // A nested class reloads under its outer name too, so count at least.
        assertTrue(reloads(app, simpleName) >= count, app.tail());
    }

    /** Polls until the response matches, then returns it; returns the last response when it never does. */
    static HttpResponse<String> settle(java.util.concurrent.Callable<HttpResponse<String>> call,
            java.util.function.Predicate<HttpResponse<String>> done) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        HttpResponse<String> last = call.call();
        while (!done.test(last) && System.nanoTime() < until) { Thread.sleep(100); last = call.call(); }
        return last;
    }

    static java.util.List<String> lines(WatchedApp app, String... needles) {
        return app.output().stream().filter(s -> java.util.Arrays.stream(needles).anyMatch(s::contains)).toList();
    }
}
