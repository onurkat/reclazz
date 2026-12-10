/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.e2e;

import com.onurkat.reclazz.e2e.harness.WatchedApp;
import com.sun.tools.attach.VirtualMachine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SapStartupWatchdogTest {
    @TempDir Path home;

    @Test void blockedStartupRecordsMonitorOwnerAndStopsWhenReady() throws Exception {
        String log = launch("recover");
        Path first = onlyDump();
        String dump = Files.readString(first);
        assertTrue(first.getFileName().toString().matches("startup-[0-9]+-1\\.txt"));
        assertTrue(dump.contains("startup-test-holder") && dump.contains("startup-test-waiter"), dump);
        assertTrue(dump.lines().anyMatch(l -> l.contains("java.lang.Object@") && l.contains("startup-test-holder")), dump);
        assertTrue(dump.contains("watcher=") && dump.contains("reloadQueueSize="), dump);
        assertEquals(1, log.lines().filter(l -> l.contains("ready after")).count(), log);
        assertEquals(1, log.lines().filter(l -> l.contains(first.toString())).count(), log);
    }

    @Test void persistentFreezeProducesExactlyTwoDumps() throws Exception {
        launch("stuck");
        try (var files = Files.list(home.resolve(".reclazz/startup-dumps"))) {
            assertEquals(2, files.filter(p -> p.toString().endsWith(".txt")).count());
        }
    }

    @Test void unwritableDestinationFallsBackToConsoleOnce() throws Exception {
        Files.createDirectories(home.resolve(".reclazz"));
        Files.writeString(home.resolve(".reclazz/startup-dumps"), "occupied");
        String log = launch("stuck");
        assertTrue(log.contains("startup-test-waiter") && log.contains("startup-test-holder"), log);
        assertEquals(1, log.lines().filter(l -> l.contains("[WARN]") && l.contains("startup-dumps")).count(), log);
        assertEquals("occupied", Files.readString(home.resolve(".reclazz/startup-dumps")));
    }

    @Test void readyBeforeDeadlineCreatesNoDumpDirectory() throws Exception {
        launch("ready");
        assertFalse(Files.exists(home.resolve(".reclazz/startup-dumps")));
    }

    @Test void lateAttachCreatesNoDumpDirectory() throws Exception {
        launch("attach");
        assertFalse(Files.exists(home.resolve(".reclazz/startup-dumps")));
    }

    private Path onlyDump() throws Exception {
        try (var files = Files.list(home.resolve(".reclazz/startup-dumps"))) {
            List<Path> dumps = files.filter(p -> p.toString().endsWith(".txt")).toList();
            assertEquals(1, dumps.size());
            return dumps.get(0);
        }
    }

    private String launch(String mode) throws Exception {
        Path jar = Path.of(WatchedApp.agentJarOrSkip());
        Files.createDirectories(home.resolve("bin/platform"));
        Files.createDirectories(home.resolve("bin/custom/example/classes"));
        Files.createDirectories(home.resolve("config"));
        Files.writeString(home.resolve("config/localextensions.xml"),
                "<hybrisconfig><extensions><extension name='example'/></extensions></hybrisconfig>");
        Files.writeString(home.resolve("bin/custom/example/extensioninfo.xml"),
                "<extensioninfo><extension name='example'/></extensioninfo>");
        String options = "platform=hybris,hybrisHome=" + home + ",autoCompile=false,startupDelaySec=30,startupDumpSec=3";
        List<String> command = new ArrayList<>(WatchedApp.utf8Java(
                Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        if (!mode.equals("attach")) command.add("-javaagent:" + jar + "=" + options);
        Path classes = Path.of(StartupWatchdogChild.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        command.addAll(List.of("-cp", classes.toString(), StartupWatchdogChild.class.getName(), mode));
        Path log = home.resolve("child.log");
        Process child = new ProcessBuilder(command).directory(home.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
        try {
            if (mode.equals("attach")) {
                // A Windows process has a PID before the launcher has loaded jvm.dll.
                Path ready = home.resolve("ready-for-attach");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                while (!Files.exists(ready) && child.isAlive() && System.nanoTime() < deadline) Thread.sleep(25);
                assertTrue(Files.exists(ready), () -> "Child did not reach Java main: " + read(log));
                VirtualMachine vm = VirtualMachine.attach(Long.toString(child.pid()));
                try { vm.loadAgent(jar.toString(), options); } finally { vm.detach(); }
                Files.createFile(home.resolve("attached"));
            }
            assertTrue(child.waitFor(28, TimeUnit.SECONDS), () -> "Child timed out: " + log);
            assertEquals(0, child.exitValue(), () -> read(log));
            String output = Files.readString(log);
            assertFalse(output.contains("Failed to initialize Reclazz"), output);
            return output;
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor();
        }
    }

    private static String read(Path p) {
        try { return Files.readString(p); } catch (Exception e) { return e.toString(); }
    }
}

class StartupWatchdogChild {
    public static void main(String[] args) throws Exception {
        Object monitor = new Object();
        var acquired = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (monitor) {
                acquired.countDown();
                try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }, "startup-test-holder");
        holder.setDaemon(true);
        holder.start();
        acquired.await();
        Thread waiter = new Thread(() -> { synchronized (monitor) { } }, "startup-test-waiter");
        waiter.setDaemon(true);
        waiter.start();
        if (args[0].equals("attach")) {
            Files.createFile(Path.of("ready-for-attach"));
            while (!Files.exists(Path.of("attached"))) Thread.sleep(25);
        }
        if (args[0].equals("recover")) {
            Path first = Path.of(".reclazz/startup-dumps/startup-" + ProcessHandle.current().pid() + "-1.txt");
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(9);
            while (!Files.isRegularFile(first) && System.nanoTime() < until) Thread.sleep(25);
            if (!Files.isRegularFile(first)) throw new AssertionError("first startup dump missing");
        }
        if (args[0].equals("recover") || args[0].equals("ready")) {
            release.countDown();
            Class.forName("com.onurkat.reclazz.platform.StartupSignal").getMethod("applicationReady").invoke(null);
        }
        Thread.sleep(7000);
        System.exit(0);
    }
}
