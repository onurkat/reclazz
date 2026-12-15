/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.reload;

import com.onurkat.reclazz.config.AgentConfig;
import com.onurkat.reclazz.ext.NoopStructuralReloadHook;
import com.onurkat.reclazz.ext.StructuralReloadHook;
import com.onurkat.reclazz.platform.BackofficeSocketEventDetector;
import com.onurkat.reclazz.agent.ClassReloader;
import com.onurkat.reclazz.agent.ReloadVerification;
import com.onurkat.reclazz.bootstrap.DispatchTable;
import com.onurkat.reclazz.bootstrap.FieldStore;
import com.onurkat.reclazz.bootstrap.MethodForge;
import com.onurkat.reclazz.bootstrap.ReflectionBridge;
import com.onurkat.reclazz.platform.PlatformContext;
import com.onurkat.reclazz.transform.CallSiteAdapter;
import com.onurkat.reclazz.transform.TransformContext;

import com.onurkat.reclazz.ui.Plural;
import com.onurkat.reclazz.ui.StatusReporter;
import com.onurkat.reclazz.ui.ReloadEffects;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import com.onurkat.reclazz.util.ClassLookup;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.bootstrap.InjectedNames;
import com.onurkat.reclazz.bootstrap.LookupCapture;
import com.onurkat.reclazz.spring.SpringValidatorReloader;
import com.onurkat.reclazz.transform.AddedMemberStripper;
import com.onurkat.reclazz.transform.ClassFileVersionGuard;
import com.onurkat.reclazz.transform.ExcludedClasses;
import com.onurkat.reclazz.transform.ReclazzTransformer;
import com.onurkat.reclazz.transform.ReflectionRootFilter;
import com.onurkat.reclazz.transform.TransformedClassCache;
import com.onurkat.reclazz.ui.Failures;
import com.onurkat.reclazz.util.BytecodeVersion;

/**
 * Orchestrates structural class reloading using the companion class pattern.
 *
 * ALL changes to watched classes (body-only and structural) use the companion
 * class pattern to avoid re-adding synthetic fields via redefineClasses, which
 * would always fail on standard JVMs.
 */
public class StructuralReloader {

    private static final String HIBERNATE_CACHE_INVALIDATOR_CLASS =
            "com.onurkat.reclazz.platform.HibernateCacheInvalidator";

    private final Instrumentation instrumentation;
    private final TransformContext context;
    private final AgentConfig config;
    private final boolean isHybris;
    private final PlatformContext platformContext;
    private final StructuralReloadHook structuralReloadHook;

    // Hybris-specific reloaders, lazily initialized only on Hybris platform
    private Object hibernateInvalidator; // HibernateCacheInvalidator, loaded via reflection to avoid import

    // Load-time transformer, used to re-transform new bytecode so body-only
    // diffs (incl. constructor bodies) can be applied via redefineClasses.
    private ReclazzTransformer transformer;

    // The VM schema can be restored during constructor refresh. Keep the last
    // published source shape separately so removing a companion-only method is
    // still observed, even when logical reflection is unavailable.
    private final ClassValue<java.util.concurrent.atomic.AtomicReference<List<TransformContext.MethodSig>>> publishedMethods =
            new ClassValue<>() {
                @Override protected java.util.concurrent.atomic.AtomicReference<List<TransformContext.MethodSig>> computeValue(Class<?> type) {
                    return new java.util.concurrent.atomic.AtomicReference<>(List.of());
                }
            };

    // Logical S reporting metadata must never replace the startup physical rewrite baseline.
    private final ClassValue<java.util.concurrent.atomic.AtomicReference<TransformContext.ClassMetadata>> recordPublishedMetadata =
            new ClassValue<>() {
                @Override protected java.util.concurrent.atomic.AtomicReference<TransformContext.ClassMetadata> computeValue(Class<?> type) {
                    return new java.util.concurrent.atomic.AtomicReference<>();
                }
            };

