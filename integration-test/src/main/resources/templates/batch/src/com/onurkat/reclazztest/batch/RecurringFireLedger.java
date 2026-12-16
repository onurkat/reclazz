package com.onurkat.reclazztest.batch;

import java.util.*;
import java.util.concurrent.*;

public final class RecurringFireLedger {
    private static final Map<String, RecurringFireLedger> runs = new ConcurrentHashMap<>();
    private final List<Fire> fires = new ArrayList<>();
    private int heldOrdinal;
    public static RecurringFireLedger open(String code) {
        var ledger = new RecurringFireLedger();
        if (runs.putIfAbsent(code, ledger) != null) throw new IllegalStateException("Scope already active");
        return ledger;
    }
    public static RecurringFireLedger forCode(String code) { return Objects.requireNonNull(runs.get(code)); }
    public static void releaseIfPresent(String code) {
        var ledger = runs.get(code);
        if (ledger != null) ledger.release();
    }
    public static void clear(String code) { runs.remove(code); }
    public synchronized void hold(int ordinal) {
        if (ordinal != fires.size()+1) throw new IllegalStateException("Next invocation already started");
        heldOrdinal = ordinal;
    }
    public synchronized void release() { fires.forEach(f -> f.latch.countDown()); heldOrdinal = 0; }
    public synchronized List<Map<String,Object>> view() { return fires.stream().map(Fire::view).toList(); }
    public synchronized Fire start(String body) {
        int ordinal = fires.size()+1;
        var fire = new Fire(ordinal, body, ordinal == heldOrdinal);
        fires.add(fire);
        return fire;
    }
    public static final class Fire {
        private final int ordinal;
        private final String entry, thread = Thread.currentThread().getName();
        private final long start = System.currentTimeMillis();
        private final CountDownLatch latch;
        private long finish;
        private String exit = "";
        Fire(int ordinal, String entry, boolean hold) {
            this.ordinal=ordinal;this.entry=entry;this.latch=new CountDownLatch(hold ? 1 : 0);
        }
        public void awaitRelease() {
            try {
                if (!latch.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("Timed out at owned gate");
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
        }
        public synchronized void finish(String version) { exit=version;finish=System.currentTimeMillis(); }
        synchronized Map<String,Object> view() {
            return Map.of("n",ordinal,"entry",entry,"exit",exit,"start",start,"finish",finish,"thread",thread);
        }
    }
}
