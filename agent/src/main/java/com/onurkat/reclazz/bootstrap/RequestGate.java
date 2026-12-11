/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.bootstrap;

/** Admission for MVC dispatches, supported async lifetimes and the reload thread. */
public final class RequestGate {
    public static final long DRAIN_MILLIS = 1000;
    private static final RequestGate GLOBAL = new RequestGate();
    private final ThreadLocal<Integer> depth = new ThreadLocal<>();
    private int active;
    private boolean closed;
    private boolean installed;
    private String failure;
    private Thread writer;

    public static RequestGate global() { return GLOBAL; }

    public synchronized void installed() {
        installed = true;
        notifyAll();
    }

    /** A failed hook must never silently turn the requested protection off. */
    public synchronized void unavailable(String reason) {
        failure = reason;
        notifyAll();
    }

    public void enter() { enter(null); }

    Lease lease() { return new Lease(); }

    final class Lease implements AutoCloseable {
        private boolean held, complete;
        private RequestGate owner() { return RequestGate.this; }
        void start() {
            synchronized (RequestGate.this) {
                if (depth.get() == null) throw new IllegalStateException("Async request was not admitted");
                if (complete) throw new IllegalStateException("Async request already completed");
                if (!held) { held = true; active++; }
            }
        }
        boolean held() { synchronized (RequestGate.this) { return held; } }
        @Override public void close() {
            synchronized (RequestGate.this) {
                complete = true;
                if (held) { held = false; active--; RequestGate.this.notifyAll(); }
            }
        }
    }

    void enter(Lease continuation) {
        if (continuation != null && continuation.owner() != this)
            throw new IllegalArgumentException("Foreign request lease");
        Integer nested = depth.get();
        if (nested != null) {
            depth.set(nested + 1);
            return;
        }
        boolean interrupted = false;
        synchronized (this) {
            // A forward/include from an existing request must not wait for the
            // writer that is waiting for that very request to return.
            while (closed && writer != Thread.currentThread()
                    && !(writer == null && continuation != null && continuation.held)) {
                try { wait(); }
                catch (InterruptedException e) { interrupted = true; }
            }
            active++;
            depth.set(1);
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    public void exit() {
        Integer nested = depth.get();
        if (nested == null) throw new IllegalStateException("Unbalanced request boundary");
        if (nested > 1) {
            depth.set(nested - 1);
            return;
        }
        depth.remove();
        synchronized (this) {
            active--;
            notifyAll();
        }
    }

    /** Close admission for at most timeoutMillis while existing requests drain. */
    public synchronized boolean tryBeginReload(long timeoutMillis) throws InterruptedException {
        if (depth.get() != null || closed) throw new IllegalStateException("Reload boundary already held");
        if (!installed || failure != null) return false;
        long remaining = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        long start = System.nanoTime();
        closed = true;
        try {
            while (active != 0) {
                if (failure != null) return false;
                if (remaining <= 0) return false;
                java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(this, remaining);
                remaining = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
                        - (System.nanoTime() - start);
            }
            if (failure != null) return false;
            writer = Thread.currentThread();
            return true;
        } finally {
            if (writer == null) {
                closed = false;
                notifyAll();
            }
        }
    }

    /** After a timeout, let traffic through until a natural idle boundary exists. */
    public synchronized void awaitIdle() throws InterruptedException {
        // DispatcherServlet may load after premain. Give an edit one drain window for
        // installation. An installed hook still waits for every admitted request.
        long start = System.nanoTime();
        while (!installed && failure == null) {
            long remaining = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(DRAIN_MILLIS)
                    - (System.nanoTime() - start);
            if (remaining <= 0) break;
            java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        while (installed && failure == null && active != 0) wait();
        if (!installed || failure != null) {
            throw new IllegalStateException("Reload refused: " + waitingFor()
                    + ". Fix the Spring MVC hook or remove reloadBoundary=request and restart.");
        }
    }

    public synchronized void endReload() {
        if (writer != Thread.currentThread()) throw new IllegalStateException("Not the reload owner");
        writer = null;
        closed = false;
        notifyAll();
    }

    public synchronized String waitingFor() {
        if (failure != null) return failure;
        if (!installed) return "Spring MVC request hook has not loaded";
        return active + " active MVC dispatches, async requests or workers";
    }
}
