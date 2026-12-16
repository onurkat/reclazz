/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.junit.jupiter.api.Assertions.*;

class PrivatePortFileGuardTest {
    @TempDir Path dir;

    @Test
    void aResolvablePosixAccountDoesNotConsultTheTemporaryFile() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(dir).supportsFileAttributeView("posix"));
        var expected = Files.getOwner(dir);
        assertEquals(expected, PrivatePortFile.posixOwner(dir.resolve("not-created"), expected.getName()));
    }

    @Test
    void aGuardLeftByAKilledJvmDoesNotBlockTheNextPublication() throws Exception {
        Path port = dir.resolve("agent.port");
        Path guard = dir.resolve(".agent.port.publishing");
        Files.createDirectory(guard);
        Files.setLastModifiedTime(guard, FileTime.fromMillis(System.currentTimeMillis() - PrivatePortFile.STALE_GUARD_MILLIS - 5_000));

        PrivatePortFile.publish(port, 4242, "secret");

        assertTrue(Files.readString(port).startsWith("4242\n"));
        assertFalse(Files.exists(guard), "the guard is released after publishing");
    }

    @Test
    void aGuardHeldByAPublicationInProgressIsRespected() throws Exception {
        Path port = dir.resolve("agent.port");
        Path guard = dir.resolve(".agent.port.publishing");
        Files.createDirectory(guard);

        assertThrows(FileAlreadyExistsException.class, () -> PrivatePortFile.publish(port, 4242, "secret"));
        assertTrue(Files.exists(guard), "a live publication keeps its guard");
        assertFalse(Files.exists(port));
    }

    @Test
    void aSymbolicLinkNamedLikeTheGuardIsNeverRemoved() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse(System.getProperty("os.name").toLowerCase().contains("win"));
        Path port = dir.resolve("agent.port");
        Path target = Files.createDirectory(dir.resolve("elsewhere"));
        Path guard = Files.createSymbolicLink(dir.resolve(".agent.port.publishing"), target);

        assertThrows(FileAlreadyExistsException.class, () -> PrivatePortFile.publish(port, 4242, "secret"));
        assertTrue(Files.isSymbolicLink(guard));
        assertTrue(Files.isDirectory(target));
    }

    @Test
    void onlyOneOfTwoClaimsOfTheSameStaleGuardWins() throws Exception {
        Path guard = dir.resolve(".agent.port.publishing");
        Files.createDirectory(guard);
        Files.setLastModifiedTime(guard, FileTime.fromMillis(System.currentTimeMillis() - PrivatePortFile.STALE_GUARD_MILLIS - 5_000));

        PrivatePortFile.claim(guard);
        assertThrows(FileAlreadyExistsException.class, () -> PrivatePortFile.claim(guard),
                "the fresh guard the first claim created is not taken over again");
    }
}
