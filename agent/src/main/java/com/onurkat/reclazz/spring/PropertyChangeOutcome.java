/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import java.util.List;

/**
 * Only APPLIED permits accepting a file version. PARTIAL cannot promise rollback.
 *
 * <p>{@code listenerKeys} are the changed keys a message listener still reads
 * from its startup placeholders. {@code notices} are what an applied save still
 * leaves to a restart (a bean built from a rebound properties bean keeps the
 * values it read at creation). Neither makes a save partial: the file is
 * applied, and retrying it would not change those beans either.
 */
public record PropertyChangeOutcome(State state, List<String> rebound, int valueFields,
                                    List<String> rebuilt, List<String> findings,
                                    java.util.Set<String> listenerKeys, List<String> notices) {
    public enum State { REJECTED, UNCHECKABLE, NOT_RUN, APPLIED, PARTIAL }

    public PropertyChangeOutcome {
        rebound = List.copyOf(rebound);
        rebuilt = List.copyOf(rebuilt);
        findings = List.copyOf(findings);
        listenerKeys = listenerKeys == null ? java.util.Set.of() : java.util.Set.copyOf(listenerKeys);
        notices = notices == null ? List.of() : List.copyOf(notices);
    }

    /** No message listener reads the changed keys, or none was looked for, and nothing is left to a restart. */
    public PropertyChangeOutcome(State state, List<String> rebound, int valueFields,
                                 List<String> rebuilt, List<String> findings) {
        this(state, rebound, valueFields, rebuilt, findings, java.util.Set.of(), List.of());
    }

    public PropertyChangeOutcome(State state, List<String> rebound, int valueFields,
                                 List<String> rebuilt, List<String> findings, java.util.Set<String> listenerKeys) {
        this(state, rebound, valueFields, rebuilt, findings, listenerKeys, List.of());
    }

    public PropertyChangeOutcome(State state, List<String> rebound, int valueFields,
                                 List<String> rebuilt, List<String> findings, List<String> notices) {
        this(state, rebound, valueFields, rebuilt, findings, java.util.Set.of(), notices);
    }

    static PropertyChangeOutcome held(State state, List<String> findings) {
        return new PropertyChangeOutcome(state, List.of(), 0, List.of(), findings);
    }
}
