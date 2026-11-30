/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import static com.onurkat.reclazz.e2e.ProbeMvcApp.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Probe P1: a plain public method added to a bean that is proxied because
 * another method is {@code @Transactional}, on a class that also carries an
 * ordinary runtime annotation; and a new endpoint added to such a controller.
 */
class ProbeAddedMethodOnAnnotatedProxyTest {
    @TempDir Path tmp;

    private static final String PLAIN = "public String added(String name) { return \"added:\" + name; }";
    private static final String STALE = "metadata may still be stale";

    /** Control: only {@code @Service} on the class. Works like after a restart, without a restart warning. */
    @Test void addedPlainServiceMethodOnTransactionalService() throws Exception { service(""); }

    /**
     * A plain method added to a {@code @Transactional}-proxied service whose
     * class also carries an inert runtime annotation. Before the fix the call
     * answered HTTP 500 "Added Spring operation refused for app.Greeter.added
     * [greeter]: unsupported class annotation ...", announced at save time
     * only by the generic "cache/transaction metadata may still be stale" warning.
     */
    @ParameterizedTest(name = "addedPlainServiceMethodWithClassAnnotation [{0}]")
    @ValueSource(strings = {"@org.springframework.validation.annotation.Validated",
            "@org.springframework.context.annotation.Primary", "@org.springframework.context.annotation.Lazy",
            "@org.springframework.beans.factory.annotation.Qualifier(\"q\")",
            "@org.springframework.context.annotation.Profile(\"default\")",
            "@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = \"probe.absent\", matchIfMissing = true)",
            "@org.springframework.context.annotation.Primary @org.springframework.validation.annotation.Validated"})
    void addedPlainServiceMethodWithClassAnnotation(String classAnnotation) throws Exception { service(classAnnotation); }

    /** The added plain service method is called from the hot-compiled controller. */
    private void service(String classAnnotation) throws Exception {
        try (var app = builder(tmp).with("Greeter", greeter(classAnnotation, ""))
                .with("Controller", caller(false)).start()) {
            int port = port(app);
            String nonce = get(port, "/nonce").body();
            assertEquals("existing:true", get(port, "/existing").body(), app.tail());
            assertEquals("none", get(port, "/call").body());
            app.rewriteAll(Map.of("Greeter", greeter(classAnnotation, PLAIN), "Controller", caller(true)));
            awaitReload(app, "Controller", 1);
            HttpResponse<String> response = settle(() -> get(port, "/call"), r -> r.statusCode() == 200 && r.body().equals("added:x"));
            assertEquals(200, response.statusCode(), response.body() + "\n" + app.tail());
            assertEquals("added:x", response.body());
            assertEquals("existing:true", get(port, "/existing").body(), "existing transactional method kept its advice");
            assertEquals(nonce, get(port, "/nonce").body(), "context was restarted");
            assertEquals(List.of(), lines(app, STALE, "Added Spring operation refused"), "no restart warning for a plain added method");
        }
    }

    /**
     * Unchanged behaviour for an added method that takes advice of its own on
     * such a class: the call is still held with a named refusal, never run
     * without its transaction.
     */
    @ParameterizedTest(name = "addedTransactionalMethodWithClassAnnotationIsStillRefused [{0}]")
    @ValueSource(strings = {"@org.springframework.context.annotation.Primary", "@org.springframework.validation.annotation.Validated"})
    void addedTransactionalMethodWithClassAnnotationIsStillRefused(String classAnnotation) throws Exception {
        refused(classAnnotation, "@org.springframework.transaction.annotation.Transactional " + PLAIN, "unsupported class annotation");
    }

    /**
     * A constrained parameter on an added method of a {@code @Validated}
     * class needs Spring's method validation, which the added-method route
     * does not apply: it stays a named refusal rather than skipping validation.
     */
    @Test void addedConstrainedMethodOnValidatedClassIsRefused() throws Exception {
        refused("@org.springframework.validation.annotation.Validated",
                "public String added(@javax.validation.constraints.NotBlank String name) { return \"added:\" + name; }",
                "additional proxy advisor");
    }

