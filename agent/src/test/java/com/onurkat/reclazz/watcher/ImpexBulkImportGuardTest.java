/* Copyright 2026 Onur Kat; SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.watcher;

import com.onurkat.reclazz.config.AgentConfig;
import com.onurkat.reclazz.platform.NoopPlatformContext;
import com.onurkat.reclazz.ui.StatusReporter;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * With autoImpex on, an ImpEx is imported only when a save changed its bytes. A touch, a rewrite
 * with the same bytes, a folder that comes back (git checkout, stash, move), an overflow rescan or
 * more than three ImpEx files changing together runs no rows. Every case goes through
 * {@link FileWatcher#admit}, the step the poll loop delivers through.
 */
class ImpexBulkImportGuardTest {
    @TempDir Path root;
    FileWatcher watcher;
    final List<String> warnings = new ArrayList<>(), infos = new ArrayList<>();
    final StatusReporter.StatusListener listener = (level, text) -> {
        if (level.equals("WARN")) warnings.add(text);
        if (level.equals("INFO")) infos.add(text);
    };
    long clock = 1_000_000;

    @BeforeEach void open() throws Exception { ImpexBaselines.clearForTests(); start("autoImpex=true"); StatusReporter.addListener(listener); }
    @AfterEach void close() { watcher.stopWatching(); StatusReporter.removeListener(listener); ImpexBaselines.clearForTests(); }
    private void start(String args) throws Exception { watcher = new FileWatcher(new NoopPlatformContext(), AgentConfig.parse(args)); }

    private Path impex(String name, String code) throws Exception {
        Path file = root.resolve(name); Files.createDirectories(file.getParent());
        Files.writeString(file, "INSERT_UPDATE Title;code[unique=true]\n;" + code + "\n");
        return file;
    }
    private FileWatcher.PendingEvent saved(Path file, ChangeEvent.Type type) {
        return new FileWatcher.PendingEvent(System.currentTimeMillis(), file, type, "example", "resources");
    }
    /** One poll pass with these events, then enough quiet for ImpEx saves to settle. */
    private List<Path> pass(Collection<FileWatcher.PendingEvent> pending) throws Exception {
        var due = new ArrayList<ChangeEvent>();
        for (var p : pending) { var e = watcher.eventFor(p); if (e != null) due.add(e); }
        var now = new ArrayList<>(watcher.admit(due, clock));
        clock += FileWatcher.IMPEX_SETTLE_MS;
        now.addAll(watcher.admit(List.of(), clock));
        clock += 1;
        Thread.sleep(120); // past the watcher's 100 ms same-write window
        return now.stream().map(ChangeEvent::getPath).toList();
    }
    private void bump(Path file) throws Exception {
        Files.setLastModifiedTime(file, FileTime.fromMillis(Files.getLastModifiedTime(file).toMillis() + 5000));
    }
    private void baseline() { watcher.baselineImpexFiles(root); }
    @SuppressWarnings("unchecked")
    private Map<Path, Long> newDirectories() throws Exception {
        var field = FileWatcher.class.getDeclaredField("newDirectories"); field.setAccessible(true);
        return (Map<Path, Long>) field.get(watcher);
    }

    @Test void aTouchWithTheSameBytesIsNotImportedAndAnEditIs() throws Exception {
        Path file = impex("impex/data.impex", "one"); baseline();
        bump(file);
        assertEquals(List.of(), pass(List.of(saved(file, ChangeEvent.Type.MODIFIED))), "same bytes, new timestamp");
        assertTrue(infos.stream().anyMatch(i -> i.startsWith("1 ImpEx file saved with the bytes") && i.contains("data.impex")), infos.toString());
        assertEquals(List.of(), pass(List.of(saved(file, ChangeEvent.Type.MODIFIED))), "the same touch reported again");
        assertEquals(1, infos.stream().filter(i -> i.contains("data.impex")).count(), "said once: " + infos);
        impex("impex/data.impex", "two");
        assertEquals(List.of(file), pass(List.of(saved(file, ChangeEvent.Type.MODIFIED))), "changed bytes are a save");
        assertEquals(List.of(), pass(List.of(saved(file, ChangeEvent.Type.MODIFIED))), "an echo of the save");
        assertEquals(1, infos.stream().filter(i -> i.contains("data.impex")).count(), "an echo after an import says nothing: " + infos);
        Thread.sleep(FileWatcher.IMPEX_ECHO_MS);
        bump(file);
        assertEquals(List.of(), pass(List.of(saved(file, ChangeEvent.Type.MODIFIED))), "the imported bytes are the new baseline");
        assertEquals(2, infos.stream().filter(i -> i.contains("data.impex")).count(), "a later save of the same bytes is told why: " + infos);
    }

