/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.watcher;

import com.onurkat.reclazz.config.AgentConfig;
import com.onurkat.reclazz.platform.NoopPlatformContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A second save of a file shortly after its previous change was dispatched. Delivery is
 * synchronous, so a reload that finds nothing to do (a late duplicate event of the earlier
 * write) can return in well under 100ms; the next save of the same file, found by the scan
 * as due at once, then fell inside the duplicate-suppression window and was dropped. Nothing
 * reloaded it, so the server kept the earlier content with no message.
 */
class RapidResaveDispatchTest {
    @TempDir Path tempDir;
    private FileWatcher watcher;
    private final List<ChangeEvent> dispatched = new CopyOnWriteArrayList<>();

    @BeforeEach void setUp() throws Exception {
        watcher = new FileWatcher(new NoopPlatformContext(), AgentConfig.parse(null));
        watcher.onFileChange(dispatched::add);
    }

    @AfterEach void stop() { if (watcher != null) watcher.stopWatching(); }

    private FileWatcher.PendingEvent eventFor(Path file) {
        return new FileWatcher.PendingEvent(System.currentTimeMillis(), file, ChangeEvent.Type.MODIFIED, "m", "spring-xml");
    }

    /** Place the previous dispatch at a known distance without sleeping. */
    @SuppressWarnings("unchecked")
    private void dispatchedMillisAgo(Path file, long elapsed) throws Exception {
        var field = FileWatcher.class.getDeclaredField("lastModifiedMap");
        field.setAccessible(true);
        ((java.util.Map<Path, Long>) field.get(watcher)).put(file, System.currentTimeMillis() - elapsed);
    }

    private void write(Path file, String text, long mtime) throws Exception {
        Files.writeString(file, text);
        Files.setLastModifiedTime(file, FileTime.fromMillis(mtime));
    }

    @Test void aNewWriteRightAfterADispatchIsStillDispatched() throws Exception {
        Path xml = tempDir.resolve("probe-spring.xml");
        long t = System.currentTimeMillis() - 60_000;
        write(xml, "<beans><!-- v2 --></beans>", t);
        watcher.dispatchEvent(eventFor(xml));
        assertEquals(1, dispatched.size());

        // The next save lands within 100ms of that dispatch.
        write(xml, "<beans><!-- v3 --></beans>", t + 1_000);
        dispatchedMillisAgo(xml, 0);
        watcher.dispatchEvent(eventFor(xml));
        assertEquals(2, dispatched.size(), "a changed file must reach the reloader even right after a dispatch");
    }

    @Test void aDuplicateEventOfTheSameWriteIsStillSuppressed() throws Exception {
        Path xml = tempDir.resolve("probe-spring.xml");
        write(xml, "<beans><!-- v2 --></beans>", System.currentTimeMillis() - 60_000);
        watcher.dispatchEvent(eventFor(xml));
        dispatchedMillisAgo(xml, 0);
        watcher.dispatchEvent(eventFor(xml));
        assertEquals(1, dispatched.size(), "a second event for the same write within 100ms is a duplicate");
    }
    @Test void hotScanAndLateJdkNotificationDeliverOneXmlVersion() throws Exception {
        Path xml = tempDir.resolve("probe-spring.xml");
        write(xml, "<beans/>", 123456);
        watcher.dispatchEvent(eventFor(xml));
        dispatchedMillisAgo(xml, 1800);
        watcher.dispatchEvent(eventFor(xml));
        assertEquals(1, dispatched.size());
    }

    @Test void differentBytesAtTheSameMtimeReachTheHandler() throws Exception {
        Path xml = tempDir.resolve("probe-spring.xml");
        write(xml, "<beans><!-- A --></beans>", 123456);
        watcher.dispatchEvent(eventFor(xml));
        write(xml, "<beans><!-- B --></beans>", 123456);
        dispatchedMillisAgo(xml, 0);
        watcher.dispatchEvent(eventFor(xml));
        assertEquals(2, dispatched.size());
    }

    @Test void identicalBytesAtANewerMtimeAcknowledgeOneMoreSave() throws Exception {
        Path xml = tempDir.resolve("probe-spring.xml");
        write(xml, "<beans/>", 123456);
        watcher.dispatchEvent(eventFor(xml));
        write(xml, "<beans/>", 125456);
        watcher.dispatchEvent(eventFor(xml));
        dispatchedMillisAgo(xml, 1800);
        watcher.dispatchEvent(eventFor(xml));
        assertEquals(2, dispatched.size());
    }

    @Test void deletingAndRecreatingTheSameXmlVersionIsDelivered() throws Exception {
        Path xml = tempDir.resolve("probe-spring.xml");
        write(xml, "<beans/>", 123456);
        watcher.dispatchEvent(eventFor(xml));
        Files.delete(xml);
        watcher.dispatchEvent(new FileWatcher.PendingEvent(System.currentTimeMillis(), xml,
                ChangeEvent.Type.DELETED, "m", "spring-xml"));
        write(xml, "<beans/>", 123456);
        watcher.dispatchEvent(new FileWatcher.PendingEvent(System.currentTimeMillis(), xml,
                ChangeEvent.Type.CREATED, "m", "spring-xml"));
        assertEquals(List.of(ChangeEvent.Type.MODIFIED, ChangeEvent.Type.DELETED, ChangeEvent.Type.CREATED),
                dispatched.stream().map(ChangeEvent::getType).toList());
    }

    @Test void firstXmlSaveAfterInventoryBaselineIsDelivered() throws Exception {
        Path xml = tempDir.resolve("probe-spring.xml");
        long stamp = System.currentTimeMillis() - 60_000;
        write(xml, "<beans/>", stamp);
        watcher.registerRecursive(tempDir, "m", "resources");
        var pending = new java.util.LinkedHashMap<Path, FileWatcher.PendingEvent>();
        watcher.scanWatchedDirectories(pending, 0);
        assertTrue(pending.isEmpty());
        write(xml, "<beans><!-- first edit --></beans>", stamp);
        watcher.dispatchEvent(eventFor(xml));
        dispatchedMillisAgo(xml, 1800);
        watcher.dispatchEvent(eventFor(xml));
        assertEquals(1, dispatched.size(), "inventory is not a dispatched save");
    }

}
