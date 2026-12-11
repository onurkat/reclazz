/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.compiler;

import com.onurkat.reclazz.config.MavenCompilerSnapshot;

import com.onurkat.reclazz.platform.ExtensionInfo;
import com.onurkat.reclazz.platform.HybrisContext;
import com.onurkat.reclazz.platform.PlatformContext;
import com.onurkat.reclazz.ui.StatusReporter;

import javax.tools.*;
import java.io.*;
import java.nio.file.*;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Compiles source groups into staging with javac and the application classpath.
 * CompileAttempt owns publication after all groups and modules succeed.
 */
public class IncrementalCompiler {

    private final String classpath;
    private final HybrisContext context; // null for non-Hybris platforms
    private final PlatformContext platformContext; // used for non-Hybris platforms
    private final JavaCompiler compiler;
    private MavenCompilerSnapshot maven;
    private String mavenError;
    private java.util.function.Predicate<Path> knownClassOutput = path -> true;
    private java.util.function.Consumer<Path> publishedClassOutput = path -> { };

    public void setClassOutputHistory(java.util.function.Predicate<Path> known,
                                      java.util.function.Consumer<Path> published) {
        knownClassOutput = known;
        publishedClassOutput = published;
    }

    boolean firstClassOutput(Path output) {
        return Files.notExists(output) && !knownClassOutput.test(output);
    }

    void noteClassPublication(Path output) {
        publishedClassOutput.accept(output);
    }

    public void configureMaven(com.onurkat.reclazz.config.AgentConfig config) {
        maven = config.getMavenCompiler();
        mavenError = config.getMavenCompilerError();
    }

    Path generatedDirectory() { return maven == null ? null : maven.generated(); }

    private java.util.function.Function<Set<String>, java.util.function.BiPredicate<String, byte[]>> byproductProof =
            names -> (name, bytes) -> false;

    public void setByproductAlreadyRunning(java.util.function.BiPredicate<String, byte[]> proof) {
        Objects.requireNonNull(proof);
        setByproductProof(names -> proof);
    }

    public void setByproductProof(java.util.function.Function<Set<String>, java.util.function.BiPredicate<String, byte[]>> proof) {
        byproductProof = Objects.requireNonNull(proof);
    }

    java.util.function.BiPredicate<String, byte[]> byproductProofFor(Set<String> names) {
        if (names.isEmpty()) return (name, bytes) -> false;
        try {
            var proof = byproductProof.apply(Set.copyOf(names));
            if (proof == null) return (name, bytes) -> false;
            return (name, bytes) -> {
                try { return proof.test(name, bytes); }
                catch (RuntimeException | LinkageError unknown) { return false; }
            };
        } catch (RuntimeException | LinkageError unknown) {
            return (name, bytes) -> false;
        }
    }
    private final Set<String> watchedBackofficeModules;

    public IncrementalCompiler(String classpath, HybrisContext context) {
        this(classpath, context, context.getExtensions().keySet());
    }

    public IncrementalCompiler(String classpath, HybrisContext context, Set<String> watchedBackofficeModules) {
        this.watchedBackofficeModules = Set.copyOf(watchedBackofficeModules);
        this.classpath = classpath;
        this.context = context;
        this.platformContext = null;
        this.compiler = ToolProvider.getSystemJavaCompiler();

        if (this.compiler == null) {
            StatusReporter.error("No Java compiler found! Make sure you're running with a JDK, not JRE.");
            throw new RuntimeException("javax.tools.JavaCompiler not available. JDK required.");
        }
    }

    public IncrementalCompiler(String classpath, PlatformContext platformContext) {
        this.classpath = classpath;
        this.watchedBackofficeModules = Set.of();
        this.context = null;
        this.platformContext = platformContext;
        this.compiler = ToolProvider.getSystemJavaCompiler();

        if (this.compiler == null) {
            StatusReporter.error("No Java compiler found! Make sure you're running with a JDK, not JRE.");
            throw new RuntimeException("javax.tools.JavaCompiler not available. JDK required.");
        }
    }

