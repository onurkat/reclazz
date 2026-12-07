/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.hybris.codegen;

import com.onurkat.reclazz.platform.codegen.GeneratedBuildTransaction;
import com.onurkat.reclazz.platform.codegen.GeneratedPublication;
import com.onurkat.reclazz.ui.Failures;
import com.onurkat.reclazz.ui.StatusReporter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Session-local fast path. Only a successful full native generation can seed the first baseline. */
final class DtoFastBuild {
    private record Known(Properties settings, Properties extensions, GeneratedBaseline outputs,
                         Map<Path,String> dtos, NativeBuildInputs inputs) { }
    private Known known;
    private String missing = "first save in this server";
    private NativeBuildWorkspace workspace;
    private Known pending;

    GeneratedBuildTransaction.Result build(Path platform, Path saved, Set<CodegenReloader.Kind> kinds, BooleanSupplier full) throws IOException {
        Path bootstrap = platform.resolve("bootstrap");
        var removedTypes = new java.util.TreeSet<String>();
        var removedProperties = new java.util.TreeSet<String>();
        // Adding or removing a DTO class changes the build inputs, so it always takes the full build.
        final Known before = known;
        try {
            var result = GeneratedBuildTransaction.run(platform, () -> {
                if (known == null) throw new IOException(missing);
                if (!kinds.equals(Set.of(CodegenReloader.Kind.BEANS))) throw new IOException("item generation may change ordinary extension output");
                workspace = new NativeBuildWorkspace(platform);
                return stage(platform, saved, removedTypes, removedProperties);
            }, () -> {
                known = null;
                pending = null;
                if (!full.getAsBoolean()) return false;
                if (!Files.isRegularFile(bootstrap.resolve("bin/models.jar"))) {
                    missing = "native build did not produce models.jar";
                    return true;
                }
                if (kinds.equals(Set.of(CodegenReloader.Kind.ITEMS))) {
                    missing = "the previous items-only build cleared the DTO baseline";
                    return true;
                }
                try {
                    known = captureBaseline(platform, 0, () -> true);
                    removedTypes.addAll(staleTypes(bootstrap, before, known));
                } catch (IOException | RuntimeException failure) {
                    missing = "baseline unavailable: " + Failures.describe(failure);
                    StatusReporter.detail("Codegen " + missing);
                }
                return true;
            });
            if (result.success() && result.fullReason() == null) known = pending;
            if (!result.success()) return result;
            return new GeneratedBuildTransaction.Result(true, result.fastClasses(), result.fullReason(),
                    List.copyOf(removedTypes), List.copyOf(removedProperties));
        } finally {
            pending = null;
            if (workspace != null) {
                var completed = workspace;
                workspace = null;
                try { completed.close(); }
                catch (IOException cleanup) { StatusReporter.warn("Codegen staging cleanup failed: " + Failures.describe(cleanup)); }
            }
        }
    }

    // The run loop joins this job before dispatching another build. Only the worker holds the
    // installation writer lease here; the schema update is a database operation on the caller.
    java.util.concurrent.CompletableFuture<Void> itemsAdmitted(Path platform, BooleanSupplier current) {
        if (!Files.isRegularFile(platform.resolve("bootstrap/bin/models.jar")))
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        return java.util.concurrent.CompletableFuture.runAsync(() -> {
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
            try {
                known = GeneratedBuildTransaction.inspect(platform, () -> {
                    Known seed = captureBaseline(platform, deadline, current);
                    if (!current.getAsBoolean() || System.nanoTime() >= deadline)
                        throw new IOException("DTO baseline expired or a new edit arrived");
                    return seed;
                });
            } catch (Exception failure) {
                known = null;
                missing = "baseline unavailable: " + Failures.describe(failure);
                StatusReporter.detail("Codegen " + missing);
            }
        }, task -> {
            var worker = new Thread(task, "reclazz-dto-baseline");
            worker.setDaemon(true);
            worker.start();
        });
    }

    /**
     * DTO classes the previous generation had and this one no longer produces, whose compiled class
     * the native build left in place: they stay loaded and on disk until a clean build and restart.
     */
    static java.util.List<String> staleTypes(Path bootstrap, Known before, Known after) {
        if (before == null || after == null) return java.util.List.of();
        return staleTypes(bootstrap, before.dtos().keySet(), after.dtos().keySet());
    }

    static java.util.List<String> staleTypes(Path bootstrap, Set<Path> before, Set<Path> after) {
        var stale = new java.util.TreeSet<String>();
        for (Path old : before) {
            if (after.contains(old)) continue;
            String source = old.toString().replace(old.getFileSystem().getSeparator(), "/");
            String binary = source.substring(0, source.length() - ".java".length());
            if (Files.isRegularFile(bootstrap.resolve("modelclasses").resolve(binary + ".class")))
                stale.add(binary.replace('/', '.'));
        }
        return java.util.List.copyOf(stale);
    }

