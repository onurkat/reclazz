/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.transform.KeepBaseline;

import com.onurkat.reclazz.platform.PlatformContext;
import com.onurkat.reclazz.ui.ReloadEffects;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;

import java.lang.reflect.Method;
import com.onurkat.reclazz.ui.Failures;
import com.onurkat.reclazz.ui.Plural;
import com.onurkat.reclazz.util.Reflect;

/**
 * Generic Spring bean reloader that works with any Spring application.
 * Refreshes singleton beans by destroying and recreating them.
 *
 * All Spring interaction is via reflection, no compile-time Spring dependency.
 * Graceful no-op if Spring is not present.
 */
public class SpringBeanReloader {

    private final PlatformContext platformContext;
    private final java.util.List<SpringProxyRecreation.Receipt> nativeProxyReceipts=new java.util.ArrayList<>();
    java.util.List<SpringProxyRecreation.Receipt> nativeProxyReceipts(){return java.util.List.copyOf(nativeProxyReceipts);}

    private java.util.function.Supplier<Class<?>[]> loadedClasses=()->null;
    public void setLoadedClasses(java.util.function.Supplier<Class<?>[]> census){loadedClasses=java.util.Objects.requireNonNull(census);}

    private com.onurkat.reclazz.platform.PreservedSingletons preservedSingletons =
            com.onurkat.reclazz.platform.PreservedSingletons.NONE;

    public void setPreservedSingletons(com.onurkat.reclazz.platform.PreservedSingletons hook) {
        preservedSingletons = java.util.Objects.requireNonNull(hook);
    }

    private Object[] refreshPreserving(Object context, String name) throws Exception {
        Object factory = SpringBeans.getBeanFactory(context);
        var names = preservedSingletons.names(context);
        try (var edges = SpringSingletonPreservation.detach(factory, name, names)) {
            return destroyAndRefreshBean(context, name);
        }
    }

    public SpringBeanReloader(PlatformContext platformContext) {
        this.platformContext = platformContext;
    }

