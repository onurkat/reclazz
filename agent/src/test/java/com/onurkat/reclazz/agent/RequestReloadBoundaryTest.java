/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.agent;

import com.onurkat.reclazz.bootstrap.RequestGate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.onurkat.reclazz.watcher.ChangeEvent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class RequestReloadBoundaryTest {
    @TempDir Path directory;

    @Test
    void failedHookRefusesGeneratedOutputAndFreesQueue() throws Exception {
        RequestGate gate = new RequestGate();
        gate.unavailable("synthetic hook failure");
        assertRefused(work -> RequestReloadBoundary.run(gate, work), "synthetic hook failure");
    }

    @Test
    void missingHookRefusesGeneratedOutputAndFreesQueue() throws Exception {
        RequestGate gate = new RequestGate();
        assertRefused(work -> RequestReloadBoundary.run(gate, work), "has not loaded");
    }

    @Test
    void interruptedWaitRefusesGeneratedOutputAndFreesQueue() throws Exception {
        RequestGate gate = new RequestGate();
        gate.installed();
        gate.enter();
        try {
            assertRefused(work -> {
                Thread.currentThread().interrupt();
                RequestReloadBoundary.run(gate, work);
            }, "interrupted");
        } finally {
            gate.exit();
        }
    }

    private void assertRefused(Consumer<Runnable> boundary, String reason) throws Exception {
        AtomicBoolean applied = new AtomicBoolean();
        ReloadQueue queue = ReloadQueue.start(event -> applied.set(true), new ReloadQueue.Bracket() {
            public void begin() { }
            public void end() { }
        }, boundary);
        try {
            Path output = Files.write(directory.resolve("Example.class"), new byte[] {1});
            var hold = queue.holdGeneratedClasses(List.of(directory), () ->
                    queue.enqueueClassFile(new ChangeEvent(output, ChangeEvent.Type.MODIFIED, "demo", "classes")));
            var result = hold.compiled(() -> {}).toCompletableFuture();
            CountDownLatch following = new CountDownLatch(1);
            queue.submit("following edit", following::countDown);
            var failure = assertThrows(ExecutionException.class, () -> result.get(3, TimeUnit.SECONDS));
            String message = failure.getCause().getMessage();
            assertTrue(message.contains(reason), message);
            assertTrue(message.contains("reloadBoundary=request"), message);
            assertTrue(following.await(2, TimeUnit.SECONDS));
            assertFalse(applied.get());
        } finally {
            queue.shutdown();
        }
    }

    @Test
    void failedWorkAlwaysReopensAdmission() throws Exception {
        RequestGate.global().installed();
        Error original = new AssertionError("failed batch");
        assertSame(original, assertThrows(Error.class,
                () -> RequestReloadBoundary.run(() -> { throw original; })));
        assertTrue(RequestGate.global().tryBeginReload(10));
        RequestGate.global().endReload();
    }
}
