/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e.harness;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A real application in a real JVM with the agent attached, for tests that
 * cannot be answered in process.
 *
 * <p>Several tests need the same thing: compile some sources, start a child JVM
 * under {@code -javaagent}, edit a class on disk, and read what the running
 * application says about it. Each of them arrived with its own copy of that,
 * which by six tests was around three hundred lines of the same process
 * plumbing, the same compile call, the same wait loop and the same tail of the
 * output for a failure message. It was written that way once and then copied,
 * which is how it usually goes.
 *
 * <p>What is left in the tests is what each one is actually about. What lives
 * here is what none of them are about.
 */
public final class WatchedApp implements AutoCloseable {
    /**
     * JVM options that make a child print UTF-8. Without them the child prints in the
     * platform charset (Cp1252 or Cp1254 on Windows, ASCII under LANG=C), and a test that
     * reads its output as UTF-8 sees '?' or fails on a Turkish log line from Tomcat.
     */
    public static final List<String> UTF8_OUTPUT = List.of("-Dfile.encoding=UTF-8", "-Dsun.stdout.encoding=UTF-8",
            "-Dsun.stderr.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8");

    /** {@code java} followed by {@link #UTF8_OUTPUT} and {@code args}, for a child whose output a test reads as UTF-8. */
    public static List<String> utf8Java(String java, String... args) {
        List<String> command = new ArrayList<>();
        command.add(java);
        command.addAll(UTF8_OUTPUT);
        command.addAll(List.of(args));
        return command;
    }


    /** Long enough for a cold JVM under an agent on a loaded machine. */
    public static final long DEFAULT_TIMEOUT_SEC = 60;

    private final Path sourceDir;

    private final Path classesDir;

    private final String classpath;

    private final Process process;
    private final Path childTemp;

    private final List<String> output = new CopyOnWriteArrayList<>();


    /** When each line of {@link #output()} was read, by this JVM's clock. */

    private final List<Long> outputTimes = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Extra javac options for every compile of this application, e.g. {@code -parameters}. */
    private List<String> javacOptions = List.of();

    private WatchedApp(Path sourceDir, Path classesDir, String classpath, Process process, Path childTemp) {
        this.childTemp = childTemp;
        this.sourceDir = sourceDir;
        this.classesDir = classesDir;
        this.classpath = classpath;
        this.process = process;
    }

    /**
     * The agent jar, or an assumption failure that skips the test.
     *
     * <p>A plain {@code :agent:test} without the shaded jar cannot run any of
     * these, and skipping says so rather than failing as though the code were
     * broken.
     */
    public static String agentJarOrSkip() {
        String agentJar = System.getProperty("reclazz.agent.jar");
        org.junit.jupiter.api.Assumptions.assumeTrue(
                agentJar != null && Files.exists(Path.of(agentJar)),
                "agent shadow jar not built, run :agent:shadowJar");
        return agentJar;
    }

    public static Builder in(Path tempDir) {
        return new Builder(tempDir);
    }

