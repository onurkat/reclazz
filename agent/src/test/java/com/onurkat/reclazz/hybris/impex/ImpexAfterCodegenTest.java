/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.hybris.impex;

import com.onurkat.reclazz.config.AgentConfig;
import com.onurkat.reclazz.ext.*;
import com.onurkat.reclazz.hybris.SapPremiumModuleFactory;
import com.onurkat.reclazz.platform.*;
import com.onurkat.reclazz.ui.StatusReporter;
import com.onurkat.reclazz.watcher.ChangeEvent;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * An ImpEx saved with the items.xml that defines its type. Saved while that items.xml is being
 * generated, it waits and is imported once the generation is accepted. Saved before it, its
 * import fails, and it is imported once more after the generation, unless it was saved again.
 */
class ImpexAfterCodegenTest {
    @TempDir Path root;
    private final List<String> messages = new ArrayList<>();
    private final StatusReporter.StatusListener listener = (level, text) -> messages.add(level + ":" + text);
    private Object assembly;
    private Method handle, afterCodegen;
    private final List<Path> imports = new ArrayList<>();
    private final Deque<ImpexAutoImporter.Outcome> outcomes = new ArrayDeque<>();
    private final ImpexAutoImporter importer = new ImpexAutoImporter() {
        @Override public Outcome importFile(Path file, HybrisContext owner, boolean allowRemove) {
            imports.add(file);
            return outcomes.isEmpty() ? Outcome.IMPORTED : outcomes.pop();
        }
    };

    @BeforeEach void start() throws Exception {
        StatusReporter.addListener(listener);
        var config = AgentConfig.parse("autoImpex=true");
        var platform = new HybrisPlatformContext(root, config);
        PremiumContext context = new PremiumContext() {
            public PlatformContext platform() { return platform; }
            public AgentConfig config() { return config; }
            public PropertyFileSnapshots propertySnapshots() { return new PropertyFileSnapshots(); }
            public java.lang.instrument.Instrumentation instrumentation() { return null; }
            public int applyLoggerLevels(Map<String, String> values, Collection<String> keys) { throw new AssertionError(); }
            public boolean requestRunningSystemUpdate() { throw new AssertionError(); }
        };
        Class<?> type = Arrays.stream(SapPremiumModuleFactory.class.getDeclaredClasses())
                .filter(c -> c.getSimpleName().equals("Assembly")).findFirst().orElseThrow();
        var constructor = type.getDeclaredConstructor(PremiumContext.class); constructor.setAccessible(true);
        assembly = constructor.newInstance(context);
        handle = type.getDeclaredMethod("handleImpexChange", ChangeEvent.class, ImpexAutoImporter.class); handle.setAccessible(true);
        afterCodegen = type.getDeclaredMethod("importAfterCodegen", ImpexAutoImporter.class); afterCodegen.setAccessible(true);
    }
    @AfterEach void stop() { StatusReporter.removeListener(listener); }

    private void generating(Boolean items) throws Exception {
        generating(items == null ? null : (java.util.function.BooleanSupplier) () -> items);
    }
    private void generating(java.util.function.BooleanSupplier items) throws Exception {
        Field field = assembly.getClass().getDeclaredField("generatingItems"); field.setAccessible(true);
        field.set(assembly, items);
    }
    /** The items.xml run ended; {@code accepted} when its generation was accepted. */
    private void ended(boolean accepted) throws Exception {
        Field field = assembly.getClass().getDeclaredField("itemsAccepted"); field.setAccessible(true);
        field.setBoolean(assembly, accepted);
        afterCodegen.invoke(assembly, importer);
    }
    private void save(Path file) throws Exception {
        handle.invoke(assembly, new ChangeEvent(file, ChangeEvent.Type.MODIFIED, "example", "resources"), importer);
    }
    private void accepted() throws Exception { ended(true); }
    private Path impex(String rows) throws Exception {
        return Files.writeString(root.resolve("added-type.impex"), "INSERT_UPDATE AddedType;code[unique=true]\n" + rows);
    }

