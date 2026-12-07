/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.ext;

import com.onurkat.reclazz.config.AgentConfig;
import com.onurkat.reclazz.platform.PlatformContext;
import com.onurkat.reclazz.platform.PropertyFileSnapshots;
import java.lang.instrument.Instrumentation;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Set;
import java.util.Map;

/** Only the existing automation inputs and core logger/admission callbacks. */
public interface PremiumContext {
    interface GeneratedOutput {
        java.util.concurrent.CompletionStage<Void> compiled(Runnable expose);
        void failed();
    }
    default GeneratedOutput holdGeneratedClasses(Collection<java.nio.file.Path> roots) {
        throw new IllegalStateException("Generated class admission is not ready");
    }
    /** Release once the admitted generation and all of its coalesced runs terminate. */
    default Runnable beginCodegenSourceHold() { return () -> { }; }
    /** A final codegen run has admitted bytecode and completed its persistence step. */
    default void generatedOutputAccepted() { }
    /** Queue follow-up work on the reload thread, coalesced by key like any automatic reload. */
    default void submitAutomatic(String key, String what, Runnable work) { work.run(); }
    default com.onurkat.reclazz.config.ScopeFence scopeFence() { return null; }
    PlatformContext platform();
    AgentConfig config();
    PropertyFileSnapshots propertySnapshots();
    Instrumentation instrumentation();
    int applyLoggerLevels(Map<String, String> content, Collection<String> keys);
    default int resetLoggerLevels(Map<String, String> previous, Collection<String> keys,
                                  Map<String, String> effective) { return 0; }
    boolean requestRunningSystemUpdate();
    /** Configuration keys the platform now answers with new values; consumers that read them once read again. */
    default void propertiesApplied(Collection<String> keys) { }
    default Set<String> pendingValueKeys(Path file) { return Set.of(); }
    default void reapplyAnnotatedValues(Path file, Map<String,String> effective,
                                       Collection<String> changed, Set<String> removed) { }
    /** Effective native values, never raw file values, for bounded XML setter replay. */
    default void reapplyXmlProperties(Map<String,String> values) { }
}
