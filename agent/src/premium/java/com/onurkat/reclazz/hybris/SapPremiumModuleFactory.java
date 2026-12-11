/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.hybris;

import com.onurkat.reclazz.ext.*;
import com.onurkat.reclazz.config.AgentConfig;
import com.onurkat.reclazz.platform.HybrisPlatformContext;
import com.onurkat.reclazz.platform.PlatformContext;
import com.onurkat.reclazz.platform.PropertyFileSnapshots;
import com.onurkat.reclazz.platform.SapConfigFiles;
import com.onurkat.reclazz.hybris.interceptor.InterceptorReloader;
import com.onurkat.reclazz.hybris.impex.ImpexAutoImporter;
import com.onurkat.reclazz.hybris.codegen.CodegenReloader;
import com.onurkat.reclazz.hybris.backoffice.BackofficeConfigReloader;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;
import com.onurkat.reclazz.ui.Plural;
import com.onurkat.reclazz.watcher.ChangeEvent;
import java.lang.instrument.Instrumentation;
import java.nio.file.Path;
import java.util.List;

/** Explicit optional module; all automation remains behind core admission. */
public final class SapPremiumModuleFactory implements PremiumModuleFactory {
    @Override public PremiumModule create(PremiumContext context) {
        return new Assembly(context).create();
    }

    private static final class Assembly {
        private final PremiumContext context;
        private final ImpexHeaderCheck impexHeaders = new ImpexHeaderCheck();
        private final PlatformContext platformContext;
        private final PropertyFileSnapshots propertySnapshots;
        private final Instrumentation instrumentation;
        private final java.util.Set<Path> pendingLoggerMerges=java.util.concurrent.ConcurrentHashMap.newKeySet();
        private static final String LOGGER_MERGE_PENDING="logger reset pending: lower configuration merge unavailable";

        private Assembly(PremiumContext context) {
            this.context = context;
            platformContext = context.platform();
            propertySnapshots = context.propertySnapshots();
            instrumentation = context.instrumentation();
        }

