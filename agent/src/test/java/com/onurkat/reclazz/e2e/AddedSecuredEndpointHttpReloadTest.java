/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e;

import com.onurkat.reclazz.e2e.harness.WatchedApp;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A secured endpoint added to an existing controller, over real HTTP: it answers
 * allowed users, denies the others like the existing secured endpoint, or the
 * save itself asks for a restart and the added body never runs.
 */
class AddedSecuredEndpointHttpReloadTest {
    enum Base {
        NONE("", "", true), PLAIN("public abstract class Base { protected String tenant() { return \"t\"; } }", "extends Base", true),
        CONTROLLER("@org.springframework.stereotype.Controller public class Base { }", "extends Base", true),
        POLICY("@org.springframework.security.access.prepost.PreAuthorize(\"isAuthenticated()\") public abstract class Base { }", "extends Base", false),
        MAPPING("@org.springframework.web.bind.annotation.RequestMapping(\"/base\") public abstract class Base { }", "extends Base", false);
        final String source, clause; final boolean supported;
        Base(String source, String clause, boolean supported) { this.source = source; this.clause = clause; this.supported = supported; }
    }
    @TempDir Path tmp;
    static String servlet() {
        try { Class.forName("jakarta.servlet.http.HttpServletRequest"); return "jakarta"; } catch (ClassNotFoundException e) { return "javax"; }
    }
    String security() { return "@org.springframework.security.config.annotation.method.configuration.EnableGlobalMethodSecurity(prePostEnabled=true,proxyTargetClass=true)"; }
    String rule() { return "@org.springframework.security.access.prepost.PreAuthorize(\"hasAuthority('ROLE_ADMIN')\")"; }

    @ParameterizedTest @EnumSource(Base.class)
    void addedSecuredEndpointMatchesRestartOrAsksForOneOnSave(Base base) throws Exception {
        var builder = WatchedApp.in(tmp).classpath(ValidationConstraintReloadTest.nativeClasspath())
                .agentArgs("startupDelaySec=1,debounceMs=100,verbose=true").jvmArgs("-Dprobe.dir=" + tmp)
                .with("App", APP.replace("SERVLET", servlet()).replace("SECURITY", security())).with("Controller", controller(base, false));
        if (!base.source.isEmpty()) builder.with("Base", "package app;\n" + base.source);
        var client = HttpClient.newHttpClient();
        try (var app = builder.start()) {
            app.awaitOrFail("PORT=", "native servlet did not start");
            app.awaitWatcherReady();
            int port = Integer.parseInt(app.latest("PORT=").substring(5));
            check(client, port, "/existing", "ROLE_USER", false, null);
            check(client, port, "/existing", "ROLE_ADMIN", true, "existing-body");
            assertEquals(404, get(client, port, "/added", "ROLE_ADMIN").statusCode());
            app.rewrite("Controller", controller(base, true));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
            while (app.output().stream().noneMatch(s -> s.contains("Structural reload: app.Controller ")) && System.nanoTime() < until) Thread.sleep(20);
            Thread.sleep(300);
            boolean refusedOnSave = app.output().stream().anyMatch(s -> s.contains("Added Spring operation refused for app.Controller.added"));
            assertEquals(!base.supported, refusedOnSave, app.tail());
            check(client, port, "/existing", "ROLE_USER", false, null);
            check(client, port, "/existing", "ROLE_ADMIN", true, "existing-body");
            if (base.supported) {
                long settled = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
                while (true) {
                    try {
                        check(client, port, "/added", "ROLE_USER", false, null);
                        check(client, port, "/added", "ROLE_ADMIN", true, "added-body");
                        break;
                    } catch (AssertionError notSettled) {
                        if (System.nanoTime() >= settled) throw notSettled;
                        Thread.sleep(25);
                    }
                }
            } else {
                for (String role : new String[]{"ROLE_USER", "ROLE_ADMIN"})
                    assertFalse(get(client, port, "/added", role).body().contains("added-body"), "refused body ran for " + role);
            }
        }
    }
    static HttpResponse<String> get(HttpClient client, int port, String path, String role) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api" + path)).header("X-Role", role)
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
    static void check(HttpClient client, int port, String path, String role, boolean allowed, String body) throws Exception {
        var response = get(client, port, path, role);
        if (allowed) { assertEquals(200, response.statusCode(), response.body()); assertEquals(body, response.body()); }
        else { assertNotEquals(200, response.statusCode(), response.body()); assertFalse(response.body().contains("-body"), response.body()); }
    }
    private String controller(Base base, boolean added) {
        return """
                package app;
                import org.springframework.web.bind.annotation.*;
                @CoreComponent @RestController @RequestMapping("/api") public class Controller %s {
                    %s @GetMapping("/existing") public String existing() { return "existing-body"; }
                    %s
                }
                """.formatted(base.clause, rule(), added ? rule() + " @GetMapping(\"/added\") @ResponseStatus(org.springframework.http.HttpStatus.OK) public String added() { return \"added-body\"; }" : "");
    }
    static final String APP = """
            package app;
            import java.lang.annotation.*;
            import java.nio.file.*;
            import org.springframework.context.annotation.*;
            import org.springframework.web.servlet.config.annotation.*;
            import org.springframework.web.servlet.HandlerInterceptor;
            import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
            import org.springframework.web.servlet.DispatcherServlet;
            import org.springframework.security.core.context.SecurityContextHolder;
            import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
            import org.springframework.security.core.authority.AuthorityUtils;
            @Retention(RetentionPolicy.RUNTIME) @Target(ElementType.TYPE) @Conditional(Always.class) @interface CoreComponent { }
            class Always implements Condition {
                public boolean matches(ConditionContext c, org.springframework.core.type.AnnotatedTypeMetadata m) { return true; }
            }
            @Configuration @EnableWebMvc @ComponentScan("app") SECURITY
            public class App implements WebMvcConfigurer {
                public void addInterceptors(InterceptorRegistry registry) {
                    registry.addInterceptor(new HandlerInterceptor() {
                        public boolean preHandle(SERVLET.servlet.http.HttpServletRequest q, SERVLET.servlet.http.HttpServletResponse s, Object h) {
                            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("u", "x",
                                    AuthorityUtils.createAuthorityList(q.getHeader("X-Role"))));
                            return true;
                        }
                    });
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
                    Thread.sleep(120000);
                }
            }
            """;
}
