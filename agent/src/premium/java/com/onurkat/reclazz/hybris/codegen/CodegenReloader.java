/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.hybris.codegen;

import com.onurkat.reclazz.platform.ExtensionInfo;
import com.onurkat.reclazz.platform.HybrisContext;
import com.onurkat.reclazz.hybris.RunningSystemUpdater;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;
import com.onurkat.reclazz.watcher.ChangeEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import com.onurkat.reclazz.ui.Failures;
import com.onurkat.reclazz.util.BoundedProcess;

/**
 * Tier 1 hot-reload for Hybris code generation, handles both
 * {@code *-beans.xml} (DTO classes) and {@code *-items.xml} (model
 * classes). Both file types flow through the same Hybris
 * {@code gensource} / {@code ycodegenerator} ant macro, so the reloader
 * is a single instance that detects the file kind from its suffix and
 * customises only its post-run reporting.
 *
 * <h2>Pipeline</h2>
 * <ol>
 *   <li>Watcher detects a {@code *-beans.xml} or {@code *-items.xml}
 *       change and maps it to its owning extension.</li>
 *   <li>Background thread spawns
 *       {@code bash -c "cd <platform> && source ./setantenv.sh && ant build"}.
 *       Platform-level {@code ant build} is the only target that
 *       invokes {@code gensource}.</li>
 *   <li>Before running ant, the reloader touches the XML file so
 *       Hybris's CodeGenerator doesn't short-circuit with
 *       "No changes found, skipping". The resulting watcher re-fire
 *       is suppressed by content: an event for the touched file whose bytes
 *       still match what was touched is our own echo, however late it arrives.</li>
 *   <li>Hybris generates {@code .java} into {@code platform/bootstrap/gensrc}
 *       and {@code ant build} compiles into {@code platform/bootstrap/modelclasses}.</li>
 *   <li>Agent's class watcher picks up the new bytecode and the
 *       structural reload path takes over automatically.</li>
 * </ol>
 *
 * <h2>beans.xml vs items.xml, the only functional difference</h2>
 * {@code *-items.xml} changes generate model classes tied to the Hybris
 * persistence layer: new attributes need new database columns plus a
 * refresh of the type system cache. Reclazz can regenerate the class
 * bytecode automatically but cannot safely run DDL against a live
 * database, the user must click <b>HAC → Platform → Update Running
 * System</b> after the regen finishes. The reloader prints an explicit
 * reminder whenever an items.xml save is in the batch.
 *
 * <h2>Single instance serialises ant runs</h2>
 * Both kinds share one {@link #lock} + {@link #running} flag. A
 * simultaneous save of beans.xml + items.xml doesn't fork two parallel
 * ant subprocesses, the second save hits the coalesce path and waits
 * for the current run to finish. {@code ant build} is platform-wide
 * anyway, so a single run regenerates both kinds regardless of which
 * file triggered it.
 */
public class CodegenReloader {

    /** Distinguishes the two supported Hybris code-generation sources. */
    public enum Kind {
        BEANS,
        ITEMS;

        static Kind fromFileName(String fileName) {
            if (fileName.endsWith("-beans.xml")) return BEANS;
            if (fileName.endsWith("-items.xml")) return ITEMS;
            return null;
        }

        String label() {
            return this == BEANS ? "Beans XML" : "Items XML";
        }

        String codegenSubject() {
            return this == BEANS ? "DTOs" : "model classes";
        }
    }

    private java.util.function.Supplier<ClassLoader> hacConfigLoader = () -> null;

    public void setHacConfigLoader(java.util.function.Supplier<ClassLoader> loader) {
        hacConfigLoader = java.util.Objects.requireNonNull(loader);
    }

    private final HybrisContext hybrisContext;
    private final DtoFastBuild fastBuild = new DtoFastBuild();
    private java.util.function.Predicate<String> watchedExtensions = name -> true;
    private final boolean autoUpdateRunningSystem;
    private java.util.function.Supplier<com.onurkat.reclazz.config.AgentConfig.LiveOptions> liveOptions;
    public void setLiveOptions(java.util.function.Supplier<com.onurkat.reclazz.config.AgentConfig.LiveOptions> options) {
        liveOptions = java.util.Objects.requireNonNull(options);
    }

    private final RunningSystemUpdater runningSystemUpdater;
    private final Runnable generatedClassesReady;
    private final Runnable generatedOutputAccepted;
    private java.util.function.Supplier<Runnable> sourceHold = () -> () -> { };

