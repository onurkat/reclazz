/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.agent;

import com.onurkat.reclazz.config.AgentConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class SapStartupWatchdogLimitsTest {
    @TempDir Path work;

    @Test void configurationAndScope() {
        AgentConfig defaults = AgentConfig.parse("");
        assertEquals(180, defaults.getStartupDumpSec());
        assertEquals(180, AgentConfig.parse("startupDumpSec=invalid").getStartupDumpSec());
        assertEquals(7, AgentConfig.parse("startupDumpSec=7").getStartupDumpSec());
        assertTrue(SapStartupWatchdog.enabled(true, true, defaults));
        assertFalse(SapStartupWatchdog.enabled(true, false, defaults));
        assertFalse(SapStartupWatchdog.enabled(false, true, defaults));
        for (String option : new String[]{"startupDelaySec=0", "startupDumpSec=0", "startupDumpSec=-1"})
            assertFalse(SapStartupWatchdog.enabled(true, true, AgentConfig.parse(option)), option);
    }

    @Test void oversizedDumpStopsWithinFourMebibytes() {
        ThreadInfo sample = ManagementFactory.getThreadMXBean()
                .getThreadInfo(Thread.currentThread().getId(), Integer.MAX_VALUE);
        ThreadInfo[] many = new ThreadInfo[20000];
        Arrays.fill(many, sample);
        byte[] dump = SapStartupWatchdog.render("watcher=starting", many);
        assertTrue(dump.length <= 4 * 1024 * 1024);
        String text = new String(dump, StandardCharsets.UTF_8);
        assertTrue(text.startsWith("SAP startup: watcher=starting"));
        assertTrue(text.endsWith("[startup dump truncated]\n"));
    }

    @Test void retainsEightNewestDumpsWithPrivateDirectory() throws Exception {
        Path dir = work.resolve("startup-dumps");
        Files.createDirectory(dir);
        Path unrelated = Files.writeString(dir.resolve("startup-notes-1.txt"), "retain");
        for (int i = 1; i <= 9; i++) {
            Path path = SapStartupWatchdog.write(dir, 1000 + i, 1, new byte[]{1});
            Files.setLastModifiedTime(path, FileTime.fromMillis(1000L * i));
        }
        assertFalse(Files.exists(dir.resolve("startup-1001-1.txt")));
        assertEquals("retain", Files.readString(unrelated));
        try (var files = Files.list(dir)) {
            assertEquals(8, files.filter(p -> !p.equals(unrelated)).count());
        }
        if (dir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)));
        }
    }

    @Test void watchdogFirstCreatesIgnoreOnlyInTheAgentWorkDir() throws Exception {
        Path explicit = work.resolve("custom-endpoints/agent.port");
        var published = PrivatePortFile.publish(explicit, 34567, "fixture");
        try {
            Path root = work.resolve(".reclazz");
            SapStartupWatchdog.write(root.resolve("startup-dumps"), 1, 1, new byte[]{1});
            assertEquals("*", Files.readString(root.resolve(".gitignore")).trim());
            Files.writeString(root.resolve(".gitignore"), "# owner rules\n");
            SapStartupWatchdog.write(root.resolve("startup-dumps"), 1, 2, new byte[]{2});
            assertEquals("# owner rules\n", Files.readString(root.resolve(".gitignore")));
            assertFalse(Files.exists(explicit.getParent().resolve(".gitignore")));
        } finally {
            published.removeIfCurrent();
        }
    }
}
