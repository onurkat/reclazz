/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.e2e;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.onurkat.reclazz.e2e.harness.StatusTestClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.fail;
import com.onurkat.reclazz.e2e.harness.WatchedApp;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;

class AddedConfigurationPropertyTest {
    @TempDir Path tmp;

    static String settings(boolean added) {
        return """
                package app;
                import org.springframework.boot.context.properties.ConfigurationProperties;
                @ConfigurationProperties("settings") public class Settings {
                    private String label;
                    public String getLabel() { return label; }
                    public void setLabel(String label) { this.label = label; }
                """ + (added ? """
                    private String region;
                    public String getRegion() { return region; }
                    public void setRegion(String region) { this.region = region; }
                    public String sample() { return label + "/" + region; }
                """ : "public String sample() { return label + \"/absent\"; }") + "}";
    }

    static final String APP = application("Settings.class", "", "var held = context.getBean(Settings.class);",
            "held.sample()", "held.sample() + \"|\" + context.getBean(Settings.class).sample()");

    static String application(String roots, String definitions, String setup, String initial, String observation) {
        return """
            package app;
            import java.nio.file.*;
            import org.springframework.context.annotation.*;
            import org.springframework.boot.context.properties.EnableConfigurationProperties;
            @Configuration @EnableConfigurationProperties(%s)
            @PropertySource("classpath:application.properties")
            public class App {
                %s
                public static void main(String... args) throws Exception {
                    var context = new AnnotationConfigApplicationContext(App.class);
                    %s
                    System.out.println("READY " + %s);
                    for (int i = 0; ; i++) {
                        while (!Files.exists(Path.of(System.getProperty("probe.dir"), "read" + i))) Thread.sleep(20);
                        System.out.println("VALUE" + i + "=" + %s);
                    }
                }
            }
            """.formatted(roots, definitions, setup, initial, observation);
    }

    Path properties() throws Exception {
        return Files.createDirectories(tmp.resolve("classes")).resolve("application.properties");
    }

    String validationNamespace() { return "javax.validation"; }

    WatchedApp start() throws Exception {
        return WatchedApp.in(tmp).classpath(WatchedApp.springClasspath())
                .with("App", APP).with("Settings", settings(false))
                .jvmArgs("-Dprobe.dir=" + tmp).agentArgs("startupDelaySec=1,debounceMs=100,portFile=" + tmp.resolve("agent.port")).start();
    }