    @Test void aFailedImportIsRetriedBySavingTheSameBytes() throws Exception {
        Path file = impex("data.impex", "one"); baseline();
        impex("data.impex", "two");
        assertEquals(List.of(file), pass(List.of(saved(file, ChangeEvent.Type.MODIFIED))));
        ImpexBaselines.forget(file); // what the SAP handler does when the import did not go through
        bump(file);
        assertEquals(List.of(file), pass(List.of(saved(file, ChangeEvent.Type.MODIFIED))));
    }

    @Test void aFolderThatComesBackImportsNothing() throws Exception {
        impex("impex/same.impex", "same"); impex("impex/other.impex", "other"); baseline();
        Path folder = root.resolve("impex");
        try (var files = Files.walk(folder)) { files.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        impex("impex/same.impex", "same");
        impex("impex/other.impex", "changed on the other branch");
        Path added = impex("impex/added.impex", "only on the other branch");
        var pending = new LinkedHashMap<Path, FileWatcher.PendingEvent>();
        watcher.enqueueExistingFiles(folder, "example", "resources", pending);
        assertEquals(3, pending.size());
        assertEquals(List.of(), pass(pending.values()), "nothing from a folder scan is imported");
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).startsWith("2 ImpEx files not imported"), warnings.get(0));
        assertTrue(warnings.get(0).contains("other.impex") && warnings.get(0).contains("added.impex"), warnings.get(0));
        assertFalse(warnings.get(0).contains("same.impex"), "identical bytes are not reported as held");
        assertTrue(infos.stream().noneMatch(i -> i.contains("same.impex")), "nor as a same-bytes save");
        // The JDK reports the same files again: one line per file and content, not one per event.
        var echo = new ArrayList<FileWatcher.PendingEvent>();
        for (var p : pending.values()) echo.add(saved(p.path(), ChangeEvent.Type.MODIFIED));
        var dirs = (Map<Path, Long>) newDirectories();
        dirs.put(folder, System.currentTimeMillis());
        assertEquals(List.of(), pass(echo));
        assertEquals(1, warnings.size(), "reported once: " + warnings);
        dirs.clear();
        impex("impex/added.impex", "edited after the checkout");
        assertEquals(List.of(added), pass(List.of(saved(added, ChangeEvent.Type.MODIFIED))), "a real save of a file the scan brought imports");
    }

    @Test void filesWrittenIntoAFolderThatJustAppearedCameWithIt() throws Exception {
        baseline();
        Path folder = Files.createDirectories(root.resolve("fresh"));
        // What the poll loop records when the JDK reports the directory, before its files' own events.
        var field = FileWatcher.class.getDeclaredField("newDirectories"); field.setAccessible(true);
        @SuppressWarnings("unchecked") var dirs = (Map<Path, Long>) field.get(watcher);
        dirs.put(folder, System.currentTimeMillis());
        Path file = impex("fresh/data.impex", "from a checkout");
        assertEquals(List.of(), pass(List.of(saved(file, ChangeEvent.Type.CREATED))));
        assertTrue(warnings.stream().anyMatch(w -> w.contains("data.impex")), warnings.toString());
        dirs.put(folder, System.currentTimeMillis() - FileWatcher.NEW_DIRECTORY_MS);
        impex("fresh/data.impex", "edited later");
        assertEquals(List.of(file), pass(List.of(saved(file, ChangeEvent.Type.MODIFIED))));
    }

    @Test void anOverflowRescanImportsNothing() throws Exception {
        Path file = impex("data.impex", "one");
        Files.setLastModifiedTime(file, FileTime.fromMillis(1000));
        watcher.registerRecursive(root, "example", "resources"); baseline();
        impex("data.impex", "rewritten while events were dropped"); bump(file);
        var pending = new LinkedHashMap<Path, FileWatcher.PendingEvent>();
        watcher.handleOverflow(new FileWatcher.WatchedDirectory(root, "example", "resources"), pending);
        assertEquals(1, pending.size());
        assertEquals(List.of(), pass(pending.values()));
        assertTrue(warnings.stream().anyMatch(w -> w.startsWith("1 ImpEx file not imported") && w.contains("data.impex")), warnings.toString());
    }

    @Test void aNewFileSavedInAWatchedFolderIsImported() throws Exception {
        baseline();
        Path file = impex("new.impex", "new");
        assertEquals(List.of(file), pass(List.of(saved(file, ChangeEvent.Type.CREATED))));
    }

    @Test void moreImpexThanASaveImportsNoneEvenWhenSpreadOverPasses() throws Exception {
        baseline();
        List<Path> files = new ArrayList<>();
        for (int i = 0; i <= FileWatcher.MAX_IMPEX_PER_PASS; i++) files.add(impex("f" + i + ".impex", "bulk " + i));
        // A pull that writes its files over several passes, each closer than the settle time.
        var delivered = new ArrayList<ChangeEvent>();
        for (Path f : files) {
            var e = watcher.eventFor(saved(f, ChangeEvent.Type.CREATED));
            delivered.addAll(watcher.admit(List.of(e), clock));
            clock += FileWatcher.IMPEX_SETTLE_MS - 100;
        }
        clock += FileWatcher.IMPEX_SETTLE_MS;
        delivered.addAll(watcher.admit(List.of(), clock));
        assertEquals(List.of(), delivered);
        assertTrue(warnings.stream().anyMatch(w -> w.startsWith((FileWatcher.MAX_IMPEX_PER_PASS + 1) + " ImpEx files not imported")), warnings.toString());
        // A class file in the same pass is not held back by the ImpEx.
        ChangeEvent other = new ChangeEvent(root.resolve("Other.class"), ChangeEvent.Type.MODIFIED, "example", "classes");
        assertEquals(List.of(other), watcher.admit(List.of(other), clock));
    }

    @Test void aFewImpexSavedTogetherAreImported() throws Exception {
        baseline();
        var pending = new ArrayList<FileWatcher.PendingEvent>();
        List<Path> files = new ArrayList<>();
        for (int i = 0; i < FileWatcher.MAX_IMPEX_PER_PASS; i++) { Path f = impex("s" + i + ".impex", "save " + i); files.add(f); pending.add(saved(f, ChangeEvent.Type.MODIFIED)); }
        assertEquals(files, pass(pending));
    }

    @Test void aScanTheIdeWaitsForAppliesTheSaveInThatPassAndStillHoldsABulkChange() throws Exception {
        baseline();
        Path file = impex("scan.impex", "saved before the build finished");
        var e = watcher.eventFor(saved(file, ChangeEvent.Type.MODIFIED));
        assertEquals(List.of(file), watcher.admit(List.of(e), clock, true).stream().map(ChangeEvent::getPath).toList());
        var bulk = new ArrayList<ChangeEvent>();
        for (int i = 0; i <= FileWatcher.MAX_IMPEX_PER_PASS; i++) bulk.add(watcher.eventFor(saved(impex("k" + i + ".impex", "k" + i), ChangeEvent.Type.CREATED)));
        assertEquals(List.of(), watcher.admit(bulk, clock, true));
    }

    @Test void withAutoImpexOffNothingIsHeldOrReported() throws Exception {
        watcher.stopWatching(); start("autoImpex=false");
        impex("impex/data.impex", "one"); baseline();
        Path folder = root.resolve("impex");
        var pending = new LinkedHashMap<Path, FileWatcher.PendingEvent>();
        watcher.enqueueExistingFiles(folder, "example", "resources", pending);
        for (int i = 0; i < 5; i++) { Path f = impex("impex/b" + i + ".impex", "b" + i); pending.put(f, saved(f, ChangeEvent.Type.CREATED)); }
        assertEquals(6, pass(pending.values()).size(), "header validation still sees every file");
        assertEquals(List.of(), warnings);
    }
}