    private Known captureBaseline(Path platform, long deadline, BooleanSupplier current) throws IOException {
        try (var capture = new NativeBuildWorkspace(platform, deadline)) {
            if (!current.getAsBoolean()) throw new IOException("another edit arrived before DTO baseline preparation");
            if (deadline != 0) Files.createFile(capture.path.resolve("verify-seed"));
            var options = capture.captureSettings();
            NativeCompilerPolicy.classpath(platform, options);
            if (!current.getAsBoolean()) throw new IOException("another edit arrived during DTO baseline preparation");
            capture.generate(options);
            var outputs = GeneratedBaseline.capture(platform.resolve("bootstrap"));
            var dtos = GeneratedSources.inventory(capture.path.resolve("sources"));
            for (var dto : dtos.entrySet()) {
                if (!dto.getValue().equals(outputs.sources().get(dto.getKey())))
                    throw new IOException("full build and staged DTO sources disagree");
            }
            var extensions = capture.properties("extensions.properties");
            var inputs = NativeBuildInputs.capture(platform, options, extensions);
            if (deadline != 0 && !inputs.fingerprint().equals(capture.properties("seed-inputs.properties")))
                throw new IOException("native inputs changed during DTO baseline preparation");
            return new Known(options, extensions, outputs, dtos, inputs);
        }
    }

    private GeneratedBuildTransaction.Candidate stage(Path platform, Path saved, Set<String> removedTypes,
                                                       Set<String> removedProperties) throws IOException {
        Path bootstrap = platform.resolve("bootstrap");
        Path jar = bootstrap.resolve("bin/models.jar");
        if (Files.size(jar) != known.outputs().jarSize())
            throw new IOException("external platform build changed models.jar");
        NativeBuildInputs current = NativeBuildInputs.capture(platform, known.settings(), known.extensions());
        known.inputs().verify(current, saved);
        if (!known.outputs().equals(GeneratedBaseline.capture(bootstrap))) throw new IOException("generated baseline changed");
        workspace.generate(known.settings());
        if (!known.extensions().equals(workspace.properties("extensions.properties"))) throw new IOException("extension graph changed");
        Map<Path,String> generated = GeneratedSources.inventory(workspace.path.resolve("sources"));
        for (Path old : known.dtos().keySet()) {
            if (generated.containsKey(old)) continue;
            String source = old.toString().replace(old.getFileSystem().getSeparator(), "/");
            String binary = source.substring(0, source.length() - ".java".length());
            if (known.outputs().classes().containsKey(Path.of(binary + ".class")))
                removedTypes.add(binary.replace('/', '.'));
        }
        List<Path> changed = GeneratedSources.changes(known.dtos(), generated);
        if (changed.isEmpty()) throw new IOException("no changed DTO class confirmed");
        workspace.compile(changed);
        Map<Path,Path> compiled = NativeCompilerPolicy.expectedOutputs(workspace.path.resolve("classes"), changed);
        List<GeneratedPublication.Change> changes = new ArrayList<>();
        for (Path source : changed) {
            if (!known.dtos().containsKey(source) && known.outputs().sources().containsKey(source))
                throw new IOException("new DTO collides with existing generated source");
            Path relative = Path.of("gensrc").resolve(source);
            changes.add(new GeneratedPublication.Change(relative, GeneratedPublication.digest(bootstrap.resolve(relative)),
                    workspace.path.resolve("sources").resolve(source)));
        }
        Set<String> names = new HashSet<>();
        Set<String> removedNames = new HashSet<>();
        for (var file : compiled.entrySet()) {
            Path relative = Path.of("modelclasses").resolve(file.getKey());
            Path original = bootstrap.resolve(relative);
            String before = known.outputs().classes().getOrDefault(file.getKey(), "-");
            byte[] previous = before.equals("-") ? null : Files.readAllBytes(original);
            byte[] next = Files.readAllBytes(file.getValue());
            if (previous != null && !GeneratedClassCompatibility.preservesDeclarations(previous, next)) {
                var removal = GeneratedClassCompatibility.removedMembers(previous, next);
                if (removal.isEmpty()) throw new IOException("existing generated declaration or constant changed");
                String owner = new org.objectweb.asm.ClassReader(previous).getClassName().replace('/', '.');
                for (var member : removal) {
                    removedNames.add(member.name());
                    String descriptor = member.descriptor();
                    removedProperties.add(owner + "." + member.name() + (descriptor.startsWith("(") ? "" : ":") + descriptor);
                }
            }
            names.addAll(GeneratedClassCompatibility.newNames(previous, next));
            changes.add(new GeneratedPublication.Change(relative, before, file.getValue()));
        }
        if (!removedNames.isEmpty()) {
            names.addAll(removedNames);
            Path sources = bootstrap.resolve("gensrc");
            var unchanged = known.outputs().sources().keySet().stream().filter(p -> !changed.contains(p))
                    .map(sources::resolve).toList();
            if (!NativeBuildInputs.possibleConsumerNames(unchanged, removedNames, Set.of()).isEmpty())
                throw new IOException("unchanged generated consumer may use a removed DTO property");
        }
        if (!current.possibleConsumerNames(names, Set.of()).isEmpty()) throw new IOException("ordinary consumer may require recompilation");
        Path nextJar = workspace.path.resolve("models.jar");
        StagedModelsJar.build(jar, nextJar, compiled);
        changes.add(new GeneratedPublication.Change(Path.of("bin/models.jar"), known.outputs().jarDigest(), nextJar));
        if (!GeneratedPublication.digest(saved).equals(current.inputs.get(saved.toRealPath())))
            throw new IOException("Saved generator input changed during compilation");
        pending = new Known(known.settings(), known.extensions(),
                known.outputs().afterPublication(generated, compiled, nextJar), generated, current);
        return new GeneratedBuildTransaction.Candidate(List.copyOf(changes), compiled.size());
    }
}
