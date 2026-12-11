/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.ui;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything this session did that a restart would still change.
 *
 * Reclazz already says so at the moment it happens, once, in a log that keeps
 * moving. An hour later the developer is looking at a static field that reads
 * null and has no way to connect it to a line that scrolled past before lunch.
 * The two ways that ends are both bad: hours spent debugging something that was
 * announced, or a restart every time anything looks odd, which is the habit
 * this tool exists to break.
 *
 * So the notes are kept. Asked, Reclazz can say exactly what a restart would
 * fix, or that nothing would.
 */
public final class RestartLedger {

    /** Bounded: a long session must not turn its own warnings into a leak. */
    private static final int MAX_ENTRIES = 200;

    private static long lastInsertion; // guarded by entries
    private static final Map<String, Entry> entries =
            java.util.Collections.synchronizedMap(new LinkedHashMap<>(32, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, RestartLedger.Entry> eldest) {
                    return size() > MAX_ENTRIES;
                }
            });

    /**
     * Which running web application a concern belongs to, when reloading only
     * that application would apply it. Null when there is none.
     */
    private static volatile java.util.function.Function<String, String> scopes = subject -> null;

    private RestartLedger() {
    }

    public static void setScopeResolver(java.util.function.Function<String, String> resolver) {
        scopes = resolver == null ? subject -> null : resolver;
    }

    /** Reasons that a new class loader does not fix: other files still hold the old value until rebuilt. */
    private static boolean needsRebuild(String reason) {
        return reason.contains("inlined") || reason.contains("rebuil");
    }

    private static String scopeOf(String subject, String reason) {
        if (needsRebuild(reason)) return null;
        try {
            return scopes.apply(subject);
        } catch (RuntimeException | LinkageError unknown) {
            return null;
        }
    }

    private static void announce(String subject, String scope) {
        if (scope != null) StatusReporter.info(subject + ": reloading only the web application " + scope
                + " applies this in a few seconds without a restart (its sessions end). Ask for it with "
                + "reclazz_webapp_reload " + scope + ".");
    }

    /**
     * @param subject what it concerns: a class, a file, a bean
     * @param reason  what a restart would change, in the developer's terms
     */
    public static void note(String subject, String reason) {
        note(subject, reason, subject);
    }

    /**
     * The same, when the subject shown is shorter than what places it: a
     * Spring XML file is shown by name, and its full path says which web
     * application, if any, reading it again at startup would apply it.
     */
    public static void note(String subject, String reason, String locatedBy) {
        if (subject == null || reason == null) return;
        String key = subject + "\u0000" + reason;
        String scope = scopeOf(locatedBy == null ? subject : locatedBy, reason);
        boolean[] added = {false};
        entries.compute(key, (ignored, existing) -> {
            if (existing == null) { added[0] = true; return new Entry(++lastInsertion, subject, reason, Instant.now(), 1, scope, locatedBy); }
            // The same concern from two same-named files belongs to neither path alone.
            String place = existing.locatedBy == null || existing.locatedBy.equals(locatedBy) ? locatedBy : CONFLICTING;
            return new Entry(existing.insertion, subject, reason, existing.first, existing.count + 1, merged(existing.scope, scope), place);
        });
        if (added[0]) announce(subject, scope);
    }

    /**
     * A repeat while that application is reloading finds nothing running and
     * keeps what the first note found. The same concern from two applications
     * (two storefronts built from one template) belongs to neither alone.
     */
    static String merged(String before, String now) {
        if (now == null) return before;
        if (before == null || before.equals(now)) return now;
        return CONFLICTING;
    }

    /** Never a context path, so never cleared by a reload and never offered. */
    private static final String CONFLICTING = "\u0000several web applications";

    /** Record a concern once even if a busy endpoint encounters it on concurrent requests. */
    public static boolean noteOnce(String subject, String reason) {
        if (subject == null || reason == null) return false;
        String key = subject + "\u0000" + reason;
        synchronized (entries) {
            if (entries.containsKey(key)) return false;
        }
        String scope = scopeOf(subject, reason);
        synchronized (entries) {
            if (entries.containsKey(key)) return false;
            entries.put(key, new Entry(++lastInsertion, subject, reason, Instant.now(), 1, scope, subject));
        }
        announce(subject, scope);
        return true;
    }

    /**
     * After that web application was reloaded and is running again: its
     * concerns are applied. Returns how many were cleared.
     */
    public static int resolveScope(String scope) {
        return resolveScope(scope, Instant.MAX);
    }

    /** Only concerns first noted before the reload was requested: a later one may not be in what was reloaded. */
    public static int resolveScope(String scope, Instant requested) {
        if (scope == null || requested == null) return 0;
        synchronized (entries) {
            int before = entries.size();
            entries.values().removeIf(entry -> scope.equals(entry.scope) && !entry.first.isAfter(requested));
            return before - entries.size();
        }
    }

    /** Resolve only this concern after a verified recovery; other reasons remain visible. */
    public static void resolve(String subject, String reason) {
        if (subject == null || reason == null) return;
        entries.remove(subject + "\u0000" + reason);
    }

    /**
     * Resolves every concern placed by {@code locatedBy} (a file's full path, so two files with the
     * same name stay apart) whose reason passes the filter; returns how many.
     */
    public static int resolveWhere(String locatedBy, java.util.function.Predicate<String> reason) {
        if (locatedBy == null || reason == null) return 0;
        synchronized (entries) {
            int before = entries.size();
            entries.values().removeIf(entry -> locatedBy.equals(entry.locatedBy) && reason.test(entry.reason));
            return before - entries.size();
        }
    }

    /** Current exact reasons for one owner, so a verified repair can resolve only its own notes. */
    public static List<String> reasonsFor(String subject) {
        if(subject==null)return List.of();
        synchronized(entries){return entries.values().stream().filter(e->e.subject.equals(subject)).map(Entry::reason).toList();}
    }

    /** Cleared when the JVM this ledger describes is gone. */
    public static void clear() {
        entries.clear();
    }

    public static int size() {
        return entries.size();
    }

    /** One line per entry, newest concern first, ready to print. */
    public static List<String> digest() {
        List<Entry> snapshot;
        synchronized (entries) {
            snapshot = new ArrayList<>(entries.values());
        }

        List<String> report = new ArrayList<>();
        if (snapshot.isEmpty()) {
            report.add("Nothing from this session needs a restart.");
            return report;
        }

        report.add(snapshot.size() == 1
                ? "One thing from this session needs a restart:"
                : snapshot.size() + " things from this session need a restart:");

        snapshot.sort((a, b) -> b.first.compareTo(a.first));
        for (Entry entry : snapshot) {
            report.add("  " + entry.subject + ": " + entry.reason
                    + " (" + ago(entry.first)
                    + (entry.count > 1 ? ", " + entry.count + " times" : "") + ")");
        }
        Map<String, Integer> byScope = new java.util.TreeMap<>();
        for (Entry entry : snapshot) if (entry.scope != null && !CONFLICTING.equals(entry.scope)) byScope.merge(entry.scope, 1, Integer::sum);
        for (Map.Entry<String, Integer> scoped : byScope.entrySet()) {
            int n = scoped.getValue();
            report.add("Reloading only the web application " + scoped.getKey() + " applies "
                    + (n == snapshot.size() ? (n == 1 ? "it" : "all of them") : n + " of them")
                    + " in a few seconds without a restart (its sessions end): reclazz_webapp_reload "
                    + scoped.getKey() + ".");
        }
        report.add("Everything else you changed is already live.");
        return report;
    }

    private static String ago(Instant when) {
        long seconds = Duration.between(when, Instant.now()).getSeconds();
        if (seconds < 90) return "just now";
        if (seconds < 5400) return (seconds / 60) + " min ago";
        return (seconds / 3600) + "h ago";
    }

    static long lastInsertion() {
        synchronized (entries) { return lastInsertion; }
    }

    static int pendingInsertions(java.util.function.LongPredicate selected) {
        synchronized (entries) {
            return (int) entries.values().stream().filter(entry -> selected.test(entry.insertion)).count();
        }
    }

    private record Entry(long insertion, String subject, String reason, Instant first, int count, String scope, String locatedBy) {}
}
