/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e;

import com.onurkat.reclazz.e2e.harness.WatchedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;

/**
 * A hand-written builder that calls its outer class's private constructor, and
 * reads a private method and field of it, keeps building after a field is added
 * to both classes.
 *
 * <p>After such a save the builder's body runs from a companion, and its {@code new}
 * is resolved through a lookup. On JDK 17 that lookup belonged to a hidden
 * {@code Dto$Builder$$InjectedInvoker} outside the nest, so every build() failed
 * with IllegalAccessException until a restart; it showed on every Windows run and
 * only now and then on a faster machine. The App is not recompiled, so it reaches
 * the added {@code note} setter by reflection, as JSON binding would.
 */
class BuilderPrivateConstructorReloadTest {
    @TempDir Path tmp;

    static String dto(boolean added) {
        return """
                package app;
                public class Dto {
                    private final String name;
                    %s
                    private Dto(Builder b) { this.name = b.name; %s }
                    public String show() { return "name=" + name %s; }
                    private String secret() { return "s"; }
                    private static int counter = 1;
                    public static Builder builder() { return new Builder(); }
                    public static class Builder {
                        private String name;
                        %s
                        public Builder name(String value) { name = value; return this; }
                        %s
                        public Dto build() { Dto d = new Dto(this); counter++; return d; }
                        public String peek(Dto d) { return d.secret() + counter; }
                    }
                }
                """.formatted(added ? "private final String note;" : "", added ? "this.note = b.note;" : "",
                added ? "+ \";note=\" + note" : "", added ? "private String note;" : "",
                added ? "public Builder note(String value) { note = value; return this; }" : "");
    }

    @Test
    void builderStillBuildsAfterBothGainAField() throws Exception {
        try (WatchedApp app = WatchedApp.in(tmp).with("Dto", dto(false)).with("App", """
                package app;
                public class App {
                    public static void main(String[] args) throws Exception {
                        System.out.println("APP_STARTED");
                        while (true) {
                            Thread.sleep(300);
                            String seen;
                            try {
                                Dto.Builder b = Dto.builder().name("x");
                                try { b.getClass().getMethod("note", String.class).invoke(b, "y"); } catch (NoSuchMethodException none) { }
                                Dto built = b.build(); seen = built.show() + "|" + b.peek(built).charAt(0);
                            } catch (Throwable failure) {
                                Throwable root = failure; while (root.getCause() != null) root = root.getCause();
                                seen = failure.getClass().getName() + ": " + failure.getMessage() + " / root " + root;
                                failure.printStackTrace(System.out);
                            }
                            System.out.println("SAW=" + seen);
                        }
                    }
                }
                """).start()) {
            app.awaitOrFail("SAW=name=x|s", "start");
            app.rewrite("Dto", dto(true));
            app.awaitOrFail("SAW=name=x;note=y|s", "builder after reload");
            // The failure was intermittent on a fast machine: one good line is not enough.
            // Keep building for a while and require that no access error shows up.
            Thread.sleep(2_500);
            String recent = app.tail();
            org.junit.jupiter.api.Assertions.assertTrue(recent.contains("SAW=name=x;note=y|s"), recent);
            org.junit.jupiter.api.Assertions.assertFalse(recent.contains("IllegalAccess"), recent);
        }
    }
}
