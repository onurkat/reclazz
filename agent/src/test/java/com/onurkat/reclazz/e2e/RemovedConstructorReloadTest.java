/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e;

import com.onurkat.reclazz.e2e.harness.WatchedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A save that removes a constructor (here: it gains a parameter). The loaded
 * class keeps the removed constructor with its previous body, hidden from
 * reflection, so the redefinition is admitted.
 *
 * <p>What a restart would do with the callers is the bar: a class that was
 * not recompiled and still says {@code new Dto("x")} fails to link, so it gets
 * NoSuchMethodError instead of the previous body mixed with the new version's
 * lambdas. A Constructor obtained before the save still reaches the previous
 * body, and the one-time notice says so; neither is a restart item.
 *
 * <p>The retyped case is the regression a review found: when the JVM refuses
 * the prepared payload for another reason (a field retyped), the class stayed
 * recorded in the new shape, the next save was read as body-only, and objects
 * built by the physical constructor read the added fields as null.
 */
class RemovedConstructorReloadTest {
    @TempDir Path dir;

    private static final String V0 = """
            package app;
            public class Dto {
                public final String s;
                public java.util.List<String> items = new java.util.ArrayList<>();
                public int count = 5;
                public java.util.function.Supplier<String> sup;
                public Dto(String s) { this.s = s; items.add("v0"); sup = () -> "lam0:" + this.s; }
                public String describe() { return "v0:" + s + ":" + items + ":" + count + ":" + sup.get(); }
            }
            """;
    /** count retyped int to String, a new final n, a new field with an initialiser, the constructor gains n. */
    private static final String V1_RETYPED = """
            package app;
            public class Dto {
                public final String s;
                public final int n;
                public java.util.List<String> items = new java.util.ArrayList<>();
                public String count = "five";
                public String tag = "T";
                public java.util.function.Supplier<String> sup;
                public Dto(String s, int n) { this.s = s; this.n = n; items.add("v1"); sup = () -> "lamNEW:" + this.s; }
                public String describe() { return "v1:" + s + ":" + n + ":" + items + ":" + count + ":" + tag + ":" + sup.get(); }
            }
            """;
    private static final String V1 = V1_RETYPED.replace("public String count = \"five\";", "public int count = 5;");

    @Test void callerOfRemovedConstructorFailsToLinkAndHolderIsNamed() throws Exception {
        try (var app = start()) {
            String check1 = save(app, V1, 1);
            assertTrue(check1.contains("make=NoSuchMethodError:"), check1 + "\n" + app.tail());
            // A Constructor held from before the save reaches the previous body,
            // which the notice names.
            assertTrue(check1.contains("held=v1:held:0:[v0]:5:T:"), check1 + "\n" + app.tail());
            assertTrue(check1.contains("fresh=v1:fresh:3:[v1]:5:T:lamNEW:fresh"), check1 + "\n" + app.tail());
            assertTrue(check1.contains("ctors=[class java.lang.String, int] |"), check1 + "\n" + app.tail());
            assertTrue(app.output().stream().anyMatch(l -> l.contains("Removed constructor Dto(String) in app.Dto")
                    && l.contains("NoSuchMethodError")), app.tail());
            assertTrue(app.output().stream().noneMatch(l -> l.contains("Native redefine refusal for app.Dto")), app.tail());
            String check2 = save(app, V1.replace("\"v1:\"", "\"v2:\""), 2);
            assertTrue(check2.contains("fresh=v2:fresh:3:[v1]:5:T:lamNEW:fresh"), check2 + "\n" + app.tail());
            assertTrue(check2.contains("held=v2:held:0:[v0]:5:T:"), check2 + "\n" + app.tail());
            assertTrue(app.output().stream().noneMatch(l -> l.contains("Native redefine refusal for app.Dto")), app.tail());
            // Restart-equivalent, so said once and never counted as waiting on one.
            assertEquals(1, app.output().stream().filter(l -> l.contains("Removed constructor Dto(String) in app.Dto")).count(), app.tail());
            assertTrue(app.output().stream().noneMatch(l -> l.contains("app.Dto")
                    && (l.contains("on a restart") || l.contains("ask PENDING"))), app.tail());
        }
    }

