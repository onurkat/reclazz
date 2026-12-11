/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.watcher;

import com.onurkat.reclazz.config.AgentConfig;
import com.onurkat.reclazz.ext.Capability;
import com.onurkat.reclazz.ext.PlatformChangeHandler;
import com.onurkat.reclazz.ext.AdviceOnlyChangeHandler;
import com.onurkat.reclazz.platform.PlatformContext;
import com.onurkat.reclazz.platform.TomcatContextScanner;
import com.onurkat.reclazz.platform.SapProcessResources;
import com.onurkat.reclazz.platform.SpringXmlResources;
import com.onurkat.reclazz.ui.StatusReporter;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.zip.CRC32;

import static java.nio.file.StandardWatchEventKinds.*;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.platform.SapConfigFiles;
import com.onurkat.reclazz.platform.HybrisPlatformContext;
import com.onurkat.reclazz.platform.StartupSignal;
import com.onurkat.reclazz.transform.TransformedClassCache;
import com.onurkat.reclazz.ui.Failures;
import com.onurkat.reclazz.ui.Plural;
import com.onurkat.reclazz.util.Supervised;

/**
 * Watches application directories for file changes using Java NIO WatchService.
 *
 * Supports both Hybris (extension-based) and Spring Boot (output-directory-based) layouts.
 *
 * Default mode (autoCompile=false):
 *   Watches compiled output directories for .class file changes.
 *
 * AutoCompile mode (autoCompile=true):
 *   Watches source directories and compiles changed .java files internally.
 */
public class FileWatcher {

    private final PlatformContext platformContext;
    private final AgentConfig config;
    private final WatchService watchService;
    private final Map<WatchKey, WatchedDirectory> watchKeyMap = new ConcurrentHashMap<>();

    /**
     * Directories whose watch went away with them, kept so they can be picked
     * up again when they come back.
     *
     * <p>A clean build deletes the output tree and rebuilds it, which is a
     * thing developers do several times an hour. On Linux the watch is on the
     * inode, so the key is invalidated for good and this code dropped it and
     * never looked again: every later edit went unnoticed, and if the tree was
     * the only watched one the loop stopped outright, having said one line
     * during the noisiest part of a build. macOS hides this, because the JDK
     * has no native file-watching there and falls back to polling, which
     * re-reads the directory and never notices it left.
     */
    private final Map<Path, WatchedDirectory> lostDirectories = new ConcurrentHashMap<>();

    /**
     * Files this session has already seen change, with the mtime they were
     * last seen at, checked directly instead of waiting for the JDK to notice.
     *
     * <p>macOS has no native file watching in the JDK, so
     * {@code FileSystems.getDefault().newWatchService()} is
     * {@code sun.nio.fs.PollingWatchService}, which walks its registered
     * directories on a two-second cycle. Measured on this machine, writing a
     * class file and timing until the watcher was handed the event: 611ms to
     * 1301ms depending on where in the cycle the write landed, and in the
     * agent's own trace, 1.9 seconds of a 2.45-second save-to-live. The
     * SensitivityWatchEventModifier that used to shorten that cycle is ignored
     * by modern JDKs; measured with and without it, the numbers were identical
     * to the millisecond.
     *
     * <p>What a developer actually does is edit the same few files over and
     * over, so those files are stat-ed directly on a short cycle. It costs a
     * handful of syscalls rather than a walk of the tree, the first change to
     * any file still waits for the JDK, and every one after it does not.
     */
    private final Map<Path, WatchedFile> hotFiles = new ConcurrentHashMap<>();

    /** A file worth checking directly, and what it looked like last time. */
    private record WatchedFile(long modifiedAt, long lastChangedAt,
                               String moduleName, String sourceRoot) {}

    /** Enough for the handful of files an edit-run-edit loop touches. */
    private static final int MAX_HOT_FILES = 64;

    /**
     * After this long without changing, a file is not what is being worked on.
     * Not final so a test can reach the expiry without waiting for it.
     */
    static long hotForMs = 5 * 60 * 1000;

    /** How often the hot files are checked. */
    static final long HOT_SCAN_MS = 150;

    /**
     * Only where the JDK polls; a native watcher is already faster than this.
     * Not final so a test can exercise the path on a machine that has one.
     */
    boolean jdkPolls = watchServicePolls();

    private static boolean watchServicePolls() {
        // Closed at once: on Linux every open WatchService holds one of the
        // user's inotify instances (128 by default), and this probe used to
        // keep one per FileWatcher for the life of the JVM.
        try (WatchService probe = FileSystems.getDefault().newWatchService()) {
            return probe.getClass().getSimpleName().contains("Polling");
        } catch (Exception cannotTell) {
            return false;
        }
    }

    /** When the first directory went missing, or 0 while none are. */
    private volatile long missingSince = 0;

    /** Whether the developer has been told; said once, not once per cycle. */
    private volatile boolean missingReported = false;

    /**
     * Long enough that an ordinary clean build finishes without a word.
     * Not final so a test can ask what happens after it without waiting.
     */
    static long missingGraceMs = 30_000;
    private static final int MAX_DEDUP_ENTRIES = 5000;
    private final Map<Path, Long> lastModifiedMap = new ConcurrentHashMap<>();
    /** The file's modification time when its last event was dispatched (0 for a deletion). */
    private final Map<Path, Long> dispatchedMtimes = new ConcurrentHashMap<>();

    /**
     * What the watcher remembers about one watched file.
     *
     * <p>Class baseline and delivery metadata share one object rather than
     * separate maps of boxed longs. Java sources and Backoffice config files also remember the timestamp
     * actually delivered, so inventory sightings and late JDK notifications
     * cannot be mistaken for a new source save.
     *
     * <p>{@code contentHash} skips dispatch when the file's bytes are
     * identical to the last dispatched version. Hybris's {@code ant build}
     * regenerates every generated model class from its items.xml template
     * on every run, deterministically, so most come out byte-identical;
     * without the check every items.xml save flooded the structural reloader
     * with hundreds of no-op reloads.
     *
     * <p>{@code baselineMtime} is the modification time the file had when the
     * baseline hashed it, needed to tell two look-alike situations apart when
     * an event arrives for a file whose hash matches the baseline: rewritten
     * with identical bytes after the baseline (a build touching everything,
     * skip it) or rewritten between watch registration and the baseline walk
     * (the baseline captured the new bytes while the JVM runs the old ones,
     * so it must be dispatched or the class never reloads again). Cleared
     * once its first post-baseline event is handled.
     *
     * <p>{@code seenMtime} is the modification time the file was last seen
     * with, by the baseline, a dispatch, or a scan; a requested scan compares
     * against it so it enqueues only what changed since.
     */
    private static final class FileState {
        /** CRC32 of the bytes last dispatched or baselined, or -1 for none. */
        volatile long contentHash = -1L;
        volatile boolean compilerPublished;
        long lastClassWrite;
        volatile long heldClassHash = -1L;
        /** Source/config disk version already delivered; independent of inventory/scan sightings. */
        long deliveredSourceMtime;
        /** The baseline's mtime, or 0 once consumed or never taken. */
        long baselineMtime;
        /** The mtime last seen with, or 0 when never seen (or deleted). */
        long seenMtime;
    }

    private final Map<Path, FileState> fileStates = new ConcurrentHashMap<>();
    /**
     * Files enqueued because their folder was scanned (a new or returning directory, an overflow
     * rescan), not because a write to them was observed. An ImpEx among them is not imported:
     * a git checkout, merge, stash or move rewrites whole folders, and importing what it brings
     * runs rows nobody asked to run against the database.
     */
    private final Set<Path> discoveredFiles = ConcurrentHashMap.newKeySet();
    /** ImpEx files not imported, reported in one line. */
    private final Set<Path> heldImpex = new LinkedHashSet<>();
    /** ImpEx saves whose bytes had not changed, reported in one line. */
    private final Set<Path> unchangedImpex = new LinkedHashSet<>();
    /** ImpEx saves waiting for the ImpEx changes around them to settle. */
    private final Map<Path, ChangeEvent> settlingImpex = new LinkedHashMap<>();
    private long lastImpexArrival;
    /** The bytes each ImpEx was last reported with: one save, one line, however many events echo it. */
    private final Map<Path, Long> reportedImpex = new ConcurrentHashMap<>();
    /** When each ImpEx was last imported: the events echoing that save say nothing. */
    private final Map<Path, Long> importedAt = new ConcurrentHashMap<>();
    /** Events for an imported file this soon after the import are echoes of the save that imported it. */
    static final long IMPEX_ECHO_MS = 3000;
    /** Directories that appeared or came back, with when: what is written into them at once came with them. */
    private final Map<Path, Long> newDirectories = new ConcurrentHashMap<>();
    /** More ImpEx files than this changing together is a bulk change (checkout, merge, pull), not a save. */
    static final int MAX_IMPEX_PER_PASS = 3;
    /**
     * ImpEx changes are imported after this much quiet, so a bulk change is seen whole first. Longer
     * than the JDK's two-second polling cycle on macOS, where a checkout arrives over several polls.
     */
    static final long IMPEX_SETTLE_MS = 3000;
    /** Files written into a new or returning directory this soon after it appeared came with it. */
    static final long NEW_DIRECTORY_MS = 5000;
    private final Set<Path> constantsSources=ConcurrentHashMap.newKeySet();
    private volatile java.util.function.BooleanSupplier generatedOutputHeld=()->false;

    public void onGeneratedOutputHold(java.util.function.BooleanSupplier hold) {
        generatedOutputHeld=Objects.requireNonNull(hold);
    }
    void baselineConstantsSource(Path file) { Path source=file;baselineConstantsSource(source,()->computeContentHash(source)); }
    void baselineConstantsSource(Path file,java.util.function.LongSupplier hash) {
        file=file.toAbsolutePath().normalize();constantsSources.add(file);
        FileState state=stateOf(file);
        state.contentHash=-1;state.baselineMtime=0;state.deliveredSourceMtime=0;
        long before=lastModifiedMillis(file),value=hash.getAsLong(),after=lastModifiedMillis(file);
        if(before>0 && before==after && value!=-1) {
            state.contentHash=value;state.baselineMtime=before;state.deliveredSourceMtime=before;
        }
    }

    /** A withheld class has been seen on disk but not installed in the VM. Deliver its next real rewrite. */
    public void retryHeldClassOnRewrite(ChangeEvent captured) {
        var state = fileStates.get(captured.getPath());
        if (state == null) return;
        CRC32 crc = new CRC32();
        crc.update(captured.getBytes());
        state.heldClassHash = crc.getValue();
    }

    /** Also covers ordinary compiler outputs when only their Java sources are watched. */
    public boolean hasClassDefinition(Path path) {
        FileState state = fileStates.get(path);
        return state != null && (state.contentHash != -1L || state.compilerPublished);
    }

    public void notePublishedClass(Path path) {
        stateOf(path).compilerPublished = true;
    }

    private FileState stateOf(Path file) {
        return fileStates.computeIfAbsent(file, f -> new FileState());
    }

    /** Set by {@link #requestScan()}, taken by the poll loop. */
    private volatile boolean scanRequested;
    private final java.util.concurrent.ConcurrentLinkedQueue<java.util.concurrent.CompletableFuture<Integer>> scanBarriers =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    private final Object scanBarrierLock = new Object();
    private final WatcherTiming timing = new WatcherTiming(System::nanoTime);
    private final java.util.Set<java.util.concurrent.CompletableFuture<Integer>> outstandingScans =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Returns only after the poll loop has delivered all pending files from its scan. */
    public void scanNow() {
        scanNowAndCount();
    }

    /** Valid events delivered in the barrier pass; coalesced callers share this count. */
    public int scanNowAndCount() {
        var done = new java.util.concurrent.CompletableFuture<Integer>();
        synchronized (scanBarrierLock) {
            if (!active) throw new IllegalStateException("The file watcher is stopped; build remains held");
            outstandingScans.add(done);
            scanBarriers.add(done);
        }
        try {
            return timing.awaitScan(done);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Build scan interrupted; build remains held", interrupted);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            throw new IllegalStateException("Build scan did not finish; build remains held", failure);
        } finally {
            scanBarriers.remove(done);
            outstandingScans.remove(done);
        }
    }