    private void refused(String classAnnotation, String added, String reason) throws Exception {
        try (var app = builder(tmp).with("Greeter", greeter(classAnnotation, ""))
                .with("Controller", caller(false)).start()) {
            int port = port(app);
            assertEquals("existing:true", get(port, "/existing").body(), app.tail());
            app.rewriteAll(Map.of("Greeter", greeter(classAnnotation, added), "Controller", caller(true)));
            awaitReload(app, "Controller", 1);
            HttpResponse<String> response = settle(() -> get(port, "/call"), r -> r.statusCode() == 500);
            assertEquals(500, response.statusCode(), response.body() + "\n" + app.tail());
            assertTrue(response.body().contains("Added Spring operation refused for app.Greeter.added"), response.body());
            app.awaitOrFail("Added Spring operation refused for app.Greeter.added", "refusal was not named in the log");
            assertTrue(lines(app, "Added Spring operation refused").stream().anyMatch(s -> s.contains(reason)), app.tail());
            assertEquals("existing:true", get(port, "/existing").body(), "existing transactional method kept its advice");
        }
    }

    /**
     * A plain method with generic types in its signature on a
     * {@code @Transactional}-proxied service. Before the E1 follow-up it was
     * refused "generic operation metadata" although it takes no advice.
     */
    @ParameterizedTest(name = "addedGenericPlainServiceMethod [{0}]")
    @ValueSource(strings = {"", "@org.springframework.context.annotation.Primary"})
    void addedGenericPlainServiceMethod(String classAnnotation) throws Exception {
        String added = """
                public java.util.List<String> names(java.util.Map<String, Integer> counts) {
                    return new java.util.TreeMap<>(counts).entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList();
                }
                """;
        try (var app = builder(tmp).with("Greeter", greeter(classAnnotation, ""))
                .with("Controller", caller(false)).start()) {
            int port = port(app);
            assertEquals("existing:true", get(port, "/existing").body(), app.tail());
            app.rewriteAll(Map.of("Greeter", greeter(classAnnotation, added),
                    "Controller", caller("greeter.existing()", "\"\" + greeter.names(java.util.Map.of(\"b\", 2, \"a\", 1))")));
            awaitReload(app, "Controller", 1);
            HttpResponse<String> response = settle(() -> get(port, "/call"), r -> r.statusCode() == 200);
            assertEquals(200, response.statusCode(), response.body() + "\n" + app.tail());
            assertEquals("[a=1, b=2]", response.body());
            assertEquals(List.of(), lines(app, STALE, "Added Spring operation refused"), "no restart warning for a plain added method");
        }
    }

