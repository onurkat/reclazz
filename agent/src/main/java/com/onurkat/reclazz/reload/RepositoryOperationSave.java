/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.reload;

import com.onurkat.reclazz.agent.ReclazzAgent;
import com.onurkat.reclazz.spring.RepositoryGeneration;
import com.onurkat.reclazz.transform.InterfaceOperationCalls;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/** Candidates prepared and published together by one reload thread. */
public final class RepositoryOperationSave {
    private static final ThreadLocal<RepositoryOperationSave> current = new ThreadLocal<>();
    private final InterfaceOperationCalls operations;
    private final Set<String> missing;
    private final Map<Class<?>, RepositoryGeneration.Prepared> candidates = new LinkedHashMap<>();
    private final Map<Class<?>, Runnable> redefined = new LinkedHashMap<>();
    private boolean failed;

    private RepositoryOperationSave(InterfaceOperationCalls operations, Set<String> expected) {
        this.operations = operations;
        this.missing = new HashSet<>(expected);
    }

    static void stage(InterfaceOperationCalls operations, Class<?> owner, RepositoryGeneration.Prepared candidate,
                      Set<String> expected) {
        var save = current.get();
        if (save == null) {
            save = new RepositoryOperationSave(operations, expected);
            current.set(save);
        }
        save.candidates.put(owner, candidate);
    }

    public static void outcome(String name, boolean success) {
        var save = current.get();
        if (save != null) {
            save.missing.remove(name);
            if (!success) save.failed = true;
        }
    }

    public static boolean active() { return current.get() != null; }

    public static void fail() {
        var save = current.get();
        if (save != null) save.failed = true;
    }

    public static boolean preparing(Class<?> owner) {
        var save = current.get();
        return save != null && save.candidates.containsKey(owner);
    }

    static void redefined(Class<?> owner, Runnable publish) {
        current.get().redefined.put(owner, publish);
    }

    public static void complete(BiConsumer<Class<?>, String> refused) {
        var save = current.get();
        if (save == null) return;
        if (StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).getCallerClass().getNestHost()
                != ReclazzAgent.class)
            throw new IllegalStateException("Repository publication belongs to the reload engine");
        boolean installed = false;
        try {
            if (save.failed || !save.missing.isEmpty() || !save.redefined.keySet().equals(save.candidates.keySet())) {
                String reason = "Kept previous repository queries because the complete save did not apply";
                StatusReporter.warn(reason);
                save.candidates.keySet().forEach(owner -> refused.accept(owner, reason));
                return;
            }
            for (var candidate : save.candidates.values()) candidate.validate();
            var retired = RepositoryGeneration.installAll(save.candidates.values());
            installed = true;
            try {
                save.redefined.values().forEach(Runnable::run);
                save.candidates.keySet().forEach(save.operations::installed);
            } finally {
                retired.forEach(RepositoryGeneration.Prepared::close);
            }
        } catch (Exception | LinkageError failure) {
            String reason = "Repository publication failed: " + failure;
            StatusReporter.warn(reason);
            for (Class<?> owner : save.candidates.keySet()) {
                RestartLedger.note(owner.getName(), reason);
                refused.accept(owner, reason);
            }
        } finally {
            if (installed) current.remove();
            else discard();
        }
    }

    public static void discard() {
        var save = current.get();
        current.remove();
        if (save != null) save.candidates.values().forEach(RepositoryGeneration.Prepared::close);
    }
}