        private PremiumModule create() {
            AgentConfig config = context.config();
            PlatformContext platform = platformContext;
            boolean sap = platform.getPlatformId() == PlatformContext.Platform.HYBRIS;
            InterceptorReloader interceptors = sap ? new InterceptorReloader() : null;
            ImpexAutoImporter importer = sap ? new ImpexAutoImporter(config.isImpexAllowRemove()) : null;
            var solr = new java.util.concurrent.atomic.AtomicReference<SolrReindexer>();
            CodegenReloader codegen;
            if (platform instanceof HybrisPlatformContext hybris) {
                java.util.function.Supplier<ClassLoader> loader = () -> {
                    Object app = platform.getApplicationContext();
                    return app != null ? app.getClass().getClassLoader() : platform.getClass().getClassLoader();
                };
                var updater = new com.onurkat.reclazz.hybris.HacRunningSystemUpdater(loader);
                codegen = new CodegenReloader(hybris.getHybrisContext(), config.isAutoUpdateRunningSystem(),
                        () -> {
                            if (!context.requestRunningSystemUpdate() || !updater.updateSchema()) return false;
                            retryEnumLabelsAfterSchemaUpdate();
                            return true;
                        },
                        () -> {
                            if (!GeneratedClassPath.ready(loader.get(), hybris.getGeneratedClassDirs().values().stream()
                                    .flatMap(List::stream).toList(), instrumentation))
                                throw new IllegalStateException("Generated class roots are not available to the platform");
                        },
                        () -> context.holdGeneratedClasses(hybris.getGeneratedClassDirs().values().stream()
                                .flatMap(List::stream).toList()), () -> {
                            context.generatedOutputAccepted();
                            itemsAccepted = true;
                        });
                if (context.scopeFence() != null) codegen.setScopeFence(context.scopeFence());
                codegen.setSourceHold(context::beginCodegenSourceHold);
                codegen.setWatchedExtensions(platform::shouldWatch);
                codegen.setHacConfigLoader(loader);
                codegen.setLiveOptions(config::liveOptions);
            } else codegen = null;
            if (codegen != null) {
                generatingItems = codegen::generatingItems;
                codegen.setItemsIdle(() -> importAfterCodegen(importer));
            }
            java.util.Map<Capability, PlatformChangeHandler> handlers = new java.util.EnumMap<>(Capability.class);
            // This dispatch also existed for non-SAP contexts; preserve it.
            handlers.put(Capability.BACKOFFICE_RELOAD, change -> {
                handleBackofficeConfigChange(changeEvent(change));
                return PlatformChangeHandler.Outcome.HANDLED;
            });
            java.util.Set<Capability> capabilities = java.util.EnumSet.of(Capability.BACKOFFICE_RELOAD);
            if (sap) {
                capabilities.addAll(java.util.EnumSet.of(Capability.INTERCEPTOR_REFRESH, Capability.IMPEX_IMPORT, Capability.IMPEX_VALIDATE,
                        Capability.CONFIG_APPLY, Capability.LOCALIZATION_RELOAD, Capability.PROCESS_RELOAD,
                        Capability.SOLR_REINDEX));
                handlers.put(Capability.PROCESS_RELOAD, new SapProcessDefinitionReloader());
                handlers.put(Capability.IMPEX_VALIDATE, change -> {
                    if (!config.isAutoImpex() && !change.eventType().equals("DELETED")) {
                        impexHeaders.check(change.path(), platform::getApplicationContext);
                    }
                    return PlatformChangeHandler.Outcome.HANDLED;
                });
                handlers.put(Capability.IMPEX_IMPORT, change -> {
                    handleImpexChange(changeEvent(change), importer);
                    return PlatformChangeHandler.Outcome.HANDLED;
                });
                handlers.put(Capability.CONFIG_APPLY, change -> {
                    handlePropertiesChange(changeEvent(change));
                    return PlatformChangeHandler.Outcome.HANDLED;
                });
                handlers.put(Capability.LOCALIZATION_RELOAD, change -> {
                    handleLocalizationChange(changeEvent(change));
                    return PlatformChangeHandler.Outcome.HANDLED;
                });
            }
            if (codegen != null) {
                capabilities.add(Capability.CODEGEN);
                capabilities.add(Capability.RUNNING_SYSTEM_UPDATE);
                handlers.put(Capability.CODEGEN, change -> {
                    handleCodegenXmlChange(changeEvent(change), codegen);
                    return PlatformChangeHandler.Outcome.HANDLED;
                });
            }
            return new PremiumModule() {
                @Override public java.util.Set<Capability> capabilities() { return capabilities; }
                @Override public java.util.Map<Capability, PlatformChangeHandler> changeHandlers() { return handlers; }
                @Override public boolean reindex(Class<?> type) {
                    var options = config.liveOptions();
                    if (!sap || !options.autoSolrReindex()) return false;
                    synchronized (solr) {
                        if (solr.get() == null) solr.set(new SolrReindexer(platform::getAllApplicationContexts));
                        return solr.get().enqueue(type);
                    }
                }
                @Override public com.onurkat.reclazz.platform.XmlBeanLifecycle xmlBeanLifecycle() {
                    if (!sap) return com.onurkat.reclazz.platform.XmlBeanLifecycle.NONE;
                    var mappings = new com.onurkat.reclazz.hybris.interceptor.XmlInterceptorMappings();
                    return (owner, name, previous) -> {
                        if (previous != null && !com.onurkat.reclazz.hybris.interceptor.XmlInterceptorMappings.isMapping(previous))
                            return com.onurkat.reclazz.platform.XmlBeanLifecycle.NONE.before(owner, name, previous);
                        // New beans need no pre-state; avoid touching native infrastructure for ordinary beans.
                        if (previous == null) return (current, applied) -> {
                            if (!com.onurkat.reclazz.hybris.interceptor.XmlInterceptorMappings.isMapping(current)) return;
                            try { SapOwnerScope.execute(owner, () -> {
                                mappings.before(owner, name, null).complete(current, applied); return null;
                            }); } catch (Exception failure) { xmlMappingFailure(name, failure); }
                        };
                        // Scope each half to its real owner, never the caller's current/master tenant.
                        try {
                            var pending = (com.onurkat.reclazz.platform.XmlBeanLifecycle.Pending)
                                    SapOwnerScope.execute(owner, () -> mappings.before(owner, name, previous));
                            return (current, applied) -> {
                                if (previous == null && !com.onurkat.reclazz.hybris.interceptor.XmlInterceptorMappings.isMapping(current)) return;
                                try { SapOwnerScope.execute(owner, () -> { pending.complete(current, applied); return null; }); }
                                catch (Exception failure) { xmlMappingFailure(name, failure); }
                            };
                        } catch (Exception failure) {
                            if (previous != null) xmlMappingFailure(name, failure);
                            return (current, applied) -> {
                                if (com.onurkat.reclazz.hybris.interceptor.XmlInterceptorMappings.isMapping(current))
                                    xmlMappingFailure(name, failure);
                            };
                        }
                    };
                }
                @Override public com.onurkat.reclazz.platform.PreservedSingletons preservedSingletons() {
                    return sap ? com.onurkat.reclazz.hybris.interceptor.InterceptorSingletons::preserved
                            : com.onurkat.reclazz.platform.PreservedSingletons.NONE;
                }
                @Override public PreparedRefresh prepareInterceptor(String name, List<Object> contexts) {
                    if (interceptors == null) return null;
                    var pending = new java.util.ArrayList<PreparedRefresh>();
                    var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Object, Boolean>());
                    for (Object owner : contexts) {
                        try {
                            Object factory = owner.getClass().getMethod("getBeanFactory").invoke(owner);
                            if (!seen.add(factory)) continue;
                            ClassLoader loader = (ClassLoader) owner.getClass().getMethod("getClassLoader").invoke(owner);
                            Class<?> type;
                            try { type = Class.forName(name, false, loader); }
                            catch (ClassNotFoundException notVisible) {
                                // This context cannot resolve the interceptor on this reload thread.
                                continue;
                            }
                            String[] beans = (String[]) owner.getClass().getMethod("getBeanNamesForType", Class.class).invoke(owner, type);
                            boolean local = false;
                            for (String bean : beans) if (Boolean.TRUE.equals(factory.getClass().getMethod("containsBeanDefinition", String.class).invoke(factory, bean))) local = true;
                            if (!local) continue;
                            var refresh = (InterceptorReloader.Refresh) SapOwnerScope.execute(owner,
                                    () -> interceptors.prepareInContext(name, owner, loader));
                            pending.add(() -> {
                                try { return (Boolean) SapOwnerScope.execute(owner, refresh::complete); }
                                catch (Exception failure) { xmlMappingFailure(name, failure); return false; }
                            });
                        } catch (Exception failure) { xmlMappingFailure(name, failure); pending.add(() -> false); }
                    }
                    return () -> { boolean success = !pending.isEmpty(); for (var refresh : pending) success &= refresh.complete(); return success; };
                }

            };
        }