    /**
     * A plain method added to a bean whose class is asynchronous (class-level
     * {@code @Async}, an annotation meta-annotated with it, or a custom
     * {@code @EnableAsync(annotation=...)} type). After a restart it would run
     * on the executor; it must never silently run on the caller thread. Either
     * it runs on the executor or the call is refused with a name.
     */
    @ParameterizedTest(name = "addedPlainMethodOnAsyncClassIsNeverRunSynchronously [{0}]")
    @ValueSource(strings = {"async", "meta-async", "custom-type", "async-without-transaction"})
    void addedPlainMethodOnAsyncClassIsNeverRunSynchronously(String shape) throws Exception {
        String enable = shape.equals("custom-type")
                ? "@org.springframework.scheduling.annotation.EnableAsync(proxyTargetClass = true, annotation = Background.class)"
                : "@org.springframework.scheduling.annotation.EnableAsync(proxyTargetClass = true)";
        String appSource = ProbeMvcApp.APP.replace("@Configuration @EnableWebMvc", enable + " @Configuration @EnableWebMvc");
        String background = """
                package app;
                %s
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                @java.lang.annotation.Target({java.lang.annotation.ElementType.TYPE, java.lang.annotation.ElementType.METHOD})
                public @interface Background { }
                """.formatted(shape.equals("meta-async") ? "@org.springframework.scheduling.annotation.Async" : "");
        String classAnnotation = shape.startsWith("async") ? "@org.springframework.scheduling.annotation.Async" : "@Background";
        String existing = """
                public java.util.concurrent.CompletableFuture<String> existing() {
                    return java.util.concurrent.CompletableFuture.completedFuture(Thread.currentThread().getName());
                }
                """;
        String before = "package app; @org.springframework.stereotype.Service " + classAnnotation
                + " public class Greeter { " + (shape.contains("without-transaction") ? "" : "@org.springframework.transaction.annotation.Transactional ") + existing + " %s }";
        String added = """
                public java.util.concurrent.CompletableFuture<String> added(String name) {
                    return java.util.concurrent.CompletableFuture.completedFuture(Thread.currentThread().getName());
                }
                """;
        String call = "Thread.currentThread().getName() + \"|\" + greeter.%s.get()";
        try (var app = builder(tmp, "", appSource).with("Background", background)
                .with("Greeter", before.formatted("")).with("Controller", caller(call.formatted("existing()"), "\"none\"")).start()) {
            int port = port(app);
            String[] warm = get(port, "/existing").body().split("\\|");
            assertEquals(2, warm.length, app.tail());
            assertNotEquals(warm[0], warm[1], "the existing method must run on the executor for this probe");
            app.rewriteAll(Map.of("Greeter", before.formatted(added),
                    "Controller", caller(call.formatted("existing()"), call.formatted("added(\"x\")"))));
            awaitReload(app, "Controller", 1);
            HttpResponse<String> response = settle(() -> get(port, "/call"), r -> !r.body().equals("none")); System.out.println("[probe async " + shape + "] " + response.statusCode() + " " + lines(app, "Added Spring operation refused for app.Greeter.added"));
            if (response.statusCode() == 500) {
                assertTrue(response.body().contains("Added Spring operation refused for app.Greeter.added"), response.body());
                app.awaitOrFail("Added Spring operation refused for app.Greeter.added", "refusal was not named in the log");
            } else {
                assertEquals(200, response.statusCode(), response.body() + "\n" + app.tail());
                String[] threads = response.body().split("\\|");
                assertNotEquals(threads[0], threads[1], "added method ran synchronously on the caller thread: " + response.body());
            }
        }
    }

    /**
     * A custom {@code @Aspect} whose pointcut matches every Greeter method,
     * the new one included. After a restart the aspect wraps the new method;
     * it must be either applied or refused with a name, never skipped.
     */
    @Test void addedPlainMethodMatchedByCustomAspectIsNeverSilentlyUnadvised() throws Exception {
        String appSource = ProbeMvcApp.APP.replace("@Configuration @EnableWebMvc",
                "@org.springframework.context.annotation.EnableAspectJAutoProxy(proxyTargetClass = true) @Configuration @EnableWebMvc");
        String tracer = """
                package app;
                @org.aspectj.lang.annotation.Aspect @org.springframework.stereotype.Component
                public class Tracer {
                    @org.aspectj.lang.annotation.Around("execution(* app.Greeter.*(..))")
                    public Object around(org.aspectj.lang.ProceedingJoinPoint point) throws Throwable { return "traced:" + point.proceed(); }
                }
                """;
        try (var app = builder(tmp, jar("aspectjweaver-"), appSource).with("Tracer", tracer)
                .with("Greeter", greeter("", "")).with("Controller", caller(false)).start()) {
            int port = port(app);
            assertEquals("traced:existing:true", get(port, "/existing").body(), app.tail());
            app.rewriteAll(Map.of("Greeter", greeter("", PLAIN), "Controller", caller(true)));
            awaitReload(app, "Controller", 1);
            HttpResponse<String> response = settle(() -> get(port, "/call"), r -> !r.body().equals("none")); System.out.println("[probe aspect] " + response.statusCode() + " " + lines(app, "Added Spring operation refused for app.Greeter.added"));
            if (response.statusCode() == 500) {
                assertTrue(response.body().contains("Added Spring operation refused for app.Greeter.added"), response.body());
                app.awaitOrFail("Added Spring operation refused for app.Greeter.added", "refusal was not named in the log");
            } else {
                assertEquals(200, response.statusCode(), response.body() + "\n" + app.tail());
                assertEquals("traced:added:x", response.body(), "the aspect was silently skipped");
            }
            assertEquals("traced:existing:true", get(port, "/existing").body());
        }
    }

    /** A class-level {@code @Validated} controller (CGLIB method-validation proxy, no transaction). Works. */
    @Test void addedEndpointOnValidatedController() throws Exception { endpoint("validated-class"); }