    public void setSourceHold(java.util.function.Supplier<Runnable> hold) {
        sourceHold = java.util.Objects.requireNonNull(hold);
    }
    private final java.util.function.Supplier<com.onurkat.reclazz.ext.PremiumContext.GeneratedOutput> outputAdmission;
    private com.onurkat.reclazz.ext.PremiumContext.GeneratedOutput currentOutput;
    private final ScheduledExecutorService executor;
    private final Object lock = new Object();
    private volatile boolean running = false;
    /** An items.xml save is part of the generation running now or queued behind it. */
    private boolean itemsInFlight;
    private com.onurkat.reclazz.config.ScopeFence scopeFence = new com.onurkat.reclazz.config.ScopeFence();
    private final java.util.Map<Path, ChangeEvent> deferredChanges = new java.util.LinkedHashMap<>();
    private final Runnable retryDeferred = this::retryDeferredChanges;
    public void setScopeFence(com.onurkat.reclazz.config.ScopeFence fence) {
        scopeFence = java.util.Objects.requireNonNull(fence);
    }
    private void retryDeferredChanges() {
        java.util.List<ChangeEvent> changes;
        synchronized (lock) { changes = java.util.List.copyOf(deferredChanges.values()); deferredChanges.clear(); }
        for (ChangeEvent change : changes) handle(change);
    }

    private volatile boolean rerunPending = false;
    private volatile String pendingExtName = null;
    private volatile Path pendingFile = null;
    private volatile Path lastTouchedFile = null;
    private volatile long lastTouchedAtMs = 0L;
    private byte[] lastTouchedDigest; // guarded by lock, together with the touch identity

    /**
     * Kinds of XML that were saved during (or just before) the current
     * ant run, used to decide which post-run reminder messages to
     * surface (items.xml always triggers the HAC updatesystem note).
     * Guarded by {@link #lock}.
     */
    private final Set<Kind> pendingKinds = EnumSet.noneOf(Kind.class);

    public CodegenReloader(HybrisContext hybrisContext) {
        this(hybrisContext, false, null);
    }

    /**
     * @param autoUpdateRunningSystem opt-in: after an items.xml change regenerates and
     *                                reloads the models, run the schema-only running-system
     *                                update so a new attribute's column exists without a
     *                                manual HAC click
     * @param runningSystemUpdater    how that update is applied; may be null when the opt-in
     *                                is off
     */
    public CodegenReloader(HybrisContext hybrisContext, boolean autoUpdateRunningSystem,
                           RunningSystemUpdater runningSystemUpdater) {
        this(hybrisContext, autoUpdateRunningSystem, runningSystemUpdater, () -> { });
    }

    /**
     * @param generatedClassesReady run after a successful regen, before the schema step, so
     *                              the platform can load the classes the regen just wrote
     */
    public CodegenReloader(HybrisContext hybrisContext, boolean autoUpdateRunningSystem,
                           RunningSystemUpdater runningSystemUpdater, Runnable generatedClassesReady) {
        this(hybrisContext, autoUpdateRunningSystem, runningSystemUpdater, generatedClassesReady, null);
    }

    public CodegenReloader(HybrisContext hybrisContext, boolean autoUpdateRunningSystem,
                           RunningSystemUpdater runningSystemUpdater, Runnable generatedClassesReady,
                           java.util.function.Supplier<com.onurkat.reclazz.ext.PremiumContext.GeneratedOutput> outputAdmission) {
        this(hybrisContext, autoUpdateRunningSystem, runningSystemUpdater, generatedClassesReady, outputAdmission, () -> { });
    }