    /** A convenience attempt for callers compiling one module. */
    public CompileResult compile(Path javaFile, String moduleName) {
        return compileBatch(List.of(javaFile), moduleName);
    }

    public CompileResult compileBatch(List<Path> javaFiles, String moduleName) {
        return compilePackage(Map.of(moduleName, javaFiles));
    }

    public CompileResult compilePackage(Map<String, List<Path>> modules) {
        return new CompileAttempt(this).compile(modules);
    }

    List<String> dependencies(String module) {
        if (context == null) return List.of();
        ExtensionInfo extension = context.getExtensions().get(module);
        if (extension == null) throw new IllegalArgumentException("Unknown extension: " + module);
        return extension.getRequiredExtensions();
    }

    Map<Path, List<Path>> groups(String module, List<Path> sources) {
        Map<Path, List<Path>> groups = new LinkedHashMap<>();
        ExtensionInfo ext = context == null ? null : context.getExtensions().get(module);
        if (context != null && ext == null) throw new IllegalArgumentException("Unknown extension: " + module);
        // The core output is available before a web group compiles against it.
        List<Path> ordered = new ArrayList<>(sources);
        if (ext != null) ordered.sort(Comparator.comparingInt(f ->
                isBackofficeSource(f, ext) ? 2 : f.startsWith(ext.getPath().resolve("web/src")) ? 1 : 0));
        for (Path source : ordered) {
            Path output = ext == null ? genericOutput() : resolveOutputDir(source, ext);
            groups.computeIfAbsent(output, p -> new ArrayList<>()).add(source);
        }
        return groups;
    }

    private Path genericOutput() {
        if (platformContext != null) {
            for (var dirs : platformContext.getClassOutputDirs().values()) {
                if (!dirs.isEmpty()) return dirs.get(0);
            }
        }
        Path cwd = Paths.get(System.getProperty("user.dir"));
        Path maven = cwd.resolve("target/classes");
        if (Files.isDirectory(maven)) return maven;
        Path gradle = cwd.resolve("build/classes/java/main");
        if (Files.isDirectory(gradle)) return gradle;
        return cwd.resolve("classes");
    }

    private Charset sourceEncoding() throws IOException {
        if (maven != null) return maven.encoding();
        if (context == null) return StandardCharsets.UTF_8;

        // SAP Commerce passes build.encoding to yjavac. Prefer the installed
        // platform's resolved configuration, including environment overrides.
        String encoding;
        try {
            Class<?> config = Class.forName("de.hybris.platform.util.Config", false,
                    Thread.currentThread().getContextClassLoader());
            encoding = (String) config.getMethod("getParameter", String.class).invoke(null, "build.encoding");
        } catch (ClassNotFoundException unavailable) {
            encoding = null;
        } catch (ReflectiveOperationException | LinkageError failure) {
            throw new IOException("Cannot read SAP Commerce build.encoding", failure);
        }
        if (encoding == null && context.getPlatformHome() != null) {
            // Standalone compilation has no running Config. Read the platform
            // default and the local installation override when available.
            Properties properties = new Properties();
            Path platform = context.getPlatformHome();
            for (Path file : List.of(platform.resolve("resources/advanced.properties"),
                    platform.resolve("../../config/local.properties").normalize())) {
                if (Files.notExists(file)) continue;
                try (var input = Files.newInputStream(file)) { properties.load(input); }
            }
            encoding = properties.getProperty("build.encoding");
        }
        if (encoding == null) return StandardCharsets.UTF_8;
        try {
            return Charset.forName(encoding.trim());
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid SAP Commerce build.encoding: " + encoding, invalid);
        }
    }