        private static void xmlMappingFailure(String name, Exception failure) {
            String reason = "interceptor mapping registration failed; restart required: "
                    + com.onurkat.reclazz.ui.Failures.describe(failure);
            StatusReporter.warn("Spring bean " + name + ": " + reason);
            RestartLedger.note(name, reason);
        }

        private static ChangeEvent changeEvent(PlatformChangeHandler.Change change) {
            return new ChangeEvent(change.path(), ChangeEvent.Type.valueOf(change.eventType()),
                    change.moduleName(), change.sourceRoot());
        }

        private void handleBackofficeConfigChange(ChangeEvent event) {
            var options = context.config().liveOptions();
            StatusReporter.info("Backoffice config changed: "
                    + event.getPath().getFileName() + " [" + event.getModuleName() + "]");
            var result = BackofficeConfigReloader
                    .reload(event.getPath().getFileName().toString(),
                            platformContext.getAllApplicationContexts(), options.backofficeConfigReset(),
                            SapOwnerScope::execute);
            if (!result.disabled() && result.contexts() == 0 && result.failures() == 0) {
                StatusReporter.info("No running backoffice holds this configuration "
                        + "(the backoffice web context is not up, or this is not a "
                        + "backoffice server). Nothing to reset.");
            }
        }

        private void handlePropertiesChange(ChangeEvent event) {
            String fileName = event.getPath().getFileName().toString();

            // A .properties file in an extension is far more often a message bundle
            // or a library's settings than the platform's configuration, and the
            // difference matters: applying one changes what the whole server reads,
            // and it takes no edit at all to arrive, a checked-out branch will do.
            if (platformContext instanceof HybrisPlatformContext
                    && !SapConfigFiles
                            .isPlatformConfiguration(event.getPath())) {
                StatusReporter.info(fileName + " is not platform configuration, so nothing was applied.");
                return;
            }

            StatusReporter.info("Config file changed: " + fileName);
            var candidate = fileName.endsWith(".properties") ? propertySnapshots.pending(event.getPath()) : null;
            if (candidate == null) return;
            java.util.Map<String,String> previous=propertySnapshots.previous(candidate);
            java.util.Set<String> removed = propertySnapshots.removed(candidate);
            var loggerResetKeys=com.onurkat.reclazz.platform.LoggingPropertyKeys.resetKeys(previous,removed,candidate.changed().keySet(),candidate.content());
            var otherRemoved=new java.util.TreeSet<>(removed);otherRemoved.removeIf(Assembly::isLoggingKey);
            if (!otherRemoved.isEmpty()) {
                StatusReporter.warn("Removed from " + fileName + ": " + otherRemoved + ". The running configuration keeps its value until a restart, since what a removed key falls back to depends on the other files.");
                RestartLedger.note(fileName,"removed " + otherRemoved + ", still set in the running configuration");
            }
            propertySnapshots.acceptKeys(candidate,otherRemoved);
            if(loggerResetKeys.isEmpty()) {
                pendingLoggerMerges.remove(candidate.file());
                RestartLedger.resolve(fileName,LOGGER_MERGE_PENDING);
            }
            var retryValues = context.pendingValueKeys(candidate.file());
            boolean needsValueReplay = !otherRemoved.isEmpty() || !retryValues.isEmpty();
            if (candidate.changed().isEmpty() && loggerResetKeys.isEmpty() && !needsValueReplay) {
                propertySnapshots.accept(candidate);
                if (removed.isEmpty()) StatusReporter.info("No property values changed.");
                return;
            }

            // On SAP Commerce the platform keeps its properties in memory and only
            // reads the files at startup, so an edit reaches nothing on its own.
            // The keys that actually differ are applied the same way the HAC
            // console applies them.
            if (platformContext instanceof HybrisPlatformContext) {
                // The platform's classloader, not the agent's: the agent is on the
                // system classpath and cannot see de.hybris.platform.util.Config
                // from there. The application context is loaded by the platform,
                // so its loader is the one that can.
                Object appContext = platformContext.getApplicationContext();
                ClassLoader platformLoader = appContext != null
                        ? appContext.getClass().getClassLoader()
                        : platformContext.getClass().getClassLoader();
                HybrisConfigReloader configReloader =
                        new HybrisConfigReloader(platformLoader, propertySnapshots);
                var deferred=candidate.changed().keySet().stream().filter(Assembly::isLoggingKey).toList();
                var propertyResult = configReloader.applyResult(candidate,deferred);
                java.util.List<String> applied = propertyResult.applied();
                if (propertyResult.reachable() && (needsValueReplay || !applied.isEmpty())) {
                    var valueKeys = new java.util.LinkedHashSet<>(applied);
                    valueKeys.addAll(retryValues);
                    valueKeys.removeAll(otherRemoved);
                    valueKeys.removeAll(propertyResult.pending());
                    context.reapplyAnnotatedValues(candidate.file(), configReloader.currentValues(valueKeys),
                            applied, otherRemoved);
                }
                int loggerSets=context.applyLoggerLevels(candidate.content(), applied);
                if(propertyResult.reachable()) {
                    int resetCount=0;
                    boolean resetVerified=true;
                    try {
                        if(!loggerResetKeys.isEmpty()) {
                            java.util.Map<String,String> effective=new java.util.LinkedHashMap<>(configReloader.effectiveLoggingValues(candidate,removed));
                            var knownKeys=new java.util.LinkedHashSet<>(previous.keySet());knownKeys.addAll(candidate.content().keySet());
                            effective.putAll(configReloader.currentValues(knownKeys.stream().filter(Assembly::isLoggingKey).filter(key->!removed.contains(key)).toList()));
                            resetCount=context.resetLoggerLevels(previous,loggerResetKeys,effective);
                        }
                        pendingLoggerMerges.remove(candidate.file());
                        RestartLedger.resolve(fileName,LOGGER_MERGE_PENDING);
                    } catch(RuntimeException failure) {
                        resetVerified=false;
                        if(pendingLoggerMerges.add(candidate.file())) {
                            StatusReporter.warn("Logger reset remains pending for "+fileName+"; lower configuration layers could not be verified. Save again to retry.");
                            RestartLedger.note(fileName,LOGGER_MERGE_PENDING);
                        }
                    }
                    var properties=new java.util.Properties();properties.putAll(candidate.content());
                    int expectedSets=com.onurkat.reclazz.platform.LoggingPropertyKeys.levelsIn(properties,applied).size();
                    boolean handled=resetVerified && resetCount==com.onurkat.reclazz.platform.LoggingPropertyKeys.resetLoggerNames(previous,loggerResetKeys).size()
                            && loggerSets==expectedSets;
                    if(handled) {
                        var acknowledge=new java.util.LinkedHashSet<String>(removed);
                        applied.stream().filter(Assembly::isLoggingKey).forEach(acknowledge::add);
                        propertySnapshots.acceptKeys(candidate,acknowledge);
                    }
                    if(candidate.changed().isEmpty()) return;
                }
                // A no-change save may retry a failed setter; Config acceptance stays independent.
                java.util.Set<String> replayKeys=new java.util.LinkedHashSet<>(candidate.changed().isEmpty()
                        ? candidate.content().keySet() : candidate.changed().keySet());
                replayKeys.removeAll(propertyResult.pending());
                context.reapplyXmlProperties(configReloader.currentValues(replayKeys));


                if (applied.isEmpty() && propertyResult.reachable()) {
                    if (!propertyResult.pending().isEmpty()) return;
                    // The file was compared against the running configuration and
                    // held nothing new: a comment, a reformat, or a save with no
                    // edit. Warning about a restart here would be noise.
                    StatusReporter.info("No property values changed.");
                    return;
                }
                if (!applied.isEmpty()) {
                    StatusReporter.info("Applied "
                            + Plural.of(applied.size(), "property change") + ": "
                            + (applied.size() > 8 ? applied.subList(0, 8) + " …" : applied.toString())
                            + ". Config readers see the new value; consumers that were not refreshed may still hold the previous value.");
                    context.propertiesApplied(applied);
                    return;
                }
            }

            java.util.Map<String, String> changed = candidate.changed();
            if (platformContext instanceof HybrisPlatformContext) {
                // Preserve the logger-only fallback when the platform Config API is absent.
                int levels = context.applyLoggerLevels(candidate.content(), changed.keySet());
                int resetCount=context.resetLoggerLevels(previous,loggerResetKeys,candidate.content());
                var properties=new java.util.Properties();properties.putAll(candidate.content());
                if(levels==com.onurkat.reclazz.platform.LoggingPropertyKeys.levelsIn(properties,changed.keySet()).size()
                        && resetCount==com.onurkat.reclazz.platform.LoggingPropertyKeys.resetLoggerNames(previous,loggerResetKeys).size()) {
                    var acknowledge=new java.util.LinkedHashSet<>(loggerResetKeys);
                    changed.keySet().stream().filter(Assembly::isLoggingKey).forEach(acknowledge::add);
                    propertySnapshots.acceptKeys(candidate,acknowledge);
                }
                levels+=resetCount;
                if (!changed.isEmpty() && (levels == 0 || !changed.keySet().stream().allMatch(Assembly::isLoggingKey)))
                    reportUnconsumedProperties(changed);
                return;
            }
        }

