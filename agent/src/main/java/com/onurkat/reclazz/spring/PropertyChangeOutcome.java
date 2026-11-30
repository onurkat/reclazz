/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import java.util.List;

/** Only APPLIED permits accepting a file version. PARTIAL cannot promise rollback. */
public record PropertyChangeOutcome(State state, List<String> rebound, int valueFields,
                                    List<String> rebuilt, List<String> findings,
                                    java.util.Set<String> listenerKeys) {
    public enum State { REJECTED, UNCHECKABLE, NOT_RUN, APPLIED, PARTIAL }

    public PropertyChangeOutcome {
        rebound = List.copyOf(rebound);
        rebuilt = List.copyOf(rebuilt);
        findings = List.copyOf(findings);
        listenerKeys = listenerKeys == null ? java.util.Set.of() : java.util.Set.copyOf(listenerKeys);
    }

    /** No message listener reads the changed keys, or none was looked for. */
    public PropertyChangeOutcome(State state, List<String> rebound, int valueFields,
                                 List<String> rebuilt, List<String> findings) {
        this(state, rebound, valueFields, rebuilt, findings, java.util.Set.of());
    }

    static PropertyChangeOutcome held(State state, List<String> findings) {
        return new PropertyChangeOutcome(state, List.of(), 0, List.of(), findings);
    }
}