    private void failScanBarriers() {
        synchronized (scanBarrierLock) {
            active = false;
            outstandingScans.forEach(barrier -> barrier.completeExceptionally(new IOException("File watcher stopped")));
            scanBarriers.clear();
        }
    }

    /** Class files modified after JVM start, found during the baseline walk. */
    private final Map<Path, WatchedDirectory> startupChangedClasses = new ConcurrentHashMap<>();

    /**
     * When this JVM started. Class files newer than this may have been
     * rewritten by a build after the JVM loaded them.
     */
    private static final long JVM_START_MILLIS = resolveJvmStart();

    private static long resolveJvmStart() {
        try {
            return java.lang.management.ManagementFactory.getRuntimeMXBean().getStartTime();
        } catch (Throwable t) {
            // java.management not present, fall back to agent load time,
            // which is the JVM start for -javaagent.
            return System.currentTimeMillis();
        }
    }
    private volatile boolean active = true;
    private volatile String watchState = "starting";
    private volatile Thread watchThread;
    private volatile long completedPoll = System.nanoTime();
    private volatile String watchFailure;

    public WatcherHealth health() {
        return timing.health(watchThread, watchState, completedPoll, IDLE_WAIT_MS, watchFailure, false);
    }

    /** Called only by the independently scheduled status-server health checker. */
    public WatcherHealth checkHealth() {
        return timing.health(watchThread, watchState, completedPoll, IDLE_WAIT_MS, watchFailure, true);
    }
    private Consumer<ChangeEvent> changeHandler;
    private Consumer<List<ChangeEvent>> batchHandler;

    private final boolean attachBaseline;

    public FileWatcher(PlatformContext platformContext, AgentConfig config) throws IOException {
        this(platformContext, config, false);
    }

    /** Dynamic attach inventories current disk bytes without replaying pre-attach startup changes. */
    public FileWatcher(PlatformContext platformContext, AgentConfig config, boolean attachBaseline) throws IOException {
        this.attachBaseline = attachBaseline;
        this.platformContext = platformContext;
        this.config = config;
        this.watchService = FileSystems.getDefault().newWatchService();
        health().line(); // Load the independent report before any watcher failure.
    }

    /**
     * Everything that became due in one pass of the poll loop, delivered as
     * one list. A build writes its class files together and they become due
     * together; handed over one at a time they reached the reload thread one
     * at a time, and the first could be under way before the second had
     * arrived, which split a save into a batch and a straggler. When both
     * handlers are set this one wins.
     */
    /**
     * What to do with each properties file found under a watched directory
     * at start-up: the agent baselines it, so the first save after start-up
     * reads as the keys that changed rather than every key in the file. A
     * callback rather than a call into the agent, so the watcher does not
     * know the class that assembles it.
     */
    private com.onurkat.reclazz.platform.PropertyFileSnapshots propertySnapshots;
    public void onPropertySnapshots(com.onurkat.reclazz.platform.PropertyFileSnapshots snapshots) {
        propertySnapshots=Objects.requireNonNull(snapshots);
    }
    private volatile Consumer<Path> propertyFileBaseline = file -> { };

    public void onPropertyFileFound(Consumer<Path> baseline) {
        this.propertyFileBaseline = baseline;
    }

    private volatile PlatformChangeHandler platformChangeHandler = new AdviceOnlyChangeHandler();

    public void onPlatformChange(PlatformChangeHandler handler) {
        this.platformChangeHandler = Objects.requireNonNull(handler);
    }

    /** Called by the queued reload dispatch; no automation runs on the polling thread. */
    public PlatformChangeHandler.Outcome dispatchPlatformChange(Capability capability, ChangeEvent event) {
        return platformChangeHandler.handle(new PlatformChangeHandler.Change(capability, event.getPath(),
                event.getType().name(), event.getModuleName(), event.getSourceRoot()));
    }

    public void onFileChanges(Consumer<List<ChangeEvent>> handler) {
        this.batchHandler = handler;
    }

    public void onFileChange(Consumer<ChangeEvent> handler) {
        this.changeHandler = handler;
    }

    /**
     * Start watching all configured directories.
     * Delays registration to avoid exhausting file descriptors during server startup.
     * This method blocks until stopWatching() is called.
     */
    public void startWatching() {
        watchThread=Thread.currentThread();
        try {
            int delaySec = config.getStartupDelaySec();
            if (delaySec > 0) {
                StatusReporter.info("FileWatcher starts when the application reports ready, "
                        + "or in " + delaySec + " seconds, whichever comes first...");
                long waited = StartupSignal.awaitReady(delaySec);
                if (StartupSignal.isReady()) {
                    StatusReporter.info("Application context refreshed after " + waited
                            + "ms; watching from here instead of waiting out the "
                            + delaySec + "s cap");
                }
            }

            if (!active) return;

            registerDirectories();
            reportUnwatchable();
            completedPoll=System.nanoTime();
            watchState = "watching";
            pollLoop();

            if(active)watchFailure="loop ended unexpectedly";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            watchFailure="InterruptedException";
        } catch (Throwable failure) {
            // Capture only JDK-owned text. Reporting runs on the status side, even
            // when the failed watcher's jar can no longer load reporting classes.
            watchFailure=failure.getClass().getSimpleName();
        } finally {
            watchState = "stopped";
            failScanBarriers(); failReconfigurations();
        }
    }

    public void stopWatching() {
        failScanBarriers(); failReconfigurations();
        watchState = "stopped";
        try {
            watchService.close();
        } catch (IOException ignored) {}
    }

    private record Reconfiguration(PlatformContext view,AgentConfig.LiveOptions target,
            java.util.function.Predicate<Runnable> guard, Runnable beforeInstall,java.util.function.Consumer<Runnable> publish,
            java.util.concurrent.CompletableFuture<Boolean> result) { }
    private final java.util.Queue<Reconfiguration> reconfigurations = new java.util.concurrent.ConcurrentLinkedQueue<>();