    /**
     * A new endpoint on a controller proxied by a {@code @Transactional}
     * method. Before the fix the save logged "... added handlers mapped; 1
     * thing now waits on a restart" and GET /added answered HTTP 500 "Added
     * Spring operation refused for app.Controller.added [controller]:
     * unsupported method annotation .../GetMapping;".
     */
    @ParameterizedTest(name = "addedEndpointOnTransactionalController [{0}]")
    @ValueSource(strings = {"tx-method", "tx-method+validated-class", "tx-method+request-mapping"})
    void addedEndpointOnTransactionalController(String shape) throws Exception { endpoint(shape); }

    /** A new @GetMapping on a controller that is proxied for another reason. */
    private void endpoint(String shape) throws Exception {
        try (var app = builder(tmp).with("Greeter", greeter("", ""))
                .with("Controller", endpointController(shape, false)).start()) {
            int port = port(app);
            String nonce = get(port, "/nonce").body();
            assertEquals(404, get(port, "/added").statusCode());
            assertEquals("true", get(port, "/proxied").body(), "the controller must be a CGLIB proxy for this probe");
            assertEquals(shape.contains("tx") ? "existing:true" : "existing:false", get(port, "/existing").body(), app.tail());
            app.rewrite("Controller", endpointController(shape, true));
            awaitReload(app, "Controller", 1);
            HttpResponse<String> response = settle(() -> get(port, "/added"), r -> r.statusCode() == 200);
            assertEquals(200, response.statusCode(), response.body() + "\n" + app.tail());
            assertEquals("added-endpoint", response.body());
            assertEquals(shape.contains("tx") ? "existing:true" : "existing:false", get(port, "/existing").body());
            assertEquals(nonce, get(port, "/nonce").body(), "context was restarted");
            assertEquals(List.of(), lines(app, STALE, "Added Spring operation refused", "now waits on a restart",
                    "now wait on a restart"), "no restart warning for an added endpoint");
        }
    }

    private static String greeter(String classAnnotation, String added) {
        return """
                package app;
                @org.springframework.stereotype.Service %s
                public class Greeter {
                    @org.springframework.transaction.annotation.Transactional public String existing() {
                        return "existing:" + org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive();
                    }
                    %s
                }
                """.formatted(classAnnotation, added);
    }

    private static String caller(boolean added) {
        return caller("greeter.existing()", added ? "greeter.added(\"x\")" : "\"none\"");
    }

    private static String caller(String existing, String call) {
        return """
                package app;
                import org.springframework.web.bind.annotation.*;
                @RestController public class Controller {
                    private final Greeter greeter;
                    private final org.springframework.context.ApplicationContext context;
                    public Controller(Greeter greeter, org.springframework.context.ApplicationContext context) { this.greeter = greeter; this.context = context; }
                    @GetMapping("/nonce") public String nonce() { return context.getBean("nonce", String.class); }
                    @GetMapping("/existing") public String existing() throws Exception { return %s; }
                    @GetMapping("/call") public String call() throws Exception { return %s; }
                }
                """.formatted(existing, call);
    }

    private static String endpointController(String shape, boolean added) {
        return """
                package app;
                import org.springframework.web.bind.annotation.*;
                @RestController %s %s public class Controller {
                    private final org.springframework.context.ApplicationContext context;
                    public Controller(org.springframework.context.ApplicationContext context) { this.context = context; }
                    @GetMapping("/nonce") public String nonce() { return context.getBean("nonce", String.class); }
                    @GetMapping("/proxied") public String proxied() {
                        return "" + org.springframework.aop.support.AopUtils.isCglibProxy(context.getBean(Controller.class));
                    }
                    %s @GetMapping("/existing") public String existing() {
                        return "existing:" + org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive();
                    }
                    %s
                }
                """.formatted(shape.contains("validated") ? "@org.springframework.validation.annotation.Validated" : "",
                shape.contains("request-mapping") ? "@RequestMapping(\"/\")" : "",
                shape.contains("tx") ? "@org.springframework.transaction.annotation.Transactional" : "",
                added ? "@GetMapping(\"/added\") public String added() { return \"added-endpoint\"; }" : "");
    }
}