    /** Prepare bookkeeping without invoking the ordinary eager publication/redefinition path. */
    public java.util.function.Supplier<ClassReloader.ReloadResult> prepareRecordAftermath(Class<?> owner,byte[] incoming,ClassReloader reloader) {
        LookupCapture.requireTrustedCaller(StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).getCallerClass(),"preparing stock record aftermath");
        byte[] bytes=incoming.clone();String name=owner.getName().replace('.','/');
        TransformContext.ClassMetadata previous=recordPublishedMetadata.get(owner).get();
        if(previous==null)previous=context.getMetadata(name);
        if(previous==null)throw new IllegalArgumentException("Stock aftermath requires watched physical metadata");
        var diff=StructuralAnalyzer.analyze(previous,bytes);
        boolean structural=diff.isStructural()||RecordShapeCheck.changed(owner,bytes);
        var source=new org.objectweb.asm.tree.ClassNode();new org.objectweb.asm.ClassReader(bytes).accept(source,org.objectweb.asm.ClassReader.SKIP_CODE);
        var metadata=new TransformContext.ClassMetadata(diff.getNewMethods(),diff.getNewFields(),0,diff.getNewSuperName(),diff.getNewAnnotations(),Set.copyOf(source.interfaces))
                .withOperationDescriptors(diff.getNewOperationDescriptors());
        MethodHandles.Lookup lookup=LookupCapture.get(owner);if(lookup==null)throw new IllegalArgumentException("Stock aftermath requires captured lookup");
        var ordinaryAftermath=reloader.prepareNativeAftermath(owner,bytes);
        return () -> {
            // The CAS already installed the source. Keep the reporting fact even if a later cache repair fails.
            recordPublishedMetadata.get(owner).set(metadata);publishedMethods.get(owner).set(List.copyOf(diff.getNewMethods()));
            try {
                com.onurkat.reclazz.transform.ReflectionMethodTransformer.invalidate(instrumentation,owner);
                var targets=new LinkedHashMap<String,MethodHandle>();
                for(var method:owner.getDeclaredMethods())if(!InjectedNames.isInjected(method.getName()))
                    targets.put(InjectedNames.siteKey(method.getName(),CallSiteAdapter.descHash(org.objectweb.asm.Type.getMethodDescriptor(method)),Modifier.isStatic(method.getModifiers())),lookup.unreflect(method));
                com.onurkat.reclazz.spring.SpringAddedOperations.publish(owner,bytes,lookup,platformContext==null?List.of():platformContext.getAllApplicationContexts());
                JacksonAddedGetters.publish(owner,bytes,lookup,targets);LibraryCaches.flushIfMembersChanged(owner);
                com.onurkat.reclazz.bootstrap.OrikaBridge.reloaded(owner,com.onurkat.reclazz.bootstrap.JacksonBridge.hasGetters(owner)?bytes:null);
                AddedExceptionHandlers.publish(owner,bytes,lookup,targets);AddedMvcBindingMethods.publish(owner,bytes,lookup,targets);
                JacksonEnumCaches.flush();SpringValidatorReloader.flush(owner);JaxbContextCaches.evict(owner);
                ClassReloader.ReloadResult nativeResult=ordinaryAftermath.get();
                ClassReloader.ReloadResult result=ClassReloader.ReloadResult.structuralSuccess(nativeResult.isSpringBean(),nativeResult.isInterceptor(),structural);
                result.setAnnotationsChanged(diff.isAnnotationsChanged());result.setPreviousOperationDescriptors(diff.getPreviousOperationDescriptors());
                result.setMethodsAdded(!diff.getAddedMethods().isEmpty());result.setAddedMethodSigs(diff.getAddedMethods());result.setNewBytecode(bytes);
                if(structural)result.setShape(diff.getSummary());return result;
            }catch(Throwable failure){
                if(failure instanceof ThreadDeath death)throw death;
                if(failure instanceof VirtualMachineError fatal)throw fatal;
                throw new IllegalStateException("Stock record aftermath did not finish: "+Failures.describe(failure),failure);
            }
        };
    }

    /** An admitted stock record has logical members absent from its physical JVM definition.
     * Publish its new bodies on that owner's existing dispatch slot, without redefining a cohort.
     */
    public ClassReloader.ReloadResult reloadRecordBodies(Class<?> owner, byte[] incoming, ClassReloader reloader) {
        LookupCapture.requireTrustedCaller(StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).getCallerClass(),
                "reloading admitted record bodies");
        try {
            var slot = com.onurkat.reclazz.bootstrap.RecordSchema.slot(owner);
            var previous = slot.current();
            var rejection = BytecodeVersion.rejectionReason(incoming);
            if (rejection != null) return ClassReloader.ReloadResult.failure(rejection, false);
            if (!com.onurkat.reclazz.transform.KeepBaseline.hasVirtualRecordReceipt(owner)
                    || com.onurkat.reclazz.transform.KeepBaseline.requiresVirtualRecordPublication(owner, incoming))
                return ClassReloader.ReloadResult.failure("Record declaration changed during body reload", false);
            var aftermath = prepareRecordAftermath(owner, incoming, reloader);
            int version = versionCounters.merge(owner.getName().replace('.', '/'), 1, Integer::sum);
            var bodies = RecordCompanion.prepare(owner, LookupCapture.get(owner), incoming, context, version).snapshot();
            try (var publication = slot.prepareVirtual(bodies.members())) {
                if (slot.current() != previous)
                    return ClassReloader.ReloadResult.failure("Record changed during body reload", false);
                publication.stageDispatch(owner, bodies.targets());
                if (!publication.commit())
                    return ClassReloader.ReloadResult.failure("Record changed during body reload", false);
            }
            try {
                return aftermath.get();
            } catch (RuntimeException | LinkageError failure) {
                return ClassReloader.ReloadResult.failure("Record bodies are installed; cache refresh failed: "
                        + Failures.describe(failure) + ". Save the record again to retry.", false);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            return ClassReloader.ReloadResult.failure(Failures.describe(failure), false);
        }
    }

    private List<TransformContext.MethodSig> previousPublishedMethods(Class<?> owner) {
        List<TransformContext.MethodSig> previous = new ArrayList<>(publishedMethods.get(owner).get());
        // Also covers a held logical Method published by another reloader instance.
        for (var method : ReflectionBridge.addedMethods(owner)) previous.add(new TransformContext.MethodSig(
                method.getName(), org.objectweb.asm.Type.getMethodDescriptor(method), method.getModifiers()));
        return previous;
    }

    private static List<TransformContext.MethodSig> removedPublishedMethods(
            List<TransformContext.MethodSig> previous, List<TransformContext.MethodSig> current,
            List<TransformContext.MethodSig> physicalRemoved) {
        Set<String> present = new HashSet<>();
        for (var method : current) present.add(method.name() + method.descriptor() + (method.access() & Modifier.STATIC));
        Map<String, TransformContext.MethodSig> removed = new LinkedHashMap<>();
        for (var method : physicalRemoved) removed.put(method.name() + method.descriptor() + (method.access() & Modifier.STATIC), method);
        for (var method : previous) {
            String key = method.name() + method.descriptor() + (method.access() & Modifier.STATIC);
            if (!present.contains(key)) removed.putIfAbsent(key, method);
        }
        return List.copyOf(removed.values());
    }

    // Per-class version counter, thread-safe
    private final ConcurrentHashMap<String, Integer> versionCounters = new ConcurrentHashMap<>();

    public StructuralReloader(Instrumentation instrumentation, TransformContext context,
                              AgentConfig config, PlatformContext platformContext) {
        this(instrumentation, context, config, platformContext, new NoopStructuralReloadHook());
    }

    public StructuralReloader(Instrumentation instrumentation, TransformContext context,
                              AgentConfig config, PlatformContext platformContext,
                              StructuralReloadHook structuralReloadHook) {
        this.structuralReloadHook = Objects.requireNonNull(structuralReloadHook);
        this.instrumentation = instrumentation;
        this.context = context;
        this.config = config;
        this.platformContext = platformContext;
        this.isHybris = platformContext != null &&
                platformContext.getPlatformId() == PlatformContext.Platform.HYBRIS;
        if (isHybris) {
            try {
                this.hibernateInvalidator = Class.forName(HIBERNATE_CACHE_INVALIDATOR_CLASS)
                        .getDeclaredConstructor().newInstance();
            } catch (Exception e) {
                // Swallowing this silently used to disable Hibernate L2
                // invalidation with no trace: reloads would appear to work
                // while the ORM kept serving cached instances.
                StatusReporter.warn("Hibernate cache invalidation unavailable ("
                        + e + "), reloaded entities may serve cached data until restart");
                RestartLedger.note("the Hibernate second-level cache",
                        "could not be invalidated, so a reloaded entity may still be served "
                        + "from it");
            }
        }
    }

    public void setTransformer(ReclazzTransformer transformer) {
        this.transformer = transformer;
    }

    /**
     * Reload a class, handling both body-only and structural changes.
     * Always uses the companion class pattern for watched classes to avoid
     * re-adding synthetic fields (which redefineClasses cannot do on standard JVMs).
     */
    public ClassReloader.ReloadResult reload(String className, byte[] newBytecode) {
        var census = SwitchMapRefresh.loadedClasses();
        try {
            Class<?> owner = census == null ? findLoadedClass(className) : census.reloadTarget(className, context == null ? null : context::recordedLoaders);
            return reload(className, newBytecode, owner);
        } catch (ClassLookup.AmbiguousDefinition ambiguity) {
            RestartLedger.note(className, ambiguity.getMessage());
            return ClassReloader.ReloadResult.failure(ambiguity.getMessage(), false);
        } catch (IllegalStateException unavailable) {
            return ClassReloader.ReloadResult.failure(unavailable.getMessage(), false);
        }
    }

    public ClassReloader.ReloadResult reload(String className, byte[] newBytecode, Class<?> definingClass) {
        String internalName = className.replace('.', '/');

        // Before anything is generated or swapped: the JVM cannot load a class
        // file newer than itself, and finding that out halfway through leaves a
        // warning in the middle of a reload that then reports success.
        String tooNew = BytecodeVersion.rejectionReason(newBytecode);
        if (tooNew != null) {
            return ClassReloader.ReloadResult.failure(className + " " + tooNew, false);
        }

        try {
            TransformContext.ClassMetadata oldMetadata = context.getMetadata(internalName);
            boolean instrumented=instrumentedIdentity(definingClass);

            if (oldMetadata == null || !instrumented) {
                // Watched, but never instrumented: there is no companion to
                // dispatch to, so the structural path has nothing to work with
                // and this used to fall straight through to a redefine the JVM
                // rejects. Adding a field to a JPA entity ended exactly there,
                // losing the method bodies with it, and nothing said why.
                Class<?> loaded=definingClass;
                reportUninstrumented(className, loaded);
                if(loaded!=null){
                    var next=com.onurkat.reclazz.transform.RawClassSchema.read(newBytecode);
                    com.onurkat.reclazz.transform.RawClassSchema old=null;
                    try {old=com.onurkat.reclazz.transform.VmClassShape.read(loaded,instrumentation);}
                    catch(Exception|LinkageError unavailable){
                        if(next.knownChangeFrom(loaded))return loaded.isInterface() ? interfaceMembersChanged(className)
                                : ClassReloader.ReloadResult.failure(
                                className+" was loaded before Reclazz could instrument it; class members changed; restart to apply",false);
                        StatusReporter.detail("Loaded schema preflight unavailable; the JVM will check this edit atomically: "+className);
                    }
                    if (old != null && loaded.isInterface()) {
                        if (!old.interfaces().equals(next.interfaces())) {
                            return interfaceRefusal(className, "the superinterface hierarchy changed");
                        }
                        var history = InterfaceMethodReload.history(loaded);
                        synchronized (history) {
                            if (!old.equals(next) || history.hasMembers()) {
                                if (config.isClassExcluded(internalName)) {
                                    return interfaceRefusal(className, "the interface is excluded from structural reload");
                                }
                                InterfaceMethodReload.Prepared prepared;
                                try {
                                    prepared = InterfaceMethodReload.prepare(loaded, interfaceLookup(loaded),
                                            newBytecode, old, context::isWatched, history, context.interfaceOperations().routes(loaded));
                                } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                                    return interfaceRefusal(className, Failures.describe(failure));
                                }
                                var targets = prepared.invocationTargets();
                                synchronized (com.onurkat.reclazz.bootstrap.InterfaceCalls.publicationLock(loaded)) {
                                    var result = reloadInterfaceBodies(loaded, prepared.definition(), newBytecode);
                                    if (result.isSuccess()) {
                                        prepared.publish(loaded, history);
                                        var operations = context.interfaceOperations().pendingManagedOperations(loaded);
                                        if (operations != null && !operations.isEmpty()
                                                && operations.values().stream().allMatch(op -> op.repository())) {
                                            var publish = com.onurkat.reclazz.bootstrap.InterfaceCalls
                                                    .prepareRepositoryPublication(loaded, operations);
                                            RepositoryOperationSave.redefined(loaded, publish);
                                            result.markRepositoryOperationsInstalled();
                                        } else {
                                            if (operations != null)
                                                com.onurkat.reclazz.bootstrap.InterfaceCalls.publishServiceOperations(loaded, operations);
                                            context.interfaceOperations().installed(loaded);
                                        }
                                        com.onurkat.reclazz.bootstrap.InterfaceCalls.publish(loaded, targets);
                                        com.onurkat.reclazz.transform.ReflectionMethodTransformer.invalidate(instrumentation, loaded);
                                    }
                                    return result;
                                }
                            }
                        }
                    }
                    if(old!=null && !old.equals(next)){
                        return ClassReloader.ReloadResult.failure(
                            className+" was loaded before Reclazz could instrument it; class schema changed; restart to apply",false);
                    }
                }
                if (loaded != null && loaded.isInterface()) {
                    byte[] definition = com.onurkat.reclazz.transform.InterfaceMethodCalls.rewrite(
                            newBytecode, context::isWatched, java.util.Set.of());
                    return reloadInterfaceBodies(loaded, definition, newBytecode);
                }
                return standardReload(className, newBytecode, newBytecode, definingClass);
            }

            // Analyze structural changes
            StructuralAnalyzer.StructuralDiff diff = StructuralAnalyzer.analyze(oldMetadata, newBytecode);

            // Method bodies the superclass salvage pins to their previous
            // implementation, and the pre-spliced payload that carries those
            // previous bodies. Both stay empty outside the salvage path.
            java.util.Map<String, String> pinnedMethods = java.util.Map.of();
            byte[] pinnedRedefinePayload = null;

            if (diff.isUnsupported()) {
                // Reclazz does not apply this superclass change. The rest
                // of the file still can be, and refusing the whole save threw
                // away method bodies edited alongside the extends clause.
                Class<?> loadedForRevert = definingClass;
                HierarchyRevert.Result reverted = HierarchyRevert.toLoadedSuperclass(
                        newBytecode, oldMetadata.getSuperName(),
                        loadedForRevert == null ? null : loadedForRevert.getSuperclass());

                if (!reverted.applied()) {
                    RestartLedger.note(className,
                            "superclass change not applied; restart required");
                    return ClassReloader.ReloadResult.failure(
                            className + " changed its superclass, and the rest of the class "
                                    + "cannot be applied without it (" + reverted.reason() + "). "
                                    + "Reclazz keeps the loaded superclass. This save was refused; "
                                    + "restart required to pick it up.",
                            true);
                }

                String newSuper = simpleName(superNameOf(newBytecode));
                String oldSuper = simpleName(oldMetadata.getSuperName());

                // Everything downstream reads the payload, so it has to be the
                // one that is actually going to be redefined.
                newBytecode = reverted.bytecode();
                diff = StructuralAnalyzer.analyze(oldMetadata, newBytecode);

                if (reverted.entangled().isEmpty()) {
                    StatusReporter.warn(className + ": superclass change not applied; restart required. "
                            + "Still extends " + oldSuper + " instead of " + newSuper
                            + ". Eligible method bodies will be attempted separately.");
                    RestartLedger.note(className,
                            "superclass change not applied; restart required");
                } else {
                    // One or more bodies need the new superclass. The rest of
                    // the save still applies; those bodies are pinned to the
                    // implementation they had. The spliced payload is built
                    // NOW, before anything is generated or retargeted, so a
                    // refusal here leaves the class exactly as it was.
                    PinnedPrep prep = preparePinnedPayload(internalName, diff, newBytecode,
                            loadedForRevert, reverted.entangled().keySet());
                    if (prep.refusal() != null) {
                        String entangledSummary = reverted.entangled().entrySet().stream()
                                .map(e -> e.getKey().substring(0, e.getKey().indexOf(':'))
                                        + " " + e.getValue())
                                .collect(java.util.stream.Collectors.joining("; "));
                        RestartLedger.note(className,
                                "superclass change not applied; restart required");
                        return ClassReloader.ReloadResult.failure(
                                className + " changed its superclass, and the rest of the class "
                                        + "cannot be applied without it (" + entangledSummary
                                        + ", and " + prep.refusal() + "). "
                                        + "Reclazz keeps the loaded superclass. This save was refused; "
                                        + "restart required to pick it up.",
                                true);
                    }
                    pinnedMethods = reverted.entangled();
                    pinnedRedefinePayload = prep.payload();

                    StatusReporter.warn(className + ": superclass change not applied; restart required. "
                            + "Still extends " + oldSuper + " instead of " + newSuper
                            + ". Eligible method bodies will be attempted separately, except " + describePinned(pinnedMethods)
                            + ", which " + (pinnedMethods.size() == 1 ? "keeps" : "keep")
                            + " the implementation " + (pinnedMethods.size() == 1 ? "it" : "they")
                            + " had.");
                    RestartLedger.note(className,
                            "superclass change not applied; restart required; " + pinnedNames(pinnedMethods)
                                    + ", pinned to the previous implementation");
                }
            }

            // An added or removed interface is not the same case. Enhanced
            // redefinition applies it, existing objects included, and Reclazz
            // hands the class straight to the JVM there. On a stock JDK the
            // redefinition is refused, and the refusal used to be swallowed by
            // the handler that covers the benign constructor-refresh case: the
            // method bodies landed, the interface did not, and the reload was
            // reported as a plain success. Whatever else happens below, that
            // has to be said out loud.
            if (diff.isInterfacesChanged()) {
                reportInterfaceChange(className, diff);
            }

            // Same gap on this engine as on the enhanced one, and for the same
            // reason: the mapping is Hibernate's, built once, and a class
            // redefinition is not something it listens for.
            JpaEntityChange.reportIfChanged(className, definingClass, newBytecode);

            // Removed methods are reported at the redefinition site below,
            // because what happens to their existing callers depends on
            // whether that redefinition lands and on where their call sites
            // already dispatch, and the message has to say the true thing for
            // the case that actually occurred.

            // Always use companion class pattern for watched classes.
            // Even body-only changes go through this path to avoid re-adding
            // __reclazz$ext and __reclazz$lookup fields via redefineClasses.
            return structuralReload(className, internalName, definingClass, newBytecode, diff,
                    pinnedMethods, pinnedRedefinePayload);

        } catch (Exception e) {
            StatusReporter.error("Structural reload error for " + className + ": " + Failures.describe(e));
            if (config.isVerbose()) {
                e.printStackTrace();
            }
            return ClassReloader.ReloadResult.failure("Structural reload error: " + e.getMessage(), false);
        }
    }

    /** The methods this version declares synchronized, for the warning above. */
    private static java.util.List<String> synchronizedMethodNames(byte[] bytecode) {
        java.util.List<String> names = new ArrayList<>();
        try {
            new org.objectweb.asm.ClassReader(bytecode).accept(
                    new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
                        @Override
                        public org.objectweb.asm.MethodVisitor visitMethod(
                                int access, String name, String descriptor,
                                String signature, String[] exceptions) {
                            if ((access & org.objectweb.asm.Opcodes.ACC_SYNCHRONIZED) != 0
                                    && !"<init>".equals(name) && !"<clinit>".equals(name)
                                    && !names.contains(name)) {
                                names.add(name);
                            }
                            return null;
                        }
                    }, org.objectweb.asm.ClassReader.SKIP_CODE);
        } catch (RuntimeException unreadable) {
            // A class that cannot be read produces no claim.
        }
        return names;
    }

    private static String simpleName(String internalName) {
        if (internalName == null) return "its previous superclass";
        return internalName.substring(internalName.lastIndexOf('/') + 1).replace('$', '.');
    }

    private static String superNameOf(byte[] bytecode) {
        try {
            return new org.objectweb.asm.ClassReader(bytecode).getSuperName();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** What the pinned-payload preparation produced: a payload, or the reason it could not. */
    private record PinnedPrep(byte[] payload, String refusal) {
    }

    /**
     * The removal payload, plus the schema the loaded class ends up with.
     *
     * <p>The metadata is the part that was missed the first time, and the live
     * suite is what found it. On the ordinary path the raw payload goes to
     * {@code redefineClasses} and the registered transformer runs during the
     * redefinition, re-recording the class's members FROM that payload, which
     * carries the removed method because the JVM will not let it leave. A
     * pre-transformed payload is passed through untouched, so that recording
     * never happened and the class was left recorded without a member it still
     * has. Restoring the method in a later save then read as adding one, and a
     * class carrying an added member cannot be redefined at all: the
     * constructor-body refresh stopped landing from that point on, and a field
     * added afterwards read its default on new objects. Two of the twenty-three
     * live scenarios failed on exactly that, having passed for a year.
     */
    private record RemovalPrep(byte[] payload, String refusal,
                               TransformContext.ClassMetadata schema) {
    }

    /**
     * Build the redefine payload for a reload with pinned methods.
     *
     * <p>The first per-method salvage skipped the entangled method in the
     * companion and let the ordinary payload through, and the payload still
     * carried the method's NEW body, which the transformer renamed over
     * {@code __reclazz$v0$...}. The trampoline's fallback then dispatched into
     * a body calling a member only the new superclass provides and killed the
     * application thread. So the payload is prepared here, up front: reshaped,
     * transformed, and spliced so the pinned methods' OLD bodies are what the
     * loaded class ends up holding. Any doubt refuses, which is the
     * pre-salvage behaviour for the whole class.
     */
    private PinnedPrep preparePinnedPayload(String internalName,
                                            StructuralAnalyzer.StructuralDiff diff,
                                            byte[] revertedBytecode,
                                            Class<?> loadedClass,
                                            java.util.Set<String> pinnedKeys) {
        // A pinned body is the OLD body, and it may use a member this save
        // removes: the payload would then carry the remover's stub where the
        // pinned body expects an implementation, and the pin would throw at
        // its first call. Refusing is today's behaviour and stays the floor.
        if (!diff.getRemovedMethodSigs().isEmpty() || !diff.getRemovedFieldSigs().isEmpty()) {
            return new PinnedPrep(null,
                    "the same save also removes members, which a pinned body may still use");
        }
        if (transformer == null) {
            return new PinnedPrep(null, "no transformer is registered to prepare the payload");
        }
        byte[] lastKnownGood =
                TransformedClassCache.get(internalName);
        if (lastKnownGood == null) {
            return new PinnedPrep(null,
                    "no last-known-good bytecode is cached for this class");
        }
        try {
            byte[] stripped = reshapeForRedefinition(revertedBytecode, diff, loadedClass);
            // doTransform records metadata as a side effect, and the stripped
            // payload is not the class this reload installs. The record from
            // before is put back right after: the reload writes the real new
            // one when it commits, and a refusal below must leave no trace.
            TransformContext.ClassMetadata before = context.getMetadata(internalName);
            byte[] transformed = transformer.doTransform(internalName, stripped,
                    loadedClass == null ? null : loadedClass.getClassLoader());
            context.putMetadata(internalName, before);
            PinnedMethodSplice.Result spliced = PinnedMethodSplice.apply(
                    transformed, lastKnownGood, pinnedKeys);
            if (!spliced.applied()) {
                return new PinnedPrep(null, spliced.reason());
            }
            return new PinnedPrep(spliced.bytecode(), null);
        } catch (Exception e) {
            return new PinnedPrep(null, "preparing the pinned payload failed: " + e);
        }
    }

    /** The removed methods a payload can carry a previous body for. */
    private static java.util.Set<String> removableMethodKeys(
            StructuralAnalyzer.StructuralDiff diff) {
        java.util.Set<String> keys = new java.util.LinkedHashSet<>();
        for (var m : diff.getRemovedMethodSigs()) {
            // A removed constructor is kept too. Left out, the payload was one
            // member short of the loaded class, the JVM refused it, and so it
            // refused every later save of the class until a restart: a DTO
            // whose @JsonCreator gained a parameter stopped taking edits.
            if ("<clinit>".equals(m.name())) continue;
            // A body that is not there in the first place has nothing to keep.
            if ((m.access() & (Modifier.ABSTRACT | Modifier.NATIVE)) != 0) continue;
            keys.add(m.name() + ":" + m.descriptor());
        }
        return keys;
    }

    /**
     * The redefine payload for a save that removes methods, with those
     * methods' previous implementations spliced back in.
     *
     * <p>The JVM will not let a method leave a loaded class, so the payload
     * has to carry it either way; the only question is what is in it.
     * {@link AddedMemberStripper} puts a stub
     * there that throws, and for a while that was what an existing caller
     * met: measured on Spring Boot, a removed getter turned its JSON endpoint
     * into an HTTP 500 on the next request. Worse than the crash was the
     * inconsistency, because the same edit did something else entirely when
     * an earlier reload had already retargeted the call site, and something
     * else again when the redefinition was refused. Three outcomes for one
     * edit, decided by history the developer cannot see.
     *
     * <p>What a caller of a removed method meets is now decided at its call
     * site (see {@link RemovedMethodTargets}), the same way for every
     * history. The body kept here matters for methods without a call site:
     * a lambda body that an object created before the save still calls.
     *
     * <p>Same route as the pinned-superclass payload, for the same reason:
     * the splice works on transformed bytes, so the payload is reshaped,
     * transformed and spliced up front, and a refusal anywhere leaves the
     * stub behaviour exactly as it was.
     */
    private RemovalPrep prepareRemovalPayload(String internalName,
                                              StructuralAnalyzer.StructuralDiff diff,
                                              byte[] newBytecode,
                                              Class<?> loadedClass) {
        if (transformer == null) {
            return new RemovalPrep(null, "no transformer is registered to prepare the payload", null);
        }
        byte[] lastKnownGood =
                TransformedClassCache.get(internalName);
        if (lastKnownGood == null) {
            return new RemovalPrep(null,
                    "no last-known-good bytecode is cached for this class", null);
        }
        try {
            // A removed constructor enters as a stub only here, where the
            // splice below replaces it with the previous body or refuses.
            byte[] stripped = reshapeForRedefinition(newBytecode, diff, loadedClass, true);
            // doTransform records metadata as a side effect and this payload
            // is not the class the reload installs, so the record from before
            // is put back: a refusal below must leave no trace.
            TransformContext.ClassMetadata before = context.getMetadata(internalName);
            byte[] transformed = transformer.doTransform(internalName, stripped,
                    loadedClass == null ? null : loadedClass.getClassLoader());
            // What the transformer recorded from the payload IS the schema the
            // loaded class is about to have. It is put back only if the
            // redefinition lands, so a refusal here leaves no trace.
            TransformContext.ClassMetadata fromPayload = context.getMetadata(internalName);
            context.putMetadata(internalName, before);
            PinnedMethodSplice.Result spliced = PinnedMethodSplice.apply(
                    transformed, lastKnownGood, removableMethodKeys(diff));
            if (!spliced.applied()) {
                return new RemovalPrep(null, spliced.reason(), null);
            }
            return new RemovalPrep(spliced.bytecode(), null, fromPayload);
        } catch (Exception e) {
            return new RemovalPrep(null, "preparing the removal payload failed: " + e, null);
        }
    }

    /**
     * Say what a removed method's existing callers meet now, which is what
     * they would meet after a restart (see {@link RemovedMethodTargets}).
     * Only the case where that answer could not be given is a restart item.
     */
    private void reportRemovedMethods(String className, RemovedMethodTargets.Plan removal) {
        java.util.List<String> throwing = removal.throwing().stream()
                .map(RemovedMethodTargets.Removal::name).toList();
        if (!throwing.isEmpty()) {
            ReloadVerification.restartEquivalentNotice(Plural.word(throwing.size(), "A removed method", "Removed methods")
                    // ledger-exempt: the restart is named to say this already
                    // is its answer; a restart would change nothing here.
                    + " detected in " + className + ": " + throwing
                    + ". A caller that still uses " + (throwing.size() == 1 ? "it" : "them")
                    + " now gets NoSuchMethodError, as it would after a restart.");
        }
        for (var inherited : removal.inherited()) {
            StatusReporter.info("Removed override " + className + "." + inherited.name()
                    + ": its callers now run the inherited " + inherited.inheritedFrom()
                    + "." + inherited.name() + ", as they would after a restart.");
        }
        if (!removal.kept().isEmpty()) {
            StatusReporter.warn(Plural.word(removal.kept().size(), "A removed method", "Removed methods")
                    + " detected in " + className + ": " + removal.kept()
                    + ". Code that already holds " + (removal.kept().size() == 1 ? "it" : "them")
                    + " keeps the previous implementation until restart.");
            RestartLedger.note(className,
                    Plural.word(removal.kept().size(), "removed method ", "removed methods ")
                            + removal.kept() + " whose existing callers keep the previous implementation");
        }
    }

    private static final java.util.Set<String> KEPT_CONSTRUCTORS_SAID =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * A removed constructor whose previous body the redefinition kept. A
     * {@code new} in watched code now fails with NoSuchMethodError (see
     * MemberForge.invokeConstructor), which is what a restart gives a caller
     * that was not recompiled, so this is a restart-equivalent notice and not
     * a restart item. A Constructor or MethodHandle obtained before the save
     * still reaches the previous body; the notice says so.
     */
    private static void reportKeptConstructors(String className, StructuralAnalyzer.StructuralDiff diff) {
        java.util.List<String> kept = new java.util.ArrayList<>();
        String simple = className.substring(className.lastIndexOf('.') + 1);
        for (var m : diff.getRemovedMethodSigs()) {
            if (!"<init>".equals(m.name())) continue;
            kept.add(simple + "(" + java.util.Arrays.stream(org.objectweb.asm.Type.getArgumentTypes(m.descriptor()))
                    .map(t -> { String n = t.getClassName(); return n.substring(n.lastIndexOf('.') + 1); })
                    .collect(java.util.stream.Collectors.joining(", ")) + ")");
        }
        if (kept.isEmpty()) return;
        String names = String.join(", ", kept);
        // Every later save of the class keeps the same constructor again; said once.
        if (!KEPT_CONSTRUCTORS_SAID.add(className + "#" + names)) return;
        ReloadVerification.restartEquivalentNotice(
                // ledger-exempt: a restart gives the stale callers NoSuchMethodError too.
                Plural.word(kept.size(), "Removed constructor ", "Removed constructors ") + names
                + " in " + className + ": code that still calls " + (kept.size() == 1 ? "it" : "them")
                + " gets NoSuchMethodError, as after a restart; a Constructor or MethodHandle obtained"
                + " before the save keeps the previous body.");
    }

    /** "c (calls yalnizB2, which only Base2 provides)" for each pinned method. */
    private static String describePinned(java.util.Map<String, String> pinned) {
        return pinned.entrySet().stream()
                .map(e -> e.getKey().substring(0, e.getKey().indexOf(':'))
                        + " (" + e.getValue() + ")")
                .collect(java.util.stream.Collectors.joining(" and "));
    }

    private static String pinnedNames(java.util.Map<String, String> pinned) {
        return pinned.keySet().stream()
                .map(k -> k.substring(0, k.indexOf(':')))
                .collect(java.util.stream.Collectors.joining(", "));
    }

    /** Whether the new bytecode declares an enum. */
    private static boolean isEnum(byte[] newBytecode) {
        try {
            final boolean[] result = {false};
            new org.objectweb.asm.ClassReader(newBytecode).accept(
                    new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
                        @Override
                        public void visit(int version, int access, String name, String signature,
                                          String superName, String[] interfaces) {
                            result[0] = (access & org.objectweb.asm.Opcodes.ACC_ENUM) != 0
                                    || "java/lang/Enum".equals(superName);
                        }
                    }, org.objectweb.asm.ClassReader.SKIP_CODE);
            return result[0];
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Which of the added fields are static, read from the new bytecode.
     *
     * The diff carries name and descriptor but not access flags, and the
     * distinction matters here: an instance field added by a reload is
     * initialised on new objects, a static one is not.
     */
    /**
     * Say what happened to a changed interface list.
     *
     * <p>This runs only where Reclazz's own engine runs, which is a JVM
     * without enhanced redefinition; on JetBrains Runtime or DCEVM the agent
     * disables this engine and the VM applies the change itself, so there is
     * nothing to warn about there.
     *
     * <p>The message names the interface. "An interface changed" would send
     * the developer back to the diff to work out which one, and the whole
     * reason this exists is that they were previously sent to look for a bug
     * in their own code.
     */
    private void reportInterfaceChange(String className, StructuralAnalyzer.StructuralDiff diff) {
        List<String> added = simpleNames(diff.getAddedInterfaces());
        List<String> removed = simpleNames(diff.getRemovedInterfaces());

        StringBuilder what = new StringBuilder();
        if (!added.isEmpty()) what.append("now declares ").append(String.join(", ", added));
        if (!removed.isEmpty()) {
            if (what.length() > 0) what.append(" and ");
            what.append("no longer declares ").append(String.join(", ", removed));
        }

        // The way out differs by how the JVM was launched, and one sentence for
        // both was wrong for the audience that meets this most. A hybris server
        // runs SapMachine, started by the wrapper outside any IDE: "IntelliJ
        // already ships JBR" is true and useless there, because the bundled
        // runtime only reaches JVMs the IDE launches. Switching a hybris
        // server means installing standalone JBR and repointing the server's
        // own JVM, and JBR is not an SAP-supported runtime, which a team
        // deserves to know before rather than after.
        // Only an ADDED interface has a way out. DCEVM documents its one
        // unsupported operation as the hierarchy change, and counts removing an
        // interface as exactly that, alongside changing the superclass. Sending
        // someone to a different JVM for something that JVM also refuses is
        // worse than saying nothing, and on a hybris server it is worse again,
        // because taking that advice means running the platform on a runtime
        // SAP does not support. So a removal says restart, and only a removal
        // mixed with an addition mentions the flag at all.
        String wayOut;
        if (removed.isEmpty()) {
            wayOut = isHybris
                    ? "JBR or DCEVM with -XX:+AllowEnhancedClassRedefinition applies an added "
                      + "interface without a restart, but for this server that means changing "
                      + "its JVM: install standalone JetBrains Runtime, point the wrapper's java "
                      + "at it, and add the flag to tomcat.javaoptions. Note JBR is not an "
                      + "SAP-supported JVM."
                    : "JetBrains Runtime or DCEVM with -XX:+AllowEnhancedClassRedefinition "
                      + "applies an added interface without one; for an application launched "
                      + "from IntelliJ, the IDE already bundles JBR, so it is a "
                      + "run-configuration JVM change.";
        } else if (added.isEmpty()) {
            wayOut = "No JVM removes an interface from a loaded class: DCEVM counts that as a "
                    + "hierarchy change and refuses it the same way it refuses a changed "
                    + "superclass, so a restart is the only thing that applies it.";
        } else {
            wayOut = "An added interface is applied without a restart by JetBrains Runtime or "
                    + "DCEVM with -XX:+AllowEnhancedClassRedefinition; the removal is not, on "
                    + "any JVM, because removing an interface is a hierarchy change. A restart "
                    + "applies that half.";
        }
        StatusReporter.warn(className + " " + what + ", and this JVM will not change the "
                + "interfaces of a loaded class. Everything else in this class reloaded, so "
                + "an instanceof or a cast against " + (added.isEmpty() ? "it" : added.get(0))
                + " still answers the old way until a restart. " + wayOut);
        RestartLedger.note(className, what.toString()
                + ", which a stock JVM cannot apply to a loaded class");
    }

    private static List<String> simpleNames(java.util.Collection<String> internalNames) {
        List<String> names = new ArrayList<>();
        for (String n : internalNames) {
            names.add(n.substring(n.lastIndexOf('/') + 1).replace('$', '.'));
        }
        return names;
    }

    /**
     * The added static fields that still have no value.
     *
     * <p>A field a reload adds never enters the loaded class's schema, because
     * the JVM cannot add one. So every later reload diffs it as added again,
     * and initialising it again would throw away whatever the application has
     * put there since. Asking the store what it already holds is what keeps an
     * unrelated edit from emptying a cache.
     */
    private static java.util.Set<String> uninitialisedStatics(
            StructuralAnalyzer.StructuralDiff diff, byte[] newBytecode, Class<?> owner) {
        java.util.Set<String> pending = new java.util.LinkedHashSet<>();
        try {
            new org.objectweb.asm.ClassReader(newBytecode).accept(
                    new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
                        @Override
                        public org.objectweb.asm.FieldVisitor visitField(
                                int access, String name, String descriptor,
                                String signature, Object value) {
                            boolean isStatic =
                                    (access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0;
                            String key = name + ":" + descriptor;
                            // owner null (class not loaded) makes every added
                            // static count as pending; the reload fails right
                            // after this anyway, so it costs nothing.
                            if (isStatic && diff.getAddedFields().contains(key)
                                    && !FieldStore.isStaticInitialised(owner, name, descriptor)) {
                                pending.add(key);
                            }
                            return null;
                        }
                    }, org.objectweb.asm.ClassReader.SKIP_CODE);
        } catch (Exception ignored) {
            // An unreadable class fails later and louder; there is nothing
            // useful to initialise from it here.
        }
        return pending;
    }

    /**
     * Give the added static fields their initial values, and say plainly which
     * ones kept null or zero and why.
     */
    private void initialiseAddedStatics(String className, Class<?> targetClass,
                                        CompanionGenerator.CompanionResult companion,
                                        MethodHandles.Lookup companionLookup,
                                        Class<?> companionClass,
                                        java.util.Set<String> attempted) {
        StaticInitialiserSlicer.Plan plan = companion.getStaticPlan();
        java.util.List<String> done = new java.util.ArrayList<>();

        // Compile-time constants never reach <clinit>: javac puts them in a
        // ConstantValue attribute on the field, so there is nothing to run.
        for (var entry : plan.constants.entrySet()) {
            String key = entry.getKey();
            String name = key.substring(0, key.indexOf(':'));
            String desc = key.substring(key.indexOf(':') + 1);
            Object value = StaticInitialiserSlicer.narrowConstant(desc, entry.getValue());
            if (FieldStore.initialiseStaticOnce(targetClass, name, desc, value)) {
                done.add(name + " = " + describe(value));
            }
        }

        if (plan.hasCode()) {
            try {
                companionLookup.findStatic(companionClass,
                        StaticInitialiserSlicer.INIT_METHOD,
                        java.lang.invoke.MethodType.methodType(void.class)).invokeExact();
                for (String key : plan.slicedKeys) {
                    done.add(key.substring(0, key.indexOf(':')));
                }
            } catch (Throwable t) {
                // The initialiser threw where <clinit> would have thrown at
                // startup. The class is otherwise reloaded, so this is a
                // warning about one field rather than a failed reload.
                StatusReporter.warn("Initialiser for an added static field in " + className
                        + " threw " + t.getClass().getSimpleName()
                        + (Failures.describe(t) == null ? "" : ": " + Failures.describe(t))
                        + ". Those fields read as null/0.");
                RestartLedger.note(className,
                        "an added static field's initialiser threw, so it reads as null/0");
            }
        }

        if (!done.isEmpty()) {
            StatusReporter.info(Plural.word(done.size(), "Initialised added static field: ",
                    "Initialised added static fields: ") + String.join(", ", done));
        }

        java.util.List<String> refused = new java.util.ArrayList<>();
        for (var entry : plan.refused.entrySet()) {
            String key = entry.getKey();
            if (!attempted.contains(key)) continue;
            refused.add(key.substring(0, key.indexOf(':')) + " (" + entry.getValue() + ")");
        }
        if (!refused.isEmpty()) {
            StatusReporter.warn(Plural.word(refused.size(), "Added static field reads",
                    "Added static fields read") + " as null/0 until restart: "
                    + String.join(", ", refused));
            RestartLedger.note(className,
                    Plural.word(refused.size(), "an added static field ", "added static fields ")
                            + refused + " that read as null/0");
        }
    }

    /** A value as it should appear in a one-line log, strings quoted. */
    private static String describe(Object value) {
        if (value instanceof String s) {
            String shown = s.length() > 40 ? s.substring(0, 37) + "..." : s;
            return '"' + shown + '"';
        }
        return String.valueOf(value);
    }

    private static java.util.List<String> staticFieldNames(StructuralAnalyzer.StructuralDiff diff,
                                                            byte[] newBytecode) {
        java.util.List<String> statics = new java.util.ArrayList<>();
        try {
            new org.objectweb.asm.ClassReader(newBytecode).accept(
                    new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
                        @Override
                        public org.objectweb.asm.FieldVisitor visitField(
                                int access, String name, String descriptor,
                                String signature, Object value) {
                            boolean isStatic =
                                    (access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0;
                            if (isStatic && diff.getAddedFields().contains(name + ":" + descriptor)) {
                                statics.add(name);
                            }
                            return null;
                        }
                    }, org.objectweb.asm.ClassReader.SKIP_CODE);
        } catch (Exception ignored) {
            // Nothing to report is better than failing the reload over a message.
        }
        return statics;
    }

    /**
     * Hand the field store the companion methods that compute an added
     * instance field's initial value, one per field, so the first read of
     * the field on an object built before the reload gets the value the
     * initialiser would have given it. Failing here costs the value, not the
     * reload: the field then reads as the type default, which is what it read
     * before there was an initialiser to run.
     */
    private static void registerInstanceInitialisers(String className, Class<?> targetClass,
                                                     CompanionGenerator.CompanionResult companion,
                                                     MethodHandles.Lookup companionLookup,
                                                     Class<?> companionClass) {
        Map<String, MethodHandle> handles = new LinkedHashMap<>();
        for (String key : companion.getInstancePlan().initialisers.keySet()) {
            String fieldName = key.substring(0, key.indexOf(':'));
            try {
                MethodHandle producer = companionLookup.findStatic(companionClass,
                        InstanceInitialiserSlicer.methodName(fieldName),
                        MethodType.methodType(Object.class, targetClass));
                handles.put(key, producer.asType(
                        MethodType.methodType(Object.class, Object.class)));
            } catch (ReflectiveOperationException | RuntimeException e) {
                StatusReporter.warn("The initialiser of added field " + fieldName + " in "
                        + className + " could not be resolved: " + Failures.describe(e)
                        + ". Objects that already existed read it as null/0/false.");
            }
        }
        FieldStore.setInstanceInitialisers(targetClass, handles);
    }

    /**
     * What an added instance field reads on the objects that already existed,
     * said at the reload rather than found from a stack trace. A field whose
     * initialiser was lifted gets its value on first read; one whose
     * initialiser could not be lifted is named with the reason, because that
     * is the field that will read null on a line that looks as though it
     * cannot.
     */
    private static void reportInstanceFieldValues(StructuralAnalyzer.StructuralDiff diff,
                                                  byte[] newBytecode,
                                                  InstanceInitialiserSlicer.Plan plan) {
        java.util.List<String> assigned = initialisedInstanceFields(diff, newBytecode);
        java.util.List<String> lifted = new java.util.ArrayList<>();
        java.util.List<String> waiting = new java.util.ArrayList<>();
        for (String name : assigned) {
            String reason = null;
            boolean isLifted = false;
            for (var entry : plan.refused.entrySet()) {
                if (entry.getKey().startsWith(name + ":")) reason = entry.getValue();
            }
            for (String key : plan.initialisers.keySet()) {
                if (key.startsWith(name + ":")) isLifted = true;
            }
            if (isLifted) {
                lifted.add(name);
            } else {
                waiting.add(reason == null ? name : name + " (" + reason + ")");
            }
        }
        if (assigned.isEmpty()) {
            StatusReporter.info("Added fields are set on new instances; "
                    + "objects that already existed keep the default (null/0/false).");
            return;
        }
        if (!lifted.isEmpty()) {
            StatusReporter.info(Plural.word(lifted.size(), "Added field ", "Added fields ")
                    + String.join(", ", lifted) + (lifted.size() == 1 ? " gets its" : " get their")
                    + " initialiser's value on first read, on objects that already existed too.");
        }
        if (!waiting.isEmpty()) {
            // Naming them is the whole value of the line. A developer who
            // added one field wants to know that one field is empty, not that
            // a category of thing behaves a way.
            StatusReporter.warn(waiting + " " + (waiting.size() == 1 ? "has" : "have")
                    + " an initialiser that will not have run on objects that already "
                    + "existed: a field's initialiser is constructor code, and those "
                    + "objects were constructed before the field was written. They read "
                    + "null/0/false until they are rebuilt. Instances created from now on "
                    + "get the value.");
        }
    }

    /**
     * The added instance fields whose value the constructor sets.
     *
     * <p>The distinction is what makes the warning worth printing. An added
     * field with no initialiser reads null on a live object and reads null on
     * a new one, so nothing surprising has happened and there is nothing to
     * say. An added field WITH an initialiser reads the developer's value on
     * every object built from now on and null on every object that already
     * exists, and for a Spring singleton every object is one that already
     * exists. That is the case that produces a NullPointerException on a line
     * that reads as though it cannot produce one, which is measured in
     * AddedFieldInitialiserTest.
     *
     * <p>Read from the constructors rather than guessed: a field is counted
     * when some {@code <init>} assigns it, which is exactly what javac emits
     * for an initialiser and for an assignment in the constructor body alike.
     * Both leave a live object without the value, so both are worth naming.
     */
    private static java.util.List<String> initialisedInstanceFields(
            StructuralAnalyzer.StructuralDiff diff, byte[] newBytecode) {
        java.util.Set<String> added = new java.util.LinkedHashSet<>();
        java.util.List<String> assigned = new java.util.ArrayList<>();
        try {
            new org.objectweb.asm.ClassReader(newBytecode).accept(
                    new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
                        @Override
                        public org.objectweb.asm.FieldVisitor visitField(
                                int access, String name, String descriptor,
                                String signature, Object value) {
                            boolean isStatic =
                                    (access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0;
                            if (!isStatic && diff.getAddedFields().contains(name + ":" + descriptor)) {
                                added.add(name);
                            }
                            return null;
                        }

                        @Override
                        public org.objectweb.asm.MethodVisitor visitMethod(
                                int access, String name, String descriptor,
                                String signature, String[] exceptions) {
                            if (!"<init>".equals(name)) return null;
                            return new org.objectweb.asm.MethodVisitor(
                                    org.objectweb.asm.Opcodes.ASM9) {
                                @Override
                                public void visitFieldInsn(int opcode, String owner,
                                                            String fieldName, String fieldDesc) {
                                    if (opcode == org.objectweb.asm.Opcodes.PUTFIELD
                                            && added.contains(fieldName)
                                            && !assigned.contains(fieldName)) {
                                        assigned.add(fieldName);
                                    }
                                }
                            };
                        }
                    }, 0);
        } catch (Exception ignored) {
            // Nothing to report is better than failing the reload over a message.
        }
        return assigned;
    }

    /**
     * Say why a watched class cannot be reloaded structurally.
     *
     * The companion engine needs two fields in the class, and they can only be
     * put there while it is being loaded: retransforming an already-loaded
     * class to add them is a schema change and the JVM rejects it, which was
     * measured rather than assumed. So a class that missed the load-time
     * transform can never get the infrastructure, for the life of that JVM.
     *
     * JPA entities are the case that meets this in practice. They are loaded
     * while the EntityManagerFactory is being built, early enough to slip past
     * instrumentation, and adding a field to one then failed with a JVM
     * message about schemas that said nothing about why this class and not
     * the one next to it.
     */
    private void reportUninstrumented(String className, Class<?> loaded) {
        // Missing metadata has two causes and they are not the same news.
        //
        // A class the JVM has never loaded is an ordinary new file: it will be
        // instrumented the first time something asks for it, and there is
        // nothing for the developer to do. Telling them it "was loaded before
        // Reclazz could instrument it" is a statement about their server that
        // is simply untrue, and it was being made every time a new class was
        // compiled beside a changed one.
        //
        // A class the JVM does have, with no metadata, really did miss the
        // load-time transform, and that one is worth saying.
        if (loaded == null) return;

        // Interfaces are left uninstrumented on purpose (they cannot hold the private fields the
        // transform adds). Their method bodies, default methods included, reload completely, so a save
        // that only edits bodies must not warn or leave a restart in the ledger. A member change is
        // reported by interfaceMembersChanged when it actually happens.
        if (loaded.isInterface()) return;
        if (uninstrumentedReported.add(className)) {
            // Two different reasons produce an uninstrumented class, and
            // guessing the common one would be telling this developer
            // something untrue: a restart is exactly what will not help when
            // the class file is simply newer than this build can read.
            // Nothing for the restart ledger: a restart does not change an
            // exclusion, editing the setting does, and the message says so.
            if (ExcludedClasses.wasExcluded(className)) {
                StatusReporter.warn(className + " is matched by excludeClasses, so it was left "
                        + "uninstrumented on purpose and members cannot be added to it or "
                        + "removed from it. Method body changes still reload. Narrow the "
                        + "pattern if this class was not the one you meant to exclude.");
                return;
            }
            if (ClassFileVersionGuard.wasSkipped(className)) {
                // ledger-exempt: this one names a restart to rule it out. The
                // ledger answers "what would a restart fix", and the answer
                // here is nothing, so an entry would be a wrong answer rather
                // than a missing one.
                StatusReporter.warn(className + " is compiled to a class file version this "
                        + "build cannot read, so it was never instrumented and members cannot "
                        + "be added to it or removed from it. A restart changes nothing here; "
                        + "compiling with an older --release, or a Reclazz that knows this "
                        + "version, does.");
                return;
            }
            StatusReporter.warn(className + " was loaded before Reclazz could instrument it, "
                    + "so only method bodies can be reloaded; adding or removing members "
                    + "needs a restart. JPA entities hit this because the "
                    + "EntityManagerFactory loads them during startup.");
            RestartLedger.note(className,
                    "was loaded before Reclazz could instrument it, so members cannot be "
                    + "added to it or removed from it");
        }
    }

    /** An interface whose methods or fields were added, removed or changed in signature: a restart on a stock JVM. */
    private static ClassReloader.ReloadResult interfaceMembersChanged(String className) {
        String reason = "an interface method or field was added, removed or changed in signature; a stock JVM applies only "
                + "method body changes to an interface (default and static method bodies reload), and JetBrains Runtime "
                + "with enhanced class redefinition applies member changes";
        return interfaceRefusal(className,reason);
    }

    private MethodHandles.Lookup interfaceLookup(Class<?> owner) {
        try {
            var direct = MethodHandles.privateLookupIn(owner, MethodHandles.lookup());
            if (direct.hasFullPrivilegeAccess()) return direct;
        } catch (IllegalAccessException unavailable) {
            // A watched application class in the same module may already have supplied a lookup.
        }
        for (Class<?> type : instrumentation.getAllLoadedClasses()) {
            if (type.getModule() != owner.getModule() || !context.isTransformed(type)) continue;
            var anchor = LookupCapture.get(type);
            if (anchor == null || !anchor.hasFullPrivilegeAccess()) continue;
            try {
                return MethodHandles.privateLookupIn(owner, anchor);
            } catch (IllegalAccessException ignored) {
                // Continue to another application-provided lookup.
            }
        }
        return null;
    }

    private ClassReloader.ReloadResult reloadInterfaceBodies(Class<?> owner, byte[] definition, byte[] source) {
        String className = owner.getName();
        var init = StaticInitializerReset.interfaceInitialization(owner, source);
        var result = standardReload(className, definition, source, owner);
        if (result.isSuccess()) {
            StaticInitializerReset.reportAcceptedInterfaceInitialization(owner, source, init);
        }
        return result;
    }

    private static ClassReloader.ReloadResult interfaceRefusal(String className,String reason) {
        RestartLedger.note(className, reason);
        return ClassReloader.ReloadResult.failure(className + ": " + reason + "; restart to apply", false);
    }

    private final java.util.Set<String> uninstrumentedReported =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    private ClassReloader.ReloadResult standardReload(String className, byte[] newBytecode, byte[] rawAdmission,
                                                      Class<?> existingClass) {
        try {
            if (existingClass == null) {
                StatusReporter.info("New class detected: " + className);
                return ClassReloader.ReloadResult.success(false, false);
            }

            var definition = new java.lang.instrument.ClassDefinition(existingClass, newBytecode);
            com.onurkat.reclazz.transform.PhysicalDefinitions.redefine(instrumentation, definition);
            com.onurkat.reclazz.transform.KeepBaseline.constructorBodiesApplied(existingClass,rawAdmission);
            StaticInitializerReset.afterReload(existingClass, newBytecode, config.isResetStatics());
            // Repository interfaces deliberately have no companion metadata.
            // A successful shape-preserving JVM redefinition must still reach
            // the Data step, or a changed @Query remains cached in its proxy.
            boolean repository = com.onurkat.reclazz.spring.SpringDataReloader.isRepository(existingClass);
            var result = ClassReloader.ReloadResult.success(repository, false);
            if (repository) {
                result.setAnnotationsChanged(true);
                result.setNewBytecode(newBytecode);
            }
            return result;
        } catch (Exception e) {
            return ClassReloader.ReloadResult.failure("Standard reload failed: " + e.getMessage(), false);
        }
    }

    /**
     * @param pinnedMethods         {@code name:descriptor} keys of methods the
     *                              superclass salvage pins to their previous
     *                              implementation, with the reason; empty
     *                              outside that path
     * @param pinnedRedefinePayload the pre-spliced, already-transformed
     *                              payload carrying the pinned methods' old
     *                              bodies, or null outside that path
     */
    private ClassReloader.ReloadResult structuralReload(String className, String internalName, Class<?> targetClass,
                                                         byte[] newBytecode,
                                                         StructuralAnalyzer.StructuralDiff diff,
                                                         java.util.Map<String, String> pinnedMethods,
                                                         byte[] pinnedRedefinePayload) {
        try {
            // Increment version (thread-safe)
            int version = versionCounters.merge(internalName, 1, Integer::sum);

            // Generate companion class. Added statics that have not been given
            // a value yet are worked out first, because the companion carries
            // the code that gives them one.
            // Resolved once here: the added-static bookkeeping and the enum
            // check both need the loaded class, and the storage is now keyed
            // by it. Null means "not loaded", handled by each callee and by
            // the explicit guard a few lines down.
            Class<?> loadedClass = targetClass;
            java.util.Set<String> staticsNeedingValue =
                    uninitialisedStatics(diff, newBytecode, loadedClass);
            // Taken before anything is redefined, for the same reason as every
            // other check of this kind.
            EnumConstantChange.Change enumChange =
                    EnumConstantChange.check(loadedClass, newBytecode);
            Set<String> reflectionConstructors=new HashSet<>();
            var constructorShape=new org.objectweb.asm.tree.ClassNode();
            new org.objectweb.asm.ClassReader(newBytecode).accept(constructorShape,org.objectweb.asm.ClassReader.SKIP_CODE);
            Set<String> physicalConstructors=new HashSet<>();
            if(loadedClass!=null)for(var constructor:ReflectionBridge.physicalDeclaredConstructors(loadedClass))
                physicalConstructors.add(org.objectweb.asm.Type.getConstructorDescriptor(constructor));
            for(var method:constructorShape.methods)if(method.name.equals("<init>") && !physicalConstructors.contains(method.desc))reflectionConstructors.add(method.desc);
            CompanionGenerator.CompanionResult companion = AddedStatics.generating(loadedClass, com.onurkat.reclazz.util.ClassLookup.loadedClasses(instrumentation), () -> CompanionGenerator.generate(
                    internalName, newBytecode, diff, version, staticsNeedingValue,
                    pinnedMethods.keySet(), context,reflectionConstructors,loadedClass.getClassLoader()));

            // Get Lookup from the target class's __reclazz$lookup field
            if (targetClass == null) {
                return ClassReloader.ReloadResult.failure(
                        "Class not loaded, cannot perform structural reload", false);
            }

            // Captured on the first reload, before ReflectionRootFilter hides
            // the field: from then on getDeclaredField answers
            // NoSuchFieldException for it, which the branch below reads as
            // "loaded before the agent". That is true for the class that
            // really was, and wrong for one whose field is merely filtered.
            MethodHandles.Lookup classLookup =
                    LookupCapture.get(targetClass);
            if (classLookup == null) {
                java.lang.reflect.Field lookupField;
                try {
                    lookupField = targetClass.getDeclaredField(InjectedNames.LOOKUP_FIELD);
                } catch (NoSuchFieldException e) {
                    // The loaded class carries no reclazz infrastructure: it was
                    // loaded BEFORE the agent attached, so the load-time transform
                    // never ran (and standard JVMs cannot retrofit fields via
                    // retransform). Body-only changes still work through plain
                    // redefinition; structural changes genuinely need the agent
                    // present at class-load time.
                    if (!diff.isStructural()) {
                        return standardReload(className, newBytecode, newBytecode, targetClass);
                    }
                    return ClassReloader.ReloadResult.failure(
                            "Class " + className + " was loaded before Reclazz attached; " +
                            "structural changes need the Java agent at server start " +
                            "(-javaagent in wrapper.conf / JVM args) or JBR/DCEVM.", true);
                }
                lookupField.setAccessible(true);
                classLookup = (MethodHandles.Lookup) lookupField.get(null);
            }

            if (classLookup == null) {
                return ClassReloader.ReloadResult.failure(
                        "No Lookup available for " + className + " (class may not have been transformed)", false);
            }

            // Define hidden companion class with NESTMATE access
            MethodHandles.Lookup companionLookup = classLookup.defineHiddenClass(
                    companion.getBytecode(), true,
                    MethodHandles.Lookup.ClassOption.NESTMATE);
            Class<?> companionClass = companionLookup.lookupClass();

            // Build method handle map from companion methods
            Map<String, MethodHandle> newTargets = new LinkedHashMap<>();
            for (var entry : companion.getMethodHandleKeys().entrySet()) {
                String siteKey = entry.getKey();
                String methodDesc = entry.getValue();

                // Parse method name and descriptor
                int descStart = methodDesc.indexOf('(');
                String methodName = methodDesc.substring(0, descStart);
                String descriptor = methodDesc.substring(descStart);

                try {
                    MethodType mt = MethodType.fromMethodDescriptorString(descriptor,
                            targetClass.getClassLoader());
                    MethodHandle mh = companionLookup.findStatic(companionClass, methodName, mt);
                    newTargets.put(siteKey, mh);
                } catch (Exception e) {
                    StatusReporter.warn("Failed to resolve companion method: " +
                            methodName + descriptor + ": " + Failures.describe(e));
                }
            }

            // A removed method's callers get what a restart would give them,
            // in the same switch as the new bodies: NoSuchMethodError, or the
            // inherited implementation when it was an override.
            var previousMethods = previousPublishedMethods(targetClass);
            // The physical schema still lacks added members on every later save.
            // Only a source addition, not another body edit, deserves new-handler advice.
            Set<String> addedHandlerMethods = new HashSet<>(diff.getAddedMethods());
            for (var method : previousMethods) addedHandlerMethods.remove(method.name() + ":" + method.descriptor());
            RemovedMethodTargets.Plan removal = RemovedMethodTargets.plan(
                    targetClass, classLookup, removedPublishedMethods(previousMethods, diff.getNewMethods(), diff.getRemovedMethodSigs()));
            removal.targets().forEach(newTargets::putIfAbsent);

            // Before the switch, so no read of an added field on a live object
            // can slip in between the new bodies going live and the field
            // learning its value.
            registerInstanceInitialisers(className, targetClass, companion,
                    companionLookup, companionClass);

            // Snapshot added operation metadata and existing bean identities
            // before publishing bodies or letting Spring recreate a singleton.
            Set<String> operationMethods = com.onurkat.reclazz.spring.SpringAddedOperations.publish(targetClass, newBytecode,
                    classLookup, platformContext == null ? java.util.List.of()
                            : platformContext.getAllApplicationContexts());

            // Re-target all call sites atomically via bootstrap-CL DispatchTable
            DispatchTable.getOrCreate(targetClass).retarget(newTargets, removal.targets());
            publishedMethods.get(targetClass).set(List.copyOf(diff.getNewMethods()));

            // From this line the JVM serves the new bodies, and nothing below
            // can take that back. So each piece of bookkeeping that follows is
            // best-effort on its own: one that throws used to reach the catch
            // at the end of this method, which reported the reload as failed
            // while the class was already dispatching the new code, and took
            // every step after it down with it.

            // Hide the injected members at the root of reflection. Placed
            // after the lookup and companion work above (the filter's captures
            // need the pre-hiding window this reload is still in on its first
            // pass), and before the added members are shown to reflection: a
            // class loaded after startup is first registered here, and a scan
            // landing between the two steps used to see the added members and
            // the __reclazz$ ones together. Also before the constructor-body
            // redefinition below, so the redefinition's reflection-cache
            // invalidation lands on a class whose filter is already on.
            // Idempotent from the second reload on.
            afterSwitch(className, "hiding the injected members from reflection", () -> {
            ReflectionRootFilter
                    .registerInjectedMembersOn(targetClass);

            // A name this save declares stops being hidden, so a
            // remove-then-restore round trip lands where it started.
            //
            // Driven by what the source declares NOW, not by what the diff
            // calls added, and the difference is a bug the live suite found
            // twice. Since the removal payload records the schema the loaded
            // class actually has, a removed method stays in the record, so
            // bringing it back is not an addition and an "added" gate never
            // fires: the member stayed hidden from reflection for good, the
            // MVC scan could not see the handler, and the endpoint the save
            // had just restored answered 404. Declared names are the honest
            // question anyway, and passing one that was never hidden costs a
            // set lookup that finds nothing.
            java.util.Set<String> declaredFieldNames = new java.util.LinkedHashSet<>();
            for (var f : diff.getNewFields()) {
                declaredFieldNames.add(f.name());
            }
            java.util.Set<String> declaredMethodNames = new java.util.LinkedHashSet<>();
            for (var m : diff.getNewMethods()) {
                declaredMethodNames.add(m.name());
            }
            ReflectionRootFilter
                    .unhideRestoredMembersOn(targetClass, declaredFieldNames, declaredMethodNames);
            java.util.Set<String> declaredSignatures = new java.util.LinkedHashSet<>();
            for (var m : diff.getNewMethods()) declaredSignatures.add(m.name() + m.descriptor());
            com.onurkat.reclazz.bootstrap.ReflectionBridge
                    .unhideRestoredOverloads(targetClass, declaredSignatures);
            });

            // Register new fields in FieldStore (bootstrap-CL copy)
            afterSwitch(className, "registering the added fields", () -> {
            Runnable probe = afterSwitchProbe;
            if (probe != null) probe.run();
            for (String fieldKey : diff.getAddedFields()) {
                int colonIdx = fieldKey.indexOf(':');
                String fieldName = fieldKey.substring(0, colonIdx);
                String fieldDesc = fieldKey.substring(colonIdx + 1);
                FieldStore.registerField(internalName, fieldName, fieldDesc);
            }
            });

            // Register forged Method/Field objects with ReflectionBridge
            // so that getDeclaredMethods()/getDeclaredFields() return added members
            afterSwitch(className, "showing the added members to reflection", () -> {
            registerReflectionMetadata(targetClass, newBytecode, newTargets, companionLookup, companionClass);
            });


            Set<String> jacksonGetters = new LinkedHashSet<>();
            boolean hadJacksonGetters = com.onurkat.reclazz.bootstrap.JacksonBridge.hasGetters(targetClass);
            final MethodHandles.Lookup getterLookup = classLookup;
            afterSwitch(className, "making added properties available to Jackson", () -> {
                jacksonGetters.addAll(JacksonAddedGetters.publish(targetClass, newBytecode,
                        getterLookup, newTargets));
                com.onurkat.reclazz.bootstrap.OrikaBridge.reloaded(targetClass,
                        com.onurkat.reclazz.bootstrap.JacksonBridge.hasGetters(targetClass) ? newBytecode : null);
            });

            Set<String> exceptionHandlers = new LinkedHashSet<>();
            afterSwitch(className, "making added exception handlers available to Spring MVC", () -> {
                exceptionHandlers.addAll(AddedExceptionHandlers.publish(targetClass, newBytecode, getterLookup, newTargets));
            });

            Set<String> bindingMethods = new LinkedHashSet<>();
            afterSwitch(className, "making added binder/model methods available to Spring MVC", () -> {
                bindingMethods.addAll(AddedMvcBindingMethods.publish(targetClass, newBytecode, getterLookup, newTargets));
            });

            // A method this reload added is in the companion, which the call
            // sites reach and reflection does not. Anything a framework
            // discovers by looking at the class therefore misses it, and
            // misses it silently: the reload succeeds and the annotation the
            // developer just wrote does nothing.
            afterSwitch(className, "checking what frameworks can see of the added methods", () -> {
            Set<String> reflectedMethods = new HashSet<>();
            for (var method : targetClass.getDeclaredMethods())
                reflectedMethods.add(method.getName() + org.objectweb.asm.Type.getMethodDescriptor(method));
            var missingMethods = diff.getNewMethods().stream()
                    .filter(method -> !reflectedMethods.contains(method.name() + method.descriptor())).toList();
            for (AddedMethodVisibility.Unseen unseen
                    : AddedMethodVisibility.check(newBytecode, missingMethods, isSpringBean(targetClass), jacksonGetters, operationMethods, exceptionHandlers, bindingMethods)) {
                // True on every reload of the class, and information on the
                // first one. The ledger still counts each occurrence, so
                // asking later still knows how long this has been the case.
                if (!AddedMethodVisibility.sayOnce(className, unseen.method())) {
                    RestartLedger.note(className,
                            "added method " + unseen.method() + " that only a restart makes "
                            + "visible to framework scans");
                    continue;
                }
                StatusReporter.warn(className + "." + unseen.method() + " was added, and "
                        + unseen.reason() + ". Calls to it from your own code work; a restart "
                        + "is what puts it where the framework can see it.");
                RestartLedger.note(className,
                        "added method " + unseen.method() + " that only a restart makes visible "
                        + "to framework scans");
            }
            });

            // Members this reload REMOVED stay on the loaded class (a stock
            // JDK will not take them out), and a scan that keeps seeing them
            // keeps acting on them: a removed getter kept being serialised.
            // Hide them the way the injected members are hidden. A method
            // name is only hidden when no overload of it survives, because
            // the JDK filter works by name and would take the survivor too.
            afterSwitch(className, "hiding the removed members from reflection", () -> {
            if (!diff.getRemovedFieldSigs().isEmpty() || !diff.getRemovedMethodSigs().isEmpty()) {
                java.util.Set<String> removedFieldNames = new java.util.LinkedHashSet<>();
                for (var f : diff.getRemovedFieldSigs()) {
                    removedFieldNames.add(f.name());
                }
                java.util.Set<String> survivingMethodNames = new java.util.LinkedHashSet<>();
                for (var m : diff.getNewMethods()) {
                    survivingMethodNames.add(m.name());
                }
                java.util.Set<String> removedMethodNames = new java.util.LinkedHashSet<>();
                java.util.Set<String> removedOverloads = new java.util.LinkedHashSet<>();
                for (var m : diff.getRemovedMethodSigs()) {
                    if (!survivingMethodNames.contains(m.name())) {
                        removedMethodNames.add(m.name());
                    } else {
                        // The name stays, so only this signature goes.
                        removedOverloads.add(m.name() + m.descriptor());
                    }
                }
                com.onurkat.reclazz.bootstrap.ReflectionBridge
                        .hideRemovedOverloads(targetClass, removedOverloads);
                ReflectionRootFilter
                        .hideRemovedMembersOn(targetClass, removedFieldNames, removedMethodNames);
                if (!removedFieldNames.isEmpty() || !removedMethodNames.isEmpty()) {
                    int hidden = removedFieldNames.size() + removedMethodNames.size();
                    StatusReporter.info(Plural.word(hidden, "Removed member", "Removed members")
                            + " hidden from reflection: "
                            + java.util.stream.Stream.concat(
                                    removedFieldNames.stream(), removedMethodNames.stream())
                                    .collect(java.util.stream.Collectors.joining(", "))
                            + Plural.word(hidden,
                                    ". Scans no longer see it; old code holding it still runs.",
                                    ". Scans no longer see them; old code holding them still runs."));
                }
            }
            });

            // Descriptor caches observe the published shape, including names hidden by this save.
            afterSwitch(className, "refreshing caches for the published members",
                    () -> LibraryCaches.flushIfMembersChanged(targetClass));

            // Two different limits, and they used to be reported as one.
            //
            // An instance field added by a reload is initialised on objects
            // built after it, because the new constructor now reaches the
            // loaded class. Objects that already existed keep the type
            // default: they were built before the field did.
            //
            // A static field has no constructor to carry it. Its initialiser
            // is in <clinit>, which the JVM will not run a second time, and
            // re-running the whole of it would reset every other static the
            // application is holding. What can be done is to run the part that
            // belongs to the new field, which is what happens here; what
            // cannot is reported with the reason rather than left to be
            // discovered as a null.
            afterSwitch(className, "initialising the added fields", () -> {
            if (!diff.getAddedFields().isEmpty()) {
                java.util.List<String> addedStatics = staticFieldNames(diff, newBytecode);
                // An enum constant is a static field of the enum's own type, so
                // without this it would be reported as a static field that reads
                // as null, which is true and useless. It is worth its own
                // sentence because the answer is different: not "wait for a
                // restart to see the value" but "this cannot work at all".
                //
                // Even if the constant were conjured up, every switch table,
                // EnumSet and EnumMap in the application is sized for the old
                // count and indexed by ordinal, so the new value would surface
                // as an ArrayIndexOutOfBoundsException somewhere unrelated. A
                // reload that half-works here is worse than one that refuses.
                // The wording lives in EnumConstantChange because the other
                // engine needs the same sentence: on JetBrains Runtime this
                // reloader is switched off, the JVM accepts the redefinition,
                // and the constant is still unusable.
                if (isEnum(newBytecode) && !addedStatics.isEmpty()) {
                    EnumConstantAppender.applyOrExplain(className, targetClass,
                            newBytecode, enumChange, instrumentation);
                } else if (!addedStatics.isEmpty()) {
                    initialiseAddedStatics(className, targetClass, companion,
                            companionLookup, companionClass, staticsNeedingValue);
                }
                reportInstanceFieldValues(diff, newBytecode, companion.getInstancePlan());
            }
            });

            // A pure removal never enters the added-fields branch above, so a
            // tail removal (the one removal that moves no ordinal) is handed
            // to the same decider, which applies it or refuses with the same
            // sentences the other engine uses.
            afterSwitch(className, "applying the enum change", () -> {
            if (isEnum(newBytecode) && enumChange != null && diff.getAddedFields().isEmpty()) {
                EnumConstantAppender.applyOrExplain(className, targetClass,
                        newBytecode, enumChange, instrumentation);
            }
            });

            // Update metadata in TransformContext
            context.putMetadata(internalName, new TransformContext.ClassMetadata(
                    diff.getNewMethods(), diff.getNewFields(), 0, diff.getNewSuperName(),
                    diff.getNewAnnotations()).withOperationDescriptors(diff.getNewOperationDescriptors()));

            boolean isStructural = diff.isStructural();
            String shape = null;

            // A synchronized method whose body moves to the companion used to
            // stop excluding: the companion holds every body as a static
            // method, where the flag would take the companion class's monitor
            // rather than the object's. SynchronizedBodyAdapter wraps the
            // copied body in the monitor the original took, so there is
            // nothing to warn about; SynchronizedSurvivesReloadTest measures
            // the instance case, the static case and the throwing one.

            // Jackson builds a class's serializer once per mapper and keeps it,
            // so a change to what that class serialises to reaches the JSON
            // only when the cache is dropped. Measured on Boot 3.3, stock JDK
            // 21, on a DTO whose endpoint had already been called: renaming a
            // property with @JsonProperty changed nothing at all in the
            // response until this ran.
            //
            // Both kinds of change qualify and for different reasons. An
            // annotation change is the one Jackson can actually see, since
            // redefinition puts the new annotations on the loaded class. A
            // structural change can add companion getters: JacksonAddedGetters
            // supplies their saved metadata to Jackson's reflection calls. A
            // removed one disappears on the next scan, but a mapper holding
            // the old serializer would keep writing it. Later saves also need
            // this flush when only an added getter's annotations changed.
            //
            // It says nothing when it runs: a cache that rebuilds lazily and
            // correctly is not news. The enum path keeps its own sentence,
            // because there the constant was failing outright.
            if (isStructural || diff.isAnnotationsChanged() || hadJacksonGetters || !jacksonGetters.isEmpty()) {
                int mappers = JacksonEnumCaches.flush(); GsonCaches.flush();

                // Bean Validation resolves a class's constraints once and keeps
                // them, so adding @NotBlank to a field of a request body
                // reloaded and changed nothing: measured on Boot 3.3, the
                // request that should now be rejected was still accepted. Here
                // rather than in the Spring orchestrator, because that runs
                // only for classes that are beans and a request body is not.
                int constraints = SpringValidatorReloader.flush(targetClass);

                // SAP Commerce's OCC converters keep a MOXy context per
                // response type, with the type's properties fixed in it.
                int jaxbContexts = JaxbContextCaches.evict(targetClass);
                if (jaxbContexts > 0) {
                    StatusReporter.info("OCC will map " + targetClass.getSimpleName() + " again on its next response ("
                            + Plural.of(jaxbContexts, "cached JAXB context") + " dropped).");
                }

                // Only when something was actually dropped. Under verbose this
                // printed "Framework caches flushed: 0 Jackson mapper(s), 0
                // constraint cache(s)" on every save of a class no framework
                // had ever cached, which is the sentence directly above saying
                // it says nothing when it runs, and then saying it anyway.
                if (config.isVerbose() && (mappers > 0 || constraints > 0)) {
                    StatusReporter.info("Framework caches flushed: "
                            + Plural.of(mappers, "Jackson mapper") + ", "
                            + Plural.of(constraints, "constraint cache"));
                }
            }

            if (isStructural) {
                // The shape of the change travels with the result so the single
                // STRC line can carry it. Printing it here as well produced two
                // adjacent lines opening with the same four words, one with the
                // shape and one with the timing, for one event: watched live,
                // "Structural reload: app.Greeter (v1, +1 method)" and
                // "Structural reload: app.Greeter (29ms)" in the same second.
                shape = "v" + version + ", " + diff.getSummary();
                // Invalidate Hibernate L2 cache for structurally changed classes (Hybris only)
                if (isHybris && hibernateInvalidator != null) {
                    invalidateHibernateCache(hibernateInvalidator, className, platformContext::getAllApplicationContexts);
                }
            }

            // Constructor bodies never route through the companion (super()
            // call chains can't be dispatched), so a changed constructor was
            // silently lost: refreshed beans were still built by the OLD
            // constructor. For body-only diffs the schema is unchanged (same
            // members, same injected infrastructure), so we can legally
            // redefine the original class with the freshly transformed new
            // bytecode, this applies constructor bodies directly.
            // Constructor bodies reach the loaded class either way. For a
            // body-only diff the shape already matches. For a structural one
            // the added members are stripped first, which is the only reason
            // the JVM would have refused: without this, an object created
            // after the reload still ran the constructor compiled before the
            // new field existed, so the field it was supposed to initialise
            // came back null.
            boolean removedBodiesKept = false;
            {
                // RAW bytes on the ordinary path: the registered
                // ReclazzTransformer runs during redefineClasses and injects
                // the infrastructure exactly like at load time. The pinned
                // payload is the exception, prepared and transformed up front
                // so the old bodies could be spliced in; the transformer
                // recognises its own output and passes it through untouched
                // (see ConstructorBodyRedefineTest).
                byte[] redefinePayload = pinnedRedefinePayload != null
                        ? pinnedRedefinePayload
                        : reshapeForRedefinition(newBytecode, diff, targetClass);

                // The reshape above re-adds the member the JVM will not let us
                // delete and gives it a throwing stub. This puts the previous
                // implementation there instead. A trampolined method's callers
                // never reach it (its call site was retargeted above); a lambda
                // body has no call site, and an object made before the save
                // still calls it.
                RemovalPrep kept = null;
                if (pinnedRedefinePayload == null && diff.isStructural()
                        && !removableMethodKeys(diff).isEmpty()) {
                    kept = prepareRemovalPayload(internalName, diff, newBytecode,
                            targetClass);
                    if (kept.payload() != null) {
                        redefinePayload = kept.payload();
                        removedBodiesKept = true;
                    } else if (config.isVerbose()) {
                        StatusReporter.info("Removed methods in " + className
                                + " could not keep their previous implementation ("
                                + kept.refusal() + ").");
                    }
                }

                final byte[] payloadToApply = redefinePayload;
                final boolean keptBodies = removedBodiesKept;
                final RemovalPrep keptPrep = kept;
                // A removed constructor is not an edit of one when its previous
                // body went back into the payload. When it could not, the
                // payload is short of it and the refusal below is about it.
                boolean removedConstructorLost = !keptBodies && diff.getRemovedMethodSigs().stream()
                        .anyMatch(m -> "<init>".equals(m.name()));
                final boolean constructorEdit = removedConstructorLost
                        || !com.onurkat.reclazz.transform.KeepBaseline
                        .survivingConstructorBodiesUnchanged(targetClass,newBytecode);
                final boolean initializerEdit=!com.onurkat.reclazz.transform.KeepBaseline.staticInitializerUnchanged(targetClass,newBytecode);
                // What this class does with the outcome, now or at the end of
                // the batch it is part of. See redefine().
                RedefineOutcome.Handler afterRedefine = outcome -> {
                    if (outcome.applied()) {
                        com.onurkat.reclazz.transform.KeepBaseline.constructorBodiesApplied(targetClass,newBytecode);
                        StaticInitializerReset.afterReload(targetClass, newBytecode, config.isResetStatics(), diff.getAddedFields());
                        // The loaded class now holds what the payload holds,
                        // removed methods included, and the record has to say so
                        // or the next save reads restoring one as adding one.
                        if (keptBodies && keptPrep != null && keptPrep.schema() != null) {
                            context.putMetadata(internalName, keptPrep.schema());
                        }
                        if (keptBodies) reportKeptConstructors(className, diff);
                    } else if (outcome.refused()) {
                        // Refused, the loaded class keeps the shape it had, which is
                        // the shape this payload was built to match. A raw payload
                        // gets that record from the transformer during the attempt;
                        // a prepared one passes through it unrecorded, and the class
                        // stayed recorded in the new logical shape: the next save
                        // then read as body-only and objects built by the physical
                        // constructor read the added fields as null, silently.
                        if (keptBodies && keptPrep != null && keptPrep.schema() != null) {
                            context.putMetadata(internalName, keptPrep.schema());
                        }
                        if (config.isVerbose()) StatusReporter.info("Native redefine refusal for "
                                + className + ": " + outcome.failure());
                        if(constructorEdit) {
                            StatusReporter.warn("Constructor bodies not refreshed for " + className
                                    + ": new objects are still built by the previous constructor. "
                                    + "Other method bodies reloaded; restart to apply the constructor edit.");
                            RestartLedger.note(className,
                                    "a constructor the JVM would not redefine: " + outcome.failure());
                        }
                        if(initializerEdit) {
                            StatusReporter.warn("Static initializer not refreshed for "+className
                                    +": the JVM refused the initializer edit; restart to apply it.");
                            RestartLedger.note(className,"a static initializer the JVM would not redefine: "+outcome.failure());
                        }
                        // Only annotations on members both versions declare, or on
                        // the class: an added member carries its own to
                        // reflection, and a removed one is hidden from it.
                        if(diff.isSurvivingAnnotationsChanged()) {
                            StatusReporter.warn("Annotation metadata not refreshed for " + className
                                    + ": the JVM refused redefinition; restart to apply the annotation edit.");
                            RestartLedger.note(className,"annotation metadata the JVM would not redefine: " + outcome.failure());
                        }
                    } else {
                        StatusReporter.warn("Constructor-body refresh skipped for " + className + ": " + outcome.failure());
                    }
                    if (!removal.isEmpty()) reportRemovedMethods(className, removal);
                };
                // Annotations reach reflection only through the redefinition, and
                // the frameworks re-scan the class as soon as this returns, before
                // the batch ends: deferred, an MVC re-scan mapped the old path.
                if (diff.isAnnotationsChanged()) publishOutcome(targetClass, afterRedefine, redefineOne(targetClass, payloadToApply));
                else redefine(targetClass, payloadToApply, afterRedefine);
            }

            afterSwitch(className, "refreshing reflection and JavaBeans caches", () ->
                    com.onurkat.reclazz.transform.ReflectionMethodTransformer.invalidate(instrumentation,targetClass));
            boolean springBean = isSpringBean(targetClass);

            // Spring reload orchestration is now handled by ReclazzAgent.handleClassFileChange()
            // via SpringReloadOrchestrator.onClassReloaded()

            // Advice is derived from the saved handler shape, without rebinding
            // live components or changing widget definitions.
            if (isHybris && isStructural) {
                var handlers = BackofficeSocketEventDetector.addedHandlers(newBytecode, addedHandlerMethods);
                if (!handlers.isEmpty()) structuralReloadHook.afterReload(targetClass, handlers);
            }

            ClassReloader.ReloadResult result = ClassReloader.ReloadResult.structuralSuccess(
                    springBean, isInterceptor(targetClass), isStructural);
            result.setAnnotationsChanged(diff.isAnnotationsChanged());
            result.setPreviousOperationDescriptors(diff.getPreviousOperationDescriptors());
            result.setMethodsAdded(!diff.getAddedMethods().isEmpty());
            result.setAddedMethodSigs(diff.getAddedMethods());
            result.setRemovedMethodSigs(diff.getRemovedMethods());
            result.setNewBytecode(newBytecode);
            result.setShape(shape);
            if (diff.isAnnotationOnly()) {
                StatusReporter.info("Annotation change on " + className
                        + ", re-scanning the frameworks that read it");
            }
            return result;

        } catch (Throwable e) {
            // Throwable: defineHiddenClass surfaces VerifyError (an Error)
            // for e.g. cross-companion invocations between nested classes.
            // For body-only diffs a plain redefinition of the original class
            // is a fully valid application of the change, the registered
            // transformer re-injects the infrastructure during redefine.
            if (!diff.isStructural()) {
                StatusReporter.warn("Companion reload failed for " + className +
                        " (" + e + "), falling back to class redefinition");
                // On the pinned path the raw payload still carries the
                // entangled methods' NEW bodies, and redefining it would put
                // exactly the crash back that the splice exists to prevent.
                // The spliced payload is the one that is safe to redefine.
                return standardReload(className,
                        pinnedRedefinePayload != null ? pinnedRedefinePayload : newBytecode, newBytecode, targetClass);
            }
            return ClassReloader.ReloadResult.failure(
                    "Structural reload failed: " + e.getMessage(), true);
        }
    }

    /** One step of the bookkeeping that follows the dispatch switch. */
    private interface AfterSwitchStep {
        void run() throws Throwable;
    }

    /**
     * Run first inside the first post-switch step, by tests only, to stand
     * in for a failure the bookkeeping has no other way to be given.
     */
    static volatile Runnable afterSwitchProbe;
    /** Test hook: told each completed post-switch step, in order. */
    static volatile java.util.function.Consumer<String> afterSwitchStepProbe;

    static void invalidateHibernateCache(Object invalidator, String className,
                                         java.util.function.Supplier<java.util.List<Object>> contexts) {
        try {
            invalidator.getClass().getMethod("invalidateCache", String.class, java.util.List.class)
                    .invoke(invalidator, className, contexts.get());
        } catch (Exception failure) {
            StatusReporter.warn("Hibernate L2 cache invalidation failed for " + className + ": "
                    + Failures.describe(failure));
        }
    }

    /**
     * Bookkeeping after the switch is best-effort, step by step: the new
     * bodies are already live, so a step that fails costs what that step
     * does, not the reload, and not the steps after it. Said as what will be
     * missing rather than as a stack.
     */
    private static void afterSwitch(String className, String what, AfterSwitchStep step) {
        try {
            step.run();
            java.util.function.Consumer<String> probe = afterSwitchStepProbe;
            if (probe != null) probe.accept(what);
        } catch (Throwable t) {
            StatusReporter.warn("Reloading " + className + ": " + what + " did not complete ("
                    + Failures.describe(t) + "). The new method bodies are "
                    + "live; what that step does is missing until the next reload of this class "
                    + "or a restart.");
            RestartLedger.note(className,
                    what + " did not complete after a reload");
        }
    }

    /** Strip every logical-only member, including constructors from earlier saves. */
    private static byte[] reshapeForRedefinition(byte[] bytecode,
                                                  StructuralAnalyzer.StructuralDiff diff,
                                                  Class<?> loaded) {
        return reshapeForRedefinition(bytecode, diff, loaded, false);
    }

    private static byte[] reshapeForRedefinition(byte[] bytecode,
                                                  StructuralAnalyzer.StructuralDiff diff,
                                                  Class<?> loaded, boolean constructorStubs) {
        if (loaded == null) return AddedMemberStripper.reshape(bytecode,
                diff.getAddedFields(), diff.getAddedMethods(),
                diff.getRemovedMethodSigs(), diff.getRemovedFieldSigs(), constructorStubs);
        Set<String> methods = new HashSet<>(), fields = new HashSet<>();
        for (var method : ReflectionBridge.physicalDeclaredMethods(loaded))
            methods.add(method.getName() + ":" + org.objectweb.asm.Type.getMethodDescriptor(method));
        for (var constructor : ReflectionBridge.physicalDeclaredConstructors(loaded))
            methods.add("<init>:" + org.objectweb.asm.Type.getConstructorDescriptor(constructor));
        for (var field : ReflectionBridge.physicalDeclaredFields(loaded))
            fields.add(field.getName() + ":" + field.getType().descriptorString());
        var source = new org.objectweb.asm.tree.ClassNode();
        new org.objectweb.asm.ClassReader(bytecode).accept(source, org.objectweb.asm.ClassReader.SKIP_CODE);
        Set<String> addedMethods = new HashSet<>(), addedFields = new HashSet<>();
        for (var method : source.methods) {
            String key = method.name + ":" + method.desc;
            if (!method.name.equals("<clinit>") && !methods.contains(key)) addedMethods.add(key);
        }
        for (var field : source.fields) {
            String key = field.name + ":" + field.desc;
            if (!fields.contains(key)) addedFields.add(key);
        }
        return AddedMemberStripper.reshape(bytecode, addedFields, addedMethods,
                diff.getRemovedMethodSigs(), diff.getRemovedFieldSigs(), constructorStubs);
    }

    /** What one class's redefinition came to, for that class's own follow-up. */
    record RedefineOutcome(boolean applied, boolean refused, Throwable failure) {
        interface Handler {
            void handle(RedefineOutcome outcome);
        }

        static RedefineOutcome ok() {
            return new RedefineOutcome(true, false, null);
        }

        static RedefineOutcome refusedByTheJvm(UnsupportedOperationException failure) {
            return new RedefineOutcome(false, true, failure);
        }

        static RedefineOutcome failed(Throwable t) {
            return new RedefineOutcome(false, false, t);
        }
    }

    private record PendingRedefinition(Class<?> target, byte[] payload, RedefineOutcome.Handler then) {
    }

    /** Terminal native result, distinct from the provisional companion reload result. */
    public enum NativeOutcome { APPLIED, BENIGN_REFUSAL, FAILED }
    private final Map<Class<?>, NativeOutcome> nativeOutcomes = new LinkedHashMap<>();
    private boolean collectingNativeOutcomes;

    public NativeOutcome nativeOutcome(Class<?> type) {
        // A successful reload that needed no deferred native mutation is ready already.
        return nativeOutcomes.getOrDefault(type, NativeOutcome.APPLIED);
    }

    /** The coordinator has consumed these results; release their class/loader references. */
    public void clearNativeOutcomes() { nativeOutcomes.clear(); }

    private int redefineBatchDepth;
    private final List<PendingRedefinition> pendingRedefinitions = new ArrayList<>();

    /**
     * Defer the JVM redefinitions of the reloads that follow until
     * {@link #endBatch()}, which applies them in one call.
     *
     * <p>Each {@code redefineClasses} call is a safepoint and a
     * deoptimisation: measured on 30 small classes, 30 calls took 268 to
     * 284ms and one call with the same 30 definitions 17 to 24ms, in a
     * per-class reload that took 360 to 400ms all told. A save of many
     * classes therefore spends most of its time in the redefinitions, taken
     * one at a time. Between a class's dispatch switch and its redefinition
     * the class already serves its new bodies through the companion; what
     * the redefinition brings is the constructors and the renamed copies, so
     * deferring it to the end of the batch widens that window from nothing to
     * the length of the batch. A class whose annotations changed is the
     * exception and is redefined at once: its annotations are read by the
     * framework re-scans that follow it inside the batch.
     */
    public void beginBatch() {
        if (redefineBatchDepth++ == 0) {
            nativeOutcomes.clear();
            collectingNativeOutcomes = true;
        }
    }

    /** Apply the deferred redefinitions, in one call where the JVM lets us. */
    public void endBatch() {
        if (redefineBatchDepth == 0) return;
        if (--redefineBatchDepth > 0) return;
        try { flushRedefinitions(); }
        finally { collectingNativeOutcomes = false; }
    }

    /** Redefine now, or at the end of the batch this reload is part of. */
    void redefine(Class<?> target, byte[] payload, RedefineOutcome.Handler then) {
        if (redefineBatchDepth > 0) {
            pendingRedefinitions.add(new PendingRedefinition(target, payload, then));
            return;
        }
        publishOutcome(target, then, redefineOne(target, payload));
    }

    private RedefineOutcome redefineOne(Class<?> target, byte[] payload) {
        try {
            com.onurkat.reclazz.transform.PhysicalDefinitions.redefine(instrumentation, new java.lang.instrument.ClassDefinition(target, payload));
            return RedefineOutcome.ok();
        } catch (UnsupportedOperationException refused) {
            return RedefineOutcome.refusedByTheJvm(refused);
        } catch (Throwable t) {
            return RedefineOutcome.failed(t);
        }
    }

    /**
     * One call for the whole batch. The call is all or nothing, so when the
     * JVM refuses any one definition (a class that carries members added
     * since startup is the usual one) every class goes back to its own call
     * and its own outcome, which is exactly what it would have had.
     */
    private void flushRedefinitions() {
        List<PendingRedefinition> pending = new ArrayList<>(pendingRedefinitions);
        pendingRedefinitions.clear();
        if (pending.isEmpty()) return;
        if (pending.size() > 1) {
            java.lang.instrument.ClassDefinition[] definitions =
                    new java.lang.instrument.ClassDefinition[pending.size()];
            for (int i = 0; i < definitions.length; i++) {
                definitions[i] = new java.lang.instrument.ClassDefinition(
                        pending.get(i).target(), pending.get(i).payload());
            }
            try {
                com.onurkat.reclazz.transform.PhysicalDefinitions.redefine(instrumentation, definitions);
                for (PendingRedefinition each : pending) {
                    publishOutcome(each.target(), each.then(), RedefineOutcome.ok());
                }
                return;
            } catch (Throwable oneOfThemWasRefused) {
                if (config.isVerbose()) {
                    StatusReporter.info("Redefining " + pending.size() + " classes in one call was refused ("
                            + oneOfThemWasRefused + "); redefining them one by one");
                }
            }
        }
        for (PendingRedefinition each : pending) {
            publishOutcome(each.target(), each.then(), redefineOne(each.target(), each.payload()));
        }
    }

    private void publishOutcome(Class<?> target, RedefineOutcome.Handler then, RedefineOutcome outcome) {
        if (collectingNativeOutcomes) nativeOutcomes.put(target, outcome.applied() ? NativeOutcome.APPLIED
                : outcome.refused() ? NativeOutcome.BENIGN_REFUSAL : NativeOutcome.FAILED);
        ReloadEffects.forClass(target.getName(), () -> handleOutcome(then, outcome));
    }

    private static void handleOutcome(RedefineOutcome.Handler then, RedefineOutcome outcome) {
        try {
            then.handle(outcome);
        } catch (Throwable t) {
            StatusReporter.warn("A reload's follow-up after redefinition failed: "
                    + Failures.describe(t));
        }
    }

    private boolean instrumentedIdentity(Class<?> type) {
        // Neither record lookup initializes a loaded-but-uninitialized application class.
        return type!=null && (context.isTransformed(type) || LookupCapture.get(type)!=null);
    }

    private Class<?> findLoadedClass(String className) {
        return ClassLookup.findLoadedClass(className, instrumentation,
                context == null ? null : context::recordedLoaders);
    }

    /**
     * Whether the container has an instance of this class to look after.
     *
     * <p>By the annotation's own name, and the list has to include the
     * stereotypes that are only stereotypes through a meta-annotation.
     * {@code @ControllerAdvice} is a {@code @Component} one level up, and
     * reading direct annotations misses that: measured on Boot 3.3, adding
     * {@code @ExceptionHandler} to an advice class reached none of the Spring
     * reloaders at all, because the class was not counted as a bean and the
     * whole orchestrator was skipped. The reload said it had succeeded, which
     * it had, and the endpoint went on answering the default error body.
     */
    private boolean isSpringBean(Class<?> clazz) {
        try {
            for (var annotation : clazz.getAnnotations()) {
                String annotName = annotation.annotationType().getName();
                if (annotName.contains("springframework") &&
                        (annotName.endsWith(".Service") ||
                         annotName.endsWith(".Component") ||
                         annotName.endsWith(".Repository") ||
                         annotName.endsWith(".Controller") ||
                         annotName.endsWith(".RestController") ||
                         annotName.endsWith(".ControllerAdvice") ||
                         annotName.endsWith(".RestControllerAdvice") ||
                         annotName.endsWith(".Configuration") ||
                         annotName.endsWith(".Bean"))) {
                    return true;
                }
                if (annotName.contains("hybris") && annotName.endsWith(".SystemSetup")) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private boolean isInterceptor(Class<?> clazz) {
        try {
            for (Class<?> iface : clazz.getInterfaces()) {
                if (iface.getName().contains("de.hybris.platform.servicelayer.interceptor")) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    /**
     * Register forged Method/Field objects with ReflectionBridge for added members.
     */
    private void registerReflectionMetadata(Class<?> targetClass, byte[] bytecode,
                                             Map<String, MethodHandle> newTargets,
                                             MethodHandles.Lookup companionLookup,
                                             Class<?> companionClass) {
        if (!MethodForge.isAvailable()) return;
        var source = new org.objectweb.asm.tree.ClassNode();
        new org.objectweb.asm.ClassReader(bytecode).accept(source,org.objectweb.asm.ClassReader.SKIP_CODE);
        Set<String> physical = new HashSet<>(), physicalConstructors=new HashSet<>(), physicalFields=new HashSet<>();
        for (var method : ReflectionBridge.physicalDeclaredMethods(targetClass))physical.add(method.getName()+org.objectweb.asm.Type.getMethodDescriptor(method));
        for (var ctor : ReflectionBridge.physicalDeclaredConstructors(targetClass))physicalConstructors.add(org.objectweb.asm.Type.getConstructorDescriptor(ctor));
        for (var field : ReflectionBridge.physicalDeclaredFields(targetClass))physicalFields.add(field.getName()+":"+field.getType().descriptorString());
        var methods = new ArrayList<java.lang.reflect.Method>();
        var fields = new ArrayList<java.lang.reflect.Field>();
        var constructors = new ArrayList<java.lang.reflect.Constructor<?>>();
        var initializers = new LinkedHashMap<String,MethodHandle>();
        var metadataWriter = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
        metadataWriter.visit(org.objectweb.asm.Opcodes.V17,org.objectweb.asm.Opcodes.ACC_PUBLIC,
                source.name+"$__reclazz$Reflection",JacksonAddedGetters.typeParameters(source.signature),"java/lang/Object",null);
        for(var field:source.fields)if(!physicalFields.contains(field.name+":"+field.desc))field.accept(metadataWriter);
        for(var method:source.methods) {
            if(method.name.equals("<clinit>") || (!method.name.equals("<init>") && physical.contains(method.name+method.desc))
                    || method.name.equals("<init>") && physicalConstructors.contains(method.desc)
                    || (method.access & (0x0100|0x0400|0x1000|0x0040))!=0)continue;
            var mv=metadataWriter.visitMethod(method.access,method.name,method.desc,method.signature,method.exceptions.toArray(String[]::new));
            method.accept(new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9,mv){
                @Override public void visitEnd(){super.visitCode();super.visitInsn(org.objectweb.asm.Opcodes.ACONST_NULL);super.visitInsn(org.objectweb.asm.Opcodes.ATHROW);super.visitMaxs(0,0);super.visitEnd();}
            });
        }
        metadataWriter.visitEnd();
        Class<?> metadata;
        try {metadata=companionLookup.defineHiddenClass(metadataWriter.toByteArray(),false,MethodHandles.Lookup.ClassOption.NESTMATE).lookupClass();}
        catch(IllegalAccessException failure){throw new IllegalStateException(failure);}
        try {
            for(var field:source.fields)if(!physicalFields.contains(field.name+":"+field.desc)) {
                com.onurkat.reclazz.bootstrap.MemberForge.fieldSignature(metadata,field.name,field.signature);
                fields.add(com.onurkat.reclazz.bootstrap.MemberForge.field(targetClass,metadata.getDeclaredField(field.name)));
            }
            for(var method:source.methods) {
                if(method.name.equals("<clinit>") || (method.access & (0x0100|0x0400|0x1000|0x0040))!=0)continue;
                var type=MethodType.fromMethodDescriptorString(method.desc,targetClass.getClassLoader());
                if(method.name.equals("<init>")) {
                    var factoryType=MethodType.fromMethodDescriptorString(AddedConstructorGenerator.descriptor(source.name,method.desc),targetClass.getClassLoader());
                    MethodHandle factory=companionLookup.findStatic(companionClass,AddedConstructorGenerator.name(method.desc),factoryType);
                    initializers.put(method.desc,factory);
                    if(physicalConstructors.contains(method.desc))continue;
                    constructors.add(com.onurkat.reclazz.bootstrap.MemberForge.constructor(targetClass,metadata.getDeclaredConstructor(type.parameterArray()),method.access,method.signature,factory));
                    continue;
                }
                if(physical.contains(method.name+method.desc))continue;
                var handle=findDispatchHandle(method.name,method.desc,newTargets,companionLookup,companionClass,targetClass);
                String overrideSiteKey = null;
                if(handle!=null) {
                    String key = InjectedNames.siteKey(method.name, CallSiteAdapter.descHash(method.desc), Modifier.isStatic(method.access));
                    if (!Modifier.isStatic(method.access) && !Modifier.isPrivate(method.access)) overrideSiteKey = key;
                    handle=DispatchTable.getOrCreate(targetClass).getOrCreateMethodSite(key,new java.lang.invoke.MutableCallSite(handle)).dynamicInvoker();
                }
                var carrier=metadata.getDeclaredMethod(method.name,type.parameterArray());
                var forged=MethodForge.forgeMethod(targetClass,method.name,type.parameterArray(),type.returnType(),method.access,handle,method.signature,carrier.getExceptionTypes());
                if(forged!=null){MethodForge.metadata(forged,carrier,handle,overrideSiteKey);methods.add(forged);}
            }
        }catch(ReflectiveOperationException failure){throw new IllegalStateException(failure);}
        com.onurkat.reclazz.bootstrap.MemberForge.initializers(targetClass,initializers);
        ReflectionBridge.replaceClassState(targetClass,methods,fields,constructors);
        com.onurkat.reclazz.transform.ReflectionMethodTransformer.invalidate(instrumentation,targetClass);
    }

    /**
     * Find the dispatch MethodHandle for a method from the companion class targets.
     */
    private MethodHandle findDispatchHandle(String methodName, String descriptor,
                                             Map<String, MethodHandle> newTargets,
                                             MethodHandles.Lookup companionLookup,
                                             Class<?> companionClass,
                                             Class<?> targetClass) {
        // Try to find in the newTargets map by exact site key match.
        // Site keys use format "name:descHash" (instance) or "static:name:descHash" (static).
        String descHash = CallSiteAdapter.descHash(descriptor);
        String instanceKey = InjectedNames.siteKey(methodName, descHash);
        String staticKey = InjectedNames.staticSiteKey(methodName, descHash);
        MethodHandle target = newTargets.get(instanceKey);
        if (target != null) return target;
        target = newTargets.get(staticKey);
        if (target != null) return target;

        // Try direct lookup in companion class
        try {
            // For instance methods, companion has static method with receiver prepended
            String staticDesc = "(" + "L" + targetClass.getName().replace('.', '/') + ";" +
                    descriptor.substring(1);
            MethodType mt = MethodType.fromMethodDescriptorString(staticDesc, targetClass.getClassLoader());
            return companionLookup.findStatic(companionClass, methodName, mt);
        } catch (Exception e) {
            // Returning null here means "this member has no companion
            // target", which is normal for unchanged members, but a real
            // resolution failure looks identical, so surface it in verbose.
            if (config.isVerbose()) {
                StatusReporter.warn("No companion target for " + methodName
                        + descriptor + ": " + e);
            }
        }

        return null;
    }

    /**
     * Convert a JVM field descriptor to a Class object.
     */
    private static Class<?> descriptorToClass(String desc, ClassLoader cl) {
        return switch (desc.charAt(0)) {
            case 'Z' -> boolean.class;
            case 'B' -> byte.class;
            case 'C' -> char.class;
            case 'S' -> short.class;
            case 'I' -> int.class;
            case 'J' -> long.class;
            case 'F' -> float.class;
            case 'D' -> double.class;
            case 'V' -> void.class;
            case 'L' -> {
                String className = desc.substring(1, desc.length() - 1).replace('/', '.');
                try {
                    yield Class.forName(className, false, cl);
                } catch (ClassNotFoundException e) {
                    yield Object.class;
                }
            }
            case '[' -> {
                try {
                    yield Class.forName(desc.replace('/', '.'), false, cl);
                } catch (ClassNotFoundException e) {
                    yield Object[].class;
                }
            }
            default -> Object.class;
        };
    }
}