    /** Staging and event draining run on the watcher thread; the caller never swaps live maps. */
    public java.util.concurrent.CompletionStage<Boolean> requestReconfigure(AgentConfig.LiveOptions target,
            java.util.function.Predicate<Runnable> guard, Runnable publish) {
        return requestReconfigure(platformContext,target,guard,()->{},publish);
    }
    public java.util.concurrent.CompletionStage<Boolean> requestReconfigure(PlatformContext view,AgentConfig.LiveOptions target,
            java.util.function.Predicate<Runnable> guard,Runnable beforeInstall,Runnable publish) {
        return requestReconfigure(view,target,guard,beforeInstall,install->{publish.run();install.run();});
    }
    public java.util.concurrent.CompletionStage<Boolean> requestReconfigure(PlatformContext view,AgentConfig.LiveOptions target,
            java.util.function.Predicate<Runnable> guard,Runnable beforeInstall,java.util.function.Consumer<Runnable> publish) {
        var result = new java.util.concurrent.CompletableFuture<Boolean>();
        if ("stopped".equals(watchState)) result.completeExceptionally(new IllegalStateException("Watcher is stopped"));
        else reconfigurations.add(new Reconfiguration(view,target, guard,beforeInstall,publish, result));
        return result;
    }
    private void processReconfigurations(Map<Path, PendingEvent> pending) {
        for (var request = reconfigurations.poll(); request != null; request = reconfigurations.poll()) {
            try { request.result.complete(reconfigureNow(request.view,request.target, request.guard,request.beforeInstall,request.publish, pending)); }
            catch (Throwable failure) { request.result.completeExceptionally(failure); }
        }
    }
    private void failReconfigurations() {
        for (var request = reconfigurations.poll(); request != null; request = reconfigurations.poll())
            request.result.completeExceptionally(new IllegalStateException("Watcher stopped before configuration commit"));
    }
    private void inventoryRoots(PlatformContext view,Map<Path, WatchedDirectory> target, Map<String, List<Path>> roots,
                                String sourceRoot, long baseline) throws IOException {
        for (var entry : roots.entrySet()) {
            if (!view.shouldWatch(entry.getKey())) continue;
            for (Path path : entry.getValue()) {
                if ("webroot".equals(sourceRoot)) {
                    if (Files.isDirectory(path)) {
                        for (var dir : WebRootDirectories.select(path, WebRootDirectories.MAX_DIRECTORIES, this::noteUnwatchable)) {
                            try {
                                target.put(dir.path().toRealPath(), new WatchedDirectory(dir.path(), entry.getKey(), sourceRoot, baseline));
                            } catch (IOException failed) { noteUnwatchable(dir.path(), failed); }
                        }
                    }
                    continue;
                }
                // Discovery retains roots across a clean build. Match startup:
                // an output/source root absent now is not a failed transition.
                if (!Files.isDirectory(path)) continue;
                Path spelling = path.toAbsolutePath().normalize();
                try {
                    Path root = path.toRealPath();
                    Files.walkFileTree(root, new SimpleFileVisitor<>() {
                        @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                            // Canonical identity is only the comparison key. Events keep
                            // the platform's path spelling for source/output resolution.
                            Path eventDirectory = spelling.resolve(root.relativize(dir));
                            target.put(dir, new WatchedDirectory(eventDirectory, entry.getKey(), sourceRoot, baseline));
                            return FileVisitResult.CONTINUE;
                        }
                        @Override public FileVisitResult visitFileFailed(Path file, IOException failure) {
                            noteUnwatchable(spelling.resolve(root.relativize(file)), failure);
                            return FileVisitResult.CONTINUE;
                        }
                        @Override public FileVisitResult postVisitDirectory(Path dir, IOException failure) {
                            if (failure != null) {
                                target.remove(dir);
                                noteUnwatchable(spelling.resolve(root.relativize(dir)), failure);
                            }
                            return FileVisitResult.CONTINUE;
                        }
                    });
                } catch (NoSuchFileException | NotDirectoryException gone) {
                    // Root disappeared between the existence check and the walk.
                } catch (IOException cannotWalk) {
                    noteUnwatchable(spelling, cannotWalk);
                }
            }
        }
    }
    Map<Path, WatchedDirectory> inventory(AgentConfig.LiveOptions options) throws IOException {
        return inventory(platformContext,options);
    }
    Map<Path, WatchedDirectory> inventory(PlatformContext view,AgentConfig.LiveOptions options) throws IOException {
        Map<Path, WatchedDirectory> target = new LinkedHashMap<>(); long baseline = System.currentTimeMillis();
        inventoryRoots(view,target, view.getWebRoots(), "webroot", baseline);
        if (options.autoCompile()) {
            inventoryRoots(view,target, view.getSourceDirs(), "src", baseline);
            inventoryRoots(view,target, view.getGeneratedClassDirs(), "classes", baseline);
        } else if (!(view instanceof com.onurkat.reclazz.platform.SpringBootContext))
            inventoryRoots(view,target, view.getClassOutputDirs(), "classes", baseline);
        inventoryRoots(view,target, view.getResourceDirs(), "resources", baseline);
        if (view instanceof com.onurkat.reclazz.platform.SpringBootContext && !options.autoCompile())
            inventoryRoots(view,target, view.getClassOutputDirs(), "classes", baseline);
        return target;
    }
    /** Kept separate so the failure/alias tests use actual WatchKeys without replacing the watch service. */
    WatchKey registerReconfiguredDirectory(Path dir) throws IOException {
        return dir.register(watchService, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE);
    }
    private static Set<WatchKey> identityKeys(Collection<WatchKey> keys) {
        Set<WatchKey> result = Collections.newSetFromMap(new IdentityHashMap<>()); result.addAll(keys); return result;
    }
    private void scanRemoved(WatchedDirectory owner, Map<Path, PendingEvent> pending) {
        // A polling WatchService may not have queued an edit made during
        // staging yet. Inventory the departing directory before any key is cancelled.
        try (var files = Files.newDirectoryStream(owner.directory())) {
            for (Path file : files) {
                if (!Files.isRegularFile(file) || !isInterestingFile(file, owner.sourceRoot()) || config.isExcluded(file.getFileName().toString())) continue;
                var type = inventoryChange(file, owner.baselineMillis());
                var state = fileStates.get(file);
                if (type == null && file.getFileName().toString().endsWith(".class") && state != null
                        && state.contentHash != -1L && state.contentHash != computeContentHash(file)) type = ChangeEvent.Type.MODIFIED;
                if (type != null) pending.put(file, new PendingEvent(System.currentTimeMillis(), file, type, owner.moduleName(), owner.sourceRoot()));
            }
        } catch (NoSuchFileException | NotDirectoryException gone) {
            // A clean build may have removed a departing root entirely.
        } catch (IOException cannotRead) { noteUnwatchable(owner.directory(), cannotRead); }
    }
    private void drainRemoved(WatchKey key, WatchedDirectory owner, Map<Path, PendingEvent> pending) {
        for (WatchEvent<?> event : key.pollEvents()) {
            if (event.kind() == OVERFLOW) { handleOverflow(owner, pending); continue; }
            if (!(event.context() instanceof Path relative)) continue;
            Path file = owner.directory().resolve(relative);
            if (Files.isDirectory(file)) {
                if (event.kind() == ENTRY_CREATE) enqueueRecoveredFiles(new WatchedDirectory(file, owner.moduleName(), owner.sourceRoot(), owner.baselineMillis()), pending);
            } else if (isInterestingFile(file, owner.sourceRoot()) && !config.isExcluded(file.getFileName().toString())) {
                ChangeEvent.Type type = event.kind() == ENTRY_DELETE ? ChangeEvent.Type.DELETED
                        : event.kind() == ENTRY_CREATE ? ChangeEvent.Type.CREATED : ChangeEvent.Type.MODIFIED;
                pending.put(file, new PendingEvent(System.currentTimeMillis(), file, type, owner.moduleName(), owner.sourceRoot()));
            }
        }
    }
    boolean reconfigureNow(AgentConfig.LiveOptions options, java.util.function.Predicate<Runnable> guard,
                           Runnable publish, Map<Path, PendingEvent> pending) throws IOException {
        return reconfigureNow(platformContext,options,guard,()->{},publish,pending);
    }
    boolean reconfigureNow(PlatformContext view,AgentConfig.LiveOptions options,java.util.function.Predicate<Runnable> guard,
                           Runnable beforeInstall,Runnable publish,Map<Path,PendingEvent> pending)throws IOException {
        return reconfigureNow(view,options,guard,beforeInstall,install->{publish.run();install.run();},pending);
    }
    boolean reconfigureNow(PlatformContext view,AgentConfig.LiveOptions options,java.util.function.Predicate<Runnable> guard,
                           Runnable beforeInstall,java.util.function.Consumer<Runnable> publish,Map<Path,PendingEvent> pending)throws IOException {
        return reconfigureStaged(view,options,guard,beforeInstall,publish,pending,inventory(view,options));
    }
    private boolean reconfigureStaged(PlatformContext view,AgentConfig.LiveOptions options,java.util.function.Predicate<Runnable> guard,
                           Runnable beforeInstall,java.util.function.Consumer<Runnable> publish,Map<Path,PendingEvent> pending,Map<Path,WatchedDirectory> target)throws IOException {
        int refusedBefore = unwatchableCount();
        var subscriptions=stageSubscriptions(view,options,target.values());
        Map<Path, WatchKey> current = new HashMap<>();
        for (var entry : watchKeyMap.entrySet()) {
            try { current.put(entry.getValue().directory().toRealPath(), entry.getKey()); }
            catch (IOException gone) { current.put(entry.getValue().directory().toAbsolutePath().normalize(), entry.getKey()); }
        }
        Set<WatchKey> before = identityKeys(watchKeyMap.keySet());
        Map<WatchKey, WatchedDirectory> desired = new LinkedHashMap<>();
        Map<Path, FileState> newBaselines = new HashMap<>();
        Set<WatchKey> created = identityKeys(List.of());
        boolean committed = false;
        try {
            for (var entry : target.entrySet()) {
                WatchedDirectory wanted = entry.getValue(); WatchKey key = current.get(entry.getKey());
                if (key == null) {
                    try { key = registerReconfiguredDirectory(wanted.directory()); }
                    catch (IOException cannotWatch) { noteUnwatchable(wanted.directory(), cannotWatch); continue; }
                }
                if (before.contains(key)) {
                    WatchedDirectory old = watchKeyMap.get(key);
                    desired.put(key, new WatchedDirectory(old.directory(), wanted.moduleName(), wanted.sourceRoot(), old.baselineMillis()));
                } else {
                    created.add(key); desired.put(key, wanted);
                    // Snapshot after registration. A real native event racing this walk
                    // retains baselineMtime and is delivered, even for equal class hashes.
                    try (var files = Files.newDirectoryStream(wanted.directory())) {
                        for (Path file : files) if (Files.isRegularFile(file)) {
                            var baseline = new FileState(); baseline.seenMtime = lastModifiedMillis(file);
                            baseline.baselineMtime = baseline.seenMtime;
                            if (file.getFileName().toString().endsWith(".class")) baseline.contentHash = computeContentHash(file);
                            if (isImpexFile(file)) ImpexBaselines.record(file, ImpexBaselines.hash(file));
                            newBaselines.put(file, baseline);
                        }
                    } catch (IOException cannotRead) {
                        noteUnwatchable(wanted.directory(), cannotRead);
                        desired.remove(key); created.remove(key); key.cancel();
                        newBaselines.keySet().removeIf(file -> file.getParent().equals(wanted.directory()));
                    }
                }
            }
            Set<WatchKey> retained = identityKeys(desired.keySet());
            Set<Path> removed = new HashSet<>();
            for (var entry : watchKeyMap.entrySet()) if (!retained.contains(entry.getKey())) removed.add(entry.getValue().directory());
            committed = guard.test(() -> publish.accept(() -> {
                // Publication validates its revision before invoking this installer. Run
                // fallible legacy baseline callbacks before touching native subscriptions.
                for (var entry : watchKeyMap.entrySet()) if (!retained.contains(entry.getKey())) {
                    scanRemoved(entry.getValue(), pending);
                    drainRemoved(entry.getKey(), entry.getValue(), pending);
                }
                subscriptions.prepare().run();
                for (var entry : new ArrayList<>(watchKeyMap.entrySet())) if (!retained.contains(entry.getKey())) {
                    watchKeyMap.remove(entry.getKey()); entry.getKey().cancel();
                }
                // Internal cleanup is best-effort/non-throwing (prepareCompiler); no
                // external publication or baseline callback remains after cancellation.
                beforeInstall.run();
                newBaselines.keySet().removeIf(file->!regularFile(file));
                hotFiles.keySet().removeIf(file -> removed.contains(file.getParent()));
                fileStates.keySet().removeIf(file -> removed.contains(file.getParent()));
                lastModifiedMap.keySet().removeIf(file -> removed.contains(file.getParent()));
                dispatchedMtimes.keySet().removeIf(file -> removed.contains(file.getParent()));
                lostDirectories.keySet().removeIf(path -> !target.containsKey(path.toAbsolutePath().normalize()));
                Map<Path, WatchedDirectory> owners = new HashMap<>();
                desired.values().forEach(owner -> owners.put(owner.directory(), owner));
                hotFiles.replaceAll((file, hot) -> {
                    var owner = owners.get(file.getParent());
                    return owner == null ? hot : new WatchedFile(hot.modifiedAt(), hot.lastChangedAt(), owner.moduleName(), owner.sourceRoot());
                });
                fileStates.putAll(newBaselines); watchKeyMap.putAll(desired);
                subscriptions.install().run();
            }));
            if (committed && unwatchableCount() > refusedBefore) reportUnwatchable();
            return committed;
        } finally {
            if (!committed) for (WatchKey key : created) if (!before.contains(key)) key.cancel();
        }
    }

    private void registerDirectories() throws IOException {
        int watchCount = 0;
        for (var entry : platformContext.getWebRoots().entrySet()) {
            if (!platformContext.shouldWatch(entry.getKey())) continue;
            for (Path root : entry.getValue()) {
                if (Files.isDirectory(root)) {
                    registerRecursive(root, entry.getKey(), "webroot");
                    watchCount++;
                }
            }
        }

        if (config.isAutoCompile()) {
            // Snapshot before watch registration; a raced/uncertain version is delivered.
            if(platformContext instanceof HybrisPlatformContext hybris) {
                for(var extension:hybris.getHybrisContext().getExtensions().values())
                    if(platformContext.shouldWatch(extension.getName()))extension.constantsSource().ifPresent(this::baselineConstantsSource);
            }
            // AutoCompile mode: watch source directories for .java changes
            for (var entry : platformContext.getSourceDirs().entrySet()) {
                String moduleName = entry.getKey();
                if (!platformContext.shouldWatch(moduleName)) continue;

                for (Path srcDir : entry.getValue()) {
                    if (Files.isDirectory(srcDir)) {
                        registerRecursive(srcDir, moduleName, "src");
                        watchCount++;
                    }
                }
            }
            // Reclazz compiles the sources, but not what the platform's own
            // build generates: SAP Commerce models from items.xml are compiled
            // by ant into bootstrap/modelclasses, and only the class files
            // there can carry a new attribute into the running JVM.
            for (var entry : platformContext.getGeneratedClassDirs().entrySet()) {
                String moduleName = entry.getKey();
                if (!platformContext.shouldWatch(moduleName)) continue;
                for (Path classDir : entry.getValue()) {
                    if (Files.isDirectory(classDir)) {
                        registerRecursive(classDir, moduleName, "classes");
                        watchCount++;
                        prepopulateContentHashes(classDir, new WatchedDirectory(classDir, moduleName, "classes"));
                    }
                }
            }
        } else {
            // Default mode: watch compiled class output directories for .class changes
            int prepopulatedClasses = 0;
            long prepopStart = System.currentTimeMillis();
            for (var entry : platformContext.getClassOutputDirs().entrySet()) {
                String moduleName = entry.getKey();
                if (!platformContext.shouldWatch(moduleName)) continue;

                for (Path classDir : entry.getValue()) {
                    if (Files.isDirectory(classDir)) {
                        registerRecursive(classDir, moduleName, "classes");
                        // A Spring Boot build puts application.properties here
                        // rather than in a resources directory of its own, and
                        // without a baseline the first save after startup reads
                        // as though every key in the file had changed.
                        baselinePropertyFiles(classDir);
                        watchCount++;
                        prepopulatedClasses += prepopulateContentHashes(
                                classDir, new WatchedDirectory(classDir, moduleName, "classes"));
                    }
                }
            }
            long prepopMs = System.currentTimeMillis() - prepopStart;
            if (config.isVerbose()) {
                StatusReporter.info("Content-hash baseline: " + prepopulatedClasses
                        + " class files hashed in " + prepopMs + "ms, subsequent dispatches"
                        + " skip files whose bytes haven't changed");
            }
            dispatchClassesChangedDuringStartup();
        }

        // Always watch resource directories
        for (var entry : platformContext.getResourceDirs().entrySet()) {
            String moduleName = entry.getKey();
            if (!platformContext.shouldWatch(moduleName)) continue;

            Set<Path> classRoots = new HashSet<>();
            if (platformContext instanceof com.onurkat.reclazz.platform.SpringBootContext && !config.isAutoCompile()) {
                for (Path classes : platformContext.getClassOutputDirs().getOrDefault(moduleName, List.of())) {
                    classRoots.add(identity(classes));
                }
            }
            for (Path resDir : entry.getValue()) {
                // Registering the same directory again would replace its class role on the shared WatchKey.
                if (!classRoots.isEmpty() && classRoots.contains(identity(resDir))) continue;
                if (Files.isDirectory(resDir)) {
                    // Recursive: .impex/.xml/.properties live in subfolders
                    // (e.g. resources/impex/test-data.impex), a single-level
                    // watch never saw those changes.
                    registerRecursive(resDir, moduleName, "resources");
                    baselinePropertyFiles(resDir);
                    baselineImpexFiles(resDir);
                    watchCount++;
                }
            }
        }

        scanConfigurationFiles(new LinkedHashMap<>());
        scanLoadedSpringXml(new LinkedHashMap<>());

        String mode = config.isAutoCompile() ? "autoCompile (watching sources)" : "default (watching classes)";
        if (config.isVerbose()) StatusReporter.info("Mode: " + mode);
        if (attachBaseline) {
            long count = fileStates.entrySet().stream().filter(entry ->
                    entry.getKey().getFileName().toString().endsWith(".class") && entry.getValue().contentHash != -1L).count();
            StatusReporter.info("Attached to a running JVM: " + count
                    + " class files taken as the baseline. Save a file to reload it.");
        }
        if (watchKeyMap.isEmpty()) {
            StatusReporter.warn("Watching 0 directories; nothing will reload. Check the configured watch paths.");
        } else {
            StatusReporter.info("Watching " + Plural.of(watchCount, "directory", "directories"));
            StatusReporter.success("Reclazz is active. Watching for changes...");
        }

        // The transformer keeps its last emitted bytecode per class for the
        // per-method superclass salvage, deflated. This line is the memory
        // measurement for that cache on a real server: the watcher starts
        // after the application reports ready, which is when most watched
        // classes have been loaded and transformed.
        if (config.isVerbose()) {
            StatusReporter.info("Last-known-good bytecode cache: "
                    + TransformedClassCache.classCount()
                    + " classes, "
                    + (TransformedClassCache.deflatedBytes() / 1024)
                    + " KB deflated");
        }
    }

    void registerRecursive(Path root, String moduleName, String sourceRoot) throws IOException {
        long baseline = System.currentTimeMillis();
        // A new package can already contain build output before its own watch
        // is registered. It inherits the original root's observation boundary.
        for (WatchedDirectory watched : watchKeyMap.values()) {
            if (root.startsWith(watched.directory()) && moduleName.equals(watched.moduleName())
                    && sourceRoot.equals(watched.sourceRoot())) baseline = Math.min(baseline, watched.baselineMillis());
        }
        for (WatchedDirectory lost : lostDirectories.values()) {
            if (root.startsWith(lost.directory()) && moduleName.equals(lost.moduleName())
                    && sourceRoot.equals(lost.sourceRoot())) baseline = Math.min(baseline, lost.baselineMillis());
        }
        if ("webroot".equals(sourceRoot)) {
            int used = (int) watchKeyMap.values().stream()
                    .filter(dir -> "webroot".equals(dir.sourceRoot()) && moduleName.equals(dir.moduleName())).count();
            for (var dir : WebRootDirectories.select(root, WebRootDirectories.MAX_DIRECTORIES - used, this::noteUnwatchable)) {
                try {
                    registerSingle(dir.path(), moduleName, sourceRoot, baseline);
                    watchedFiles.addAndGet(dir.files());
                } catch (IOException failed) { noteUnwatchable(dir.path(), failed); }
            }
            return;
        }
        final long registeredBaseline = baseline;
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                // One directory that cannot be watched does not end the walk,
                // and does not end the watcher. The registration that fails in
                // practice is the operating system's own ceiling on how many
                // directories one user may watch: on Linux that is
                // fs.inotify.max_user_watches, it is shared with every other
                // program watching files, and an IDE indexing a large
                // repository is a heavy consumer of it. A big enough project
                // reaches it somewhere in the middle of this walk, and until
                // now that threw, which was caught where the watcher starts,
                // which meant the poll loop never ran at all: one line during
                // start-up and then nothing ever reloading again.
                //
                // Watching most of the tree is worth having. What is not worth
                // having is not being told, which is what the count below is
                // for.
                try {
                    registerSingle(dir, moduleName, sourceRoot, registeredBaseline);
                } catch (IOException cannotWatch) {
                    noteUnwatchable(dir, cannotWatch);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                watchedFiles.incrementAndGet();
                if ("starting".equals(watchState) && attrs.lastModifiedTime().toMillis() <= JVM_START_MILLIS
                        && isRuntimeTemplate(file)) {
                    stateOf(file).contentHash = computeContentHash(file);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * How many files sit under the watched directories.
     *
     * <p>The number that decides what watching costs, and the one nobody could
     * see. Where the JDK has no native watching, which is macOS, it walks every
     * registered directory and stats every entry, forever, whether or not
     * anybody is editing. Measured on this machine against a real extension
     * tree, JDK 21: 953 directories holding 18,680 files cost 11% of a core,
     * continuously, and the cost is linear in the files rather than the
     * directories. A developer whose laptop is warm has a right to know that
     * this is where it is going, and which knobs shorten the walk.
     */
    private final java.util.concurrent.atomic.AtomicInteger watchedFiles =
            new java.util.concurrent.atomic.AtomicInteger();

    public int watchedFileCount() {
        return watchedFiles.get();
    }

    /** Whether this JDK polls rather than being told, which is what costs. */
    public boolean polls() {
        return jdkPolls;
    }


    /** Directories the operating system would not let this session watch. */
    private final java.util.List<Path> unwatchable = new java.util.ArrayList<>();

    private volatile IOException firstRegistrationFailure;

    /**
     * Record a directory the operating system would not let this session
     * watch. Package-private, because what happens after one of these is the
     * part worth testing and the failure itself is the operating system's to
     * produce.
     */
    void noteUnwatchable(Path directory, IOException cause) {
        unwatchable.add(directory);
        if (firstRegistrationFailure == null) firstRegistrationFailure = cause;
    }

    /**
     * Say what could not be watched, once, with the thing that fixes it.
     *
     * <p>Package-private for test access.
     */
    void reportUnwatchable() {
        if (unwatchable.isEmpty()) return;

        Path first = unwatchable.get(0);
        StatusReporter.warn(unwatchable.size() + " director"
                + (unwatchable.size() == 1 ? "y" : "ies") + " could not be watched, starting at "
                + first + ". Edits under "
                + (unwatchable.size() == 1 ? "it" : "them") + " will not reload; everything else "
                + "is watched normally. This is almost always the operating system's limit on "
                + "how many directories one user may watch, which is shared with every other "
                + "program doing it: on Linux raise fs.inotify.max_user_watches, or narrow what "
                + "Reclazz watches with watchDirs or excludePatterns. The failure was "
                + Failures.describe(firstRegistrationFailure) + ".");
    }

    /**
     * How many directories this watcher is actually holding a key for, which is
     * the number that separates "nothing reloads" from "nothing I changed was
     * being watched".
     */
    public int watchedDirectoryCount() {
        return watchKeyMap.size();
    }

    /** How many directories were refused, for tests and diagnostics. */
    public int unwatchableCount() {
        return unwatchable.size();
    }

    /** Observational sample of live registrations, not configured or inferred output roots. */
    public record WatchEvidence(String state, int count, int refused, List<String> directories, boolean truncated,
                                List<String> directoryKinds) {
        public WatchEvidence(String state, int count, int refused, List<String> directories, boolean truncated) {
            this(state, count, refused, directories, truncated, java.util.Collections.nCopies(directories.size(), "unknown"));
        }
    }

    public WatchEvidence doctorEvidence() {
        var registrations = new java.util.TreeMap<String, String>();
        for (var entry : watchKeyMap.entrySet()) {
            WatchedDirectory watched = entry.getValue();
            if (entry.getKey().isValid() && Files.isDirectory(watched.directory())) {
                String path = watched.directory().toAbsolutePath().normalize().toString();
                registrations.put(path, java.util.Objects.toString(watched.sourceRoot(), "unknown"));
            }
        }
        List<String> paths = registrations.keySet().stream().filter(path -> path.length() <= 256).limit(8).toList();
        List<String> kinds = paths.stream().map(registrations::get).toList();
        return new WatchEvidence(health().state(), registrations.size(), unwatchableCount(), paths,
                paths.size() < registrations.size(), kinds);
    }

    private void registerSingle(Path dir, String moduleName, String sourceRoot, long baselineMillis) throws IOException {
        WatchKey key = dir.register(watchService, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE);
        watchKeyMap.put(key, new WatchedDirectory(dir, moduleName, sourceRoot, baselineMillis));
        xmlDirectoriesDirty = true;
    }

    /**
     * Walk a freshly-registered subtree and enqueue synthetic CREATE
     * events for every interesting file we find. Needed because the
     * WatchService only reports events that fire AFTER registration,
     * if a code generator creates a whole package in one go (new
     * subdirectory + new .class files inside), the file events fire
     * before the new subdirectory is registered and are lost. Called
     * from the CREATE-directory branch in pollLoop().
     *
     * Package-private for test access.
     */
    /**
     * Recover from a WatchService OVERFLOW.
     *
     * The JDK keeps a bounded per-directory event queue (~512 entries); a
     * full {@code ant build} rewrites far more than that and the kernel
     * reports OVERFLOW instead of the individual events. Skipping it, as
     * we used to, lost those changes permanently: the user's reload
     * simply never happened, with nothing in the log to explain it.
     *
     * Re-scanning preserves hash-based recovery for known classes. Resource
     * files are compared with their observed timestamp or the original watch
     * baseline; merely discovering an old ImpEx must never trigger an import.
     *
     * Package-private for test access.
     */
    /**
     * Watch again anything that has come back, and say so if it has not.
     *
     * <p>Silent when it works, because a clean build is not an event: the
     * directory goes, comes back a few seconds later, and is watched again
     * with the files it came back with treated as changes, which is what they
     * are. It speaks only when something has stayed gone long enough that it
     * is no longer a build, since at that point nothing is being watched and
     * the developer is about to spend an afternoon wondering why their edits
     * do nothing.
     *
     * <p>Package-private for test access.
     */
    /**
     * A watch that has gone invalid, which on Linux is what deleting the
     * directory does and is permanent for that key.
     *
     * <p>Package-private for test access: cancelling a key produces exactly
     * the same invalidation on any operating system, which is the only way to
     * exercise this from macOS, where the JDK polls and never sees a directory
     * leave.
     */
    void noteLostDirectory(WatchedDirectory lost) {
        if (lost == null) return;
        lostDirectories.put(lost.directory(), lost);
        if (missingSince == 0) missingSince = System.currentTimeMillis();
    }

    /** Whether this directory is currently missing its watch. */
    boolean isLost(Path directory) {
        return lostDirectories.containsKey(directory);
    }

    void recoverLostDirectories(Map<Path, PendingEvent> pendingEvents) {
        if (!lostDirectories.isEmpty()) {
            for (WatchedDirectory lost : new java.util.ArrayList<>(lostDirectories.values())) {
                if (!Files.isDirectory(lost.directory())) continue;
                try {
                    newDirectories.put(lost.directory(), System.currentTimeMillis());
                    registerRecursive(lost.directory(), lost.moduleName(), lost.sourceRoot());
                    lostDirectories.remove(lost.directory());
                    // What arrived while nothing was watching is a change that
                    // has not been seen yet, which is what these events say.
                    enqueueRecoveredFiles(lost, pendingEvents);
                } catch (IOException notYet) {
                    // Half-built directories come and go during a build; the
                    // next cycle is a second away.
                }
            }
        }

        if (lostDirectories.isEmpty()) {
            if (missingReported) {
                StatusReporter.success("Watched directories are back and being watched again.");
            }
            missingSince = 0;
            missingReported = false;
            return;
        }

        // At least the grace period, not strictly more: the boundary should be
        // the same answer every time it is asked rather than depending on
        // which millisecond the question lands in.
        boolean overdue = missingSince != 0
                && System.currentTimeMillis() - missingSince >= missingGraceMs;
        if (overdue && !missingReported) {
            missingReported = true;
            StatusReporter.warn(lostDirectories.size() + " watched director"
                    + (lostDirectories.size() == 1 ? "y has" : "ies have")
                    + " been gone for over " + (missingGraceMs / 1000) + " seconds: "
                    + lostDirectories.keySet() + ". Nothing in "
                    + (lostDirectories.size() == 1 ? "it" : "them")
                    + " is being watched, so edits there will not reload. A clean build takes "
                    + "them away and brings them back within seconds and this is not that; "
                    + "check the path, or that the build still writes there. They will be "
                    + "picked up on their own the moment they exist again.");
        }
    }

    /**
     * Remember a file as one being worked on, so the next change to it is
     * noticed directly rather than on the JDK's cycle.
     */
    void markHot(Path file, String moduleName, String sourceRoot) {
        if (!jdkPolls || file == null) return;
        long now = System.currentTimeMillis();
        if (hotFiles.size() >= MAX_HOT_FILES) {
            hotFiles.entrySet().removeIf(e -> now - e.getValue().lastChangedAt() >= hotForMs);
            if (hotFiles.size() >= MAX_HOT_FILES) {
                hotFiles.entrySet().stream()
                        .min(java.util.Comparator.comparingLong(e -> e.getValue().lastChangedAt()))
                        .ifPresent(oldest -> hotFiles.remove(oldest.getKey()));
            }
        }
        hotFiles.put(file, new WatchedFile(modifiedAt(file), now, moduleName, sourceRoot));
    }

    /**
     * Check the files being worked on, and enqueue what has changed.
     *
     * <p>Package-private for test access.
     */
    void scanHotFiles(Map<Path, PendingEvent> pendingEvents) {
        if (hotFiles.isEmpty()) return;
        long now = System.currentTimeMillis();
        for (Map.Entry<Path, WatchedFile> entry : hotFiles.entrySet()) {
            Path file = entry.getKey();
            WatchedFile seen = entry.getValue();
            // At least that long, not more than it: a boundary that depends on
            // which millisecond the question lands in gives a different answer
            // to the same state.
            if (now - seen.lastChangedAt() >= hotForMs) {
                hotFiles.remove(file);
                continue;
            }
            long modified = modifiedAt(file);
            if (modified == 0 || modified == seen.modifiedAt()) continue;

            hotFiles.put(file, new WatchedFile(modified, now, seen.moduleName(), seen.sourceRoot()));
            pendingEvents.put(file, new PendingEvent(now, file, ChangeEvent.Type.MODIFIED,
                    seen.moduleName(), seen.sourceRoot()));
        }
    }

    private static long modifiedAt(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException gone) {
            return 0;
        }
    }

    void handleOverflow(WatchedDirectory watchedDir, Map<Path, PendingEvent> pendingEvents) {
        StatusReporter.warn("File event overflow in " + watchedDir.directory()
                + ", re-scanning directory to recover dropped changes");
        enqueueRecoveredFiles(watchedDir, pendingEvents);
    }

    /** Inventory is not evidence of creation. Resource actions require an observed change. */
    private ChangeEvent.Type inventoryChange(Path file, long baselineMillis) {
        long mtime = lastModifiedMillis(file);
        if (mtime <= 0) return null;
        FileState state = stateOf(file);
        long seen = state.seenMtime;
        if (seen != 0 && mtime <= seen) return null;
        state.seenMtime = mtime;
        if (seen == 0 && mtime <= baselineMillis) return null; // silent initial baseline
        return seen == 0 ? ChangeEvent.Type.CREATED : ChangeEvent.Type.MODIFIED;
    }

    private void enqueueRecoveredFiles(WatchedDirectory owner, Map<Path, PendingEvent> pendingEvents) {
        try {
            long now = System.currentTimeMillis();
            Set<Path> allowed = webRecoveryDirectories(owner.sourceRoot());
            Files.walkFileTree(owner.directory(), new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return allowed != null && !allowed.contains(dir) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!isInterestingFile(file, owner.sourceRoot()) || config.isExcluded(file.getFileName().toString()))
                        return FileVisitResult.CONTINUE;
                    FileState state = fileStates.get(file);
                    // Known class files retain hash-based recovery, including a build
                    // preserving mtimes. Resource actions have no such content baseline.
                    ChangeEvent.Type type = file.getFileName().toString().endsWith(".class")
                            && state != null && state.contentHash != -1L ? ChangeEvent.Type.MODIFIED
                            : inventoryChange(file, owner.baselineMillis());
                    if (type != null) {
                        pendingEvents.put(file, new PendingEvent(now, file, type,
                                owner.moduleName(), owner.sourceRoot()));
                        if (isImpexFile(file)) discoveredFiles.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException gone) {
            StatusReporter.warn("Failed to scan recovered directory " + owner.directory() + ": " + Failures.describe(gone));
        }
    }

    void enqueueExistingFiles(Path root, String moduleName, String sourceRoot,
                               Map<Path, PendingEvent> pendingEvents) {
        try {
            long now = System.currentTimeMillis();
            Set<Path> allowed = webRecoveryDirectories(sourceRoot);
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return allowed != null && !allowed.contains(dir) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    String fileName = file.getFileName().toString();
                    if (!isInterestingFile(file, sourceRoot)) return FileVisitResult.CONTINUE;
                    if (config.isExcluded(fileName)) return FileVisitResult.CONTINUE;
                    pendingEvents.put(file, new PendingEvent(
                            now, file, ChangeEvent.Type.CREATED, moduleName, sourceRoot));
                    if (isImpexFile(file)) discoveredFiles.add(file);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            StatusReporter.warn("Failed to scan new directory " + root + ": " + Failures.describe(e));
        }
    }

    private void pollLoop() throws InterruptedException {
        Map<Path, PendingEvent> pendingEvents = new LinkedHashMap<>();
        long debounceMs = config.getDebounceMs();

        long nextXmlScan = 0;
        while (active) {
            if (System.currentTimeMillis() >= nextXmlScan) {
                scanConfigurationFiles(pendingEvents);
                scanLoadedSpringXml(pendingEvents);
                nextXmlScan = System.currentTimeMillis() + 1000;
            }
            // Idle, this is a poll of an in-memory queue, so a short wait costs
            // nothing and is what lets a requested scan be picked up promptly.
            long idleWait = (jdkPolls && !hotFiles.isEmpty()) ? HOT_SCAN_MS : IDLE_WAIT_MS;
            long waitMs = pendingEvents.isEmpty() ? idleWait : Math.min(quietWindow(config, pendingEvents.values()), 100);
            WatchKey key = watchService.poll(waitMs, TimeUnit.MILLISECONDS);

            if (scanRequested) {
                scanRequested = false;
                scanWatchedDirectories(pendingEvents, debounceMs);
            }
            processReconfigurations(pendingEvents);

            if (key != null) {
                WatchedDirectory watchedDir = watchKeyMap.get(key);

                if (watchedDir != null) {
                    for (WatchEvent<?> event : key.pollEvents()) {
                        WatchEvent.Kind<?> kind = event.kind();
                        if (kind == OVERFLOW) {
                            handleOverflow(watchedDir, pendingEvents);
                            continue;
                        }

                        @SuppressWarnings("unchecked")
                        WatchEvent<Path> pathEvent = (WatchEvent<Path>) event;
                        Path changedFile = watchedDir.directory.resolve(pathEvent.context());

                        if (Files.isDirectory(changedFile)) {
                            if (kind == ENTRY_CREATE) {
                                try {
                                    newDirectories.put(changedFile, System.currentTimeMillis());
                                    registerRecursive(changedFile, watchedDir.moduleName, watchedDir.sourceRoot);
                                    StatusReporter.info("Now watching new directory: " + changedFile);
                                    // Race: if files landed in the new directory
                                    // between its creation and our WatchService
                                    // registration (e.g. a code generator that
                                    // creates a whole package in one go), those
                                    // file-create events never fire. Walk the
                                    // new subtree and enqueue synthetic events
                                    // for any interesting files we find.
                                    enqueueExistingFiles(changedFile, watchedDir.moduleName,
                                            watchedDir.sourceRoot, pendingEvents);
                                } catch (IOException e) {
                                    StatusReporter.error("Failed to watch new directory: " + Failures.describe(e));
                                }
                            }
                            continue;
                        }

                        String fileName = changedFile.getFileName().toString();
                        if (!isInterestingFile(changedFile, watchedDir.sourceRoot())) continue;
                        if (config.isExcluded(fileName)) continue;

                        ChangeEvent.Type eventType = switch (kind.name()) {
                            case "ENTRY_CREATE" -> ChangeEvent.Type.CREATED;
                            case "ENTRY_DELETE" -> ChangeEvent.Type.DELETED;
                            default -> ChangeEvent.Type.MODIFIED;
                        };

                        // A write to this file was observed: it is no longer only discovered.
                        discoveredFiles.remove(changedFile);
                        pendingEvents.put(changedFile, new PendingEvent(
                                System.currentTimeMillis(), changedFile, eventType,
                                watchedDir.moduleName, watchedDir.sourceRoot));
                    }
                }

                boolean valid = key.reset();
                if (!valid) {
                    // Remembered rather than forgotten: the directory is
                    // usually on its way back, and the watcher stays alive
                    // even when every one of them has gone, because a clean
                    // build takes them all and a watcher that stops there is
                    // a watcher that stops for the rest of the day.
                    noteLostDirectory(watchKeyMap.remove(key));
                    xmlDirectoriesDirty = true;
                }
            }

            scanHotFiles(pendingEvents);
            recoverLostDirectories(pendingEvents);

            List<java.util.concurrent.CompletableFuture<Integer>> barriers = new ArrayList<>();
            for (var barrier = scanBarriers.poll(); barrier != null; barrier = scanBarriers.poll()) barriers.add(barrier);
            if (!barriers.isEmpty()) {
                try {
                    discoverBuildDirectories();
                    scanWatchedDirectories(pendingEvents, debounceMs);
                } catch (IOException failure) {
                    barriers.forEach(barrier -> barrier.completeExceptionally(failure));
                }
            }

            // A successful build is settled. Flush already observed events too.
            // Dispatch events whose debounce period has elapsed
            int deliveredCount = 0;
            boolean deliverySucceeded = true;
            if (!pendingEvents.isEmpty()) {
                long now = System.currentTimeMillis();
                List<ChangeEvent> due = new ArrayList<>();
                for (PendingEvent pending : barriers.isEmpty() ? dueNow(pendingEvents.values(), now, quietWindow(config, pendingEvents.values()))
                        : new ArrayList<>(pendingEvents.values())) {
                    pendingEvents.remove(pending.path());
                    if (!"spring-xml".equals(pending.sourceRoot()))
                        markHot(pending.path(), pending.moduleName(), pending.sourceRoot());
                    // A build boundary must not lose a second edit inside the
                    // ordinary 100ms event suppression window. Hash dedupe remains.
                    if (!barriers.isEmpty()) lastModifiedMap.remove(pending.path());
                    ChangeEvent event = toChangeEvent(pending);
                    if (event != null) due.add(event);
                }
                // A scan the IDE asked for completes when its saves are applied: ImpEx included, no settling.
                due = admit(due, System.currentTimeMillis(), !barriers.isEmpty());
                deliverySucceeded = deliver(due);
                deliveredCount = due.size();
            } else if (!settlingImpex.isEmpty()) {
                deliver(admit(List.of(), System.currentTimeMillis(), false));
            }

            synchronized (scanBarrierLock) {
                for (var barrier : barriers) {
                    if (!active || !deliverySucceeded)
                        barrier.completeExceptionally(new IOException(!active ? "File watcher stopped" : "Scan event delivery failed"));
                    else barrier.complete(deliveredCount);
                }
            }

            if (lastModifiedMap.size() > MAX_DEDUP_ENTRIES) {
                evictOldEntries();
            }
            completedPoll=System.nanoTime();
        }
    }

    /** Discover packages created by the build before its native directory events arrive. */
    private void discoverBuildDirectories() throws IOException {
        List<WatchedDirectory> roots = new ArrayList<>();
        var watched = new ArrayList<>(watchKeyMap.values());
        watched.sort(java.util.Comparator.comparingInt(w -> w.directory().getNameCount()));
        java.util.Set<Path> registered = new java.util.HashSet<>();
        for (WatchedDirectory directory : watched) {
            if ("webroot".equals(directory.sourceRoot())) continue;
            registered.add(directory.directory());
            if (roots.stream().noneMatch(root -> directory.directory().startsWith(root.directory()))) roots.add(directory);
        }
        for (WatchedDirectory root : roots) {
            Files.walkFileTree(root.directory(), new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                    if (registered.add(directory)) registerSingle(directory, root.moduleName(), root.sourceRoot(), root.baselineMillis());
                    return FileVisitResult.CONTINUE;
                }
            });
        }
    }

    /** The poll loop's wait when nothing is pending and nothing is hot. */
    static final long IDLE_WAIT_MS = 200;

    /**
     * Ask the watcher to look at every watched directory now, rather than
     * waiting for the JDK to notice.
     *
     * <p>Where the JDK has no native file watching, macOS, it polls its
     * registered directories on a two-second cycle, and the first change to a
     * file in a session waits for that cycle: measured at 611 to 1301ms
     * between the write and the event. The IDE knows the moment a build has
     * finished, which is the moment the files are worth looking at, so it
     * says so over the status socket and the watcher stats the watched
     * directories itself. Where the JDK watches natively the event has
     * usually arrived already, and the scan is a harmless check. What the
     * scan finds is enqueued as due: the build is over, there is nothing to
     * debounce.
     */
    public void requestScan() {
        scanRequested = true;
    }

    /**
     * Enqueue every watched file whose modification time is newer than the
     * one it was last seen with. Unseen pre-registration files establish a
     * silent baseline; only newer unseen files are creation candidates.
     *
     * @return how many were enqueued
     */
    int scanWatchedDirectories(Map<Path, PendingEvent> pendingEvents, long debounceMs) {
        long now = System.currentTimeMillis();
        int found = 0;
        java.util.Set<Path> visited = new java.util.HashSet<>();
        for (WatchedDirectory watched : watchKeyMap.values()) {
            if (!visited.add(watched.directory())) continue;
            try (java.nio.file.DirectoryStream<Path> entries = Files.newDirectoryStream(watched.directory())) {
                for (Path file : entries) {
                    String fileName = file.getFileName().toString();
                    if (!isInterestingFile(file, watched.sourceRoot()) || config.isExcluded(fileName)) continue;
                    if (!Files.isRegularFile(file)) continue;
                    ChangeEvent.Type type = inventoryChange(file, watched.baselineMillis());
                    if (type == null) continue;
                    // Due now: the timestamp is set back by the debounce, so
                    // the settle check passes on this pass.
                    pendingEvents.put(file, new PendingEvent(now - debounceMs, file,
                            type, watched.moduleName(), watched.sourceRoot()));
                    found++;
                }
            } catch (IOException gone) {
                // A directory the build is replacing; the lost-directory
                // handling picks it up.
            }
        }
        found += scanConfigurationFiles(pendingEvents);
        found += scanLoadedSpringXml(pendingEvents);
        if (found > 0 && config.isVerbose()) {
            StatusReporter.info("Scan on request found " + Plural.of(found, "changed file"));
        }
        return found;
    }

    private static Path identity(Path path) {
        try{return path.toRealPath();}catch(IOException missing){return path.toAbsolutePath().normalize();}
    }
    private record StagedSubscriptions(Runnable prepare, Runnable install) { }
    private static boolean regularFile(Path file) {
        try { return Files.isRegularFile(file); } catch (SecurityException unreadable) { return false; }
    }
    private StagedSubscriptions stageSubscriptions(PlatformContext view,AgentConfig.LiveOptions options,
                                         Collection<WatchedDirectory> target)throws IOException {
        Map<Path,Long> configTimes=new HashMap<>();
        Map<Path, XmlStamp> xmlTimes = new HashMap<>();
        Map<Path,com.onurkat.reclazz.platform.PropertyFileSnapshots.Candidate> properties=new HashMap<>();
        Set<Path> newProperties=new HashSet<>(),oldProperties=new HashSet<>(configurationMtimes.keySet());
        Map<Path,Path> aliases=new HashMap<>();configurationMtimes.keySet().forEach(file->aliases.put(identity(file),file));
        for(var entry:view.getConfigurationFiles().entrySet())if(view.shouldWatch(entry.getKey()))for(Path file:entry.getValue()) {
            if(config.isExcluded(file.getFileName().toString()) || configTimes.containsKey(file))continue;
            Path old=aliases.get(identity(file));
            if(old!=null) {
                configTimes.put(file,configurationMtimes.get(old));
                if(propertySnapshots!=null && !file.equals(old) && propertySnapshots.current(old)!=null)
                    properties.put(file,new com.onurkat.reclazz.platform.PropertyFileSnapshots.Candidate(file,propertySnapshots.current(old),Map.of()));
            } else {
                long before=modifiedAt(file);configTimes.put(file,before);newProperties.add(file);
                if(propertySnapshots!=null && Files.isRegularFile(file)) {
                    var candidate=propertySnapshots.pending(file);
                    if(candidate==null || before!=modifiedAt(file))throw new IOException("Configuration changed or unreadable while staging: "+file.getFileName());
                    properties.put(file,candidate);
                }
            }
        }
        Set<Path> directories=new HashSet<>();target.forEach(owner->{directories.add(owner.directory().toAbsolutePath().normalize());directories.add(identity(owner.directory()));});
        for(Path file:loadedXmlFiles(view,directories))xmlTimes.put(file,loadedXmlStamps.getOrDefault(file, XmlStamp.read(file)));
        Set<Path> constants=new HashSet<>();Map<Path,FileState> constantStates=new HashMap<>();
        if(options.autoCompile() && view instanceof HybrisPlatformContext hybris)
            for(var extension:hybris.getHybrisContext().getExtensions().values())if(view.shouldWatch(extension.getName()))extension.constantsSource().ifPresent(file->{
                constants.add(file);if(constantsSources.contains(file))return;
                var state=new FileState();long before=lastModifiedMillis(file),hash=computeContentHash(file),after=lastModifiedMillis(file);
                if(before>0 && before==after && hash!=-1){state.contentHash=hash;state.baselineMtime=before;state.deliveredSourceMtime=before;state.seenMtime=before;}
                constantStates.put(file,state);
            });
        Runnable prepare=()->{
            if(propertySnapshots==null)newProperties.forEach(file->{if(regularFile(file))propertyFileBaseline.accept(file);});
        };
        return new StagedSubscriptions(prepare,()->{
            configurationMtimes.clear();configurationMtimes.putAll(configTimes);
            loadedXmlStamps.clear();loadedXmlStamps.putAll(xmlTimes);
            xmlDirectoriesDirty = true;
            constantsSources.clear();constantsSources.addAll(constants);
            constantStates.forEach((file,state)->{if(regularFile(file))fileStates.put(file,state);});
            if(propertySnapshots!=null) {
                oldProperties.removeAll(configTimes.keySet());oldProperties.forEach(propertySnapshots::forget);
                for(Path file:newProperties)if(!properties.containsKey(file))propertySnapshots.forget(file);
                properties.forEach((file,candidate)->{if(regularFile(file))propertySnapshots.accept(candidate);else propertySnapshots.forget(file);});
            }
        });
    }
    private Set<Path> loadedXmlFiles(PlatformContext view,Set<Path> watched) {
        Set<Path> live=com.onurkat.reclazz.platform.SpringXmlResources.loadedFiles();
        live.addAll(com.onurkat.reclazz.platform.SapProcessResources.registeredFiles());
        Set<String> modules=view.getResourceDirs().keySet();
        live.removeIf(file->{
            ChangeKind named=ChangeKind.of(file.getFileName().toString());String module=view.resolveModuleName(file);
            return (named!=ChangeKind.UNKNOWN&&named!=ChangeKind.SPRING_XML) || watched.contains(file.getParent())
                    || !view.shouldWatch(module)||config.isExcluded(file.getFileName().toString())
                    || (view.getPlatformId()==PlatformContext.Platform.HYBRIS&&!modules.contains(module));
        });
        return live;
    }

    private final Map<Path, Long> configurationMtimes = new HashMap<>();

    /** Poll exact files only; never register or traverse their extension-root neighbours. */
    int scanConfigurationFiles(Map<Path, PendingEvent> pending) {
        Set<Path> live = new HashSet<>();
        int found = 0;
        for (var entry : platformContext.getConfigurationFiles().entrySet()) {
            if (!platformContext.shouldWatch(entry.getKey())) continue;
            for (Path file : entry.getValue()) {
                if (config.isExcluded(file.getFileName().toString())) continue;
                if (!live.add(file)) continue;
                long modified = modifiedAt(file);
                Long previous = configurationMtimes.put(file, modified);
                if (previous == null) {
                    if (Files.isRegularFile(file)) propertyFileBaseline.accept(file);
                    continue;
                }
                if (previous == modified) continue;
                ChangeEvent.Type type = modified == 0 ? ChangeEvent.Type.DELETED
                        : previous == 0 ? ChangeEvent.Type.CREATED : ChangeEvent.Type.MODIFIED;
                pending.put(file, new PendingEvent(System.currentTimeMillis(), file, type,
                        entry.getKey(), "resources"));
                found++;
            }
        }
        configurationMtimes.keySet().retainAll(live);
        return found;
    }

    private record XmlStamp(long modified, long size) {
        static XmlStamp read(Path path) {
            try {
                var a = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class);
                return new XmlStamp(a.lastModifiedTime().toMillis(), a.size());
            } catch (IOException missing) {
                return new XmlStamp(0, -1);
            }
        }
    }

    private final Map<Path, XmlStamp> loadedXmlStamps = new HashMap<>();
    private final com.onurkat.reclazz.platform.SapProcessResources.Tracker processXml =
            new com.onurkat.reclazz.platform.SapProcessResources.Tracker();
    private boolean xmlDirectoriesDirty = true;
    private long xmlScopeRevision = -1;
    private Set<Path> previousXmlFiles = Set.of();
    private Map<Path, String> externalXmlModules = Map.of();

    /** Poll captured XML outside native registrations. Reclassify ownership when its inputs change. */
    int scanLoadedSpringXml(Map<Path, PendingEvent> pending) {
        Set<Path> live = com.onurkat.reclazz.platform.SpringXmlResources.loadedFiles();
        Set<Path> processes = processXml.files();
        live.addAll(processes);
        long revision = config.runtime().revision();
        if (xmlDirectoriesDirty || revision != xmlScopeRevision || !live.equals(previousXmlFiles)) {
            Set<Path> watched = new HashSet<>();
            for (WatchedDirectory directory : watchKeyMap.values()) {
                watched.add(directory.directory().toAbsolutePath().normalize());
                watched.add(com.onurkat.reclazz.platform.SpringXmlResources.canonical(directory.directory()));
            }
            Set<String> modules = platformContext.getResourceDirs().keySet();
            Map<Path, String> external = new HashMap<>();
            for (Path file : live) {
                String name = file.getFileName().toString();
                ChangeKind kind = ChangeKind.of(name);
                if ((kind != ChangeKind.UNKNOWN && kind != ChangeKind.SPRING_XML)
                        || watched.contains(file.getParent()) || config.isExcluded(name)) continue;
                String module = platformContext.resolveModuleName(file);
                if (!platformContext.shouldWatch(module)) continue;
                if (platformContext.getPlatformId() == PlatformContext.Platform.HYBRIS && !modules.contains(module)) continue;
                external.put(file, module);
            }
            loadedXmlStamps.keySet().retainAll(external.keySet());
            externalXmlModules = external;
            previousXmlFiles = live;
            xmlScopeRevision = revision;
            xmlDirectoriesDirty = false;
        }

        int found = 0;
        for (var entry : externalXmlModules.entrySet()) {
            Path file = entry.getKey();
            XmlStamp current = XmlStamp.read(file);
            XmlStamp previous = loadedXmlStamps.put(file, current);
            if (previous == null || current.equals(previous)) continue;
            ChangeEvent.Type type = current.size() < 0 ? ChangeEvent.Type.DELETED
                    : previous.size() < 0 ? ChangeEvent.Type.CREATED : ChangeEvent.Type.MODIFIED;
            pending.put(file, new PendingEvent(System.currentTimeMillis(), file, type, entry.getValue(),
                    processes.contains(file) ? "sap-process-xml" : "spring-xml"));
            found++;
        }
        return found;
    }

    private static final long JAVA_SOURCE_QUIET_MS = 30;

    static long quietWindow(AgentConfig config, Collection<PendingEvent> pending) {
        if (config.hasFixedDebounce() || !config.isAutoCompile() || pending.isEmpty()) return config.getDebounceMs();
        boolean javaSource = false;
        boolean xml = false;
        for (PendingEvent event : pending) {
            if (event.type() == ChangeEvent.Type.DELETED) return config.getDebounceMs();
            String name = event.path().getFileName().toString();
            ChangeKind kind = ChangeKind.of(name);
            if (kind == ChangeKind.JAVA_SOURCE && "src".equals(event.sourceRoot())) {
                javaSource = true;
            } else if (name.endsWith(".xml") && (kind == ChangeKind.SPRING_XML || kind == ChangeKind.UNKNOWN)) {
                xml = true;
            } else {
                return config.getDebounceMs();
            }
        }
        if (!javaSource) return config.getDebounceMs();
        // Resolve live ownership only once the whole burst qualifies by file kind.
        if (xml) {
            for (PendingEvent event : pending) {
                Path path = event.path();
                if (path.getFileName().toString().endsWith(".xml")
                        && (SapProcessResources.isRegistered(path) || !SpringXmlResources.isLoaded(path)))
                    return config.getDebounceMs();
            }
        }
        return Math.min(JAVA_SOURCE_QUIET_MS, config.getDebounceMs());
    }

    /**
     * How long a burst may hold up its first file while it keeps arriving.
     * A build that writes for longer than this still gets its files in
     * batches of what is due, rather than all at once at the end.
     */
    static final long MAX_HOLD_MS = 1000;

    /**
     * What to dispatch this pass: the events past their debounce, and only
     * once the whole pending set has been quiet for that long.
     *
     * <p>The debounce used to be judged per file, so two files written 30ms
     * apart by one javac run came due in different passes of this loop and
     * reached the reload thread as two saves, with the caller in one and the
     * callee it was compiled against in the other. A save is the files that
     * land together, so the wait is measured from the newest of them: the
     * first file waits for the burst to settle, and a single save waits
     * exactly what it did. {@link #MAX_HOLD_MS} keeps a build that writes
     * for seconds from holding everything until it stops.
     */
    static List<PendingEvent> dueNow(java.util.Collection<PendingEvent> pending, long now, long debounceMs) {
        List<PendingEvent> due = new ArrayList<>();
        if (pending.isEmpty()) return due;
        long newest = Long.MIN_VALUE;
        long oldest = Long.MAX_VALUE;
        for (PendingEvent p : pending) {
            newest = Math.max(newest, p.timestamp());
            oldest = Math.min(oldest, p.timestamp());
        }
        boolean settled = now - newest >= debounceMs;
        boolean heldLongEnough = now - oldest >= Math.max(MAX_HOLD_MS, debounceMs);
        if (!settled && !heldLongEnough) return due;
        for (PendingEvent p : pending) {
            if (now - p.timestamp() >= debounceMs) due.add(p);
        }
        return due;
    }

    // Package-private for test access.
    void dispatchEvent(PendingEvent pending) {
        ChangeEvent event = toChangeEvent(pending);
        if (event != null) deliver(List.of(event));
    }

    private boolean deliver(List<ChangeEvent> events) {
        if (events.isEmpty()) return true;
        if (batchHandler != null) {
            try {
                batchHandler.accept(events);
                return true;
            } catch (Exception e) {
                StatusReporter.error("Error in change handler: " + Failures.describe(e));
                return false;
            }
        }
        if (changeHandler == null) return false;
        boolean delivered = true;
        for (ChangeEvent event : events) {
            // One at a time, as before: a handler that throws on one file
            // does not cost the others in the same pass.
            try {
                changeHandler.accept(event);
            } catch (Exception e) {
                delivered = false;
                StatusReporter.error("Error in change handler: " + Failures.describe(e));
            }
        }
        return delivered;
    }

    /** The event a due file becomes, or null when it is a repeat or its bytes did not change. */
    private ChangeEvent toChangeEvent(PendingEvent pending) {
        // Taken before any early return, so a flag never outlives the event that set it.
        boolean discovered = discoveredFiles.remove(pending.path);
        if(!platformContext.shouldWatch(pending.moduleName()))return null;
        ChangeKind kind = ChangeKind.of(pending.path.getFileName().toString());
        Path path = pending.path();
        boolean springXml = path.getFileName().toString().endsWith(".xml")
                && ChangeKind.of(path) == ChangeKind.SPRING_XML
                && (!"webroot".equals(pending.sourceRoot()) || SpringXmlResources.isLoaded(path));
        boolean versionedSource = springXml || kind == ChangeKind.JAVA_SOURCE || kind == ChangeKind.BACKOFFICE_CONFIG;
        Long lastMod = lastModifiedMap.get(pending.path);
        long now = System.currentTimeMillis();
        // A second event for the same write within 100ms is a duplicate. A write since then is
        // not: delivery is synchronous, and a reload that had nothing to do can return within
        // that window, so a save that followed it would be lost.
        long mtimeNow = pending.type == ChangeEvent.Type.DELETED ? 0L : lastModifiedMillis(pending.path);
        Long dispatchedMtime = dispatchedMtimes.get(pending.path);
        if ((!springXml || pending.type == ChangeEvent.Type.DELETED)
                && lastMod != null && (now - lastMod) < 100 && dispatchedMtime != null && dispatchedMtime == mtimeNow) {
            return null;
        }
        lastModifiedMap.put(pending.path, now);
        dispatchedMtimes.put(pending.path, mtimeNow);
        if (pending.type != ChangeEvent.Type.DELETED) {
            if (mtimeNow > 0) stateOf(pending.path).seenMtime = mtimeNow;
        } else {
            // Seen no longer; the hash stays, so a file recreated with the
            // same bytes is still known to be what the JVM already holds.
            FileState state = fileStates.get(pending.path);
            if (state != null) {
                state.seenMtime = 0;
                if (versionedSource || path.getFileName().toString().endsWith(".xml")) {
                    state.deliveredSourceMtime = 0;
                    state.contentHash = -1L;
                    state.baselineMtime=0;
                }
            }
        }

        // The hot scan can deliver a source or XML save before the JDK poll
        // reports the same write. Repeating it can recompile Java or apply XML twice. A deliberate resave (new mtime)
        // remains a retry even with identical bytes; changed same-mtime bytes
        // also remain visible. Inventory sightings are not delivery evidence.
        if (pending.type != ChangeEvent.Type.DELETED && versionedSource
                && (springXml || !"webroot".equals(pending.sourceRoot()))) {
            long mtime = mtimeNow;
            long hash = computeContentHash(pending.path);
            if (mtime > 0 && hash != -1L) {
                FileState state = stateOf(pending.path);
                boolean racedBaseline=state.baselineMtime!=0 && state.baselineMtime==mtime;
                boolean buildTouch=kind==ChangeKind.JAVA_SOURCE
                        && constantsSources.contains(pending.path.toAbsolutePath().normalize())
                        && state.contentHash==hash && !racedBaseline && generatedOutputHeld.getAsBoolean();
                boolean duplicate = !racedBaseline && state.deliveredSourceMtime == mtime && state.contentHash == hash;
                state.baselineMtime=0;
                state.deliveredSourceMtime = mtime;
                state.contentHash = hash;
                if (buildTouch || duplicate) return null;
            } else if (springXml) {
                // An unreadable intermediate save is not evidence that the old version is still installed.
                stateOf(path).deliveredSourceMtime = 0;
            }
        }

        if ("webroot".equals(pending.sourceRoot())) {
            evictWebResource(path);
            if (isDeploymentDescriptor(path)) {
                String reason = "web.xml is read only when its web application starts";
                if (RestartLedger.reasonsFor(path.toString()).isEmpty())
                    StatusReporter.warn(path.getFileName() + " changed: " + reason);
                RestartLedger.note(path.toString(), reason);
            }
            // Before webroot subscription these exact resources were delivered by
            // polling. Native directory ownership must not swallow their reload.
            if (path.getFileName().toString().endsWith(".xml")) {
                if (SapProcessResources.isRegistered(path))
                    return new ChangeEvent(path, pending.type(), pending.moduleName(), "sap-process-xml");
                if (SpringXmlResources.isLoaded(path))
                    return new ChangeEvent(path, pending.type(), pending.moduleName(), "spring-xml");
            }
            if (configurationMtimes.containsKey(path))
                return new ChangeEvent(path, pending.type(), pending.moduleName(), "resources");
            return null;
        }

        // An ImpEx runs its rows again on every import. With autoImpex on, only a file whose bytes
        // changed since they were last read or imported is imported, and only when a write to it was
        // observed: a touch, a copy back, an IDE or git rewrite with the same bytes, or a folder that
        // came back are not saves. Without autoImpex nothing is imported and nothing is held.
        if (kind == ChangeKind.IMPEX && pending.type != ChangeEvent.Type.DELETED && autoImpexOn()) {
            long current = ImpexBaselines.hash(pending.path);
            boolean cameWithFolder = discovered || inNewDirectory(pending.path, System.currentTimeMillis());
            boolean reported = Long.valueOf(current).equals(reportedImpex.get(pending.path));
            if (current != -1L && ImpexBaselines.matches(pending.path, current)) {
                Long imported = importedAt.get(pending.path);
                boolean echo = imported != null && System.currentTimeMillis() - imported < IMPEX_ECHO_MS;
                if (!cameWithFolder && !reported && !echo) {
                    reportedImpex.put(pending.path, current);
                    synchronized (heldImpex) { unchangedImpex.add(pending.path); }
                }
                return null;
            }
            if (cameWithFolder) {
                if (!reported) {
                    reportedImpex.put(pending.path, current);
                    synchronized (heldImpex) { heldImpex.add(pending.path); }
                }
                return null;
            }
        }

        // Gradle can rewrite every template on a save. Evict only changed output bytes.
        if (kind == ChangeKind.TEMPLATE && isRuntimeTemplate(pending.path)) {
            FileState state = stateOf(pending.path);
            long current = computeContentHash(pending.path);
            if (current != -1L && state.contentHash == current) return null;
            state.contentHash = current;
        }

        boolean firstClassDefinition = false;
        // Content-hash dedupe for .class files. A no-op build
        // (Hybris's ant build that rewrites identical bytecode from
        // templates) fires hundreds of ENTRY_MODIFY events for
        // unchanged files. Skip any whose bytes match the last
        // dispatched version so the class reloader / structural
        // reloader doesn't waste cycles on noise, and, more
        // importantly, doesn't apply companion-class patches to
        // classes whose bytecode didn't actually change. Deleted
        // events are exempt (nothing to hash) and so are first-ever
        // sightings (no previous hash to compare against).
        if (pending.type != ChangeEvent.Type.DELETED
                && pending.path.getFileName().toString().endsWith(".class")) {
            long newHash = computeContentHash(pending.path);
            if (newHash != -1L) {
                FileState state = stateOf(pending.path);
                long mtime = lastModifiedMillis(pending.path);
                boolean retry = state.heldClassHash == newHash && mtime != state.lastClassWrite;
                if (retry || state.heldClassHash != newHash) state.heldClassHash = -1L;
                state.lastClassWrite = mtime;
                long prevHash = state.contentHash;
                firstClassDefinition = prevHash == -1L && !state.compilerPublished;
                state.contentHash = newHash;
                long baselineMtime = state.baselineMtime;
                state.baselineMtime = 0;
                if (prevHash != -1L && prevHash == newHash && !retry) {
                    // Content matches what we recorded. Only trust that as
                    // "nothing to do" if the file has actually been touched
                    // since the baseline; an unchanged mtime means the write
                    // raced the baseline walk, so the running JVM may still
                    // hold the previous bytes.
                    boolean racedBaseline = baselineMtime != 0
                            && baselineMtime == lastModifiedMillis(pending.path);
                    if (!racedBaseline) {
                        return null;
                    }
                    StatusReporter.info("Change to " + pending.path.getFileName()
                            + " landed while Reclazz was starting, reloading it now");
                }
            }
        }

        return new ChangeEvent(
                pending.path, pending.type,
                pending.moduleName, pending.sourceRoot, firstClassDefinition);
    }

    /**
     * Walk a class output directory and pre-populate each file's {@link FileState}
     * with CRC32 hashes for every {@code .class} file we find. Called once
     * at startup, before the watcher starts polling.
     *
     * <p>Why this exists: without a baseline, the very first {@code ant
     * build} after server start dispatches a "changed" event for every
     * regenerated .class file (the dedupe logic compares against an
     * empty cache → no previous hash → dispatch). On Hybris that means
     * hundreds of unchanged platform classes get pushed through the
     * structural reloader on the FIRST save. Pre-populating fixes
     * that, every regen that produces byte-identical output is
     * dropped at the watcher boundary.
     *
     * <p>Cost: walks the entire watched class tree once and CRC32s
     * each .class file. ~5 seconds for a full Hybris install (~50k
     * class files) at 500 MB/s read throughput. Runs synchronously
     * inside {@code registerDirectories}, by the time
     * {@code pollLoop} starts, the cache is fully primed.
     */
    /**
     * Reload classes whose files changed after the JVM started but before
     * the watcher was armed.
     *
     * A build finishing during server startup (the very window
     * {@code startupDelaySec} exists for) writes new bytes to disk while
     * the JVM has already loaded the old ones. No watch event will ever
     * fire for those files, registration happened afterwards, and the
     * content baseline records the NEW bytes, so nothing downstream can
     * tell the class is stale. The result was a class that silently never
     * hot-reloaded for the rest of the session.
     *
     * Files untouched since JVM start are exactly what the JVM loaded, so
     * they are left alone and the usual no-op damping still applies.
     */
    // Package-private for test access.
    void dispatchClassesChangedDuringStartup() {
        if (attachBaseline || startupChangedClasses.isEmpty()) return;

        StatusReporter.info(Plural.of(startupChangedClasses.size(), "class file")
                + " changed while the JVM"
                + " was starting, reloading them so the running code matches disk");
        // Catch-up is one save, just like a settled watch burst. Delivering
        // each file separately can publish a caller before the record shape
        // refusal (and its dependency closure) is known.
        List<ChangeEvent> events = new ArrayList<>();
        for (var entry : startupChangedClasses.entrySet()) {
            WatchedDirectory dir = entry.getValue();
            ChangeEvent event = toChangeEvent(new PendingEvent(System.currentTimeMillis(), entry.getKey(),
                    ChangeEvent.Type.MODIFIED, dir.moduleName(), dir.sourceRoot()));
            if (event != null) events.add(event);
        }
        deliver(events);
        startupChangedClasses.clear();
    }

    /** Last-modified time in millis, or -1 when unreadable. */
    private static long lastModifiedMillis(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return -1L;
        }
    }

    // Package-private for test access.
    int prepopulateContentHashes(Path classRoot) {
        return prepopulateContentHashes(classRoot, null);
    }

    int prepopulateContentHashes(Path classRoot, WatchedDirectory owner) {
        final int[] count = {0};
        try {
            Files.walkFileTree(classRoot, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (file.getFileName().toString().endsWith(".class")) {
                        long h = computeContentHash(file);
                        if (h != -1L) {
                            long mtime = attrs.lastModifiedTime().toMillis();
                            FileState state = stateOf(file);
                            state.contentHash = h;
                            state.baselineMtime = attachBaseline ? 0 : mtime;
                            state.seenMtime = mtime;
                            if (!attachBaseline && owner != null && mtime > JVM_START_MILLIS) {
                                startupChangedClasses.put(file, owner);
                            }
                            count[0]++;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            StatusReporter.warn("Pre-populate hash walk failed for " + classRoot
                    + ": " + Failures.describe(e));
        }
        return count[0];
    }

    /**
     * Read {@code file} and return a CRC32 of its bytes, or {@code -1}
     * if the file can't be read (mid-write, vanished, etc). CRC32 is
     * massive overkill for collision resistance on our key space
     * (at most a few thousand class files per hybris install) and
     * processes ~500 MB/s on modern CPUs, the overhead per dispatch
     * is in the order of 100 microseconds for a 50 KB class file.
     */
    /** The bytes of every ImpEx under a resources root, so a rewrite with the same bytes is not imported. */
    void baselineImpexFiles(Path dir) {
        try (java.util.stream.Stream<Path> files = Files.walk(dir)) {
            files.filter(FileWatcher::isImpexFile).filter(Files::isRegularFile)
                 .forEach(f -> ImpexBaselines.record(f, ImpexBaselines.hash(f)));
        } catch (Exception e) {
            // Without a baseline the first rewrite of such a file is imported, as before.
        }
    }

    /**
     * ImpEx saves wait until no ImpEx has changed for {@link #IMPEX_SETTLE_MS}; then up to
     * {@link #MAX_IMPEX_PER_PASS} of them are imported and more than that are held, so a checkout
     * or pull that writes its files over several passes is still seen as one bulk change.
     * Returns the events to deliver now. Package-private for tests.
     */
    List<ChangeEvent> settleImpex(List<ChangeEvent> due, long now) { return settleImpex(due, now, false); }

    List<ChangeEvent> settleImpex(List<ChangeEvent> due, long now, boolean settleNow) {
        List<ChangeEvent> out = new ArrayList<>();
        for (ChangeEvent event : due) {
            if (event.getType() != ChangeEvent.Type.DELETED && isImpexFile(event.getPath()) && autoImpexOn()) {
                settlingImpex.put(event.getPath(), event);
                lastImpexArrival = now;
            } else out.add(event);
        }
        if (!settlingImpex.isEmpty() && (settleNow || now - lastImpexArrival >= IMPEX_SETTLE_MS)) {
            if (settlingImpex.size() <= MAX_IMPEX_PER_PASS) {
                for (ChangeEvent event : settlingImpex.values()) {
                    ImpexBaselines.imported(event.getPath());
                    reportedImpex.remove(event.getPath());
                    importedAt.put(event.getPath(), System.currentTimeMillis());
                    out.add(event);
                }
            } else synchronized (heldImpex) { heldImpex.addAll(settlingImpex.keySet()); }
            settlingImpex.clear();
        }
        return out;
    }

    /** What of a pass is delivered now: ImpEx saves settle first, and held files are reported. Package-private for tests. */
    List<ChangeEvent> admit(List<ChangeEvent> due, long now) { return admit(due, now, false); }

    /** {@code now}: decide ImpEx saves in this pass, for a scan whose caller waits for them to be applied. */
    List<ChangeEvent> admit(List<ChangeEvent> due, long now, boolean settleNow) {
        List<ChangeEvent> out = settleImpex(due, now, settleNow);
        reportHeldImpex();
        return out;
    }

    /** The event a pending file becomes, for tests that drive {@link #admit} as the poll loop does. */
    ChangeEvent eventFor(PendingEvent pending) { return toChangeEvent(pending); }

    private boolean autoImpexOn() { return config.liveOptions().autoImpex(); }

    private static boolean isImpexFile(Path file) { return file.getFileName().toString().endsWith(".impex"); }

    /** Whether the file sits in a directory that appeared or came back within {@link #NEW_DIRECTORY_MS}. */
    boolean inNewDirectory(Path file, long now) {
        if (newDirectories.isEmpty()) return false;
        newDirectories.values().removeIf(at -> now - at >= NEW_DIRECTORY_MS);
        for (Path dir = file.getParent(); dir != null; dir = dir.getParent())
            if (newDirectories.containsKey(dir)) return true;
        return false;
    }

    /** Says once which ImpEx files were not imported this pass and why. Package-private for tests. */
    void reportHeldImpex() {
        List<Path> held, unchanged;
        synchronized (heldImpex) {
            held = new ArrayList<>(heldImpex); heldImpex.clear();
            unchanged = new ArrayList<>(unchangedImpex); unchangedImpex.clear();
        }
        if (!unchanged.isEmpty()) StatusReporter.info(com.onurkat.reclazz.ui.Plural.of(unchanged.size(), "ImpEx file")
                + " saved with the bytes it was last read or imported with, not imported: "
                + unchanged.stream().limit(5).map(f -> f.getFileName().toString()).collect(java.util.stream.Collectors.joining(", "))
                + (unchanged.size() > 5 ? " and " + (unchanged.size() - 5) + " more" : "")
                + ". Change it to import it again, or import it in HAC.");
        if (held.isEmpty()) return;
        String names = held.stream().limit(5).map(f -> f.getFileName().toString())
                .collect(java.util.stream.Collectors.joining(", "))
                + (held.size() > 5 ? " and " + (held.size() - 5) + " more" : "");
        StatusReporter.warn(com.onurkat.reclazz.ui.Plural.of(held.size(), "ImpEx file")
                + " not imported: they changed together with a folder or many other files"
                + " (git checkout, merge, stash, build or move), not by a save: " + names
                + ". To import one, edit it and save it, or import it in HAC.");
    }

    /**
     * Record what the configuration files say right now.
     *
     * A save is applied by comparing the file against its own previous content,
     * which needs a previous content to exist. The server read these files
     * minutes ago, so this is the version already reflected in the running
     * configuration, and without it the first save after a start would treat
     * every line in the file as an edit.
     */
    private void baselinePropertyFiles(Path dir) {
        // A snapshot is the whole file, held for as long as the agent runs, so
        // it is only taken for files a save could act on. On SAP Commerce that
        // is the platform's own configuration and nothing else: the other 400
        // .properties files in an installation are message bundles and library
        // settings that the property path refuses anyway, and keeping them
        // measured 1.6 MB of strings for nothing. Elsewhere the same comparison
        // is what tells a changed log level or a rebindable property from the
        // rest of an application.properties, so there it is every file.
        java.util.function.Predicate<Path> worthKeeping =
                (platformContext instanceof HybrisPlatformContext)
                        ? SapConfigFiles::isPlatformConfiguration
                        : f -> f.getFileName().toString().endsWith(".properties");

        try (java.util.stream.Stream<Path> files = Files.walk(dir, 4)) {
            files.filter(Files::isRegularFile)
                 .filter(worthKeeping)
                 .forEach(propertyFileBaseline);
        } catch (Exception e) {
            // A directory that cannot be walked costs one over-eager first
            // save, not a broken watcher.
        }
    }

    private long computeContentHash(Path file) {
        try {
            byte[] bytes = Files.readAllBytes(file);
            CRC32 crc = new CRC32();
            crc.update(bytes);
            return crc.getValue();
        } catch (IOException e) {
            return -1L;
        }
    }

    private void evictOldEntries() {
        // Evict entries older than 60 seconds. If still over limit after eviction,
        // evict progressively with a shorter cutoff rather than clearing all entries
        // (which would cause duplicate event dispatch).
        long cutoff = System.currentTimeMillis() - 60_000;
        lastModifiedMap.entrySet().removeIf(e -> e.getValue() < cutoff);

        if (lastModifiedMap.size() > MAX_DEDUP_ENTRIES / 2) {
            long aggressiveCutoff = System.currentTimeMillis() - 10_000;
            lastModifiedMap.entrySet().removeIf(e -> e.getValue() < aggressiveCutoff);
        }
        dispatchedMtimes.keySet().retainAll(lastModifiedMap.keySet());
    }

    /**
     * Whether a file is worth an event at all. One answer, given by
     * {@link ChangeKind}: the kinds the agent handles are the files the
     * watcher reports, so a new kind is one classification rule and one
     * handler, not a third list here to keep in step. This used to be its own
     * list of extensions, wider than the handled kinds (every {@code .xml},
     * where only four patterns are handled), so an unrelated XML save was
     * hashed, queued and handled as nothing.
     */
    void evictWebResource(Path file) {
        TomcatContextScanner.evictWebResource(file);
    }

    static boolean isDeploymentDescriptor(Path file) {
        Path parent = file.getParent();
        return file.getFileName() != null && file.getFileName().toString().equals("web.xml")
                && parent != null && parent.getFileName() != null && parent.getFileName().toString().equals("WEB-INF");
    }

    private Set<Path> webRecoveryDirectories(String sourceRoot) {
        if (!"webroot".equals(sourceRoot)) return null;
        Set<Path> directories = new HashSet<>();
        for (WatchedDirectory dir : watchKeyMap.values()) {
            if ("webroot".equals(dir.sourceRoot())) directories.add(dir.directory());
        }
        return directories;
    }

    private boolean isRuntimeTemplate(Path path) {
        return platformContext instanceof com.onurkat.reclazz.platform.SpringBootContext boot
                && ChangeKind.of(path) == ChangeKind.TEMPLATE && boot.runtimeResourceName(path) != null;
    }

    private boolean isInterestingFile(Path file, String sourceRoot) {
        if ("resources".equals(sourceRoot) && platformContext instanceof com.onurkat.reclazz.platform.SpringBootContext
                && (file.toString().endsWith(".class") || file.toString().endsWith(".java"))) return false;
        return "webroot".equals(sourceRoot) || ChangeKind.of(file) != ChangeKind.UNKNOWN
                || ("resources".equals(sourceRoot) && platformContext instanceof com.onurkat.reclazz.platform.SpringBootContext boot
                    && boot.sourceResource(file));
    }

    record WatchedDirectory(Path directory, String moduleName, String sourceRoot, long baselineMillis) {
        WatchedDirectory(Path directory, String moduleName, String sourceRoot) {
            this(directory, moduleName, sourceRoot, JVM_START_MILLIS);
        }
    }
    record PendingEvent(long timestamp, Path path, ChangeEvent.Type type,
                        String moduleName, String sourceRoot) {}
}
