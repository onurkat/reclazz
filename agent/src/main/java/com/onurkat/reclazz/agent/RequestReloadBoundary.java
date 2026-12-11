/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.agent;

import com.onurkat.reclazz.bootstrap.RequestGate;
import com.onurkat.reclazz.ui.StatusReporter;

/** Keeps the work on the reload queue while a long request prevents its application. */
final class RequestReloadBoundary {
    private RequestReloadBoundary() { }

    static void run(Runnable work) {
        run(RequestGate.global(), work);
    }

    static void run(RequestGate gate, Runnable work) {
        try {
            runInterruptibly(gate, work);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Reload refused because the reloadBoundary=request wait was interrupted.", e);
        }
    }

    // Property callers leave their result at NOT_RUN until the work executes.
    static void runPropertyChange(Runnable work) {
        try {
            runInterruptibly(RequestGate.global(), work);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            StatusReporter.info("Property reload interrupted while waiting for requests. Changes remain pending.");
        }
    }

    private static void runInterruptibly(RequestGate gate, Runnable work) throws InterruptedException {
        boolean announced = false;
        while (!gate.tryBeginReload(RequestGate.DRAIN_MILLIS)) {
            if (!announced) {
                StatusReporter.info("Request boundary deferred: " + gate.waitingFor()
                        + ". New requests are admitted; the queued edit will retry at an idle boundary.");
                announced = true;
            }
            gate.awaitIdle();
        }
        try {
            work.run();
        } finally {
            gate.endReload();
        }
    }
}