    @Test void refusedRemovalPayloadKeepsTheStructuralRecord() throws Exception {
        try (var app = start()) {
            String check1 = save(app, V1_RETYPED, 1);
            assertTrue(check1.contains("held=v1:held:0:[v0]:five:T:"), check1 + "\n" + app.tail());
            String check2 = save(app, V1_RETYPED.replace("\"v1:\"", "\"v2:\""), 2);
            // Read as body-only, this save skipped the added-field machinery and
            // the physical constructor's objects read count and tag as null.
            assertTrue(check2.contains("held=v2:held:0:[v0]:five:T:"), check2 + "\n" + app.tail());
            assertTrue(check2.contains("fresh=v2:fresh:3:[v1]:five:T:lamNEW:fresh"), check2 + "\n" + app.tail());
            assertTrue(app.output().stream().noneMatch(l -> l.contains("[SWAP] Reloaded app.Dto")), app.tail());
        }
    }

    private WatchedApp start() throws Exception {
        var app = WatchedApp.in(dir).jvmArgs("-Dprobe.dir=" + dir)
                .agentArgs("verbose=true,startupDelaySec=1,debounceMs=200")
                .with("Dto", V0)
                .with("Maker", "package app; public class Maker { public static Dto make() { return new Dto(\"stale\"); } }")
                .with("App", """
                        package app;
                        import java.nio.file.*;
                        public class App {
                            public static void main(String[] args) throws Exception {
                                java.lang.reflect.Constructor<?> held = Dto.class.getConstructor(String.class);
                                System.out.println("READY=" + Maker.make().describe());
                                for (int stage = 1; stage < 3; stage++) {
                                    while (!Files.exists(Path.of(System.getProperty("probe.dir"), "probe" + stage))) Thread.sleep(10);
                                    StringBuilder ctors = new StringBuilder();
                                    for (var c : Dto.class.getDeclaredConstructors()) ctors.append(java.util.Arrays.toString(c.getParameterTypes()));
                                    System.out.println("CHECK" + stage + "= make=" + safely(() -> Maker.make().describe())
                                        + " | held=" + safely(() -> ((Dto) held.newInstance("held")).describe())
                                        + " | ctors=" + ctors
                                        + " | fresh=" + safely(() -> ((Dto) Dto.class.getConstructor(String.class, int.class).newInstance("fresh", 3)).describe()));
                                }
                            }
                            static String safely(java.util.concurrent.Callable<Object> call) {
                                try { return String.valueOf(call.call()); }
                                catch (Throwable failure) {
                                    while (failure instanceof java.lang.reflect.InvocationTargetException) failure = failure.getCause();
                                    return failure.getClass().getSimpleName() + ":" + failure.getMessage();
                                }
                            }
                        }
                        """).start();
        app.awaitOrFail("READY=v0:stale:[v0]:5:lam0:stale", "the app did not start");
        app.awaitOrFail("] Watching 1 director", "the watcher did not start");
        return app;
    }

    private String save(WatchedApp app, String source, int stage) throws Exception {
        long count = reloads(app) + 1;
        app.rewrite("Dto", source);
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (reloads(app) < count && System.nanoTime() < end) Thread.sleep(25);
        assertTrue(reloads(app) >= count, app.tail());
        Files.createFile(dir.resolve("probe" + stage));
        app.awaitOrFail("CHECK" + stage + "=", "the app did not report stage " + stage);
        return app.latest("CHECK" + stage + "=");
    }

    private static long reloads(WatchedApp app) {
        return app.output().stream().filter(s -> s.contains("Structural reload: app.Dto") || s.contains("Reloaded app.Dto")
                || s.contains("reload failed")).count();
    }
}