    public CodegenReloader(HybrisContext hybrisContext, boolean autoUpdateRunningSystem,
                           RunningSystemUpdater runningSystemUpdater, Runnable generatedClassesReady,
                           java.util.function.Supplier<com.onurkat.reclazz.ext.PremiumContext.GeneratedOutput> outputAdmission,
                           Runnable generatedOutputAccepted) {
        this.generatedOutputAccepted=java.util.Objects.requireNonNull(generatedOutputAccepted);
        this.outputAdmission=outputAdmission;
        this.generatedClassesReady = generatedClassesReady;
        this.hybrisContext = hybrisContext;
        this.autoUpdateRunningSystem = autoUpdateRunningSystem;
        this.runningSystemUpdater = runningSystemUpdater;
        this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "Reclazz-CodegenRegen");
            t.setDaemon(true);
            return t;
        });
    }

    public void setWatchedExtensions(java.util.function.Predicate<String> watchedExtensions) {
        this.watchedExtensions = java.util.Objects.requireNonNull(watchedExtensions);
    }

    public void handle(ChangeEvent event) {
        Path file = event.getPath();
        String fileName = file.getFileName().toString();
        Kind kind = Kind.fromFileName(fileName);
        if (kind == null) return; // not one of ours, defensive

        ExtensionInfo ext = findOwningExtension(file);
        if (ext == null) {
            StatusReporter.warn(kind.label() + " changed: " + fileName
                    + ", could not map to an extension. Run `ant build` manually to apply.");
            return;
        }

        if (!watchedExtensions.test(ext.getName())) return;
        com.onurkat.reclazz.config.ScopeFence.Permit permit = null;
        final Runnable releaseSources;
        synchronized (lock) {
            // Matched by content, not by time: a polling watcher under ant's CPU load
            // reported our touch 4-6 seconds late, past the old 3-second window, and
            // every late echo re-ran ant, which touched again, without end. Unchanged
            // bytes need no regeneration whenever they are reported.
            if (lastTouchedFile != null
                    && file.toAbsolutePath().normalize().equals(lastTouchedFile)
                    && lastTouchedDigest != null
                    && java.util.Arrays.equals(lastTouchedDigest, digest(file))) return;
            if (!running) {
                permit = scopeFence.tryEnterRun(retryDeferred);
                if (permit == null) { deferredChanges.put(file, event); return; }
            }
            pendingKinds.add(kind);
            if (kind == Kind.ITEMS) itemsInFlight = true;
            if (running) {
                rerunPending = true;
                if (currentOutput != null) currentOutput.failed();
                pendingExtName = ext.getName();
                pendingFile = file;
                StatusReporter.info(kind.label() + " changed: " + fileName
                        + " [" + ext.getName() + "], ant still running, will retry after it finishes");
                return;
            }
            releaseSources = sourceHold.get();
            running = true;
        }

        StatusReporter.info(kind.label() + " changed: " + fileName + " [" + ext.getName() + "]");
        StatusReporter.detail("Regenerating " + kind.codegenSubject()
                + " in the background");

        final Path targetFile = file;
        final var admitted = java.util.Objects.requireNonNull(permit);
        try {
            executor.submit(() -> {
                try { runLoop(ext, targetFile, admitted); }
                finally { releaseSources.run(); }
            });
        }
        catch (java.util.concurrent.RejectedExecutionException stopped) {
            boolean items;
            synchronized (lock) { running = false; items = itemsInFlight; itemsInFlight = false; }
            admitted.close();
            releaseSources.run();
            if (items) itemsIdle.run();
            throw stopped;
        }
    }

    private void runLoop(ExtensionInfo firstExt, Path firstFile, com.onurkat.reclazz.config.ScopeFence.Permit permit) {
        boolean released = false;
        try {
            ExtensionInfo ext = firstExt;
            Path file = firstFile;
            while (true) {
                // A queued/rerun operation captures its policy when that run starts.
                boolean updateRunningSystem = liveOptions == null ? autoUpdateRunningSystem
                        : liveOptions.get().autoUpdateRunningSystem();
                Set<Kind> batchKinds;
                synchronized (lock) {
                    batchKinds = EnumSet.copyOf(pendingKinds);
                    pendingKinds.clear();
                    rerunPending = false;
                }

                synchronized (lock) { currentOutput=outputAdmission == null ? null : outputAdmission.get(); }
                // Touch the file so Hybris's CodeGenerator doesn't
                // short-circuit. See class-level docs.
                touchFile(file);

                long started = System.currentTimeMillis();
                ExtensionInfo owner = ext;
                var outcome = fastBuild.build(platformDirectory(), file, batchKinds, () -> {
                    com.onurkat.reclazz.platform.BootstrapGeneratedCopies.remove(hybrisContext.getPlatformHome(),
                            hybrisContext.getExtensions().values().stream()
                                    .filter(candidate -> watchedExtensions.test(candidate.getName())).toList());
                    return runAnt(owner);
                });
                boolean ok = outcome.success();
                long elapsedMs = System.currentTimeMillis() - started;

                if (ok) {
                    synchronized (lock) { if (rerunPending) { pendingKinds.addAll(batchKinds); ok=false; } }
                    if (ok) {
                        try {
                            if (currentOutput == null) generatedClassesReady.run();
                            else currentOutput.compiled(generatedClassesReady).toCompletableFuture().get(60,TimeUnit.SECONDS);
                            synchronized (lock) { if (rerunPending) { pendingKinds.addAll(batchKinds); ok=false; } }
                            if (ok) reportSuccess(ext, batchKinds, elapsedMs, updateRunningSystem, outcome);
                        } catch (Exception failure) {
                            if (currentOutput != null) currentOutput.failed();
                            StatusReporter.error("Codegen class admission did not complete: " + Failures.describe(failure));
                        }
                    }
                } else {
                    if (currentOutput != null) currentOutput.failed();
                    // A failed run must not make the same bytes look already generated,
                    // or saving them again to retry would be taken for our own echo.
                    synchronized (lock) { lastTouchedDigest = null; }
                    StatusReporter.error("Codegen regen FAILED for " + ext.getName()
                            + ", ant exited non-zero. Run `ant build` manually for full output.");
                }

                synchronized (lock) {
                    if (!rerunPending) {
                        running = false;
                        released = true;
                        return;
                    }
                    String nextName = pendingExtName;
                    ExtensionInfo next = hybrisContext.getExtensions().get(nextName);
                    if (next == null) {
                        running = false;
                        released = true;
                        return;
                    }
                    ext = next;
                    file = pendingFile != null ? pendingFile : file;
                    StatusReporter.info("Codegen: pending save queued, re-running ant for " + ext.getName());
                }
            }
        } catch (Throwable failure) {
            if (currentOutput != null) currentOutput.failed();
            StatusReporter.error("Codegen output failed: " + Failures.describe(failure));
        } finally {
            boolean items;
            synchronized (lock) {
                currentOutput=null;
                if (!released) running = false;
                // The run is over, accepted or not: what waited for its items.xml may go now.
                items = itemsInFlight && !running;
                if (items) itemsInFlight = false;
            }
            permit.close();
            if (items) itemsIdle.run();
        }
    }

    private Runnable itemsIdle = () -> { };
    /** Called, outside the lock, once a run that included an items.xml save has ended, accepted or not. */
    public void setItemsIdle(Runnable idle) { itemsIdle = java.util.Objects.requireNonNull(idle); }

    /** Whether an items.xml save is being generated now: data that needs its types waits for it. */
    public boolean generatingItems() {
        synchronized (lock) { return running && itemsInFlight; }
    }

    /** A newer XML save during persistence supersedes this run's retry notification too. */
    private void notifyGeneratedOutputAccepted() {
        synchronized (lock) {
            if (!rerunPending) generatedOutputAccepted.run();
        }
    }

    void reportSuccess(ExtensionInfo ext, Set<Kind> batchKinds, long elapsedMs, boolean updateRunningSystem,
                               com.onurkat.reclazz.platform.codegen.GeneratedBuildTransaction.Result outcome) {
        if (batchKinds.isEmpty()) {
            // Shouldn't normally happen, the first save always adds a
            // kind before the run starts, but be defensive.
            StatusReporter.success("Codegen regen+compile done for " + ext.getName()
                    + " (" + (elapsedMs / 1000) + "s)");
            notifyGeneratedOutputAccepted();
            return;
        }

        boolean hasBeans = batchKinds.contains(Kind.BEANS);
        boolean hasItems = batchKinds.contains(Kind.ITEMS);
        String subject;
        if (hasBeans && hasItems) {
            subject = "DTOs + model classes";
        } else if (hasBeans) {
            subject = "DTOs";
        } else {
            subject = "model classes";
        }
        if (!outcome.removedTypes().isEmpty()) {
            String types = String.join(", ", outcome.removedTypes());
            StatusReporter.warn("Codegen regen+compile done for " + ext.getName()
                    + ". Removed DTO types: " + types + ". Clean native generated sources, modelclasses and models.jar,"
                    + " verify these types are absent, then restart to unload existing definitions.");
            for (String type : outcome.removedTypes())
                com.onurkat.reclazz.ui.RestartLedger.note(type, "DTO removed: clean generated output and restart");
        } else StatusReporter.success("Codegen regen+compile done for " + ext.getName()
                + ", " + subject + " ready (" + (elapsedMs / 1000) + "s). "
                + "Generated bytecode has been admitted. " + (outcome.fullReason() != null
                        ? "full platform build: " + outcome.fullReason()
                                + (hasBeans && outcome.removedProperties().isEmpty()
                                        ? ". DTO removal parity was not verified." : "")
                        : "generated " + outcome.fastClasses() + " changed model/DTO classes in "
                                + String.format(java.util.Locale.ROOT, "%.1f", elapsedMs / 1000.0) + " s (fast path)"));
        if (!outcome.removedProperties().isEmpty()) {
            StatusReporter.info("Removed DTO members: " + String.join(", ", outcome.removedProperties())
                    + ". Old compiled accessor calls can fail with NoSuchMethodError."
                    + " Raw reflection from uninstrumented callers may still find the old member until restart.");
        }
        var seed = hasItems && !hasBeans
                ? fastBuild.itemsAdmitted(platformDirectory(), () -> { synchronized (lock) { return !rerunPending; } })
                : java.util.concurrent.CompletableFuture.<Void>completedFuture(null);
        try {
            if (hasItems) handleNewPersistence(updateRunningSystem, runningSystemUpdater);
            notifyGeneratedOutputAccepted();
        } finally {
            seed.join();
        }
    }

    /**
     * What an items.xml change still needs after the model bytecode reloads. A new
     * attribute maps to a new DB column and the type system must refresh, which is the
     * HAC "Update Running System" action, a live operation rather than a restart.
     *
     * <p>Off by default the developer is told to run it in HAC. With the opt-in the
     * schema-only update is run in place; if it completes the new attribute is live, and
     * if it does not the manual guidance and a restart-ledger note stand instead. This
     * covers new enumtype values too: their EnumerationValue rows are created by the same
     * update.
     *
     * @return what was done, for the tests and callers to assert on
     */
    SchemaOutcome handleNewPersistence(boolean autoUpdate, RunningSystemUpdater updater) {
        boolean attempted = autoUpdate && updater != null;
        if (attempted) {
            long start = System.nanoTime();
            try {
                if (updater.updateSchema()) {
                    StatusReporter.success("items.xml changed, ran Update Running System (schema only); "
                            + "the new attributes and enum values are live. No restart, no HAC click. Elapsed "
                            + java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) + " ms."
                            // An open Backoffice session keeps its editors; a new session shows the new attributes.
                            + " Backoffice shows new attributes after you sign in again.");
                    return SchemaOutcome.APPLIED;
                }
            } catch (RunningSystemUpdater.RestartRequired applied) {
                String reason = "schema applied; " + applied.getMessage();
                StatusReporter.warn(reason + ". Elapsed "
                        + java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) + " ms.");
                RestartLedger.note("items.xml", reason);
                return SchemaOutcome.RESTART_REQUIRED;
            }
        }
        // items.xml DOESN'T just mean "new method on a POJO". Model classes are tied to
        // the Hybris persistence layer: new attributes map to new DB columns, and the
        // type system cache must be invalidated. Without the opt-in (or when the update
        // did not complete) the developer runs it in HAC before using the new attributes.
        StatusReporter.warn("items.xml changed, new attributes require a DB schema update + "
                + "type system refresh. Open HAC → Platform → Update Running System "
                + "(" + HacUpdateLocation.read(hacConfigLoader.get()) + ") to apply.");
        StatusReporter.warn("New attributes on existing model instances will return null "
                + "until HAC updatesystem runs and ModelService re-fetches from the DB.");
        // Enumtype values have the same second half. A static enumtype regenerates as a
        // Java enum and Reclazz appends the constant to the running JVM; a dynamic
        // enumtype's class materialises values through its own valueOf cache. Either way
        // the platform persists the value as a reference to its EnumerationValue item, and
        // that row is also created by Update Running System.
        StatusReporter.warn("The same applies to new enumtype values: the JVM side reloads, "
                + "but the platform can persist a value only after Update Running System "
                + "(or an ImpEx) has created its EnumerationValue item.");
        if (attempted) {
            RestartLedger.note("items.xml schema",
                    "automatic Update Running System did not complete; run it in HAC "
                            + "so the new attribute's column and type system exist");
            return SchemaOutcome.FAILED;
        }
        return SchemaOutcome.WARNED;
    }

    /** What {@link #handleNewPersistence} did about the schema side of an items.xml change. */
    enum SchemaOutcome { WARNED, APPLIED, RESTART_REQUIRED, FAILED }

    /**
     * How the platform's ant is started on this operating system: the files
     * that have to be there, and the command that runs it.
     *
     * <p>SAP Commerce ships {@code setantenv.sh} with {@code apache-ant/bin/ant}
     * for Unix and {@code setantenv.bat} with {@code ant.bat} for Windows.
     * This looked for the Unix pair only and ran bash, so on Windows, where a
     * good share of Commerce development happens, every items.xml save
     * reported that the platform's ant was not found and codegen was left to
     * the developer.
     */
    record AntLaunch(Path setEnv, Path antBin, java.util.List<String> command) {
        static AntLaunch forPlatform(Path platform, boolean windows) {
            if (windows) {
                return new AntLaunch(
                        platform.resolve("setantenv.bat"),
                        platform.resolve("apache-ant").resolve("bin").resolve("ant.bat"),
                        // The working directory is set on the process, never
                        // interpolated: a path with a space or a special
                        // character would otherwise be parsed by the shell.
                        java.util.List.of("cmd.exe", "/c", "call setantenv.bat && ant build"));
            }
            return new AntLaunch(
                    platform.resolve("setantenv.sh"),
                    platform.resolve("apache-ant").resolve("bin").resolve("ant"),
                    java.util.List.of("/bin/bash", "-c", "source ./setantenv.sh && ant build"));
        }

        boolean present() {
            return Files.exists(setEnv) && Files.exists(antBin);
        }
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }

    private Path platformDirectory() {
        Path resolved = hybrisContext.getPlatformHome();
        return resolved != null ? resolved : hybrisContext.getHybrisHome().resolve("bin/platform");
    }

    boolean runAnt(ExtensionInfo ext) {
        Path platform = platformDirectory();
        AntLaunch launch = AntLaunch.forPlatform(platform, isWindows());

        if (!launch.present()) {
            StatusReporter.warn("Codegen: Hybris platform ant not found at " + platform
                    + " (" + launch.setEnv().getFileName() + " and " + launch.antBin().getFileName()
                    + "), Tier 1 ant strategy skipped. Run `ant build` manually.");
            return false;
        }


        try {
            ProcessBuilder pb = new ProcessBuilder(launch.command());
            pb.directory(platform.toFile());

            // The output used to be read to its end before the five-minute
            // wait began, so an ant that hung with its output open held the
            // reload thread for good, and every save after it with it.
            java.util.concurrent.atomic.AtomicInteger lineCount = new java.util.concurrent.atomic.AtomicInteger();
            BoundedProcess.Result run = BoundedProcess.run(
                    pb, java.time.Duration.ofSeconds(300), line -> {
                        lineCount.incrementAndGet();
                        if (line.contains("BUILD FAILED")
                                || line.contains("error:")
                                || line.contains("ERROR")) {
                            StatusReporter.warn("  " + line);
                        }
                    }, 4000);

            if (run.timedOut()) {
                StatusReporter.error("Codegen: `ant build` timed out after 5 minutes and was stopped");
                return false;
            }
            if (lineCount.get() == 0) {
                StatusReporter.warn("Codegen: ant produced no output (suspicious)");
            }

            if (run.exitCode() != 0) {
                StatusReporter.error("Codegen: ant exit code " + run.exitCode());
                for (String failLine : run.tail().split("\n")) {
                    if (failLine.isEmpty()) continue;
                    StatusReporter.error("  " + failLine);
                }
                return false;
            }
            return true;
        } catch (Exception e) {
            StatusReporter.error("Codegen: failed to invoke ant: " + Failures.describe(e));
            return false;
        }
    }

    private void touchFile(Path file) {
        synchronized (lock) {
            try {
                // Capture content before touching. A real edit racing with the
                // touch then differs and must be queued, even inside the window.
                lastTouchedDigest = digest(file);
                lastTouchedFile = file.toAbsolutePath().normalize();
                lastTouchedAtMs = System.currentTimeMillis();
                Files.setLastModifiedTime(file, FileTime.fromMillis(lastTouchedAtMs));
            } catch (Exception ignored) { lastTouchedDigest = null; }
        }
    }

    private static byte[] digest(Path file) {
        try (var in = Files.newInputStream(file)) {
            var hash = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) hash.update(buffer, 0, n);
            return hash.digest();
        } catch (Exception e) { return null; }
    }

    /** Package-private for test access. */
    ExtensionInfo findOwningExtension(Path beansFile) {
        Path abs = beansFile.toAbsolutePath().normalize();
        ExtensionInfo best = null;
        int bestLen = -1;
        for (ExtensionInfo ext : hybrisContext.getExtensions().values()) {
            Path extAbs = ext.getPath().toAbsolutePath().normalize();
            if (abs.startsWith(extAbs) && extAbs.toString().length() > bestLen) {
                best = ext;
                bestLen = extAbs.toString().length();
            }
        }
        return best;
    }
}
