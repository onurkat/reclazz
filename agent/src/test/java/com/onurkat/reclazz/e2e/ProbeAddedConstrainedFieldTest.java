/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import static com.onurkat.reclazz.e2e.ProbeMvcApp.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Probe P4: a new {@code @NotBlank} field, with its getter and setter, added
 * to a request DTO that a running controller takes as {@code @Valid
 * @RequestBody}. A blank value must be rejected with 400, as after a restart.
 */
class ProbeAddedConstrainedFieldTest {
    @TempDir Path tmp;

    @Test void addedNotBlankFieldIsEnforced() throws Exception {
        try (var app = builder(tmp).with("Signup", signup(false)).with("Controller", CONTROLLER).start()) {
            int port = port(app);
            String nonce = get(port, "/nonce").body();
            // Warm MVC, Jackson and the validator's metadata cache with the old shape.
            var warm = postJson(port, "/signup", "{\"email\":\"a@x\",\"nickname\":\"\"}");
            assertEquals(200, warm.statusCode(), warm.body() + app.tail());
            assertEquals(400, postJson(port, "/signup", "{\"email\":\"\"}").statusCode(), "existing constraint works before the save");
            assertEquals(1, Integer.parseInt(get(port, "/calls").body()));
            app.rewrite("Signup", signup(true));
            awaitReload(app, "Signup", 1);
            HttpResponse<String> blank = settle(() -> postJson(port, "/signup", "{\"email\":\"b@x\",\"nickname\":\"\"}"),
                    r -> r.statusCode() == 400);
            HttpResponse<String> missing = postJson(port, "/signup", "{\"email\":\"b@x\"}");
            HttpResponse<String> valid = postJson(port, "/signup", "{\"email\":\"b@x\",\"nickname\":\"neo\"}");
            System.out.println("[probe P4] blank=" + blank.statusCode() + ":" + blank.body().lines().findFirst().orElse("")
                    + " missing=" + missing.statusCode() + " valid=" + valid.statusCode() + ":" + valid.body()
                    + " log=" + lines(app, "restart", "Restart", "refus", "unsupported", "WARN", "STRC", "Reloaded app.Signup"));
            assertEquals(400, blank.statusCode(), "blank nickname must be rejected: " + blank.body() + "\n" + app.tail());
            assertEquals(400, missing.statusCode(), "missing nickname must be rejected: " + missing.body());
            assertEquals(200, valid.statusCode(), valid.body() + "\n" + app.tail());
            assertEquals("ok:b@x:neo", valid.body());
            assertEquals(2, Integer.parseInt(get(port, "/calls").body()), "a rejected body must never reach the controller");
            assertEquals(nonce, get(port, "/nonce").body(), "context was restarted");
        }
    }

    private static String signup(boolean added) {
        return """
                package app;
                public class Signup {
                    @javax.validation.constraints.NotBlank private String email;
                    %s
                    public String getEmail() { return email; }
                    public void setEmail(String value) { email = value; }
                    %s
                    public String describe() { return %s; }
                }
                """.formatted(added ? "@javax.validation.constraints.NotBlank private String nickname;" : "",
                added ? "public String getNickname() { return nickname; } public void setNickname(String value) { nickname = value; }" : "",
                added ? "email + \":\" + nickname" : "email");
    }

    private static final String CONTROLLER = """
            package app;
            import org.springframework.web.bind.annotation.*;
            @RestController public class Controller {
                private final org.springframework.context.ApplicationContext context;
                private final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
                public Controller(org.springframework.context.ApplicationContext context) { this.context = context; }
                @GetMapping("/nonce") public String nonce() { return context.getBean("nonce", String.class); }
                @GetMapping("/calls") public String calls() { return "" + calls.get(); }
                @PostMapping("/signup") public String signup(@javax.validation.Valid @RequestBody Signup body) {
                    calls.incrementAndGet(); return "ok:" + body.describe();
                }
            }
            """;
}
