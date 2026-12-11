/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.agent;

import org.junit.jupiter.api.Test;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * One reload batch at a time, which everything downstream is written for.
 *
 * <p>A reload does not only redefine a class. It clears and refills state
 * shared across the whole application: injection metadata, mapping registries,
 * the validator's constraint caches, the security metadata, the AOP advisor
 * cache. Every one of those reloaders is written as though it were the only
 * thing running, because it is, and the only reason it is, is that the reload
 * executor has one thread.
 *
 * <p>That makes the thread count load-bearing while looking like a resource
 * decision, which is the kind of thing a later change makes in passing. Turning
 * it into a pool would not fail here, or in the integration suite, or on the
 * first hundred reloads; it would show up as a mapping registry that lost an
 * entry on a save that touched two controllers at once.
 */
class ReloadsAreSerialisedTest {

    @Test
    void theReloadExecutorHasOneThread() throws InterruptedException {
        var queue = ReloadQueue.start(event -> { }, new ReloadQueue.Bracket() {
            public void begin() { }
            public void end() { }
        });
        var firstStarted = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var secondFinished = new CountDownLatch(1);
        var firstWorker = new AtomicReference<Thread>();
        var secondWorker = new AtomicReference<Thread>();
        try {
            queue.submit("first", () -> {
                firstWorker.set(Thread.currentThread());
                firstStarted.countDown();
                try { releaseFirst.await(); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            });
            assertTrue(firstStarted.await(3, TimeUnit.SECONDS));
            queue.submit("second", () -> {
                secondWorker.set(Thread.currentThread());
                secondFinished.countDown();
            });
            assertEquals(1, queue.queuedTaskCount(), "second task must remain queued while the first holds the worker");
            releaseFirst.countDown();
            assertTrue(secondFinished.await(3, TimeUnit.SECONDS));
            assertSame(firstWorker.get(), secondWorker.get());
        } finally {
            releaseFirst.countDown();
            queue.shutdown();
        }
    }
}
