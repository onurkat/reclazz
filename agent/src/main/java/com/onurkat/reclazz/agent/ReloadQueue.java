/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.agent;

import com.onurkat.reclazz.reload.BatchOrder;
import com.onurkat.reclazz.ui.Plural;
import com.onurkat.reclazz.ui.StatusReporter;
import com.onurkat.reclazz.util.Supervised;
import com.onurkat.reclazz.watcher.ChangeEvent;

import java.nio.file.Path;
import java.nio.file.Files;
import java.io.IOException;
import com.onurkat.reclazz.ui.Failures;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Consumer;

/**
 * The one thread reloads run on, and what is queued for it.
 *
 * <p>Single-threaded, and that is a correctness requirement rather than a
 * resource decision. A reload does not only redefine a class: it clears and
 * refills framework state that is shared across the whole application,
 * injection metadata, mapping registries, the validator's constraint caches,
 * the security metadata. None of that is written to be entered twice at once.
 * Serialising batches here is what lets every one of those reloaders be
 * written as though it were the only thing running.
 *
 * <p>Around that thread, three things that belong together and used to be
 * spread through the agent's start-up: every piece of work is supervised, so
 * a failure is a sentence rather than a silent future, and timed, so a hang
 * is one too ({@link ReloadStall}); and class files that land together are
 * coalesced into one batch, given a moment to finish arriving, ordered
 * callees first and reloaded inside one bracket. What is done per event is
 * the {@link Handler}'s business; what a bracket means is the
 * {@link Bracket}'s.
 */
public final class ReloadQueue {

    /** What one change event gets done to it. */
    public interface Handler {
        void handle(ChangeEvent event);
    }

    public record SavePlan(List<ChangeEvent> apply, java.util.Map<ChangeEvent, String> refused) {
        public SavePlan { apply = List.copyOf(apply); refused = java.util.Map.copyOf(refused); }
    }
    public interface SavePreparer {
        SavePlan prepare(List<ChangeEvent> captured);
        default void applied() { }
        default void complete() { }
    }
    private SavePreparer preparer = captured -> new SavePlan(captured, java.util.Map.of());

    /** What surrounds a batch of class files: opened before the first, closed after the last. */
    public interface Bracket {
        void begin();

        void end();
    }

    /** How the batch waits for stragglers; a test hands in one that does not sleep. */
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /** A reload still running after this long is reported, once. */
    static final long STALL_WARN_MS = 30_000;
    static final long STALL_CHECK_MS = 5_000;
    /** How long a burst is given to finish arriving once it has been seen to be one. */
    static final long BATCH_GRACE_MS = 100;
    static final long BATCH_MAX_WAIT_MS = 1000;

    interface ByteReader { byte[] read(Path path) throws IOException; }
    private final Object buildLock = new Object();
    private long generation;
    private boolean holding;
    private boolean paused;
    private long pauseGeneration;
    private record AutomaticWork(String description, Runnable work, boolean waitGenerated) { }
    private final LinkedHashMap<String, AutomaticWork> pendingActions = new LinkedHashMap<>();
    private String buildOwner;
    private long heldSince;
    private boolean holdWarned;
    private final ByteReader reader;
    static final long BUILD_WARN_MS = 300_000;

    private GeneratedHold generatedHold;
    private long generatedEpoch;

    public boolean generatedOutputHeld() {
        synchronized(buildLock) { return generatedHold!=null; }
    }

    /** A native compiler owns only these paths, independently of user BUILD/pause. */
    public com.onurkat.reclazz.ext.PremiumContext.GeneratedOutput holdGeneratedClasses(
            java.util.Collection<Path> roots, Runnable scan) {
        List<Path> normalized = roots.stream().map(p -> p.toAbsolutePath().normalize()).distinct().toList();
        if (normalized.isEmpty()) throw new IllegalArgumentException("Generated class roots are empty");
        synchronized (buildLock) {
            if (!running) throw new IllegalStateException("Reload queue stopped");
            GeneratedHold previous = generatedHold;
            if (previous != null) {
                var combined = new java.util.LinkedHashSet<>(previous.roots);
                combined.addAll(normalized); normalized = List.copyOf(combined);
            }
            generatedEpoch++;
            GeneratedHold next = new GeneratedHold(normalized, scan);
            generatedHold = next;
            // Completion callbacks may run inline: they must already see the new gate.
            if (previous != null) previous.failed();
            return next;
        }
    }

