/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.agent;

import com.onurkat.reclazz.config.AgentConfig;
import com.onurkat.reclazz.platform.StartupSignal;
import com.onurkat.reclazz.ui.StatusReporter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MonitorInfo;
import java.lang.management.ThreadInfo;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Captures what the JVM is waiting for while SAP Spring startup is still incomplete. */
final class SapStartupWatchdog {
    static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int RETAIN = 8;
    private static final byte[] TRUNCATED = "[startup dump truncated]\n".getBytes(StandardCharsets.UTF_8);

    private SapStartupWatchdog() {}

    static boolean enabled(boolean premain, boolean sap, AgentConfig config) {
        return premain && sap && config.getStartupDelaySec() > 0 && config.getStartupDumpSec() > 0;
    }

    static void start(int seconds, Path workDir, Supplier<String> agentState) {
        if (StartupSignal.isReady()) return;
        final long start = System.nanoTime();
        Thread thread = new Thread(() -> {
            try {
                watch(start, TimeUnit.SECONDS.toNanos(seconds), workDir.resolve("startup-dumps"), agentState);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                StatusReporter.warn("Startup diagnostics failed: " + e);
            }
        }, "Reclazz-StartupWatchdog");
        thread.setDaemon(true);
        thread.start();
    }

    private static void watch(long start, long interval, Path directory, Supplier<String> state)
            throws InterruptedException {
        boolean consoleOnly = false;
        for (int number = 1; number <= 2; number++) {
            long remaining = number * interval - (System.nanoTime() - start);
            if (StartupSignal.awaitSignal(Math.max(0L, remaining))) {
                if (number == 2) {
                    long elapsed = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);
                    StatusReporter.info("SAP startup ready after " + elapsed + " s");
                }
                return;
            }
            var mx = ManagementFactory.getThreadMXBean();
            byte[] dump = render(state.get(), mx.dumpAllThreads(true, true));
            if (!consoleOnly) {
                try {
                    Path path = write(directory, ProcessHandle.current().pid(), number, dump);
                    StatusReporter.info("SAP startup thread dump: " + path);
                    continue;
                } catch (IOException | SecurityException e) {
                    consoleOnly = true;
                    StatusReporter.warn("Cannot write SAP startup diagnostics to " + directory + ": " + e
                            + ". Writing thread dumps to the console.");
                }
            }
            System.err.write(dump, 0, dump.length);
        }
    }

    static byte[] render(String state, ThreadInfo[] threads) {
        var output = new ByteArrayOutputStream();
        if (!line(output, "SAP startup: " + state)) return output.toByteArray();
        for (ThreadInfo thread : threads) {
            if (thread == null) continue;
            String lock = thread.getLockInfo() == null ? "" : " on " + thread.getLockInfo();
            String owner = thread.getLockOwnerName() == null ? "" :
                    " owned by \"" + thread.getLockOwnerName() + "\" #" + thread.getLockOwnerId();
            if (!line(output, "\n\"" + thread.getThreadName() + "\" #" + thread.getThreadId()
                    + " " + thread.getThreadState() + lock + owner)) break;
            for (StackTraceElement frame : thread.getStackTrace()) {
                if (!line(output, "    at " + frame)) return output.toByteArray();
            }
            for (MonitorInfo monitor : thread.getLockedMonitors()) {
                if (!line(output, "    locked monitor " + monitor + " at " + monitor.getLockedStackFrame()))
                    return output.toByteArray();
            }
            for (var synchronizer : thread.getLockedSynchronizers()) {
                if (!line(output, "    locked synchronizer " + synchronizer)) return output.toByteArray();
            }
        }
        return output.toByteArray();
    }

    private static boolean line(ByteArrayOutputStream out, String value) {
        int available = MAX_BYTES - TRUNCATED.length - out.size();
        if (value.length() < available) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            if (bytes.length < available) {
                out.writeBytes(bytes);
                out.write('\n');
                return true;
            }
        }
        out.writeBytes(TRUNCATED);
        return false;
    }

    static Path write(Path dir, long pid, int number, byte[] dump) throws IOException {
        boolean posix = dir.getFileSystem().supportedFileAttributeViews().contains("posix");
        if (posix) {
            Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------")));
        } else {
            Files.createDirectories(dir);
        }
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Expected directory: " + dir);
        if (posix) Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        Path parent = dir.getParent();
        if (parent != null && parent.endsWith(".reclazz") && dir.endsWith("startup-dumps")) {
            com.onurkat.reclazz.util.AgentWorkDirectory.ignoreContents(parent);
        }
        Path target = dir.resolve("startup-" + pid + "-" + number + ".txt");
        Path tmp = Files.createTempFile(dir, ".startup-", ".tmp");
        try {
            Files.write(tmp, dump);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
        prune(dir);
        return target;
    }

    private record Saved(Path path, java.nio.file.attribute.FileTime time) {}

    private static void prune(Path dir) throws IOException {
        var dumps = new ArrayList<Saved>();
        try (var entries = Files.newDirectoryStream(dir, "startup-*-*.txt")) {
            for (Path entry : entries) {
                if (!entry.getFileName().toString().matches("startup-[0-9]+-[12]\\.txt")) continue;
                try {
                    var attrs = Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (attrs.isRegularFile()) dumps.add(new Saved(entry, attrs.lastModifiedTime()));
                } catch (java.nio.file.NoSuchFileException alreadyPruned) {
                    // Another JVM can keep diagnostics in the same work directory.
                }
            }
        }
        dumps.sort(Comparator.comparing(Saved::time).thenComparing(Saved::path));
        for (int i = 0; i < dumps.size() - RETAIN; i++) Files.deleteIfExists(dumps.get(i).path());
    }
}