    /**
     * The Spring jars (and their logging bridge) from this test JVM's
     * classpath, for an application that needs a container. Only those: the
     * whole worker classpath would put the agent's own classes on the
     * application classloader too, a duplication no real user has, and one
     * that makes the agent load half-unshaded.
     */
    public static String springClasspath() {
        List<String> entries = new ArrayList<>();
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            String name = Path.of(entry).getFileName().toString();
            // Spring 6 scheduling uses its resolved Micrometer observation/commons jars.
            // Keep the child app on the actual worker graph, without agent/test classes.
            if (name.startsWith("spring-") || name.startsWith("micrometer-")
                    || name.contains("jcl") || name.contains("commons-logging")) {
                entries.add(entry);
            }
        }
        // Spring 7 reads JSpecify at runtime; older fixture graphs do not carry it.
        try {
            Class<?> nullable = Class.forName("org.jspecify.annotations.Nullable", false, WatchedApp.class.getClassLoader());
            entries.add(Path.of(nullable.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        } catch (ClassNotFoundException absent) {
            // Preserve the existing Spring 5/6 classpath byte for byte.
        } catch (java.net.URISyntaxException invalidLocation) {
            throw new IllegalStateException("Cannot locate JSpecify fixture dependency", invalidLocation);
        }
        if (entries.isEmpty()) throw new IllegalStateException("Spring jars must be on the test classpath");
        return String.join(File.pathSeparator, entries);
    }

    public static final class Builder {

        private final Path tempDir;

        private final List<Source> sources = new ArrayList<>();

        private String agentArgs = "startupDelaySec=1,debounceMs=200";

        private final List<String> jvmArgs = new ArrayList<>();

        private String extraClasspath = "";
        private boolean mavenLayout;
        private boolean childClassLoader;
        private boolean agentless;
        private final List<String> javacOptions = new ArrayList<>();

        /** Extra javac options for the first build and every later rewrite, e.g. {@code -parameters}. */
        public Builder javacOptions(String... options) {
            javacOptions.addAll(List.of(options));
            return this;
        }
        private Path childJava;

        /** A selected native-capability witness may use an explicitly configured child JVM. */
        public Builder javaExecutable(Path executable) {
            this.childJava = java.util.Objects.requireNonNull(executable); return this;
        }

        /** Launch a fresh native framework control without loading the agent. */
        public Builder withoutAgent() {
            this.agentless = true;
            return this;
        }

        private Builder(Path tempDir) {
            this.tempDir = tempDir;
        }

        /** A source file, named without its package or extension. */
        public Builder with(String simpleName, String source) {
            sources.add(new Source(simpleName, source));
            return this;
        }

        /** Agent arguments, without the watched directory, which is added. */
        public Builder agentArgs(String args) {
            this.agentArgs = args;
            return this;
        }

        /** Extra JVM options for the application, placed before the agent. */
        public Builder jvmArgs(String... args) {
            jvmArgs.addAll(List.of(args));
            return this;
        }

        /** Jars the application needs, beyond its own classes. */
        public Builder classpath(String classpath) {
            this.extraClasspath = classpath;
            return this;
        }

        /** A source/output layout the agent can discover for AutoCompile. */
        public Builder mavenLayout() {
            this.mavenLayout = true;
            return this;
        }

        /** Application classes in another unnamed module, like a Tomcat webapp. */
        public Builder childClassLoader() {
            this.childClassLoader = true;
            return this;
        }

        public WatchedApp start() throws IOException {
            String agentJar = agentless ? null : agentJarOrSkip();
            Path sourceDir = Files.createDirectories(tempDir.resolve(mavenLayout ? "src/main/java/app" : "src/app"));
            Path classesDir = Files.createDirectories(tempDir.resolve(mavenLayout ? "target/classes" : "classes"));

            List<Path> files = new ArrayList<>();
            for (Source source : sources) {
                Path file = sourceDir.resolve(source.name() + ".java");
                Files.writeString(file, source.body());
                files.add(file);
            }
            String classpath = extraClasspath.isEmpty()
                    ? classesDir.toString()
                    : extraClasspath + File.pathSeparator + classesDir;
            compile(files, classesDir, extraClasspath, javacOptions);

            String mainClass = "app.App";
            if (childClassLoader) {
                Path launcherDir = Files.createDirectories(tempDir.resolve("launcher"));
                Path launcherSource = tempDir.resolve("ChildLauncher.java");
                Files.writeString(launcherSource, """
                        package launcher;
                        public class ChildLauncher {
                            public static void main(String[] args) throws Exception {
                                var loader = new java.net.URLClassLoader(new java.net.URL[]{
                                        java.nio.file.Path.of(args[0]).toUri().toURL()
                                }, ClassLoader.getSystemClassLoader());
                                Thread.currentThread().setContextClassLoader(loader);
                                Class<?> app = Class.forName("app.App", true, loader);
                                if (app.getClassLoader() != loader || app.getModule() == ChildLauncher.class.getModule())
                                    throw new AssertionError("Fixture must use a distinct child-loader module");
                                System.out.println("APP_IN_CHILD_MODULE=true");
                                app.getMethod("main", String[].class).invoke(null, (Object) new String[0]);
                            }
                        }
                        """);
                compile(List.of(launcherSource), launcherDir, "");
                // Keep application output OFF the parent's classpath. Merely
                // wrapping the ordinary classpath in a URLClassLoader delegates
                // back to the parent and misses the module boundary again.
                classpath = launcherDir + (extraClasspath.isEmpty() ? "" : File.pathSeparator + extraClasspath);
                mainClass = "launcher.ChildLauncher";
            }

            List<String> command = new ArrayList<>();
            command.add(childJava == null ? javaBinary() : childJava.toString());
            // The harness reads the child's output as UTF-8.
            command.addAll(UTF8_OUTPUT);
            Path childTemp = Files.createTempDirectory(tempDir, "child-tmp-").toAbsolutePath();
            command.add("-Djava.io.tmpdir=" + childTemp);
            command.addAll(jvmArgs);
            if (!agentless) command.add("-javaagent:" + agentJar + "=watchDirs=" + classesDir + "," + agentArgs);
            command.add("-cp");
            command.add(classpath);
            command.add(mainClass);
            if (childClassLoader) command.add(classesDir.toString());
            Process process;
            try {
                process = new ProcessBuilder(command).redirectErrorStream(true).start();
            } catch (IOException failure) {
                try { Files.delete(childTemp); }
                catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }

            WatchedApp app = new WatchedApp(sourceDir, classesDir, extraClasspath, process, childTemp);
            app.javacOptions = List.copyOf(javacOptions);
            app.readOutputInBackground();
            return app;
        }
    }

    private record Source(String name, String body) {
    }

    /** Rewrite one source and compile it into the watched directory. */
    public void rewrite(String simpleName, String source) throws IOException {
        Path file = sourceDir.resolve(simpleName + ".java");
        Files.writeString(file, source);
        compile(List.of(file), classesDir, classpath, javacOptions);
    }

    /**
     * Rewrite several sources and compile them in one javac run, so their
     * class files land in the watched directory together: what an IDE build
     * or a save-all does, and what a reload has to cope with as a burst.
     */
    public void rewriteAll(java.util.Map<String, String> sourcesByName) throws IOException {
        List<Path> files = new ArrayList<>();
        for (var entry : sourcesByName.entrySet()) {
            Path file = sourceDir.resolve(entry.getKey() + ".java");
            Files.writeString(file, entry.getValue());
            files.add(file);
        }
        compile(files, classesDir, classpath, javacOptions);
    }

    /** Compile a source that is already on disk, unchanged. */
    public void recompile(String simpleName) throws IOException {
        compile(List.of(sourceDir.resolve(simpleName + ".java")), classesDir, classpath, javacOptions);
    }

    public Path classesDir() {
        return classesDir;
    }

    /**
     * When the first line containing {@code needle} was read, in this JVM's
     * millis, or -1. With {@link #lastSeenMillis} it brackets a span of the
     * application's output without trusting the application's own clock or
     * the second-resolution timestamps in the agent's lines.
     */
    /**
     * The child JVM's threads as jcmd prints them, for a test that has to explain a hang
     * (a request that did not answer). Best effort: returns the failure text instead.
     */
    public String threadDump() {
        try {
            Path jcmd = Path.of(javaBinary()).resolveSibling(
                    System.getProperty("os.name").toLowerCase().contains("win") ? "jcmd.exe" : "jcmd");
            Process dump = new ProcessBuilder(jcmd.toString(), Long.toString(process.pid()), "Thread.print")
                    .redirectErrorStream(true).start();
            byte[] out = dump.getInputStream().readAllBytes();
            dump.waitFor(30, java.util.concurrent.TimeUnit.SECONDS);
            return new String(out, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "thread dump unavailable: " + e;
        }
    }

    public long firstSeenMillis(String needle) {
        for (int i = 0; i < output.size(); i++) {
            if (output.get(i).contains(needle)) return outputTimes.get(i);
        }
        return -1;
    }

    /** When the last line containing {@code needle} was read, or -1. */
    public long lastSeenMillis(String needle) {
        for (int i = output.size() - 1; i >= 0; i--) {
            if (output.get(i).contains(needle)) return outputTimes.get(i);
        }
        return -1;
    }

    /**
     * A snapshot of everything the application has printed so far. A copy, not
     * the live list: the reader thread keeps appending, so handing out the live
     * CopyOnWriteArrayList let callers that sliced or iterated it race the writer
     * (a subList view threw ConcurrentModificationException on slower CI). Copying
     * a COW list is itself thread-safe.
     */
    public List<String> output() {
        return new java.util.ArrayList<>(output);
    }

    /** Waits for a line containing this, and says whether it arrived. */
    public boolean awaits(String needle, long timeoutSec) {
        return awaits(line -> line.contains(needle), timeoutSec);
    }

    private boolean awaits(Predicate<String> matches, long timeoutSec) {
        // Elapsed time, not the wall clock: when the host sleeps, the clock
        // jumps ahead on wake while this JVM and the app did not run, and a
        // wall-clock deadline then expires before either side had a chance.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec);
        while (System.nanoTime() - deadline < 0) {
            if (output.stream().anyMatch(matches)) return true;
            try {
                Thread.sleep(100);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    public boolean awaits(String needle) {
        return awaits(needle, DEFAULT_TIMEOUT_SEC);
    }

    /** Waits, and fails with the tail of the output rather than a bare false. */
    public void awaitOrFail(String needle, String whatItMeans) {
        assertTrue(awaits(needle), () -> whatItMeans + ":\n" + tail());
    }

    // Spring Boot can also log "Watching N class output directories" before registration.
    private static final Pattern WATCHER_READY = Pattern.compile("\\] Watching [1-9][0-9]* director(?:y|ies)\\b");

    public static boolean hasWatcherReadyMessage(String output) {
        return WATCHER_READY.matcher(output).find();
    }

    public static void awaitWatcherReady(Path log, long timeoutSeconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() - deadline < 0) {
            if (Files.exists(log) && hasWatcherReadyMessage(Files.readString(log))) return;
            Thread.sleep(25);
        }
        fail("watcher did not finish registering directories:\n" + (Files.exists(log) ? Files.readString(log) : "missing child log"));
    }

    /** Let the Windows exit helper finish deleting its own directory before JUnit walks the fixture. */
    public static void awaitBootstrapCleanup(Process child, Path tempRoot) throws IOException, InterruptedException {
        if (File.separatorChar != '\\') return;
        String owned = "reclazz-" + child.pid() + "-*";
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        do {
            try (var directories = Files.newDirectoryStream(tempRoot, owned)) {
                if (!directories.iterator().hasNext()) return;
            }
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        throw new IOException("Bootstrap cleanup did not finish for JVM " + child.pid());
    }

    public void awaitWatcherReady() {
        assertTrue(awaits(WATCHER_READY.asPredicate(), DEFAULT_TIMEOUT_SEC),
                () -> "watcher did not finish registering directories:\n" + tail());
    }

    /** The most recent line containing this, or null. */
    public String latest(String needle) {
        String found = null;
        for (String line : output) {
            if (line.contains(needle)) found = line;
        }
        return found;
    }

    /** The end of the output, which is what a failure message wants. */
    public String tail() {
        List<String> lines = new ArrayList<>(output);
        return String.join("\n", lines.subList(Math.max(0, lines.size() - 25), lines.size()));
    }

    @Override
    public void close() {
        boolean interrupted=false, exited=false;
        try {
            // Termination is asynchronous. Never let TempDir cleanup race a
            // live child that still owns its classpath/agent jars on Windows.
            for (int attempt=0;attempt<2 && !exited;attempt++) {
                process.destroyForcibly();
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime()<deadline) {
                    try {
                        exited=process.waitFor(Math.max(1,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
                        break;
                    } catch (InterruptedException retry) { interrupted=true; }
                }
            }
            if (!exited || process.isAlive()) throw new IllegalStateException("Child JVM did not exit; its files remain owned by the child");
        } finally {
            if (!process.isAlive()) for (var stream:List.of(process.getOutputStream(),process.getInputStream(),process.getErrorStream())) {
                try { stream.close(); } catch (IOException alreadyClosed) { }
            }
            try {
                if (!process.isAlive()) removeChildTemp();
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    private void removeChildTemp() {
        for (int attempt = 0; ; attempt++) {
            if (!Files.exists(childTemp, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
            try {
                // Close directory enumeration handles before deleting, particularly on Windows.
                List<Path> entries;
                try (var files = Files.walk(childTemp)) {
                    entries = files.sorted(Comparator.reverseOrder()).toList();
                }
                for (Path entry : entries) Files.deleteIfExists(entry);
                return;
            } catch (IOException | java.io.UncheckedIOException thrown) {
                // On Windows the agent's cleanup helper JVM deletes its bootstrap folder in here for up to 5 s after the child
                // exits; a folder pending deletion refuses access, and Files.walk reports that unchecked.
                IOException failure = thrown instanceof java.io.UncheckedIOException unchecked ? unchecked.getCause() : (IOException) thrown;
                if (attempt == 99) throw new java.io.UncheckedIOException("Could not remove child temp " + childTemp, failure);
                try { Thread.sleep(100); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted removing child temp " + childTemp, interrupted);
                }
            }
        }
    }

    private void readOutputInBackground() {
        Thread reader = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    outputTimes.add(System.currentTimeMillis());
                    output.add(line);
                }
            } catch (Exception stopped) {
                // The process was killed; there is nothing left to read.
            }
        }, "watched-app-output");
        reader.setDaemon(true);
        reader.start();
    }

    private static void compile(List<Path> sources, Path outputDir, String classpath) {
        compile(sources, outputDir, classpath, List.of());
    }

    private static void compile(List<Path> sources, Path outputDir, String classpath, List<String> options) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "a JDK is required to run this test");
        List<String> args = new ArrayList<>(List.of("-d", outputDir.toString(), "-nowarn"));
        args.addAll(options);
        // Older Spring scanners cannot read newer class formats even when the
        // application runs on that JDK. Keep its fixture target explicit;
        // Spring-free/newer-framework runs can opt into the worker's format.
        String release = System.getProperty("reclazz.fixtureRelease");
        if (release == null && Runtime.version().feature() >= 22) release = "21";
        if (release != null) args.addAll(List.of("--release", release));
        // The output directory is on the compile classpath, the way it is in a
        // real build: recompiling one source has to see the classes already
        // built beside it, or a file that refers to its neighbour fails to
        // build the moment it is edited on its own.
        String full = classpath.isEmpty()
                ? outputDir.toString()
                : classpath + File.pathSeparator + outputDir;
        args.add("-classpath");
        args.add(full);
        sources.forEach(source -> args.add(source.toString()));
        assertEquals(0, compiler.run(null, null, null, args.toArray(new String[0])),
                "fixture compilation failed");
    }

    private static String javaBinary() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }
}
