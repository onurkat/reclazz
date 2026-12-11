/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.agent;

import com.onurkat.reclazz.ui.StatusReporter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Whatever escapes {@code premain} ends the JVM before the application's
 * main method runs. The agent's own start-up dying of an Error, a missing
 * class or a static initialiser, must cost hot reload and nothing else.
 */
class AgentStartGuardTest {

    private final List<String> lines = new CopyOnWriteArrayList<>();
    private final StatusReporter.StatusListener listener = (level, message) -> lines.add(level + " " + message);

    @AfterEach
    void reset() {
        ReclazzAgent.startProbe = null;
        StatusReporter.removeListener(listener);
    }

    @Test
    void anErrorDuringStartUpDoesNotEscapePremain() throws ReflectiveOperationException {
        var running = ReclazzAgent.class.getDeclaredField("running");
        running.setAccessible(true);
        Assumptions.assumeFalse(running.getBoolean(null), "the agent was started earlier in this JVM");
        StatusReporter.addListener(listener);
        ReclazzAgent.startProbe = () -> {
            throw new NoClassDefFoundError("com/example/MissingFromTheJar");
        };

        assertDoesNotThrow(() -> ReclazzAgent.premain("", null),
                "an Error out of premain is the JVM refusing to start the application");

        assertTrue(lines.stream().anyMatch(l -> l.startsWith("ERROR")
                        && l.contains("Failed to initialize Reclazz")
                        && l.contains("MissingFromTheJar")),
                "the failure is said, with its cause: " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.contains("starts without hot reload")),
                "and what it means for the application: " + lines);
    }

    @Test
    void recordsStartupFramesAndCauseInSessionAndStderr(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var file = dir.resolve("session.log");
        var stderr = new java.io.ByteArrayOutputStream();
        var previous = System.err;
        try (var captured = new java.io.PrintStream(stderr, true, java.nio.charset.StandardCharsets.UTF_8)) {
            System.setErr(captured);
            ReclazzAgent.startProbe = AgentStartGuardTest::failStartup;
            ReclazzAgent.premain("sessionLog=" + file, null);
        } finally {
            System.setErr(previous);
        }
        for (String trace : List.of(java.nio.file.Files.readString(file),
                stderr.toString(java.nio.charset.StandardCharsets.UTF_8))) {
            assertTrue(trace.contains("AgentStartGuardTest.failStartup"), trace);
            assertTrue(trace.contains("Caused by: java.io.IOException: inner cause"), trace);
        }
    }

    private static void failStartup() {
        throw new IllegalStateException("startup probe failed", new java.io.IOException("inner cause"));
    }
}
