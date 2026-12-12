/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.agent;

import com.onurkat.reclazz.ui.StatusReporter;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.instrument.Instrumentation;
import java.lang.ref.Reference;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class AgentStartupOrderTest {
    @TempDir Path temp;

    @Test void publishesSessionAndStatusBeforeWatching() throws Exception {
        runIsolated("watch");
    }

    @ParameterizedTest
    @ValueSource(strings = {"attach-boundary", "missing-bootstrap", "late-mvc", "missing-platform"})
    void refusedStartupDoesNotLaunchLaterSteps(String scenario) throws Exception {
        runIsolated(scenario);
    }

    private void runIsolated(String scenario) throws Exception {
        Path log = temp.resolve("child.log");
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djdk.attach.allowAttachSelf=true", "-cp", System.getProperty("java.class.path"),
                Scenario.class.getName(), scenario, temp.toString());
        builder.environment().remove("HYBRIS_BIN_DIR");
        Process child = builder.directory(temp.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(45, TimeUnit.SECONDS), "Startup timed out: " + scenario);
            assertEquals(0, child.exitValue(), () -> {
                try { return Files.readString(log); }
                catch (java.io.IOException failure) { throw new AssertionError(failure); }
            });
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor();
        }
    }

    public static class Scenario {
        private static Object field(Class<?> owner, String name) {
            try {
                var field = owner.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(null);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
        }

        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[1]);
            Path port = root.resolve("agent.port");
            Instrumentation inst = ByteBuddyAgent.install();
            String config = "portFile=" + port + ",verbose=true,structuralReload=false,startupDelaySec=0";
            if (args[0].equals("watch")) {
                verifyOrder(inst, config + ",platform=generic,watchDirs=" + Files.createDirectory(root.resolve("classes"))
                        + ",wrapOutput=always,sessionLog=" + root.resolve("session.log"), port);
                return;
            }

            var messages = new CopyOnWriteArrayList<String>();
            StatusReporter.addListener((level, message) -> messages.add(message));
            String expected;
            switch (args[0]) {
                case "attach-boundary" -> {
                    expected = "reloadBoundary=request requires -javaagent";
                    ReclazzAgent.agentmain(config + ",reloadBoundary=request", inst);
                }
                case "missing-bootstrap" -> {
                    expected = "Request boundary needs the bootstrap jar";
                    Instrumentation unavailable = (Instrumentation) Proxy.newProxyInstance(
                            Scenario.class.getClassLoader(), new Class<?>[]{Instrumentation.class}, (proxy, method, values) -> {
                                if (method.getName().equals("appendToBootstrapClassLoaderSearch"))
                                    throw new UnsupportedOperationException("bootstrap unavailable");
                                try { return method.invoke(inst, values); }
                                catch (InvocationTargetException failure) { throw failure.getCause(); }
                            });
                    ReclazzAgent.premain(config + ",reloadBoundary=request", unavailable);
                }
                case "late-mvc" -> {
                    expected = "Spring MVC loaded before the request hook";
                    var mvc = Class.forName("org.springframework.web.servlet.FrameworkServlet", false,
                            Scenario.class.getClassLoader());
                    ReclazzAgent.premain(config + ",reloadBoundary=request", inst);
                    Reference.reachabilityFence(mvc);
                }
                case "missing-platform" -> {
                    expected = "Failed to detect platform.";
                    ReclazzAgent.premain(config + ",platform=hybris", inst);
                }
                default -> throw new AssertionError(args[0]);
            }
            assertTrue(messages.stream().anyMatch(message -> message.startsWith(expected)), messages::toString);
            assertFalse(Files.exists(port));
            assertEquals(false, field(ReclazzAgent.class, "running"));
            assertNull(field(ReclazzAgent.class, "watcherExecutor"));
            assertFalse(messages.stream().anyMatch(message -> message.startsWith("Failed to initialize Reclazz")));
        }

        private record Submission(boolean running, boolean portPublished) {}

        private static void verifyOrder(Instrumentation inst, String config, Path port) throws Exception {
            // A fresh watcher worker inherits this snapshot synchronously during submit.
            // Reading it in the worker cannot accidentally sample a later startup step.
            var atCreation = new InheritableThreadLocal<Submission>() {
                @Override protected Submission childValue(Submission parent) {
                    return new Submission((boolean) field(ReclazzAgent.class, "running"), Files.isRegularFile(port));
                }
            };
            atCreation.set(new Submission(false, false));
            var watcher = new CompletableFuture<Submission>();
            var session = new CopyOnWriteArrayList<String>();
            SessionReport.sessionStarted(Instant.EPOCH);
            StatusReporter.addListener((level, message) -> {
                if (message.startsWith("Session log: "))
                    session.add("wrap=" + field(StatusReporter.class, "wrapMode"));
                if (message.equals("JVM Capabilities:"))
                    session.add("clock=" + !Instant.EPOCH.equals(field(SessionReport.class, "started")));
                if (message.startsWith("Watching ") && Thread.currentThread().getName().equals("Reclazz-Watcher"))
                    watcher.complete(atCreation.get());
            });
            ReclazzAgent.premain(config, inst);
            assertEquals(List.of("wrap=always", "clock=true"), session);
            assertEquals(new Submission(true, true), watcher.get(10, TimeUnit.SECONDS));
        }
    }
}
