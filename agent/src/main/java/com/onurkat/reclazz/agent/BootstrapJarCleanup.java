/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.agent;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.UserPrincipal;
import java.util.regex.Pattern;

/** On Windows the VM keeps the bootstrap search jar open until after Java shutdown hooks finish. */
public final class BootstrapJarCleanup {
    private static final Pattern OWNER = Pattern.compile("reclazz-([0-9]{1,19})-([0-9]{1,19})-[0-9]+");
    private static final Pattern JAR = Pattern.compile("reclazz-bootstrap-[0-9]+\\.jar");
    private static final int MAX_CANDIDATES = 64;
    private BootstrapJarCleanup() { }

    static Path createDirectory() throws IOException {
        var process = ProcessHandle.current();
        var start = process.info().startInstant();
        // Without a start time a future JVM cannot distinguish a reused PID.
        if (start.isEmpty()) return Files.createTempDirectory("reclazz-");
        Path own = Files.createTempDirectory("reclazz-" + process.pid() + "-" + start.get().toEpochMilli() + "-");
        reapExitedOwners(own);
        return own;
    }

    private static void reapExitedOwners(Path own) {
        Path root = own.getParent();
        try (var entries = Files.newDirectoryStream(root, "reclazz-[0-9]*-[0-9]*-[0-9]*")) {
            UserPrincipal user = Files.getOwner(own, LinkOption.NOFOLLOW_LINKS);
            Path realRoot = root.toRealPath();
            int inspected = 0;
            for (Path entry : entries) {
                if (inspected++ >= MAX_CANDIDATES) break;
                if (entry.equals(own)) continue;
                try { reap(entry, realRoot, user); }
                catch (IOException | SecurityException busy) { /* Leave it for another startup. */ }
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException | UnsupportedOperationException | SecurityException unavailable) {
            // A temp root can allow creation but deny enumeration. Startup can still proceed.
        }
    }

    private static void reap(Path entry, Path root, UserPrincipal user) throws IOException {
        var owner = OWNER.matcher(entry.getFileName().toString());
        if (!owner.matches() || !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)
                || !entry.toRealPath().equals(root.resolve(entry.getFileName()))
                || !Files.getOwner(entry, LinkOption.NOFOLLOW_LINKS).equals(user)) return;
        long pid, started;
        try {
            pid = Long.parseLong(owner.group(1));
            started = Long.parseLong(owner.group(2));
        } catch (NumberFormatException invalid) { return; }
        if (pid <= 0 || started <= 0) return;
        var process = ProcessHandle.of(pid);
        if (process.isPresent()) {
            var start = process.get().info().startInstant();
            if (start.isEmpty() || start.get().toEpochMilli() == started) return;
        }
        Path jar;
        try (var contents = Files.newDirectoryStream(entry)) {
            var it = contents.iterator();
            if (!it.hasNext()) return;
            jar = it.next();
            if (it.hasNext() || !JAR.matcher(jar.getFileName().toString()).matches()
                    || !Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS)
                    || !Files.getOwner(jar, LinkOption.NOFOLLOW_LINKS).equals(user)) return;
        }
        // Do not retry an active OS handle on a startup thread, or recursively remove anything.
        Files.delete(jar);
        Files.delete(entry);
    }

    static void onWindowsExit(Path jar) throws Exception {
        if (File.separatorChar != '\\') return;
        Path java = Path.of(System.getProperty("java.home"), "bin", "java.exe");
        Path classpath = Path.of(BootstrapJarCleanup.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path processTemp = jar.toAbsolutePath().getParent().getParent();
        var command = new ProcessBuilder(java.toString(), "-cp", classpath.toString(), BootstrapJarCleanup.class.getName(),
                Long.toString(ProcessHandle.current().pid()), processTemp.toString(), jar.toAbsolutePath().toString());
        // The cleanup JVM must never inherit an instruction to attach the same agent.
        for (String option : new String[]{"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"})
            command.environment().remove(option);
        // The helper outlives the application. Windows keeps its working directory and log handles open.
        command.directory(java.getParent().toFile());
        command.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        command.redirectError(ProcessBuilder.Redirect.DISCARD);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { command.start().getOutputStream().close(); }
            catch (IOException failure) { System.err.println("Reclazz could not start bootstrap jar cleanup: " + failure); }
        }, "reclazz-bootstrap-cleanup"));
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("Expected parent PID, temp root and bootstrap jar");
        long parent = Long.parseLong(args[0]);
        Path root = Path.of(args[1]);
        Path jar = Path.of(args[2]);
        Path directory = jar.getParent();
        if (!root.isAbsolute() || !root.equals(directory.getParent())
                || !(OWNER.matcher(directory.getFileName().toString()).matches()
                        || directory.getFileName().toString().matches("reclazz-[0-9]+"))
                || !JAR.matcher(jar.getFileName().toString()).matches())
            throw new IllegalArgumentException("Unexpected bootstrap temporary path");
        var creator = ProcessHandle.current().parent();
        if (creator.isPresent() && creator.get().pid() == parent) creator.get().onExit().get();
        for (int attempt = 0; ; attempt++) {
            try {
                // Only remove our two names. A replaced folder or an unrelated file must survive.
                if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return;
                if (!directory.toRealPath().equals(root.toRealPath().resolve(directory.getFileName())))
                    throw new IOException("Bootstrap temporary directory was redirected: " + directory);
                Files.deleteIfExists(jar);
                Files.deleteIfExists(directory);
                return;
            } catch (NoSuchFileException alreadyCleaned) {
                return;
            } catch (IOException busy) {
                if (attempt == 49) throw busy;
                Thread.sleep(100);
            }
        }
    }
}
