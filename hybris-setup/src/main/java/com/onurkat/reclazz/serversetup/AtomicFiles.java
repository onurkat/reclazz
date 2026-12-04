/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.serversetup;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashSet;
import java.util.Set;

/**
 * Replacing one of the user's files without ever leaving half of one.
 *
 * {@code Files.writeString} truncates the target and then writes into it, so
 * for a moment the file on disk is empty. These are somebody's SAP Commerce
 * properties and wrapper configs, and a truncated {@code wrapper.conf} is a
 * server that will not start. The content goes to a temporary file beside the
 * target and is moved onto it; the file keeps its own permissions.
 */
public final class AtomicFiles {
    private AtomicFiles() {}

    public static void write(Path target, String content) throws IOException {
        write(target, content, Set.of());
    }

    /**
     * @param permissionSources files whose common POSIX permissions a NEW target
     *     inherits (the files that supplied its options); an existing target keeps
     *     its own, and a new one without sources gets 644
     */
    public static void write(Path target, String content, Set<Path> permissionSources) throws IOException {
        Path directory = target.toAbsolutePath().getParent();
        if (directory == null) throw new IOException("no directory for " + target);
        Files.createDirectories(directory);
        Path temporary = Files.createTempFile(directory, "." + target.getFileName(), ".reclazz-tmp");
        try {
            Files.writeString(temporary, content);
            carryPermissions(target, temporary, permissionSources);
            moveOnto(temporary, target);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** Windows refuses a rename onto a file another handle has open; that handle is gone in moments. */
    private static void moveOnto(Path temporary, Path target) throws IOException {
        long deadline = System.nanoTime() + 2_000_000_000L;
        while (true) {
            try {
                try {
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (AccessDeniedException denied) {
                if (System.nanoTime() >= deadline) throw denied;
                try {
                    Thread.sleep(5);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw denied;
                }
            }
        }
    }

    private static void carryPermissions(Path target, Path temporary, Set<Path> sources) throws IOException {
        // A failure here is the install's failure, so it rolls back rather than leaving an owner-only file.
        if (!sources.isEmpty() && Files.notExists(target)
                && Files.getFileStore(temporary).supportsFileAttributeView(PosixFileAttributeView.class)) {
            Set<PosixFilePermission> common = null;
            for (Path source : sources) {
                Set<PosixFilePermission> own = new HashSet<>(Files.getPosixFilePermissions(source));
                if (common == null) common = own; else common.retainAll(own);
            }
            Files.setPosixFilePermissions(temporary, common);
            return;
        }
        try {
            Set<PosixFilePermission> permissions = Files.exists(target)
                    ? Files.getPosixFilePermissions(target)
                    : PosixFilePermissions.fromString("rw-r--r--");
            Files.setPosixFilePermissions(temporary, permissions);
        } catch (UnsupportedOperationException | IOException e) {
            // Nothing to carry, which is Windows.
        }
    }
}