    private boolean generatedPath(Path path) {
        return generatedHold != null && generatedHold.contains(path);
    }

    private final class GeneratedHold implements com.onurkat.reclazz.ext.PremiumContext.GeneratedOutput {
        final List<Path> roots;
        final Runnable scan;
        final java.util.concurrent.CompletableFuture<Void> completion = new java.util.concurrent.CompletableFuture<>();
        boolean ready;
        boolean discarded;
        GeneratedHold(List<Path> roots, Runnable scan) { this.roots=roots; this.scan=scan; }
        boolean contains(Path path) { Path p=path.toAbsolutePath().normalize(); return roots.stream().anyMatch(p::startsWith); }
        public java.util.concurrent.CompletionStage<Void> compiled(Runnable expose) {
            synchronized (buildLock) { if (generatedHold != this || completion.isDone()) return completion; }
            try { expose.run(); }
            catch (Throwable failure) { reject(failure); return completion; }
            synchronized (buildLock) { if (generatedHold == this && !completion.isDone()) ready=true; }
            submitGenerated(); return completion;
        }
        public void failed() {
            boolean released = false;
            synchronized (buildLock) {
                if (generatedHold == this) {
                    released = true;
                    // Failed compiler output may be partial. Retire the gate, but
                    // discard its pending output; only later writes are ordinary work.
                    discarded = true;
                    pendingClassFiles.keySet().removeIf(this::contains);
                    generatedHold = null;
                    generatedEpoch++;
                }
                reject(new IllegalStateException("Generated output failed or was superseded"));
            }
            if (released) submitPendingAutomatic();
        }
        void reject(Throwable failure) {
            synchronized (buildLock) { ready=false; completion.completeExceptionally(failure); }
        }
    }

    private void submitGenerated() {
        synchronized (buildLock) {
            if (generatedHold == null || !generatedHold.ready || holding || paused) return;
        }
        submit("Admitting generated class output", this::acceptGenerated);
    }

    private void acceptGenerated() {
        GeneratedHold hold; long pauseEpoch; long buildEpoch;
        synchronized (buildLock) {
            hold=generatedHold;
            if (hold == null || !hold.ready || holding || paused) return;
            pauseEpoch=pauseGeneration; buildEpoch=generation;
        }
        List<ChangeEvent> batch=new ArrayList<>();
        try {
            hold.scan.run();
            synchronized (buildLock) {
                if (generatedHold != hold || !hold.ready || holding || paused) return;
                var entries=pendingClassFiles.entrySet().iterator();
                while(entries.hasNext()) {
                    var entry=entries.next();
                    if (hold.contains(entry.getKey())) { batch.add(entry.getValue().withBytes(null)); entries.remove(); }
                }
            }
            List<ChangeEvent> captured=capture(batch,true);
            synchronized (buildLock) {
                if (captured == null) {
                    restoreGenerated(batch, hold); hold.reject(new IOException("Generated class output could not be captured")); return;
                }
                if (generatedHold != hold || !hold.ready || holding || paused
                        || pauseEpoch != pauseGeneration || buildEpoch != generation) { restoreGenerated(batch, hold); return; }
            }
            if (!captured.isEmpty()) classBoundary.accept(() -> applyClassBatch(captured));
            synchronized (buildLock) {
                if (generatedHold == hold && hold.ready) {
                    generatedHold=null; generatedEpoch++; hold.completion.complete(null);
                }
            }
            submitPendingAutomatic();
            submitClassBatch(0);
        } catch (Throwable failure) {
            synchronized (buildLock) { restoreGenerated(batch, hold); hold.reject(failure); }
        }
    }