    /** Only writes to staging. The attempt owns publication of every module. */
    List<String> compileStaged(String module, List<Path> files, Path staging, List<Path> preceding) throws IOException {
        if (mavenError != null) return List.of(mavenError);
        Files.createDirectories(staging);
        List<String> options;
        if (context != null) {
            ExtensionInfo extension = context.getExtensions().get(module);
            options = buildCompilerOptions(extension, staging, isBackofficeSource(files.get(0), extension));
        } else if (maven != null) {
            options = MavenJavac.options(maven, staging);
            files = MavenJavac.sources(maven, compiler, files);
        } else {
            options = new ArrayList<>(List.of("-d", staging.toString(), "-classpath", classpath,
                    "--release", System.getProperty("java.specification.version", "17"),
                    "-nowarn", "-g", "-parameters"));
            Set<String> roots = new LinkedHashSet<>();
            for (Path file : files) {
                Path root = resolveSourceRoot(file);
                if (root != null) roots.add(root.toString());
            }
            if (!roots.isEmpty()) options.addAll(List.of("-sourcepath", String.join(File.pathSeparator, roots)));
        }
        int cpIndex = options.indexOf("-classpath") + 1;
        List<String> cp = new ArrayList<>();
        for (Path path : preceding) cp.add(path.toString());
        cp.add(options.get(cpIndex));
        options.set(cpIndex, String.join(File.pathSeparator, cp));
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        boolean success;
        try (StandardJavaFileManager manager = compiler.getStandardFileManager(diagnostics, Locale.getDefault(), sourceEncoding())) {
            success = compiler.getTask(null, manager, diagnostics, options, null,
                    manager.getJavaFileObjectsFromPaths(files)).call();
        }
        List<String> errors = new ArrayList<>();
        if (!success) {
            for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
                if (d.getKind() == Diagnostic.Kind.ERROR) {
                    String name = d.getSource() == null ? "?" : Paths.get(d.getSource().toUri()).getFileName().toString();
                    errors.add(name + ":" + d.getLineNumber() + ": " + d.getMessage(Locale.getDefault()));
                }
            }
            if (errors.isEmpty()) errors.add("Compilation failed for " + module);
        }
        return errors;
    }

    /**
     * Resolve the source root directory from a Java file path.
     * E.g., /project/src/main/java/com/example/Foo.java -> /project/src/main/java
     */
    private Path resolveSourceRoot(Path javaFile) {
        // Walk up until we find a typical source root pattern
        Path dir = javaFile.getParent();
        while (dir != null) {
            String name = dir.getFileName() != null ? dir.getFileName().toString() : "";
            if ("java".equals(name) || "src".equals(name) || "gensrc".equals(name)) {
                return dir;
            }
            dir = dir.getParent();
        }
        return null;
    }

    /** Bootstrap sourcepath byproducts belong to platform output, never an extension. */
    boolean mayPublish(Path output, byte[] bytes) {
        if (context == null) return true;
        Path destination = output.toAbsolutePath().normalize();
        ExtensionInfo owner = context.getExtensions().values().stream()
                .filter(ext -> destination.startsWith(ext.getPath().toAbsolutePath().normalize()))
                .max(Comparator.comparingInt(ext -> ext.getPath().toAbsolutePath().normalize().getNameCount()))
                .orElse(null);
        return owner == null || !com.onurkat.reclazz.platform.BootstrapGeneratedCopies.isPlatformGenerated(
                bytes, context.getPlatformHome(), owner.getPath());
    }

    /**
     * Where a staged class is published. A web file can make javac compile a
     * core source of the same extension it finds on the sourcepath; that class
     * belongs in classes/. A copy in WEB-INF/classes would be loaded by the web
     * application before the real one from the next start on, so later edits
     * to the core source would seem to do nothing there.
     */
    Path publicationDir(Path output, Path relativeClass) {
        if (context == null) return output;
        boolean backoffice = output.endsWith(Path.of("backoffice", "classes"));
        if (!backoffice && !output.endsWith(Path.of("web", "webroot", "WEB-INF", "classes"))) return output;
        Path ext = backoffice ? output.getParent().getParent()
                : output.getParent().getParent().getParent().getParent();
        String file = relativeClass.toString();
        int nested = file.indexOf('$');
        Path source = Path.of((nested < 0 ? file.substring(0, file.length() - ".class".length())
                : file.substring(0, nested)) + ".java");
        for (String root : backoffice ? List.of("backoffice/src", "backoffice/gensrc") : List.of("web/src")) {
            if (Files.isRegularFile(ext.resolve(root).resolve(source))) return output;
        }
        for (String root : List.of("src", "gensrc")) {
            if (Files.isRegularFile(ext.resolve(root).resolve(source))) return ext.resolve("classes");
        }
        return output;
    }

    private Path resolveOutputDir(Path javaFile, ExtensionInfo extInfo) {
        if (isBackofficeSource(javaFile, extInfo)) return extInfo.getPath().resolve("backoffice/classes");
        // Check if the file is under web/src
        String filePath = javaFile.toString();
        String extPath = extInfo.getPath().toString();

        if (filePath.contains(extPath + "/web/src") || filePath.contains(extPath + File.separator + "web" + File.separator + "src")) {
            // Web module classes go to web/webroot/WEB-INF/classes
            return extInfo.getPath().resolve("web").resolve("webroot").resolve("WEB-INF").resolve("classes");
        }

        // Core module classes go to classes/ directory
        return extInfo.getPath().resolve("classes");
    }

    private boolean isBackofficeSource(Path source, ExtensionInfo ext) {
        return ext.hasBackofficeModule() && (source.startsWith(ext.getPath().resolve("backoffice/src"))
                || source.startsWith(ext.getPath().resolve("backoffice/gensrc")));
    }

    private List<String> buildCompilerOptions(ExtensionInfo extInfo, Path outputDir, boolean backoffice) {
        List<String> options = new ArrayList<>();

        // Output directory
        options.add("-d");
        options.add(outputDir.toString());

        // Classpath: combine global classpath with extension-specific paths
        StringBuilder cp = new StringBuilder(classpath);

        // Add extension's own classes directory
        Path classesDir = extInfo.getPath().resolve("classes");
        if (Files.isDirectory(classesDir)) {
            cp.append(File.pathSeparator).append(classesDir);
        }

        // Add extension's lib directory jars
        Path libDir = extInfo.getPath().resolve("lib");
        if (Files.isDirectory(libDir)) {
            try (var stream = Files.list(libDir)) {
                stream.filter(p -> p.toString().endsWith(".jar"))
                        .forEach(jar -> cp.append(File.pathSeparator).append(jar));
            } catch (IOException ignored) {}
        }

        // Add web module classpath if applicable
        Path webLib = extInfo.getPath().resolve("web").resolve("webroot").resolve("WEB-INF").resolve("lib");
        if (Files.isDirectory(webLib)) {
            try (var stream = Files.list(webLib)) {
                stream.filter(p -> p.toString().endsWith(".jar"))
                        .forEach(jar -> cp.append(File.pathSeparator).append(jar));
            } catch (IOException ignored) {}
        }
        Path webClasses = extInfo.getPath().resolve("web").resolve("webroot").resolve("WEB-INF").resolve("classes");
        if (Files.isDirectory(webClasses)) {
            cp.append(File.pathSeparator).append(webClasses);
        }

        if (backoffice) {
            cp.append(File.pathSeparator).append(extInfo.getPath().resolve("backoffice/classes"));
            Set<String> required = new LinkedHashSet<>();
            collectRequiredBackoffice(extInfo.getName(), required, new HashSet<>());
            for (String name : required) {
                ExtensionInfo dependency = context.getExtensions().get(name);
                if (dependency == null || !dependency.hasBackofficeModule()) continue;
                Path classes = dependency.getPath().resolve("backoffice/classes");
                Path packaged = dependency.getPath().resolve("resources/backoffice/" + name + "_bof.jar");
                if (watchedBackofficeModules.contains(name) && Files.isDirectory(classes)) {
                    cp.append(File.pathSeparator).append(classes);
                } else if (Files.isRegularFile(packaged)) {
                    cp.append(File.pathSeparator).append(packaged);
                }
            }
        }
        options.add("-classpath");
        options.add(cp.toString());

        // Use --release to match the running JVM (preferred over -source/-target since Java 9,
        // as it also sets the correct boot classpath for cross-compilation safety)
        String javaVersion = System.getProperty("java.specification.version", "17");
        options.add("--release");
        options.add(javaVersion);

        // Suppress warnings for faster compilation
        options.add("-nowarn");

        // Match the build tool's compile settings: -g keeps the local
        // variable table and -parameters keeps reflective parameter names,
        // Spring MVC needs one of them to resolve @RequestParam names on
        // recompiled controllers.
        options.add("-g");
        options.add("-parameters");

        // Add source path for the extension
        List<String> sourcePaths = new ArrayList<>();
        Path srcDir = extInfo.getPath().resolve("src");
        if (Files.isDirectory(srcDir)) {
            sourcePaths.add(srcDir.toString());
        }
        Path genSrcDir = extInfo.getPath().resolve("gensrc");
        if (Files.isDirectory(genSrcDir)) {
            sourcePaths.add(genSrcDir.toString());
        }
        if (backoffice) {
            for (String root : List.of("backoffice/src", "backoffice/gensrc")) {
                Path source = extInfo.getPath().resolve(root);
                if (Files.isDirectory(source)) sourcePaths.add(source.toString());
            }
        }
        // Also include platform bootstrap gensrc for model classes
        Path bootstrapGensrc = context.getPlatformHome().resolve("bootstrap").resolve("gensrc");
        if (Files.isDirectory(bootstrapGensrc)) {
            sourcePaths.add(bootstrapGensrc.toString());
        }

        if (!sourcePaths.isEmpty()) {
            options.add("-sourcepath");
            options.add(String.join(File.pathSeparator, sourcePaths));
        }

        return options;
    }

    private void collectRequiredBackoffice(String module, Set<String> ordered, Set<String> visiting) {
        if (!visiting.add(module)) return;
        ExtensionInfo extension = context.getExtensions().get(module);
        if (extension != null) {
            for (String name : extension.getRequiredExtensions()) {
                collectRequiredBackoffice(name, ordered, visiting);
                ordered.add(name);
            }
        }
    }

    /**
     * Result of an incremental compilation.
     */
    public static class CompileResult {
        private final boolean success;
        private final Map<String, byte[]> compiledClasses;
        private final Set<String> firstDefinitions;
        private final List<String> errors;
        private final long compileTimeMs;

        private CompileResult(boolean success, Map<String, byte[]> compiledClasses,
                              List<String> errors, long compileTimeMs, Set<String> firstDefinitions) {
            this.firstDefinitions = Set.copyOf(firstDefinitions);
            this.success = success;
            this.compiledClasses = compiledClasses != null ? compiledClasses : Map.of();
            this.errors = errors != null ? errors : List.of();
            this.compileTimeMs = compileTimeMs;
        }

        public static CompileResult success(Map<String, byte[]> compiledClasses, long compileTimeMs) {
            return success(compiledClasses, compileTimeMs, Set.of());
        }

        static CompileResult success(Map<String, byte[]> compiledClasses, long compileTimeMs,
                                     Set<String> firstDefinitions) {
            return new CompileResult(true, compiledClasses, null, compileTimeMs, firstDefinitions);
        }

        public static CompileResult failure(List<String> errors) {
            return new CompileResult(false, null, errors, 0, Set.of());
        }

        public boolean isSuccess() { return success; }
        public Map<String, byte[]> getCompiledClasses() { return compiledClasses; }
        public Set<String> getFirstDefinitions() { return firstDefinitions; }
        public List<String> getErrors() { return errors; }
        public long getCompileTimeMs() { return compileTimeMs; }
    }
}