    @Test void savedWhileItsTypeIsGeneratedItWaitsAndIsImportedOnce() throws Exception {
        generating(true);
        Path file = impex(";first\n");
        save(file);
        assertEquals(List.of(), imports);
        assertTrue(messages.contains("INFO:Waiting for SAP code generation before importing added-type.impex"), messages.toString());
        accepted();
        assertEquals(List.of(file), imports);
        accepted();
        assertEquals(List.of(file), imports, "imported once");
    }

    @Test void failedBeforeItsTypeExistedItIsImportedAgainAfterTheGeneration() throws Exception {
        generating(false);
        Path file = impex(";first\n");
        outcomes.add(ImpexAutoImporter.Outcome.FAILED);
        save(file);
        assertEquals(List.of(file), imports);
        accepted();
        assertEquals(List.of(file, file), imports);
        assertTrue(messages.contains("INFO:Importing added-type.impex again after SAP code generation"), messages.toString());
        accepted();
        assertEquals(2, imports.size(), "one retry, not one per generation");
    }

    @Test void aFailedFileSavedAgainIsNotImportedAgainForTheOldSave() throws Exception {
        generating(false);
        Path file = impex(";first\n");
        outcomes.add(ImpexAutoImporter.Outcome.FAILED);
        save(file);
        impex(";first\n;second\n");
        accepted();
        assertEquals(List.of(file), imports);
    }

    @Test void withoutCodeGenerationAFailedImportIsNotRetried() throws Exception {
        generating((Boolean) null);
        Path file = impex(";first\n");
        outcomes.add(ImpexAutoImporter.Outcome.FAILED);
        save(file);
        accepted();
        assertEquals(List.of(file), imports);
    }

    @Test void whatWaitedIsImportedEvenWhenTheRunFailsButFailedRowsWaitForAnAcceptedOne() throws Exception {
        generating(true);
        Path waited = impex(";first\n");
        save(waited);
        generating(false);
        Path failed = Files.writeString(root.resolve("other.impex"), "INSERT_UPDATE AddedType;code[unique=true]\n;x\n");
        outcomes.add(ImpexAutoImporter.Outcome.FAILED);
        save(failed);
        ended(false);
        assertEquals(List.of(failed, waited), imports, "the waiting file is not left behind by a failed run");
        ended(true);
        assertEquals(List.of(failed, waited, failed), imports);
    }

    @Test void aSaveWhileWaitingReplacesTheWaitingEntry() throws Exception {
        generating(true);
        Path file = impex(";first\n");
        save(file);
        generating(false);
        save(file);
        accepted();
        assertEquals(List.of(file), imports, "imported by the second save only, not again after the run");
    }

    /** The run ended between the check and the entry: the entry is drained by the save itself. */
    @Test void aRunEndingDuringTheSaveDoesNotStrandTheFile() throws Exception {
        var answers = new ArrayDeque<>(List.of(true, false));
        generating(() -> answers.isEmpty() ? false : answers.pop());
        Path file = impex(";first\n");
        save(file);
        assertEquals(List.of(file), imports);
    }

    @Test void aFileNotImportedForAnotherReasonIsNotRetried() throws Exception {
        generating(false);
        Path file = impex(";first\n");
        outcomes.add(ImpexAutoImporter.Outcome.SKIPPED);
        save(file);
        accepted();
        assertEquals(List.of(file), imports);
    }

    @Test void theLatestFailedContentIsRetried() throws Exception {
        generating(false);
        Path file = impex(";first\n");
        outcomes.add(ImpexAutoImporter.Outcome.FAILED);
        save(file);
        impex(";second\n");
        outcomes.add(ImpexAutoImporter.Outcome.FAILED);
        save(file);
        accepted();
        assertEquals(List.of(file, file, file), imports);
    }
}