    /** XML/@Bean products without a stereotype enter only the verified first-proxy path. */
    void refreshPlainProxy(Class<?> type) {
        nativeProxyReceipts.clear();
        var contexts=platformContext.getAllApplicationContexts();
        var seen=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Object,Boolean>());
        var handled=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Object,Boolean>());
        for(Object context:contexts)try {
            Object factory=SpringBeans.getBeanFactory(context);if(factory==null||!seen.add(factory))continue;
            String[] names;
            try {
                names = findBeanNamesByType(context, type);
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                continue;
            }
            for (String name : names) {
                Object current=factory.getClass().getMethod("getSingleton",String.class).invoke(factory,name);
                if(current==null||handled.contains(current))continue;
                if(!SpringProxyRecreation.annotated(type)&&!SpringProxyRecreation.pending(factory,name))continue;
                var outcome=SpringProxyRecreation.refresh(contexts,context,name,type,loadedClasses,preservedSingletons);
                if(outcome.applied()){handled.addAll(outcome.replacements().values());nativeProxyReceipts.addAll(outcome.receipts());}
            }
        }catch(Exception|LinkageError failure){
            String reason="first-proxy inspection unavailable: "+Failures.describe(failure);RestartLedger.note(type.getName(),reason);StatusReporter.warn(type.getName()+": "+reason);
        }
    }

    /**
     * Refresh a specific Spring bean after its class has been reloaded.
     */
    public void refreshBean(String className) {
        refreshBean(className, null);
    }

    /**
     * Refresh with the actual reloaded Class when available, class-object
     * type matching works across contexts regardless of classloaders.
     */
    public void refreshBean(String className, Class<?> reloadedClass) {
        refreshBean(className, reloadedClass, null);
    }

    void refreshBean(String className, Class<?> reloadedClass, SpringAddedBeanReloader.PreparedRawConfigs raw) {
        refreshBean(className, reloadedClass, raw, null);
    }

    void refreshBean(String className, Class<?> reloadedClass, SpringAddedBeanReloader.PreparedRawConfigs raw,
                     KeepBaseline.Input keepInput) {
        refreshBean(className, reloadedClass, raw, keepInput, false);
    }

    void refreshBean(String className, Class<?> reloadedClass, SpringAddedBeanReloader.PreparedRawConfigs raw,
                     KeepBaseline.Input keepInput, boolean listenerOwner) {
        refreshBean(className, reloadedClass, raw, keepInput, listenerOwner, true);
    }

    void refreshBean(String className, Class<?> reloadedClass, SpringAddedBeanReloader.PreparedRawConfigs raw,
                     KeepBaseline.Input keepInput, boolean listenerOwner, boolean reportBeanRefresh) {
        nativeProxyReceipts.clear();
        try {
            // Iterate every live context (global + web contexts): the bean
            // may be defined in any of them, or in several.
            var contexts = platformContext.getAllApplicationContexts();
            if (contexts.isEmpty()) {
                // Spring context isn't ready yet. Reloads triggered during
                // server startup (before the context is built) have nothing
                // to refresh, Spring will instantiate the new class version
                // when it eventually wires beans. Stay silent: spamming this
                // on every reload is noise.
                return;
            }

            // Phase 1: refresh the bean itself wherever it is DEFINED.
            // Remember old→new instance pairs for reference healing below.
            java.util.LinkedHashSet<String> refreshedNames = new java.util.LinkedHashSet<>();
            java.util.IdentityHashMap<Object, Object> replacements = new java.util.IdentityHashMap<>();
            var nativeHandled=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Object,Boolean>());
            int totalRefreshed = 0, kept = 0;
            boolean allOwnersEmpty = true;
            SpringMvcSingletons mvcBefore = batchDepth > 0 ? batchMvcBefore : null;
            var seenFactories = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Object, Boolean>());
            int ownerIndex = 0;
            for (Object appContext : contexts) {
                ownerIndex++;
                try {
                    Object localFactory = SpringBeans.getBeanFactory(appContext);
                    if (localFactory != null && !seenFactories.add(localFactory)) continue;
                    String[] beanNames = (reloadedClass != null)
                            ? findBeanNamesByType(appContext, reloadedClass)
                            : findBeanNamesByClass(appContext, className);
                    if (beanNames.length > 0) allOwnersEmpty = false;
                    for (String beanName : beanNames) {
                        Object current=localFactory.getClass().getMethod("getSingleton",String.class).invoke(localFactory,beanName);
                        if (SpringConstructorSave.consume(current)) {
                            totalRefreshed++;
                            if (reportBeanRefresh) ReloadEffects.note("bean " + beanName + " re-created with its new constructor dependencies");
                            continue;
                        }
                        if(nativeHandled.contains(current))continue;
                        if (raw != null && raw.preserves(appContext, beanName,
                                localFactory.getClass().getMethod("getSingleton", String.class).invoke(localFactory, beanName))) {
                            ReloadEffects.note("raw configuration " + beanName + " preserved");
                            continue;
                        }
                        if(keepInput==null||!SingletonKeepPolicy.forBean(localFactory,beanName,reloadedClass,keepInput).keep()
                                ||SpringProxyRecreation.annotated(reloadedClass)||SpringProxyRecreation.pending(localFactory,beanName)) {
                            var proxyTransition=SpringProxyRecreation.refresh(contexts,appContext,beanName,reloadedClass,loadedClasses,preservedSingletons);
                            if(proxyTransition.handled()) {
                                if(proxyTransition.applied()){replacements.putAll(proxyTransition.replacements());nativeHandled.addAll(proxyTransition.replacements().values());nativeProxyReceipts.addAll(proxyTransition.receipts());totalRefreshed++;}
                                continue; // The native transaction owns its consumers; never run a second destructive cascade.
                            }
                        }
                        if (mvcBefore == null) {
                            mvcBefore = SpringMvcSingletons.capture(contexts);
                            if (batchDepth > 0) batchMvcBefore = mvcBefore;
                        }
                        var jms = SpringJmsReloader.prepareDependencyRefresh(contexts, appContext, beanName);
                        var kafka = jms == null ? SpringKafkaReloader.prepareDependencyRefresh(contexts, appContext, beanName) : null;
                        var rabbit = jms == null && kafka == null ? SpringRabbitReloader.prepareDependencyRefresh(contexts, appContext, beanName) : null;
                        var ordinary = jms == null && kafka == null && rabbit == null
                                ? SpringConstructorDependencies.prepareOrdinary(contexts, appContext, beanName) : null;
                        if (ordinary != null) {
                            if (batchDepth > 0) queueOrdinary(ordinary);
                            else ordinary.recreate(platformContext.getAllApplicationContexts(), replacements);
                            ReloadEffects.note("ordinary constructor owner prepared: " + beanName);
                            totalRefreshed++;
                            continue; // This snapshot owns its exact leaf; name-only legacy cascade must not rediscover it.
                        }
                        var decision = listenerOwner || jms != null || kafka != null || rabbit != null
                                ? new SingletonKeepPolicy.Decision(false, "listener owner")
                                : SingletonKeepPolicy.forBean(localFactory, beanName, reloadedClass, keepInput);
                        if (decision.keep()) {
                            kept++;
                            ReloadEffects.note("bean " + beanName + " kept, state preserved");
                            continue;
                        }
                        var constructor = SpringConstructorDependencies.prepare(contexts, appContext, beanName);
                        if (constructor != null) constructor.apply();
                        Object[] pair = jms != null ? jms.recreate() : kafka != null ? kafka.recreate() : rabbit != null ? rabbit.recreate() : refreshPreserving(appContext, beanName);
                        if (pair != null && pair[0] != null && pair[1] != null && pair[0] != pair[1]) {
                            replacements.put(pair[0], pair[1]);
                        }
                        // This transaction already rebuilt all leaf owners. Do not destroy them again in phase 2.
                        if (jms == null && kafka == null && rabbit == null) refreshedNames.add(beanName);
                        if (reportBeanRefresh) ReloadEffects.note("bean " + beanName + " re-created (" + decision.reason() + ")");
                        if (reportBeanRefresh) StatusReporter.detail("Spring bean refreshed: " + beanName);
                        totalRefreshed++;
                    }
                } catch (Exception | LinkageError e) {
                    allOwnersEmpty = false;
                    StatusReporter.error("Failed to refresh Spring bean for " + className + ": owner "
                            + ownerIndex + "/" + contexts.size() + ": " + Failures.describe(e));
                }
            }

            if (totalRefreshed == 0 && kept == 0) {
                if (allOwnersEmpty) StatusReporter.info("No Spring bean found for class: " + className);
                return;
            }

            // Phases 2 and 3 sweep every singleton in every context, so in a
            // batch they run ONCE at the end rather than per reloaded class.
            if (batchDepth > 0) {
                batchRefreshedNames.addAll(refreshedNames);
                batchReplacements.putAll(replacements);
                return;
            }
            applyDependentsAndHealing(contexts, refreshedNames, replacements);
            MvcResolvedHandlerCache.refresh(contexts, new SpringMvcReloader(platformContext));
            if (mvcBefore != null) mvcBefore.publishCurrent();

        } catch (Exception e) {
            StatusReporter.error("Failed to refresh Spring bean for " + className + ": " + Failures.describe(e));
        }
    }

    /**
     * Phase 2 (dependent cascade) + phase 3 (stale-reference healing).
     *
     * Phase 2: a bean that @Autowired the refreshed one records that
     * dependency in ITS OWN factory, e.g. a controller in a child
     * DispatcherServlet context depending on a service from the parent.
     * Phase 3: dependency bookkeeping is best-effort (edges are scrubbed on
     * destroy), so also sweep live singletons and re-point fields that still
     * hold a destroyed instance. Identity comparison, no type guessing.
     */
    private void applyDependentsAndHealing(java.util.List<Object> contexts,
                                           java.util.LinkedHashSet<String> refreshedNames,
                                           java.util.IdentityHashMap<Object, Object> replacements) {
        cascadeDependents(contexts, refreshedNames);
        if (!replacements.isEmpty()) {
            int healed = healStaleReferences(contexts, replacements);
            if (healed > 0) {
                StatusReporter.info("Re-pointed " + Plural.of(healed, "stale reference")
                        + " to refreshed bean instances");
            }
        }
    }

    // ---- Batch mode -------------------------------------------------
    // A single save-all can reload dozens of classes. Cascading and
    // healing per class means one full singleton sweep per class; batched,
    // it is one sweep for the whole reload.

    private int batchDepth;
    private SpringMvcSingletons batchMvcBefore;
    private final java.util.LinkedHashSet<String> batchRefreshedNames = new java.util.LinkedHashSet<>();
    private final java.util.IdentityHashMap<Object, Object> batchReplacements = new java.util.IdentityHashMap<>();
    private final java.util.List<SpringConstructorDependencies.Ordinary> batchOrdinary = new java.util.ArrayList<>();

    private void queueOrdinary(SpringConstructorDependencies.Ordinary next) throws Exception {
        // Exactly two nodes, not a graph scheduler: a helper snapshot subsumes a direct save of its leaf.
        for (var existing : java.util.List.copyOf(batchOrdinary)) {
            if (existing.covers(next.root())) {
                existing.validate(platformContext.getAllApplicationContexts());
                return;
            }
            if (next.covers(existing.root())) batchOrdinary.remove(existing);
        }
        batchOrdinary.add(next);
    }

    /** Defer dependent cascade and healing until {@link #endBatch()}. */
    public void beginBatch() {
        batchDepth++;
    }

    /** Run the deferred cascade/healing once for everything refreshed. */
    public void endBatch() {
        if (batchDepth == 0) return;
        if (--batchDepth > 0) return;
        if (batchRefreshedNames.isEmpty() && batchReplacements.isEmpty() && batchOrdinary.isEmpty()) {
            batchMvcBefore = null;
            return;
        }
        try {
            var contexts = platformContext.getAllApplicationContexts();
            for (var plan : batchOrdinary) plan.validate(contexts);
            for (var plan : batchOrdinary) plan.recreate(contexts, batchReplacements);
            applyDependentsAndHealing(platformContext.getAllApplicationContexts(),
                    new java.util.LinkedHashSet<>(batchRefreshedNames),
                    new java.util.IdentityHashMap<>(batchReplacements));
            MvcResolvedHandlerCache.refresh(platformContext.getAllApplicationContexts(), new SpringMvcReloader(platformContext));
            if (batchMvcBefore != null) batchMvcBefore.publishCurrent();
        } catch (Exception e) {
            StatusReporter.error("Deferred Spring refresh failed: " + Failures.describe(e));
        } finally {
            batchRefreshedNames.clear();
            batchReplacements.clear();
            batchOrdinary.clear();
            batchMvcBefore = null;
        }
    }

    /** Type match with the ACTUAL reloaded Class, classloader-exact. */
    private String[] findBeanNamesByType(Object appContext, Class<?> targetClass) throws ReflectiveOperationException {
        Method nonEager = Reflect.findMethod(appContext.getClass(), "getBeanNamesForType",
                Class.class, boolean.class, boolean.class);
        if (nonEager != null) {
            String[] names = (String[]) nonEager.invoke(appContext, targetClass, true, false);
            return names != null ? names : new String[0];
        }
        Method getBeanNamesForType = appContext.getClass().getMethod(
                "getBeanNamesForType", Class.class);
        String[] names = (String[]) getBeanNamesForType.invoke(appContext, targetClass);
        return names != null ? names : new String[0];
    }

    private String[] findBeanNamesByClass(Object appContext, String className) throws Exception {
        try {
            Class<?> targetClass = Class.forName(className, false,
                    appContext.getClass().getClassLoader());
            return findBeanNamesByType(appContext, targetClass);
        } catch (ClassNotFoundException e) {
            return new String[0];
        }
    }

    /** @return {oldInstance, newInstance} for singletons, else null */
    /**
     * Package-private and static: the property rebinder and the security
     * reloader recreate beans by name through this same door, so a bean is
     * destroyed and rebuilt in exactly one way everywhere.
     */
    record NamedRefresh(Object[] instances, java.util.Set<String> names) { }

    static NamedRefresh destroyAndRefreshBean(Object appContext, String beanName, java.util.List<Object> contexts) throws Exception {
        var jms = SpringJmsReloader.prepareDependencyRefresh(contexts, appContext, beanName);
        if (jms != null) return new NamedRefresh(jms.recreate(), jms.refreshedNames());
        var kafka = SpringKafkaReloader.prepareDependencyRefresh(contexts, appContext, beanName);
        if (kafka != null) return new NamedRefresh(kafka.recreate(), kafka.refreshedNames());
        var rabbit = SpringRabbitReloader.prepareDependencyRefresh(contexts, appContext, beanName);
        if (rabbit != null) return new NamedRefresh(rabbit.recreate(), rabbit.refreshedNames());
        SpringRabbitReloader.requireNoPropertyConsumer(contexts, appContext, beanName);
        SpringJmsReloader.requireNoPropertyConsumer(contexts, appContext, beanName);
        SpringKafkaReloader.requireNoPropertyConsumer(contexts, appContext, beanName);
        return new NamedRefresh(destroyAndRefreshBean(appContext, beanName), java.util.Set.of(beanName));
    }

    static Object[] destroyAndRefreshBean(Object appContext, String beanName) throws Exception {
        Object beanFactory = SpringBeans.getBeanFactory(appContext);

        Method isSingleton = beanFactory.getClass().getMethod("isSingleton", String.class);
        boolean singleton = (Boolean) isSingleton.invoke(beanFactory, beanName);

        if (singleton) {
            Object oldInstance = null;
            Method getSingleton = Reflect.findMethod(beanFactory.getClass(),
                    "getSingleton", String.class);
            if (getSingleton != null) {
                oldInstance = getSingleton.invoke(beanFactory, beanName);
            }

            Method destroySingleton = Reflect.findMethod(beanFactory.getClass(),
                    "destroySingleton", String.class);
            if (destroySingleton != null) {
                destroySingleton.invoke(beanFactory, beanName);
            }

            Method getBean = appContext.getClass().getMethod("getBean", String.class);
            Object newInstance = getBean.invoke(appContext, beanName);
            return new Object[] { oldInstance, newInstance };
        } else {
            StatusReporter.info("Bean '" + beanName + "' is not a singleton. " +
                    "New instances will use the updated class automatically.");
            return null;
        }
    }

    /**
     * Sweep every live singleton in every context and re-point fields that
     * still hold a destroyed bean instance to its replacement. This is what
     * actually fixes the "existing @Autowired references still hold the old
     * instance" problem, dependency-map cascading alone cannot, because
     * Spring scrubs those edges during destroySingleton.
     */
    /**
     * Per-class list of reference-typed instance fields, computed once.
     *
     * getDeclaredFields() allocates a fresh Field[] (with a full copy of
     * each Field) on EVERY call, and setAccessible has its own cost, at
     * ~10k singletons a naive sweep re-derived hundreds of thousands of
     * Field objects per reload. Class objects are weakly held so unloaded
     * classes (including our own hidden companions) stay collectable.
     */
    private static final java.util.Map<Class<?>, java.lang.reflect.Field[]> FIELD_CACHE =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /**
     * The cached fields name their declaring class, so a weak key alone never
     * lets go of a reloaded web application's classes. Called after such a
     * reload.
     */
    public static void dropRetiredFields() {
        synchronized (FIELD_CACHE) {
            FIELD_CACHE.keySet().removeIf(type -> com.onurkat.reclazz.util.RetiredLoaders.isRetired(type.getClassLoader()));
        }
    }

    static java.lang.reflect.Field[] candidateFields(Class<?> type) {
        return FIELD_CACHE.computeIfAbsent(type, t -> {
            java.util.List<java.lang.reflect.Field> out = new java.util.ArrayList<>();
            for (Class<?> c = t; c != null && c != Object.class; c = c.getSuperclass()) {
                java.lang.reflect.Field[] declared;
                try {
                    declared = c.getDeclaredFields();
                } catch (Throwable e) {
                    continue;
                }
                for (java.lang.reflect.Field f : declared) {
                    if (f.getType().isPrimitive()) continue;
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    try {
                        f.setAccessible(true);
                    } catch (Throwable e) {
                        continue; // module-protected, never readable, skip forever
                    }
                    out.add(f);
                }
            }
            return out.toArray(new java.lang.reflect.Field[0]);
        });
    }

    /** Package-private and static for the same reason as {@link #destroyAndRefreshBean}. */
    static int healStaleReferences(java.util.List<Object> contexts,
                                   java.util.IdentityHashMap<Object, Object> replacements) {
        // Only fields whose declared type could possibly hold one of the
        // replaced instances are worth reading. Assignability is checked
        // against the field's declared type, so an interface- or
        // Object-typed field is still considered.
        java.util.List<Class<?>> staleTypes = new java.util.ArrayList<>();
        for (Object stale : replacements.keySet()) {
            staleTypes.add(stale.getClass());
        }

        int healed = 0;
        java.util.Set<Object> visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Object appContext : contexts) {
            try {
                Object beanFactory = SpringBeans.getBeanFactory(appContext);
                Method getSingletonNames = Reflect.findMethod(beanFactory.getClass(), "getSingletonNames");
                Method getSingleton = Reflect.findMethod(beanFactory.getClass(), "getSingleton", String.class);
                if (getSingletonNames == null || getSingleton == null) continue;

                String[] names = (String[]) getSingletonNames.invoke(beanFactory);
                for (String name : names) {
                    Object bean;
                    try {
                        bean = getSingleton.invoke(beanFactory, name);
                    } catch (Exception e) {
                        continue;
                    }
                    if (bean == null || !visited.add(bean)) continue;
                    healed += swapFields(bean, replacements, staleTypes);
                }
            } catch (Exception e) {
                StatusReporter.warn("Stale-reference healing skipped a context: " + e);
            }
        }
        return healed;
    }

    private static int swapFields(Object bean,
                                  java.util.IdentityHashMap<Object, Object> replacements,
                                  java.util.List<Class<?>> staleTypes) {
        int swapped = 0;
        for (java.lang.reflect.Field f : candidateFields(bean.getClass())) {
            if (!couldHold(f.getType(), staleTypes)) continue;
            try {
                Object value = f.get(bean);
                Object replacement = (value != null) ? replacements.get(value) : null;
                if (replacement != null) {
                    f.set(bean, replacement);
                    swapped++;
                }
            } catch (Throwable ignored) {
                // final/inaccessible at write time, leave the field alone
            }
        }
        return swapped;
    }

    /** True if a field of this declared type could reference a stale bean. */
    private static boolean couldHold(Class<?> fieldType, java.util.List<Class<?>> staleTypes) {
        for (Class<?> stale : staleTypes) {
            if (fieldType.isAssignableFrom(stale)) return true;
        }
        return false;
    }

    /**
     * Iteratively refresh singletons that depend on any of the given bean
     * names, in every live context, until a fixpoint is reached. Dependency
     * registrations live in the factory that CREATED the dependent bean,
     * so each context's own factory must be queried.
     */
    private void cascadeDependents(java.util.List<Object> contexts,
                                   java.util.LinkedHashSet<String> refreshedNames) {
        java.util.Set<String> done = new java.util.HashSet<>();
        boolean progress = true;
        int guard = 0;
        while (progress && guard++ < 5) {
            progress = false;
            for (Object appContext : contexts) {
                try {
                    Object beanFactory = SpringBeans.getBeanFactory(appContext);
                    Method getDependentBeans = Reflect.findMethod(beanFactory.getClass(),
                            "getDependentBeans", String.class);
                    if (getDependentBeans == null) continue;

                    var preserved = preservedSingletons.names(appContext);
                    for (String name : java.util.List.copyOf(refreshedNames)) {
                        String[] dependents = (String[]) getDependentBeans.invoke(beanFactory, name);
                        if (dependents == null) continue;
                        for (String dep : dependents) {
                            if (!preserved.isEmpty() && preserved.contains(SpringSingletonPreservation.canonical(beanFactory, dep))) continue;
                            String key = System.identityHashCode(appContext) + "@" + dep;
                            if (!done.add(key)) continue;
                            try {
                                refreshPreserving(appContext, dep);
                                refreshedNames.add(dep);
                                progress = true;
                                StatusReporter.info("Dependent bean re-wired: " + dep);
                            } catch (Exception e) {
                                StatusReporter.warn("Could not re-wire dependent bean '" + dep + "': " + Failures.describe(e));
                            }
                        }
                    }
                } catch (Exception e) {
                    // Do not silently skip a context, that hides genuine
                    // cascade failures (e.g. a servlet context whose factory
                    // rejects the reflective dependent-beans lookup).
                    StatusReporter.warn("Dependent cascade skipped a context: " + e);
                }
            }
        }
    }
}