        private static void reportUnconsumedProperties(java.util.Map<String, String> changed) {
            StatusReporter.warn("Values a bean read once at startup still need a restart; "
                    + "nothing here reads them again on its own.");
            RestartLedger.note(changed.keySet().toString(),
                    "changed, and a bean that read the value once at startup is still holding the old one");
        }

        /**
         * The platform's step writes the names of every type, not only the edited
         * ones: 75 seconds on a full installation, measured. On the reload thread
         * every save made meanwhile waited behind it, so it runs on its own thread,
         * and saves that arrive while it runs fold into one more pass.
         */
        private final java.util.concurrent.ExecutorService localizer =
                java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "Reclazz-TypeNames");
                    t.setDaemon(true);
                    return t;
                });
        private final java.util.concurrent.atomic.AtomicBoolean localizeQueued =
                new java.util.concurrent.atomic.AtomicBoolean();

        /**
         * The keys in the saved file first, which takes well under a second; the
         * platform's whole step only when that could not run.
         */
        private void localizeInBackground(HybrisLocalizationReloader reloader, java.nio.file.Path file) {
            localizer.submit(() -> writeNames(reloader, file));
        }

        // Only the localization worker accesses this map. A later save replaces the pending file's contents.
        private final java.util.Map<Path, HybrisLocalizationReloader> pendingEnumLabels = new java.util.HashMap<>();

        private void writeNames(HybrisLocalizationReloader reloader, Path file) {
            long started = System.nanoTime();
            var result = reloader.writeStoredTypeNames(file);
            if (result.missingEnumValue()) {
                pendingEnumLabels.put(file, reloader);
                StatusReporter.info("Waiting for the enum value before applying its name from " + file.getFileName() + ".");
            } else if (result.written() >= 0) {
                pendingEnumLabels.remove(file);
            }
            if (result.written() < 0) {
                localizeAll(reloader);
            } else if (result.written() > 0) {
                StatusReporter.success("Names stored on the types updated from " + file.getFileName() + ": "
                        + result.written() + " changed (" + (System.nanoTime() - started) / 1_000_000 + "ms).");
            } else if (!result.missingEnumValue()) {
                StatusReporter.info("The names in " + file.getFileName() + " already match what the types store.");
            }
        }

        private void retryEnumLabelsAfterSchemaUpdate() {
            localizer.submit(() -> {
                if (!context.config().liveOptions().autoUpdateRunningSystem()) return;
                for (Path file : List.copyOf(pendingEnumLabels.keySet())) {
                    if (java.nio.file.Files.isRegularFile(file)) writeNames(pendingEnumLabels.get(file), file);
                    else pendingEnumLabels.remove(file);
                }
            });
        }

        private void localizeAll(HybrisLocalizationReloader reloader) {
            if (!localizeQueued.compareAndSet(false, true)) return;
            StatusReporter.info("Writing the names onto the types in the background; this covers every type "
                    + "and can take a minute. Reloads keep running meanwhile.");
            localizer.submit(() -> {
                localizeQueued.set(false);
                if (reloader.localizeStoredTypeNames()) {
                    StatusReporter.success("Names stored on the types updated from the locales files.");
                }
            });
        }

        private void handleLocalizationChange(ChangeEvent event) {
            var options = context.config().liveOptions();
            String fileName = event.getPath().getFileName().toString();
            Object appContext = platformContext.getApplicationContext();
            ClassLoader platformLoader = appContext != null
                    ? appContext.getClass().getClassLoader()
                    : platformContext.getClass().getClassLoader();
            HybrisLocalizationReloader reloader =
                    new HybrisLocalizationReloader(
                            platformLoader, instrumentation);

            java.nio.file.Path parent = event.getPath().getParent();
            boolean backofficeLabels = parent != null && parent.getFileName() != null
                    && parent.getFileName().toString().endsWith("-backoffice-labels");

            if (backofficeLabels) {
                HybrisLocalizationReloader.LabelOutcome outcome = reloader.reloadBackofficeLabels(event.getPath());
                switch (outcome.result()) {
                    case VERIFIED -> StatusReporter.success("Backoffice labels re-read from " + fileName + ": "
                            + outcome.key() + " now reads \"" + outcome.actual() + "\". Reopen the view to see them.");
                    case UNCHECKED -> StatusReporter.success("Backoffice labels re-read from " + fileName
                            + ". Reopen the view to see them.");
                    case STALE -> {
                        StatusReporter.warn("Backoffice labels were cleared but " + outcome.key()
                                + " still reads \"" + outcome.actual() + "\" instead of \"" + outcome.expected()
                                + "\". Restart the server to apply " + fileName + ".");
                        RestartLedger.note(fileName, "Backoffice label " + outcome.key() + " still reads the old text");
                    }
                    // Backoffice loads ZK lazily; before anyone opens it there is
                    // no cache to clear and nothing to report.
                    case NOT_LOADED -> StatusReporter.warn("Backoffice is not running here, so its labels were left alone.");
                }
                return;
            }

            if (reloader.reloadTypeLocalizations()) {
                StatusReporter.success("Type and enum names re-read from " + fileName + ".");
                // The names on the types themselves, which Backoffice and
                // getName() show, are rows the update writes with "Localize types".
                if (!options.autoUpdateRunningSystem()) {
                    StatusReporter.info("Names stored on the types (what Backoffice shows) change with HAC "
                            + "Update Running System and \"Localize types\", or here with autoUpdateRunningSystem=true.");
                } else {
                    localizeInBackground(reloader, event.getPath());
                }
            } else {
                StatusReporter.warn("Could not reach the platform's localization cache; "
                        + fileName + " needs a restart to take effect.");
                RestartLedger.note(fileName, "localization text the platform's cache did not take");
            }
        }

        /** Whether an items.xml save is being generated; null when this module has no code generation. */
        private java.util.function.BooleanSupplier generatingItems;
        /** Set when a generation is accepted; read and cleared when its items.xml run ends. */
        private volatile boolean itemsAccepted;
        /**
         * ImpEx files to import once the running items.xml generation ends, with their content: null
         * for a file that waited for it, the digest for one whose rows failed before it.
         */
        private final java.util.Map<Path, String> impexAfterCodegen = new java.util.LinkedHashMap<>();

        private void handleImpexChange(ChangeEvent event,
                                              ImpexAutoImporter impexImporter) {
            var options = context.config().liveOptions();
            if (!options.autoImpex()) return;
            Path file = event.getPath();
            // This save supersedes whatever an earlier one left to import.
            synchronized (impexAfterCodegen) { impexAfterCodegen.remove(file); }
            if (event.getType() == ChangeEvent.Type.DELETED || !java.nio.file.Files.exists(file)) {
                StatusReporter.detail("ImpEx file deleted: " + file.getFileName() + "; nothing to import");
                return;
            }
            StatusReporter.info("ImpEx file changed: " + file.getFileName());
            var codegen = generatingItems;
            // Saved with an items.xml whose types are still being generated: its rows may need them.
            if (codegen != null && codegen.getAsBoolean()) {
                synchronized (impexAfterCodegen) { impexAfterCodegen.put(file, null); }
                com.onurkat.reclazz.watcher.ImpexBaselines.forget(file);
                StatusReporter.info("Waiting for SAP code generation before importing " + file.getFileName());
                // The generation may have ended between the check and the entry: then nothing else drains it.
                if (!codegen.getAsBoolean()) importAfterCodegen(impexImporter);
                return;
            }
            var outcome = impexImporter.importFile(file,
                    ((HybrisPlatformContext) platformContext).getHybrisContext(), options.impexAllowRemove());
            // Not imported: saving the same bytes again, after fixing what stopped it, retries it.
            if (outcome != ImpexAutoImporter.Outcome.IMPORTED) com.onurkat.reclazz.watcher.ImpexBaselines.forget(file);
            // Rows refused before the items.xml that defines their type is applied: tried once more after it.
            if (outcome == ImpexAutoImporter.Outcome.FAILED && codegen != null) {
                String content = impexDigest(file);
                if (content != null) synchronized (impexAfterCodegen) { impexAfterCodegen.put(file, content); }
            }
        }

        /**
         * When an items.xml generation ends: import what waited for it and, if the generation was
         * accepted, once more what failed before it. The queued work takes the entries when it runs,
         * so a coalesced or held submission loses none.
         */
        private void importAfterCodegen(ImpexAutoImporter impexImporter) {
            context.submitAutomatic("impex-after-codegen", "Importing ImpEx after SAP code generation", () -> {
                boolean accepted = itemsAccepted;
                itemsAccepted = false;
                java.util.Map<Path, String> due = new java.util.LinkedHashMap<>();
                synchronized (impexAfterCodegen) {
                    var entries = impexAfterCodegen.entrySet().iterator();
                    while (entries.hasNext()) {
                        var entry = entries.next();
                        if (entry.getValue() == null || accepted) { due.put(entry.getKey(), entry.getValue()); entries.remove(); }
                    }
                }
                var options = context.config().liveOptions();
                if (!options.autoImpex()) return;
                for (var entry : due.entrySet()) {
                    Path file = entry.getKey();
                    if (!java.nio.file.Files.exists(file)) continue;
                    // A failed file saved again since was imported by that save.
                    if (entry.getValue() != null && !entry.getValue().equals(impexDigest(file))) continue;
                    StatusReporter.info(entry.getValue() == null ? "Importing " + file.getFileName() + " after SAP code generation"
                            : "Importing " + file.getFileName() + " again after SAP code generation");
                    var outcome = impexImporter.importFile(file, ((HybrisPlatformContext) platformContext).getHybrisContext(),
                            options.impexAllowRemove());
                    if (outcome == ImpexAutoImporter.Outcome.IMPORTED) com.onurkat.reclazz.watcher.ImpexBaselines.imported(file);
                    else com.onurkat.reclazz.watcher.ImpexBaselines.forget(file);
                }
            });
        }

        private static String impexDigest(Path file) {
            try { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(java.nio.file.Files.readAllBytes(file))); }
            catch (Exception unreadable) { return null; }
        }

        /**
         * Unified dispatch for both *-beans.xml and *-items.xml saves,
         * the {@link CodegenReloader}
         * picks the right kind from the file suffix and customises its
         * post-run reporting accordingly.
         */
        private void handleCodegenXmlChange(ChangeEvent event, CodegenReloader reloader) {
            if (reloader == null) {
                StatusReporter.info("Codegen XML changed: " + event.getPath().getFileName());
                StatusReporter.warn("Codegen reload requires a Hybris platform, not available here.");
                return;
            }
            reloader.handle(event);
        }
        private static boolean isLoggingKey(String key) {
            return com.onurkat.reclazz.platform.LoggingPropertyKeys.isLevelKey(key);
        }
    }
}