    MetaspaceWatch metaspace = MetaspaceWatch.SESSION;
    private final Handler handler;
    private final Bracket bracket;
    private final Executor executor;
    private final ReloadStall stall;
    private final LongSupplier clock;
    private final Sleeper sleeper;
    private final LinkedHashMap<Path, ChangeEvent> pendingClassFiles = new LinkedHashMap<>();
    private volatile boolean running = true;
    private ThreadPoolExecutor ownedExecutor;

    int queuedTaskCount() { return ownedExecutor.getQueue().size(); }
    private ReloadVerification verification;

    void setVerification(ReloadVerification verification) { this.verification = verification; }

    private Consumer<Runnable> classBoundary = Runnable::run;

    /** The production queue: its own daemon thread, a real clock, real sleeps, and the stall watch started. */
    public static ReloadQueue start(Handler handler, Bracket bracket) {
        return start(handler, bracket, Runnable::run);
    }

    public static ReloadQueue start(Handler handler, Bracket bracket, Consumer<Runnable> classBoundary) {
        return start(handler, bracket, classBoundary, captured -> new SavePlan(captured, java.util.Map.of()));
    }

    public static ReloadQueue start(Handler handler, Bracket bracket, Consumer<Runnable> classBoundary,
                                    SavePreparer preparer) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "Reclazz-Reloader");
            t.setDaemon(true);
            return t;
        });
        ReloadQueue queue = new ReloadQueue(handler, bracket, executor,
                new ReloadStall(System::currentTimeMillis, STALL_WARN_MS),
                System::currentTimeMillis, Thread::sleep);
        queue.ownedExecutor = executor;
        queue.classBoundary = classBoundary;
        queue.preparer = preparer;
        queue.startStallWatch();
        return queue;
    }

    ReloadQueue(Handler handler, Bracket bracket, Executor executor, ReloadStall stall,
                LongSupplier clock, Sleeper sleeper) {
        this(handler, bracket, executor, stall, clock, sleeper, Files::readAllBytes);
    }

    ReloadQueue(Handler handler, Bracket bracket, Executor executor, ReloadStall stall,
                LongSupplier clock, Sleeper sleeper, ByteReader reader) {
        this(handler, bracket, executor, stall, clock, sleeper, reader,
                captured -> new SavePlan(captured, java.util.Map.of()));
    }

    ReloadQueue(Handler handler, Bracket bracket, Executor executor, ReloadStall stall,
                LongSupplier clock, Sleeper sleeper, ByteReader reader, SavePreparer preparer) {
        this.preparer = preparer;
        this.reader = reader;
        this.handler = handler;
        this.bracket = bracket;
        this.executor = executor;
        this.stall = stall;
        this.clock = clock;
        this.sleeper = sleeper;
    }

    /**
     * One thread's worth of saying so when a reload never comes back: the
     * reloads behind it are queued, and a queue is silent.
     */
    private void startStallWatch() {
        Thread watch = new Thread(Supervised.forever(
                "The reload watch",
                "A reload that hangs will no longer be reported. Reloading itself is unaffected.",
                () -> {
                    while (running) {
                        try {
                            Thread.sleep(STALL_CHECK_MS);
                        } catch (InterruptedException interrupted) {
                            return;
                        }
                        stall.check();
                        checkBuildHold();
                    }
                }), "Reclazz-ReloadWatch");
        watch.setDaemon(true);
        watch.start();
    }

    /** Queue one piece of work: supervised, timed, on the reload thread. */
    public void submit(String what, Runnable work) {
        executor.execute(Supervised.once(what, stall.timed(what, work)));
    }

    /** Automatic work is coalesced by key until admitted; control tasks use submit directly. */
    public void submitAutomatic(String key, String what, Runnable work) {
        submitAutomatic(key, what, work, false);
    }

    /** Configuration cleanup also waits for the native generated-output owner. */
    void submitAutomatic(String key, String what, Runnable work, boolean waitGenerated) {
        synchronized (buildLock) { pendingActions.put(key, new AutomaticWork(what, work, waitGenerated)); }
        submit(what, () -> runAutomatic(key));
    }

    record ControlStamp(long build, long pause, long generated) { }
    ControlStamp controlStamp() {
        synchronized (buildLock) {
            if (!running) throw new java.util.concurrent.RejectedExecutionException("Reload queue stopped");
            return holding || paused || generatedHold != null ? null
                    : new ControlStamp(generation, pauseGeneration, generatedEpoch);
        }
    }
    /** Check and protected mutation are one critical section, ordered against BUILD started. */
    boolean guardControl(ControlStamp stamp, Runnable mutation) {
        synchronized (buildLock) {
            if (!running || stamp == null || holding || paused || generatedHold != null || stamp.build != generation
                    || stamp.pause != pauseGeneration || stamp.generated != generatedEpoch) return false;
            mutation.run(); return true;
        }
    }

    private void runAutomatic(String key) {
        AutomaticWork action;
        synchronized (buildLock) {
            if (holding || paused) return;
            action = pendingActions.get(key);
            if (action != null && action.waitGenerated && generatedHold != null) return;
            pendingActions.remove(key); // admission; a later pause does not cancel ordinary work
        }
        if (action != null) action.work().run();
    }

    private void submitPendingAutomatic() {
        List<String> keys;
        synchronized (buildLock) { keys = new ArrayList<>(pendingActions.keySet()); }
        for (String key : keys) submit("Admitting pending change", () -> runAutomatic(key));
    }

    record ControlState(boolean paused, int pendingClasses, int pendingActions, String buildHold) {
        String fields() {
            return "paused=" + paused + " pendingClasses=" + pendingClasses
                    + " pendingActions=" + pendingActions + " buildHold=" + buildHold;
        }
    }

    ControlState control(String action, Runnable scan) {
        ControlState result;
        synchronized (buildLock) {
            switch (action) {
                case "pause" -> { if (!paused) pauseGeneration++; paused = true; }
                case "resume" -> paused = false;
                case "status" -> { }
                default -> throw new IllegalArgumentException("Unknown reload action");
            }
            result = new ControlState(paused, pendingClassFiles.size(), pendingActions.size(), buildHoldKind());
        }
        if (action.equals("resume")) submit("Resuming automatic reload", () -> {
            // Do not hold buildLock while the watcher calls back into this queue.
            scan.run();
            submitPendingAutomatic();
            submitGenerated();
            submitClassBatch(0); // still independently gated by BUILD and manual pause
        });
        return result;
    }

    /**
     * A class file that has landed. Held until {@link #submitClassBatch} so
     * the files of one save reach the thread as one task.
     */
    public void enqueueClassFile(ChangeEvent event) {
        synchronized (buildLock) {
            pendingClassFiles.put(event.getPath(), event);
        }
    }

    /** Queue the task that reloads whatever class files have been enqueued. */
    public void submitClassBatch(int enqueuedNow) {
        synchronized (buildLock) { if (holding || paused) return; }
        submit("Reloading " + Plural.of(enqueuedNow, "class file"), this::reloadClassBatch);
    }

    /** The HEALTH line for a reload that is holding everything up, or null. */
    public String healthLine() {
        synchronized (buildLock) {
            String reload = stall.healthLine();
            if (paused) reload = "Automatic reload paused; pending class files=" + pendingClassFiles.size()
                    + ", pending actions=" + pendingActions.size() + (reload == null ? "" : ". " + reload);
            if (!holding) return reload;
            return "Build holding " + pendingClassFiles.size() + " class files and "
                    + pendingActions.size() + " actions since "
                    + java.time.Instant.ofEpochMilli(heldSince) + "; waiting for BUILD ok"
                    + (reload == null ? "" : ". " + reload);
        }
    }

    /** Stop the thread and the watch; nothing queued runs after this. */
    public void shutdown() {
        running = false;
        synchronized (buildLock) { if (generatedHold != null) generatedHold.failed(); }
        if (ownedExecutor != null) ownedExecutor.shutdownNow();
    }

    /**
     * Reload every class file that has landed, as one batch.
     *
     * <p>Each class still goes through the handler, so what is done and said
     * per class is unchanged. What the batch adds is the bracket around them.
     * A single class is handed straight through, with no bracket and no
     * waiting, so the latency of an ordinary save is what it was.
     *
     * <p>The first file of a burst can reach this thread before the rest
     * have been queued. Once two or more have been seen the burst is real,
     * and it is given a short while to finish arriving rather than being
     * split into a batch and a tail of singles, each with its own sweep.
     */
    /** Socket-thread state changes must not wait for the reload executor. */
    public void build(String state, Runnable scan) {
        build(null, state, scan);
    }

    /** Named ownership survives disconnects and failed scan/capture until admission succeeds. */
    public boolean build(String owner, String state, Runnable scan) {
        if (owner != null && !owner.matches("[A-Za-z0-9_-]{1,64}")) return false;
        if (state == null || !(state.equalsIgnoreCase("started") || state.equalsIgnoreCase("ok")
                || state.equalsIgnoreCase("failed"))) return false;
        long accepted;
        synchronized (buildLock) {
            if (holding && !java.util.Objects.equals(buildOwner, owner)) return false;
            if (!holding && owner != null && !state.equalsIgnoreCase("started")) return false;
            if (!holding) buildOwner = owner;
            if (state.equalsIgnoreCase("started") || state.equalsIgnoreCase("failed")) {
                generation++;
                if (!holding || state.equalsIgnoreCase("started")) {
                    heldSince = clock.getAsLong();
                    holdWarned = false;
                }
                holding = true;
                StatusReporter.info("Build " + state.toLowerCase(java.util.Locale.ROOT) + "; holding "
                        + pendingClassFiles.size() + " class files until BUILD ok");
                return true;
            }
            if (!state.equalsIgnoreCase("ok")) return false;
            accepted = holding ? generation : -1;
        }
        if (accepted == -1) submit("Scanning build output", scan);
        else submit("Accepting build output", () -> acceptBuild(accepted, scan));
        return true;
    }

    String buildHoldKind() {
        synchronized (buildLock) {
            return !holding ? "none" : buildOwner == null ? "legacy" : "named";
        }
    }

    void checkBuildHold() {
        synchronized (buildLock) {
            if (holding && !holdWarned && clock.getAsLong() - heldSince >= BUILD_WARN_MS) {
                holdWarned = true;
                StatusReporter.warn("Build result missing after five minutes; " + healthLine());
            }
        }
    }

    private void acceptBuild(long accepted, Runnable scan) {
        long pauseEpoch;
        synchronized (buildLock) {
            if (generation != accepted || !holding) return;
            pauseEpoch = pauseGeneration;
        }
        // Never hold buildLock while the watcher delivers its scan into this queue.
        scan.run();
        List<ChangeEvent> batch;
        synchronized (buildLock) {
            if (generation != accepted || !holding) {
                StatusReporter.info("A later build superseded this success; files remain held");
                return;
            }
            batch = drainClassFiles();
        }
        List<ChangeEvent> capture = capture(batch, true);
        synchronized (buildLock) {
            if (capture == null || generation != accepted || !holding) {
                restore(batch);
                return;
            }
            holding = false;
            buildOwner = null;
            if (paused || pauseGeneration != pauseEpoch) {
                restore(batch);
                return;
            }
        }
        try {
            if (!capture.isEmpty()) classBoundary.accept(() -> applyClassBatch(capture));
        } finally {
            // The hold is released even if an admitted class callback fails.
            // Each automatic action still checks for a newer hold or pause.
            submitPendingAutomatic();
            submitGenerated();
        }
    }

    void reloadClassBatch() {
        List<ChangeEvent> batch;
        long accepted;
        long outputEpoch;
        long pauseEpoch;
        synchronized (buildLock) {
            if (holding || paused) return;
            accepted = generation;
            outputEpoch = generatedEpoch;
            pauseEpoch = pauseGeneration;
            batch = drainClassFiles();
        }
        if (batch.isEmpty()) return;
        if (batch.size() > 1) {
            long deadline = clock.getAsLong() + BATCH_MAX_WAIT_MS;
            while (clock.getAsLong() < deadline) {
                try {
                    sleeper.sleep(BATCH_GRACE_MS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
                synchronized (buildLock) {
                    if (holding || paused || generation != accepted || pauseGeneration != pauseEpoch) break;
                    List<ChangeEvent> more = drainClassFiles();
                    if (more.isEmpty()) break;
                    batch.addAll(more);
                }
            }
        }
        // A path touched twice during the grace period has one latest event.
        LinkedHashMap<Path, ChangeEvent> latest = new LinkedHashMap<>();
        for (ChangeEvent event : batch) latest.put(event.getPath(), event);
        batch = new ArrayList<>(latest.values());
        List<ChangeEvent> capture = capture(batch, false);
        synchronized (buildLock) {
            if (holding || paused || generation != accepted || pauseGeneration != pauseEpoch || outputEpoch != generatedEpoch) {
                restore(batch);
                submitClassBatch(0);
                return;
            }
        }
        if (!capture.isEmpty()) classBoundary.accept(() -> applyClassBatch(capture));
    }

    private List<ChangeEvent> capture(List<ChangeEvent> batch, boolean whole) {
        List<ChangeEvent> capture = new ArrayList<>();
        for (ChangeEvent event : batch) {
            try {
                byte[] bytes = event.getBytes();
                if (bytes == null) bytes = reader.read(event.getPath());
                capture.add(event.withBytes(bytes));
            } catch (IOException failure) {
                // A compiler may delete stale output between the watcher notification and this read.
                // A required member of a held build must still keep the entire batch pending.
                if (!whole && failure instanceof java.nio.file.NoSuchFileException) continue;
                StatusReporter.error("Failed to read class file " + event.getPath() + ": " + Failures.describe(failure));
                if (whole) return null;
            }
        }
        return List.copyOf(capture);
    }

    /** Called under buildLock; an explicitly failed, drained batch must not return. */
    private void restoreGenerated(List<ChangeEvent> batch, GeneratedHold hold) {
        if (!hold.discarded) restore(batch);
    }

    private void restore(List<ChangeEvent> batch) {
        // Called under buildLock. New arrivals always win over drained entries.
        for (ChangeEvent event : batch) pendingClassFiles.putIfAbsent(event.getPath(), event);
    }

    private void applyClassBatch(List<ChangeEvent> batch) {
        try {
            SavePlan plan = preparer.prepare(batch);
            Runnable apply = () -> {
                if (!plan.apply().isEmpty()) applyCaptured(plan.apply());
                preparer.applied();
            };
            if (verification == null) {
                apply.run();
            } else {
                java.util.List<ChangeEvent> attempted = new java.util.ArrayList<>(plan.apply());
                for (ChangeEvent event : plan.refused().keySet()) if (!attempted.contains(event)) attempted.add(event);
                if (!attempted.isEmpty()) verification.applyFiles(attempted, () -> {
                    plan.refused().forEach((event, reason) -> verification.outcome(
                            new org.objectweb.asm.ClassReader(event.getBytes()).getClassName().replace('/', '.'), false, reason));
                    apply.run();
                });
            }
        } finally { preparer.complete(); }
        metaspace.check();
    }

    private void applyCaptured(List<ChangeEvent> batch) {
        if (batch.size() == 1) {
            handler.handle(batch.get(0));
            return;
        }

        StatusReporter.info(batch.size() + " class files changed together; reloading them as one batch");
        long startTime = clock.getAsLong();
        // Callees before callers, so no caller's new body reaches a callee
        // that still has its old shape. See BatchOrder.
        List<ChangeEvent> ordered = BatchOrder.calleesFirst(batch);
        bracket.begin();
        try {
            for (ChangeEvent event : ordered) {
                handler.handle(event);
            }
        } finally {
            bracket.end();
        }
        StatusReporter.info("Batch of " + batch.size() + " class files done ("
                + (clock.getAsLong() - startTime) + "ms)");
    }

    private List<ChangeEvent> drainClassFiles() {
        synchronized (buildLock) {
            if (pendingClassFiles.isEmpty()) return new ArrayList<>();
            List<ChangeEvent> drained = new ArrayList<>();
            var entries=pendingClassFiles.entrySet().iterator();
            while(entries.hasNext()) {
                var entry=entries.next();
                if (!generatedPath(entry.getKey())) { drained.add(entry.getValue()); entries.remove(); }
            }
            return drained;
        }
    }
}