    String request(String command, String prefix) throws Exception {
        var json = new ObjectMapper();
        try (var socket = StatusTestClient.connect(tmp.resolve("agent.port"))) {
            socket.setSoTimeout(5000);
            var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            socket.getOutputStream().write((command + "\n").getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            for (String line; (line = in.readLine()) != null;) {
                String message = json.readTree(line).path("message").asText();
                if (message.startsWith(prefix)) return message.substring(prefix.length());
            }
            throw new AssertionError("Missing status reply " + prefix);
        }
    }

    void awaitQueue(String expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        String state;
        do {
            state = request("RELOAD status request=pending", "RELOAD_STATE pending status paused=true");
            if (state.contains(expected)) return;
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        fail("Expected " + expected + ", observed " + state);
    }

    String read(WatchedApp app, int sequence) throws Exception {
        Files.createFile(tmp.resolve("read" + sequence));
        String prefix = "VALUE" + sequence + "=";
        app.awaitOrFail(prefix, "settings consumer did not respond");
        return app.latest(prefix).substring(prefix.length());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void bothClassAndPropertySaveOrdersBind(boolean javaFirst) throws Exception {
        Path file = properties();
        Files.writeString(file, "settings.label=bound\n");
        try (var app = start()) {
            app.awaitOrFail("READY bound/absent", "initial binding");
            app.awaitWatcherReady();
            if (javaFirst) {
                app.rewrite("Settings", settings(true));
                app.awaitOrFail("app.Settings (", "class receipt missing");
                assertEquals("bound/null|bound/null", read(app, 0));
            }
            Files.writeString(file, "settings.label=bound\nsettings.region=west\n");
            app.awaitOrFail("Applied 1 property change", "resource receipt missing");
            if (!javaFirst) {
                app.rewrite("Settings", settings(true));
                app.awaitOrFail("app.Settings (", "class receipt missing");
            }
            assertEquals("bound/west|bound/west", read(app, javaFirst ? 1 : 0), app.tail());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aSingleQueuedBatchBindsEitherSaveOrder(boolean javaFirst) throws Exception {
        Path file = properties();
        Files.writeString(file, "settings.label=bound\n");
        try (var app = start()) {
            app.awaitOrFail("READY bound/absent", "initial binding");
            app.awaitWatcherReady();
            request("RELOAD pause request=hold", "RELOAD_STATE hold pause paused=true");
            if (javaFirst) app.rewrite("Settings", settings(true));
            else Files.writeString(file, "settings.label=bound\nsettings.region=west\n");
            awaitQueue(javaFirst ? "pendingClasses=1 pendingActions=0" : "pendingClasses=0 pendingActions=1");
            if (javaFirst) Files.writeString(file, "settings.label=bound\nsettings.region=west\n");
            else app.rewrite("Settings", settings(true));
            awaitQueue("pendingClasses=1 pendingActions=1");
            request("RELOAD resume request=go", "RELOAD_STATE go resume paused=false");
            app.awaitOrFail("app.Settings (", "class receipt missing");
            app.awaitOrFail("Applied 1 property change", "resource receipt missing");
            assertEquals("bound/west|bound/west", read(app, 0), app.tail());
        }
    }

    @Test void bodyOnlySaveDoesNotRebind() throws Exception {
        Files.writeString(properties(), "settings.label=bound\n");
        String source = settings(false).replace("this.label = label;", "this.label = label + ++writes;")
                .replace("private String label;", "private int writes; private String label;");
        try (var app = WatchedApp.in(tmp).classpath(WatchedApp.springClasspath()).with("App", APP)
                .with("Settings", source).jvmArgs("-Dprobe.dir=" + tmp).agentArgs("startupDelaySec=1,debounceMs=100").start()) {
            app.awaitOrFail("READY bound1/absent", "initial binding");
            app.awaitWatcherReady();
            app.rewrite("Settings", source.replace("/absent", "/edited"));
            app.awaitOrFail("app.Settings (", "class receipt missing");
            assertEquals("bound1/edited|bound1/edited", read(app, 0));
            assertNull(app.latest("configuration properties rebound"));
        }
    }

    @Test void nestedTypeRebindsEachOwningRootWithItsOwnPrefix() throws Exception {
        Files.writeString(properties(), "left.group.region=west\nright.group.region=east\n");
        String container = """
                package app;
                public class Container {
                    public static class Group {
                        public String sample() { return "absent"; }
                    }
                }
                """;
        String roots = """
                package app;
                import org.springframework.boot.context.properties.ConfigurationProperties;
                public class Roots {
                    public static class Parent {
                        private final Container.Group group = new Container.Group();
                        public Container.Group getGroup() { return group; }
                    }
                    @ConfigurationProperties("left") public static class Left extends Parent {}
                    @ConfigurationProperties("right") public static class Right extends Parent {}
                }
                """;
        String appSource = application("{Roots.Left.class, Roots.Right.class}",
                "@Bean public Roots.Parent other() { return new Roots.Parent(); }",
                "var left = context.getBean(Roots.Left.class); var right = context.getBean(Roots.Right.class);"
                        + "var other = (Roots.Parent) context.getBean(\"other\");",
                "left.getGroup().sample()",
                "left.getGroup().sample() + \"|\" + right.getGroup().sample() + \"|\" + other.getGroup().sample()");
        try (var app = WatchedApp.in(tmp).classpath(WatchedApp.springClasspath()).with("App", appSource)
                .with("Container", container).with("Roots", roots).jvmArgs("-Dprobe.dir=" + tmp)
                .agentArgs("startupDelaySec=1,debounceMs=100").start()) {
            app.awaitOrFail("READY absent", "root startup");
            app.awaitWatcherReady();
            Path source = tmp.resolve("Container.java");
            Files.writeString(source, container.replace("public String sample() { return \"absent\"; }",
                    "private String region; public String getRegion(){return region;} public void setRegion(String value){region=value;} public String sample(){return region;}"));
            assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", tmp.toString(), source.toString()));
            Files.copy(tmp.resolve("app/Container$Group.class"), app.classesDir().resolve("app/Container$Group.class"),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            app.awaitOrFail("app.Container (inner class)", "nested class receipt missing");
            assertEquals("west|east|null", read(app, 0), app.tail());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"west", "bad"})
    void nativeValidationChecksAddedField(String value) throws Exception {
        Files.writeString(properties(), "settings.label=bound\nsettings.region=" + value + "\n");
        String validated = "@org.springframework.validation.annotation.Validated @ConfigurationProperties";
        String initial = settings(false).replace("@ConfigurationProperties", validated);
        String edited = settings(true).replace("@ConfigurationProperties", validated)
                .replace("private String region;", "@" + validationNamespace() + ".constraints.Pattern(regexp=\"west\") private String region;");
        try (var app = WatchedApp.in(tmp).classpath(ValidationConstraintReloadTest.nativeClasspath())
                .with("App", APP).with("Settings", initial).jvmArgs("-Dprobe.dir=" + tmp)
                .agentArgs("startupDelaySec=1,debounceMs=100,portFile=" + tmp.resolve("agent.port")).start()) {
            app.awaitOrFail("READY bound/absent", "validated properties startup");
            app.awaitWatcherReady();
            app.rewrite("Settings", edited);
            if (value.equals("west")) {
                app.awaitOrFail("app.Settings (", "valid settings receipt missing");
                assertEquals("bound/west|bound/west", read(app, 0), app.tail());
            } else {
                assertTrue(app.awaits("A restart is required", 8), app.tail());
                String failure = app.latest("Could not rebind");
                assertTrue(failure != null && failure.contains("region (Pattern)"), app.tail());
                assertNull(app.latest("configuration properties rebound"));
                app.awaitOrFail("Reload of app.Settings did not finish", "missing class failure");
                byte[] bytes = Files.readAllBytes(app.classesDir().resolve("app/Settings.class"));
                String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
                var json = new ObjectMapper();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                for (int attempt = 0; ; attempt++) {
                    String token = "cfg" + attempt;
                    String result = request("VERIFY " + token + " app.Settings " + hash, "VERIFY_RESULT " + token + " ");
                    var receipt = json.readTree(result);
                    if (!"running".equals(receipt.path("status").asText())) {
                        assertEquals("failed", receipt.path("status").asText(), result);
                        assertEquals(hash, receipt.path("observedSha256").asText(), result);
                        break;
                    }
                    assertTrue(System.nanoTime() < deadline, "VERIFY did not finish: " + result);
                    Thread.sleep(50);
                }
            }
        }
    }

    @Test void constructorBoundRecordUsesItsRecordSaveOutcome() throws Exception {
        Files.writeString(properties(), "settings.label=bound\nsettings.region=west\n");
        String prefix = "package app; @org.springframework.boot.context.properties.ConfigurationProperties(\"settings\") public record Settings";
        String before = prefix + "(String label) { public String sample(){return label + \"/absent\";} }";
        String after = prefix + "(String label, String region) { public String sample(){return label + \"/\" + region;} }";
        try (var app = WatchedApp.in(tmp).classpath(WatchedApp.springClasspath()).with("App", APP)
                .with("Settings", before).jvmArgs("-Dprobe.dir=" + tmp).agentArgs("startupDelaySec=1,debounceMs=100").start()) {
            app.awaitOrFail("READY bound/absent", "record startup");
            app.awaitWatcherReady();
            int start = app.output().size();
            app.rewrite("Settings", after);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (System.nanoTime() < deadline) {
                var lines = app.output().stream().skip(start).toList();
                if (lines.stream().anyMatch(l -> l.contains("restart") && l.contains("app.Settings"))) {
                    assertNull(app.latest("configuration properties rebound"));
                    System.out.println("Record outcome: existing restart receipt for app.Settings");
                    return;
                }
                if (lines.stream().anyMatch(l -> l.contains("app.Settings ("))) {
                    String result = read(app, 0);
                    assertTrue(result.endsWith("|bound/west"), app.tail());
                    System.out.println("Record outcome: " + result);
                    return;
                }
                Thread.sleep(25);
            }
            fail("No settings record outcome: " + app.tail());
        }
    }

    @Test void existingKeyBindsToAddedSetterOnHeldAndReacquiredBean() throws Exception {
        Files.writeString(properties(), "settings.label=bound\nsettings.region=west\n");
        try (var app = start()) {
            app.awaitOrFail("READY bound/absent", "initial properties were not bound");
            app.awaitWatcherReady();
            app.rewrite("Settings", settings(true));
            app.awaitOrFail("app.Settings (", "class receipt missing");
            assertEquals("bound/west|bound/west", read(app, 0), app.tail());
        }
    }
}
