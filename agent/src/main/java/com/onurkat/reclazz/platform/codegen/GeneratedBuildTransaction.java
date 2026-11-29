/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.platform.codegen;

import java.io.IOException;
import java.util.List;
import java.util.function.BooleanSupplier;

public final class GeneratedBuildTransaction {
    public record Candidate(List<GeneratedPublication.Change> outputs, int classes) { }
    public record Result(boolean success, int fastClasses, String fullReason, List<String> removedTypes,
                         List<String> removedProperties) {
        public Result(boolean success, int fastClasses, String fullReason) {
            this(success, fastClasses, fullReason, List.of(), List.of());
        }
    }

    @FunctionalInterface
    public interface Stage {
        Candidate prepare() throws IOException;
    }

    /** Both paths run synchronously while the reloader holds the watcher admission. */
    public static Result run(java.nio.file.Path platform, Stage stage, BooleanSupplier full) throws IOException {
        return run(GeneratedPublication.installation(platform), stage, full);
    }

    /** Takes the same installation writer lease as native builds and generated publication. */
    public static <T> T inspect(java.nio.file.Path platform, java.util.concurrent.Callable<T> capture) throws Exception {
        var publication = GeneratedPublication.installation(platform);
        try (var lease = publication.acquire()) {
            if (!java.nio.file.Files.notExists(platform.resolve(".reclazz-codegen/pending")))
                throw new IOException("Generated publication recovery pending");
            return capture.call();
        }
    }

    static Result run(GeneratedPublication publication, Stage stage, BooleanSupplier full) throws IOException {
        try (var lease = publication.acquire()) {
            publication.recover();
            try {
                Candidate generated = stage.prepare();
                publication.publish(generated.outputs());
                return new Result(true, generated.classes(), null);
            } catch (IOException | RuntimeException recoverable) {
                // Also handles a failure after the journal was installed but before publish() entered its loop.
                // A damaged or concurrently modified generation makes recover() throw, preserving the journal.
                publication.recover();
                String reason = recoverable.getMessage();
                if (reason == null || reason.isBlank()) reason = recoverable.getClass().getName();
                return new Result(full.getAsBoolean(), 0, reason);
            }
        }
    }
}
