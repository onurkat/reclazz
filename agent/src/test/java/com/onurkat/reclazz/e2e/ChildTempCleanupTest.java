/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.e2e;

import com.onurkat.reclazz.e2e.harness.WatchedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ChildTempCleanupTest {
    public static final class NormalExit {
        public static void main(String[] args) throws Exception {
            try (var paths = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
                if (paths.noneMatch(path -> path.getFileName().toString().startsWith("reclazz-")))
                    throw new AssertionError("agent did not extract its bootstrap jar");
            }
        }
    }

    @Test void aNormallyExitingAgentLeavesNoProcessTempFiles(@TempDir Path fixture) throws Exception {
        Path processTemp = Files.createDirectory(fixture.resolve("process-temp"));
        Path classes = Path.of(NormalExit.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path log = fixture.resolve("normal.log");
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djava.io.tmpdir=" + processTemp, "-javaagent:" + WatchedApp.agentJarOrSkip() +
                "=platform=spring,watchDirs=" + fixture + ",startupDelaySec=0,statusPort=0",
                "-cp", classes.toString(), NormalExit.class.getName())
                .directory(fixture.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(45, java.util.concurrent.TimeUnit.SECONDS), "agent did not exit");
            assertEquals(0, child.exitValue(), () -> log.toString());
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
            while (System.nanoTime() < deadline) {
                try (var entries = Files.list(processTemp)) {
                    if (entries.noneMatch(path -> path.getFileName().toString().startsWith("reclazz"))) break;
                }
                Thread.sleep(50);
            }
            try (var entries = Files.list(processTemp)) {
                assertTrue(entries.noneMatch(path -> path.getFileName().toString().startsWith("reclazz")),
                        "normal shutdown left agent entries in " + processTemp);
            }
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor();
        }
    }

    public static final class ExitWithCleanupPending {
        public static void main(String[] args) throws Exception {
            try (var dirs = Files.newDirectoryStream(Path.of(System.getProperty("java.io.tmpdir")), "reclazz-*")) {
                Path dir = dirs.iterator().next();
                try (var jars = Files.newDirectoryStream(dir, "reclazz-bootstrap-*.jar")) {
                    Path jar = jars.iterator().next();
                    Files.createFile(dir.resolve("hold-cleanup"));
                    Files.writeString(Path.of(args[0]), jar.toString());
                }
            }
        }
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    void exitedAppReleasesItsLogAndWorkingDirectoryWhileCleanupRetries(@TempDir Path fixture) throws Exception {
        Path temp = Files.createDirectory(fixture.resolve("process-temp"));
        Path working = Files.createDirectory(fixture.resolve("working"));
        Path log = fixture.resolve("child.log");
        Path extracted = fixture.resolve("extracted.txt");
        Path classes = Path.of(ExitWithCleanupPending.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djava.io.tmpdir=" + temp, "-javaagent:" + WatchedApp.agentJarOrSkip() +
                "=platform=spring,watchDirs=" + working + ",startupDelaySec=0,statusPort=0",
                "-cp", classes.toString(), ExitWithCleanupPending.class.getName(), extracted.toString())
                .directory(working.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(45, java.util.concurrent.TimeUnit.SECONDS), "application did not exit");
            assertEquals(0, child.exitValue(), () -> log.toString());
            Path jar = Path.of(Files.readString(extracted));
            Path dir = jar.getParent();
            try {
                awaitRemoval(jar); // The helper has run, but the marker prevents it from finishing.
                assertAll(() -> Files.delete(log), () -> Files.move(working, fixture.resolve("released")));
            } finally {
                Files.delete(dir.resolve("hold-cleanup"));
                awaitRemoval(dir);
            }
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor();
        }
    }

    private static void awaitRemoval(Path path) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
        while (Files.exists(path) && System.nanoTime() < deadline) Thread.sleep(25);
        assertTrue(Files.notExists(path), () -> "cleanup did not remove " + path);
    }

    public static final class Waiting {
        public static void main(String[] args) throws Exception {
            Files.createFile(Path.of(args[0]));
            Thread.sleep(120000);
        }
    }

    private static Process start(Path root, Path shared, String label) throws Exception {
        Path classes = Path.of(Waiting.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path marker = root.resolve(label + ".ready");
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djava.io.tmpdir=" + shared, "-javaagent:" + WatchedApp.agentJarOrSkip()
                + "=platform=spring,watchDirs=" + root + ",startupDelaySec=0,statusPort=0",
                "-cp", classes.toString(), Waiting.class.getName(), marker.toString())
                .directory(root.toFile()).redirectErrorStream(true).redirectOutput(root.resolve(label + ".log").toFile()).start();
    }

    private static java.util.Set<Path> directories(Path shared) throws Exception {
        try (var paths = Files.list(shared)) { return new java.util.HashSet<>(paths.toList()); }
    }

    private static Path createdBy(Process child, Path root, Path shared, String label, java.util.Set<Path> before)
            throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        while (!Files.exists(root.resolve(label + ".ready")) && child.isAlive() && System.nanoTime() < deadline)
            Thread.sleep(50);
        assertTrue(Files.exists(root.resolve(label + ".ready")), () -> root.resolve(label + ".log").toString());
        var added = directories(shared);
        added.removeAll(before);
        assertEquals(1, added.size(), added.toString());
        return added.iterator().next();
    }

    @Test void nextStartupReclaimsOnlyTheExitedOwnersBootstrapJar(@TempDir Path root) throws Exception {
        Path shared = Files.createDirectory(root.resolve("shared"));
        Path unmarked = Files.createDirectories(shared.resolve("reclazz-123")).resolve("reclazz-bootstrap-123.jar");
        Files.writeString(unmarked, "unattributed");
        var before = directories(shared);
        Process first = start(root, shared, "first");
        Process live = null, next = null;
        try {
            Path deadDir = createdBy(first, root, shared, "first", before);
            before = directories(shared);
            live = start(root, shared, "live");
            Path liveDir = createdBy(live, root, shared, "live", before);
            long deadPid = first.pid();
            first.destroyForcibly().waitFor();
            Path foreign = Files.createDirectories(shared.resolve("reclazz-" + deadPid + "-1-1234"));
            Files.writeString(foreign.resolve("reclazz-bootstrap-123.jar"), "unrelated");
            Files.writeString(foreign.resolve("keep.txt"), "keep");
            before = directories(shared);
            next = start(root, shared, "next");
            createdBy(next, root, shared, "next", before);
            assertFalse(Files.exists(deadDir), "stopped JVM left its bootstrap directory after the next startup");
            assertTrue(live.isAlive());
            try (var files = Files.list(liveDir)) {
                assertTrue(files.anyMatch(Files::isRegularFile), "running JVM lost its bootstrap jar");
            }
            assertEquals("unattributed", Files.readString(unmarked));
            assertEquals("unrelated", Files.readString(foreign.resolve("reclazz-bootstrap-123.jar")));
            assertEquals("keep", Files.readString(foreign.resolve("keep.txt")));
        } finally {
            for (Process child : new Process[]{first, live, next})
                if (child != null && child.isAlive()) child.destroyForcibly().waitFor();
        }
    }

    @Test void closingAnAgentChildReclaimsItsTemporaryDirectory(@TempDir Path fixture) throws Exception {
        String source = """
                package app;
                public class App {
                    public static void main(String[] args) throws Exception {
                        var entry = java.nio.file.Files.createTempDirectory("reclazz-child-proof-");
                        System.out.println("CHILD_TEMP=" + entry.toRealPath());
                        Thread.sleep(120000);
                    }
                }
                """;
        Path entry;
        try (var app = WatchedApp.in(fixture).with("App", source).start()) {
            app.awaitOrFail("CHILD_TEMP=", "child must create its private test entry");
            entry = Path.of(app.latest("CHILD_TEMP=").substring("CHILD_TEMP=".length()));
            assertTrue(Files.isDirectory(entry));
        }
        try {
            assertFalse(Files.exists(entry), "child's files survived close: " + entry);
            assertTrue(entry.startsWith(fixture.toRealPath()), "child used shared system temp");
            assertFalse(Files.exists(entry.getParent()), "bootstrap files survived close");
        } finally {
            // Only the unique, empty witness made by this test can be left by an older harness.
            Files.deleteIfExists(entry);
        }
    }
}
