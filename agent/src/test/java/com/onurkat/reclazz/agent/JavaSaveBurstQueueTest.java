/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.agent;

import com.onurkat.reclazz.watcher.ChangeEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A save of several Java files arrives from the watcher as one burst. The reload thread runs
 * queued work while the watcher is still queueing the rest of the burst, so a compile could start
 * after the first files were registered and before the last ones were: one save compiled in two
 * parts, and the later part (an interface on its own) was refused as if it had been saved alone.
 * The submitter here runs each task the moment it is queued, the earliest the reload thread can.
 */
class JavaSaveBurstQueueTest {
    private Map<Path, ChangeEvent> pending, savedPending;
    private Set<Path> speculative, savedSpeculative;
    private long savedGeneration;
    private final List<List<String>> compiles = new ArrayList<>();

    private static Field field(String name) throws Exception {
        Field f = ReclazzAgent.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    @SuppressWarnings("unchecked") @BeforeEach void isolate() throws Exception {
        pending = (Map<Path, ChangeEvent>) field("pendingJavaChanges").get(null);
        speculative = (Set<Path>) field("speculativeJava").get(null);
        synchronized (pending) {
            savedPending = new LinkedHashMap<>(pending); pending.clear();
            savedSpeculative = new HashSet<>(speculative); speculative.clear();
            savedGeneration = field("javaChangeGeneration").getLong(null);
        }
    }

    @AfterEach void restore() throws Exception {
        synchronized (pending) {
            pending.clear(); pending.putAll(savedPending);
            speculative.clear(); speculative.addAll(savedSpeculative);
            field("javaChangeGeneration").setLong(null, savedGeneration);
        }
    }

    private static ChangeEvent save(String name, String module) {
        return new ChangeEvent(Path.of("/src/app/" + name + ".java"), ChangeEvent.Type.MODIFIED, module, "src");
    }

    /** Compiles what is registered, as handleJavaBatch does. */
    private void compile() {
        synchronized (pending) {
            if (pending.isEmpty()) return;
            compiles.add(pending.keySet().stream().map(p -> p.getFileName().toString()).sorted().toList());
            pending.clear();
        }
    }

    private static final ReclazzAgent.AutomaticSubmitter IMMEDIATE = (key, what, work) -> work.run();

    @Test void everyFileOfOneSaveIsInTheSameCompile() {
        var burst = List.of(save("Impl", "m"), save("Caller", "m"), save("Other", "m"), save("Api", "m"));
        ReclazzAgent.queueJavaSaves(burst, IMMEDIATE, e -> true, this::compile);
        assertEquals(List.of(List.of("Api.java", "Caller.java", "Impl.java", "Other.java")), compiles);
    }

    @Test void unwatchedModulesAreLeftOutAndAnAllUnwatchedSaveCompilesNothing() {
        ReclazzAgent.queueJavaSaves(List.of(save("Api", "m"), save("Gen", "skip")), IMMEDIATE,
                e -> !e.getModuleName().equals("skip"), this::compile);
        ReclazzAgent.queueJavaSaves(List.of(save("Gen", "skip")), IMMEDIATE,
                e -> !e.getModuleName().equals("skip"), this::compile);
        assertEquals(List.of(List.of("Api.java")), compiles);
    }

    @Test void aDeletionInTheBurstUnregistersItsFileAndEveryEventCountsAsAChange() throws Exception {
        Path gone = Path.of("/src/app/Gone.java");
        synchronized (pending) { pending.put(gone, save("Gone", "m")); speculative.add(gone); }
        long before = field("javaChangeGeneration").getLong(null);
        var burst = List.of(save("Api", "m"), new ChangeEvent(gone, ChangeEvent.Type.DELETED, "m", "src"));
        ReclazzAgent.queueJavaSaves(burst, IMMEDIATE, e -> true, this::compile);
        assertEquals(List.of(List.of("Api.java")), compiles);
        assertEquals(before + 2, field("javaChangeGeneration").getLong(null));
        assertFalse(speculative.contains(gone), "a saved file is no longer a speculative rebuild");
    }

    @Test void separateBurstsAreNotCoalescedIntoOneAnother() {
        List<Runnable> queued = new ArrayList<>();
        Map<String, Integer> keys = new HashMap<>();
        ReclazzAgent.AutomaticSubmitter held = (key, what, work) -> { keys.merge(key, 1, Integer::sum); queued.add(work); };
        ReclazzAgent.queueJavaSaves(List.of(save("Api", "m")), held, e -> true, this::compile);
        ReclazzAgent.queueJavaSaves(List.of(save("Impl", "m")), held, e -> true, this::compile);
        assertEquals(2, keys.size(), "a second burst queued before the first ran must not replace it");
        while (!queued.isEmpty()) queued.remove(0).run();
        assertEquals(List.of(List.of("Api.java", "Impl.java")), compiles);
    }
}
