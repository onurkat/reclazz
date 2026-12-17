/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e;

import com.onurkat.reclazz.e2e.harness.WatchedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import static com.onurkat.reclazz.e2e.AddedSecuredEndpointHttpReloadTest.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * SAP Commerce OCC shape: Spring XML {@code <aop:config>} with an aspect on an annotation
 * its endpoints carry (as OCC's site channel restriction), an advisor on another class
 * and JSR-107 caching, next to modern method security. An added secured endpoint without that
 * annotation is served and checked; one carrying it is refused before its body runs.
 */
class XmlAspectAddedEndpointHttpReloadTest {
    @TempDir Path tmp;

    private static final String XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <beans xmlns="http://www.springframework.org/schema/beans"
                   xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                   xmlns:aop="http://www.springframework.org/schema/aop"
                   xsi:schemaLocation="http://www.springframework.org/schema/beans https://www.springframework.org/schema/beans/spring-beans.xsd
                       http://www.springframework.org/schema/aop https://www.springframework.org/schema/aop/spring-aop.xsd">
                <bean id="channelAspect" class="app.ChannelAspect"/>
                <bean id="counting" class="app.Counting"/>
                <bean id="cacheManager" class="org.springframework.cache.concurrent.ConcurrentMapCacheManager"/>
                <aop:config proxy-target-class="true">
                    <aop:advisor advice-ref="counting" pointcut="execution(* java.lang.String.trim(..))"/>
                    <aop:aspect ref="channelAspect">
                        <aop:around method="check" pointcut="@annotation(app.Channel)"/>
                    </aop:aspect>
                </aop:config>
            </beans>
            """;
    private static final String CHANNEL = """
            package app;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME) @Target(ElementType.METHOD) public @interface Channel { }
            """;
    private static final String ASPECT = """
            package app;
            public class ChannelAspect {
                public Object check(org.aspectj.lang.ProceedingJoinPoint point) throws Throwable {
                    Object result = point.proceed();
                    return result + "|channel";
                }
            }
            """;
    private static final String COUNTING = """
            package app;
            public class Counting implements org.aopalliance.intercept.MethodInterceptor {
                public Object invoke(org.aopalliance.intercept.MethodInvocation invocation) throws Throwable { return invocation.proceed(); }
            }
            """;
    private static String controller(String added) {
        return """
                package app;
                import org.springframework.web.bind.annotation.*;
                @RestController @RequestMapping("/api") public class Controller {
                    @Channel @org.springframework.security.access.annotation.Secured("ROLE_ADMIN") @GetMapping("/existing") public String existing() { return "existing-body"; }
                    %s
                }
                """.formatted(added);
    }

    @Test void xmlAspectsDecideByWhatTheAddedEndpointCarries() throws Exception {
        Files.writeString(tmp.resolve("aop.xml"), XML);
        String security = "@org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity(securedEnabled=true)"
                + " @org.springframework.cache.annotation.EnableCaching(proxyTargetClass=true)"
                + " @org.springframework.context.annotation.ImportResource(\"file:${probe.dir}/aop.xml\")";
        String aspectj = java.util.Arrays.stream(System.getProperty("java.class.path").split(java.io.File.pathSeparator))
                .filter(entry -> entry.contains("aspectjweaver")).findFirst().orElseThrow();
        // JSR-107 on the application classpath adds Spring's JCache advisor next to the others.
        String jcache = System.getProperty("reclazz.jcache.classpath");
        assertNotNull(jcache, "reclazz.jcache.classpath is set by the Spring test tasks");
        var builder = WatchedApp.in(tmp).classpath(ValidationConstraintReloadTest.nativeClasspath() + java.io.File.pathSeparator + aspectj
                        + java.io.File.pathSeparator + jcache)
                .agentArgs("startupDelaySec=1,debounceMs=100,verbose=true").jvmArgs("-Dprobe.dir=" + tmp)
                .with("App", APP.replace("SERVLET", "jakarta").replace("SECURITY", security)
                        )
                .with("Channel", CHANNEL).with("ChannelAspect", ASPECT).with("Counting", COUNTING)
                .with("Controller", controller(""));
        var client = HttpClient.newHttpClient();
        try (var app = builder.start()) {
            app.awaitOrFail("PORT=", "native servlet did not start");
            app.awaitWatcherReady();
            int port = Integer.parseInt(app.latest("PORT=").substring(5));
            check(client, port, "/existing", "ROLE_USER", false, null);
            check(client, port, "/existing", "ROLE_ADMIN", true, "existing-body|channel");

            app.rewrite("Controller", controller("@org.springframework.security.access.annotation.Secured(\"ROLE_ADMIN\") @GetMapping(\"/added\") public String added() { return \"added-body\"; }"));
            settle(app, 1);
            assertFalse(app.output().stream().anyMatch(s -> s.contains("Added Spring operation refused")), app.tail());
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
            while (true) {
                try {
                    check(client, port, "/added", "ROLE_USER", false, null);
                    check(client, port, "/added", "ROLE_ADMIN", true, "added-body");
                    break;
                } catch (AssertionError notYet) {
                    if (System.nanoTime() >= until) throw notYet;
                    Thread.sleep(25);
                }
            }

            app.rewrite("Controller", controller("@Channel @org.springframework.security.access.annotation.Secured(\"ROLE_ADMIN\") @GetMapping(\"/added\") public String added() { return \"added-body\"; }"));
            settle(app, 2);
            for (int i = 0; i < 3; i++) {
                var response = get(client, port, "/added", "ROLE_ADMIN");
                assertFalse(response.body().contains("added-body"), "aspect skipped: " + response.body());
            }
            assertTrue(app.output().stream().anyMatch(s -> s.contains("advisor org.springframework.aop.aspectj.AspectJPointcutAdvisor")),
                    String.join("\n", app.output().stream().filter(s -> s.contains("refused") || s.contains("Structural reload")).distinct().toList()));
            check(client, port, "/existing", "ROLE_ADMIN", true, "existing-body|channel");
        }
    }

    private static void settle(WatchedApp app, int reloads) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        while (app.output().stream().filter(s -> s.contains("Structural reload: app.Controller ")).count() < reloads && System.nanoTime() < until) Thread.sleep(20);
        Thread.sleep(300);
    }
}
