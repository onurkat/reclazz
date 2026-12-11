/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** When the metaspace warning is worth interrupting for, and when it is noise. */
class MetaspaceWatchTest {

    /** Divides by 100 exactly, so the percentages in the tests are the percentages. */
    private static final long CAP = 100L * 1024 * 1024;

    @Test
    void saysNothingWhenMetaspaceIsUncapped() {
        // The default outside a container: growth is bounded by the machine
        // and there is no ceiling to warn about approaching.
        assertEquals(0, MetaspaceWatch.thresholdCrossed(percent(99), -1, 0));
        assertEquals(0, MetaspaceWatch.thresholdCrossed(percent(99), 0, 0));
    }

    @Test
    void saysNothingWithRoomLeft() {
        assertEquals(0, MetaspaceWatch.thresholdCrossed(percent(50), CAP, 0));
        assertEquals(0, MetaspaceWatch.thresholdCrossed(percent(84), CAP, 0));
    }

    @Test
    void warnsOnceAtEachThreshold() {
        assertEquals(85, MetaspaceWatch.thresholdCrossed(percent(85), CAP, 0));
        assertEquals(0, MetaspaceWatch.thresholdCrossed(percent(90), CAP, 85),
                "the same threshold twice is nagging, not information");
        assertEquals(95, MetaspaceWatch.thresholdCrossed(percent(96), CAP, 85));
        assertEquals(0, MetaspaceWatch.thresholdCrossed(percent(99), CAP, 95));
    }

    @Test
    void aSessionThatStartsAboveBothReportsTheHigherOne() {
        assertEquals(95, MetaspaceWatch.thresholdCrossed(percent(97), CAP, 0));
    }

    @Test
    void aPoolThatSaysNothingProducesNoClaim() {
        assertEquals(0, MetaspaceWatch.thresholdCrossed(0, CAP, 0));
    }

    /**
     * The entry point the reloader calls, on whatever JVM the tests run on.
     * It has to count and it has to not throw: a reload must never fail over
     * a memory pool that will not answer.
     */
    @Test
    void countingAReloadNeverThrows() {
        int before = MetaspaceWatch.reloadCount();
        MetaspaceWatch.afterReload();
        assertEquals(before + 1, MetaspaceWatch.reloadCount());
    }

    private static long percent(int p) {
        return CAP / 100 * p;
    }

    @Test
    void queueReportsCrossedThresholdOnceAcrossTwoCompletedBatches() {
        var fixture = new ReloadBuildTest.Fixture();
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        fixture.queue.metaspace = new MetaspaceWatch(() -> {
            checks.incrementAndGet();
            return new java.lang.management.MemoryUsage(0, 90, 100, 100);
        });
        var warnings = new java.util.ArrayList<String>();
        com.onurkat.reclazz.ui.StatusReporter.StatusListener listener = (level, msg) -> {
            if (level.equals("WARN") && msg.contains("Metaspace is 85% full")) warnings.add(msg);
        };
        com.onurkat.reclazz.ui.StatusReporter.addListener(listener);
        try {
            fixture.write("A", 1);
            fixture.write("B", 2);
            fixture.run();
            fixture.write("C", 3);
            fixture.run();
            assertEquals(3, fixture.applied.size());
            assertEquals(2, checks.get());
            assertEquals(1, warnings.size());
        } finally {
            com.onurkat.reclazz.ui.StatusReporter.removeListener(listener);
            com.onurkat.reclazz.ui.RestartLedger.resolve("this session",
                    "metaspace is 85% full after 1 reloads, and the JVM does not return what redefining a class costs");
        }
    }
}
