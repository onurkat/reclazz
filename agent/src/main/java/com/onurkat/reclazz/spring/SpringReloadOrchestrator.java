/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.transform.KeepBaseline;

import com.onurkat.reclazz.platform.PlatformContext;
import com.onurkat.reclazz.ui.ReloadEffects;
import com.onurkat.reclazz.ui.StatusReporter;
import com.onurkat.reclazz.ui.RestartLedger;

/**
 * Coordinates all Spring-related reloaders in the correct order.
 *
 * <p>The opening moves are bespoke and stay written out: what the container
 * thinks the bean needs injected has to be dropped before anything re-creates
 * it, the bean is refreshed, and the MVC mappings are re-scanned with the
 * added method signatures and the new bytecode in hand. They produce results
 * that later parts of the same method read.
 *
 * <p>Everything after that is a list. See {@link #buildSteps()}: ten steps of
 * the same shape, each told which class reloaded and left to decide whether it
 * has anything to do, and each run on its own so that one throwing is one step
 * that did not happen rather than the end of the sequence. A new framework
 * integration is a name and a lambda in that list.
 *
 * <p>Each reloader is a no-op if the relevant Spring module is not on the
 * classpath or the reloaded class does not use the relevant annotations.
 */
public class SpringReloadOrchestrator {

    private final SpringBeanReloader beanReloader;
    private final SpringMvcReloader mvcReloader;
    private final SpringCacheReloader cacheReloader;
    private final SpringSchedulerReloader schedulerReloader;
    private final SpringEventReloader eventReloader;
    private final SpringKafkaReloader kafkaReloader;
    private final SpringJmsReloader jmsReloader;
    private final SpringRabbitReloader rabbitReloader;
    private final SpringAddedBeanReloader addedBeanReloader;
    private final SpringAopReloader aopReloader;
    private final SpringAsyncReloader asyncReloader;
    private final SpringDataReloader dataReloader;
    private final SpringSecurityReloader securityReloader;
    private final SpringOperationSourceReloader operationSourceReloader;
    private final SpringInjectionMetadataReloader injectionMetadataReloader;
    private final SpringLifecycleReloader lifecycleReloader;
    private final PlatformContext platformContext;
    private final SpringControllerAdviceReloader exceptionHandlerReloader;
    private final java.util.List<ReloadSteps.Step> afterTheBeanIsBack;
    private java.util.Map<String, java.util.List<String>> refreshOwnersOnHelper = java.util.Map.of();
    // Class names that have added a member at any point this session, so they
    // carry a companion the agent regenerates on every reload. A companion-added
    // @EventListener or @Transactional/@Cacheable method can later be removed by
    // an edit the per-reload structural diff cannot see: the member was never in
    // the class's baseline, so adding or editing it reads as structural but
    // removing it reads as a body-only change. Once a class is known to carry
    // added members, the event and operation-source steps below run on every one
    // of its reloads, so a removed companion listener or transactional method is
    // still cleaned up. Plain classes that never add a member stay out of this
    // set, so the common body-only save skips both context-sized steps.
    // Only an added method that takes advice of its own has companion operation
    // metadata worth a "may still be stale" warning; plain added methods do not.
    private boolean companionOperations(ReloadSteps.Reloaded r) {
        return classesWithAddedMembers.contains(r.className())
                && com.onurkat.reclazz.spring.SpringAddedOperations.addedMethodsNeedAdvice(r.type());
    }
    private final java.util.Set<String> classesWithAddedMembers =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Opt-in helper-class -> cache-owner-class names to recreate after a helper reload. */
    public void setRefreshOwnersOnHelper(java.util.Map<String, java.util.List<String>> mapping) {
        this.refreshOwnersOnHelper = mapping == null ? java.util.Map.of() : mapping;
    }

    public SpringReloadOrchestrator(PlatformContext platformContext) {
        this.platformContext = platformContext;
        this.beanReloader = new SpringBeanReloader(platformContext);
        this.mvcReloader = new SpringMvcReloader(platformContext);
        this.cacheReloader = new SpringCacheReloader(platformContext);
        this.schedulerReloader = new SpringSchedulerReloader(platformContext);
        this.eventReloader = new SpringEventReloader(platformContext);
        this.kafkaReloader = new SpringKafkaReloader(platformContext);
        this.jmsReloader = new SpringJmsReloader(platformContext);
        this.rabbitReloader = new SpringRabbitReloader(platformContext);
        this.addedBeanReloader = new SpringAddedBeanReloader(platformContext);
        this.aopReloader = new SpringAopReloader(platformContext);
        this.asyncReloader = new SpringAsyncReloader(platformContext);
        this.dataReloader = new SpringDataReloader(platformContext);
        this.securityReloader = new SpringSecurityReloader(platformContext);
        this.operationSourceReloader = new SpringOperationSourceReloader(platformContext);
        this.injectionMetadataReloader = new SpringInjectionMetadataReloader(platformContext);
        this.lifecycleReloader = new SpringLifecycleReloader(platformContext);
        this.exceptionHandlerReloader = new SpringControllerAdviceReloader(platformContext);
        this.newBeanRegistrar = new SpringNewBeanRegistrar(platformContext, mvcReloader);
        // Last, because every step refers to a reloader above it.
        this.afterTheBeanIsBack = buildSteps();
    }

    private final SpringNewBeanRegistrar newBeanRegistrar;

    public void setLoadedClasses(java.util.function.Supplier<Class<?>[]> census) {
        beanReloader.setLoadedClasses(census);
        aopReloader.setLoadedClasses(census);
    }

    public void setPreservedSingletons(com.onurkat.reclazz.platform.PreservedSingletons hook) {
        beanReloader.setPreservedSingletons(hook);
        aopReloader.setPreservedSingletons(hook);
    }

    /**
     * A brand-new class file whose class the JVM has never loaded: register it
     * as a bean when it carries a stereotype.
     *
     * @return the registration result, including terminal condition outcomes
     *         that must not enter the ordinary class-initializing reload path
     */
    public SpringNewBeanRegistrar.Outcome registerNewBeanClass(String className, byte[] bytecode) {
        return newBeanRegistrar.registerIfComponent(className, bytecode);
    }

    /**
     * Run all applicable Spring reloaders after a class has been reloaded.
     *
     * @param className the fully qualified class name
     * @param reloadedClass the reloaded Class object (may be null if class is not yet loaded)
     * @param isStructural whether the reload involved structural changes
     */
    /**
     * Defer the expensive cross-context work (dependent cascade and
     * stale-reference healing) until {@link #endBatch()} so a multi-class
     * reload sweeps the singletons once instead of once per class.
     */
    public void beginBatch() {
        addedBeanReloader.beginBatch();
        beanReloader.beginBatch();
        operationSourceReloader.beginBatch();
    }

    public void endBatch() {
        try { addedBeanReloader.endBatch(); }
        finally { try { beanReloader.endBatch(); } finally { operationSourceReloader.endBatch(); } }
    }

    private java.util.Set<String> previousOperationDescriptors;
    public void setPreviousOperationDescriptors(java.util.Set<String> descriptors) {
        previousOperationDescriptors=descriptors==null?null:java.util.Set.copyOf(descriptors);
    }
    public void setOperationScheduler(java.util.function.BiFunction<Runnable,Long,Runnable> timer,
                                      java.util.function.Consumer<Runnable> admission) {
        operationSourceReloader.setScheduler(timer,admission);
    }
    public void closeOperationRepairs() { operationSourceReloader.close(); }

    public void clearUnbatchedHierarchy() {
        addedBeanReloader.clearUnbatchedHierarchy();
    }

    public void onNativeHierarchyReloaded(Class<?> type, byte[] admitted) {
        addedBeanReloader.nativeHierarchy(type, admitted);
    }

    public void refreshAddedInjectionPoints(Class<?> type, KeepBaseline.Input input) {
        AddedInjectionPoints.refresh(platformContext, type, input);
    }

    public void onHelperReloaded(String className, Class<?> type) {
        onHelperReloaded(className, type, false, false, false, java.util.Set.of(), null);
    }

    public void onHelperReloaded(String className, Class<?> type,
                                 boolean isStructural, boolean annotationsChanged,
                                 boolean addedMethods, java.util.Set<String> addedMethodSigs,
                                 byte[] newBytecode) {
        if (type == null) return;
        if (addedMethods) SpringAddedBeanReloader.reportBootApplicationFactories(type, addedMethodSigs, newBytecode);
        addedBeanReloader.hierarchyHelper(type, newBytecode);
        operationSourceReloader.beginReload(type,isStructural||annotationsChanged);
        if((isStructural||annotationsChanged)&&SpringProxyRecreation.annotated(type))injectionMetadataReloader.reload();
        beanReloader.refreshPlainProxy(type);
        operationSourceReloader.nativeRecreated(type,beanReloader.nativeProxyReceipts());
        if (addedMethods) classesWithAddedMembers.add(className);
        ReloadSteps.runAll(java.util.List.of(new ReloadSteps.Step("Cache eviction",
                        r -> cacheReloader.reloadCaches(r.type())),
                // @Bean/programmatic aspects need not carry a Spring stereotype.
                new ReloadSteps.Step("AOP proxy refresh", r -> aopReloader.reloadAopProxies(r.type())),
                // Factory products and registered singletons may have operation
                // annotations without a class stereotype. Keep their metadata
                // current without entering bean recreation or lifecycle discovery.
                new ReloadSteps.Step("Transaction and cache metadata", r -> {
                    if (r.structural() || r.annotationsChanged()
                            || classesWithAddedMembers.contains(r.className())) {
                        operationSourceReloader.reloadOperationSources(r.type(), r.annotationsChanged(), previousOperationDescriptors, r.bytecode(), companionOperations(r));
                    }
                }),
                new ReloadSteps.Step("Method security metadata", r -> {
                    if (r.structural() || r.annotationsChanged()
                            || classesWithAddedMembers.contains(r.className())) {
                        securityReloader.refreshMethodSecurity(r.type(), r.annotationsChanged());
                    }
                })),
                new ReloadSteps.Reloaded(className, type, isStructural, annotationsChanged, addedMethodSigs, newBytecode));
        refreshMappedCacheOwners(className, type);
    }

    /**
     * Opt-in: after a helper reloads, recreate the Spring singleton cache owners a
     * developer mapped to it, so a custom cache the owner holds is rebuilt through the
     * fresh helper logic. The agent cannot infer which owner a helper feeds, so the
     * mapping is explicit; each owner is recreated through the same guarded bean-reload
     * lifecycle, which rejects non-singletons and FactoryBeans, and active-listener
     * owners are declined here rather than risking a dropped registration.
     */
    private void refreshMappedCacheOwners(String helperName, Class<?> helperType) {
        java.util.List<String> owners = refreshOwnersOnHelper.get(helperName);
        if (owners == null || owners.isEmpty()) return;
        ClassLoader loader = helperType.getClassLoader();
        for (String ownerName : owners) {
            Class<?> ownerClass;
            try {
                // Resolve in the helper's own loader, so the same owner name in a
                // different context/classloader is never refreshed by accident.
                ownerClass = Class.forName(ownerName, false, loader);
            } catch (Throwable notHere) {
                StatusReporter.warn("Cache owner " + ownerName + " not found in "
                        + helperName + "'s classloader; not refreshed");
                continue;
            }
            if (isApplicationListener(ownerClass)) {
                StatusReporter.warn("Cache owner " + ownerName
                        + " is an event listener; restart to refresh it, not refreshed here");
                RestartLedger.note(ownerName,
                        "event-listener cache owner not refreshed after a helper reload; restart to rebuild its cache");
                continue;
            }
            try {
                var lifecycle = lifecycleReloader.prepare(ownerClass, java.util.Set.of(), null);
                if (lifecycle == null) {
                    StatusReporter.warn("Cache owner " + ownerName
                            + " is not a recreatable singleton; not refreshed");
                    continue;
                }
                if (!lifecycle.install()) {
                    StatusReporter.warn("Cache owner " + ownerName
                            + " could not be prepared for refresh; not refreshed");
                    continue;
                }
                beanReloader.refreshBean(ownerName, ownerClass);
                ReloadEffects.note("cache owner refreshed");
                StatusReporter.detail("Recreated cache owner " + ownerName
                        + " after " + helperName + " reloaded");
            } catch (Throwable failure) {
                StatusReporter.warn("Cache owner " + ownerName + " refresh failed: "
                        + com.onurkat.reclazz.ui.Failures.describe(failure) + "; not refreshed");
            }
        }
    }

    private static boolean isApplicationListener(Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getSuperclass())
            for (Class<?> i : c.getInterfaces())
                if (i.getName().equals("org.springframework.context.ApplicationListener")) return true;
        return false;
    }

    public void onClassReloaded(String className, Class<?> reloadedClass, boolean isStructural) {
        onClassReloaded(className, reloadedClass, isStructural, false);
    }

    public void onClassReloaded(String className, Class<?> reloadedClass,
                                boolean isStructural, boolean annotationsChanged) {
        onClassReloaded(className, reloadedClass, isStructural, annotationsChanged, false);
    }

    /**
     * @param addedMethods whether this reload added methods, which the mapping
     *                     scan cannot see on a stock JDK
     */
    public void onClassReloaded(String className, Class<?> reloadedClass,
                                boolean isStructural, boolean annotationsChanged,
                                boolean addedMethods) {
        onClassReloaded(className, reloadedClass, isStructural, annotationsChanged,
                addedMethods, java.util.Set.of(), null);
    }

    /**
     * @param addedMethodSigs the methods this reload added, as name:descriptor
     * @param newBytecode     the compiled class, where those methods can be read
     */
    public void onClassReloaded(String className, Class<?> reloadedClass,
                                boolean isStructural, boolean annotationsChanged,
                                boolean addedMethods,
                                java.util.Set<String> addedMethodSigs,
                                byte[] newBytecode) {
        onClassReloaded(className, reloadedClass, isStructural, annotationsChanged,
                addedMethods, addedMethodSigs, newBytecode, null);
    }

    public void onClassReloaded(String className, Class<?> reloadedClass,
                                boolean isStructural, boolean annotationsChanged,
                                boolean addedMethods, java.util.Set<String> addedMethodSigs,
                                byte[] newBytecode, KeepBaseline.Input keepInput) {
        applyClassReload(className, reloadedClass, isStructural, annotationsChanged, addedMethods, addedMethodSigs,
                newBytecode, keepInput, false);
    }

    public void onClassReloaded(String className, Class<?> reloadedClass,
                                boolean isStructural, boolean annotationsChanged,
                                boolean addedMethods, java.util.Set<String> addedMethodSigs,
                                byte[] newBytecode, KeepBaseline.Input keepInput, boolean repositoryOperationsInstalled) {
        if (repositoryOperationsInstalled) {
            applyClassReload(className, reloadedClass, isStructural, annotationsChanged, addedMethods, addedMethodSigs,
                    newBytecode, keepInput, true);
        } else {
            onClassReloaded(className, reloadedClass, isStructural, annotationsChanged, addedMethods, addedMethodSigs,
                    newBytecode, keepInput);
        }
    }

    public void onClassReloaded(String className, Class<?> type, boolean structural, boolean annotationsChanged,
                                boolean addedMethods, java.util.Set<String> added, byte[] bytes,
                                KeepBaseline.Input input, boolean repositoryOperations, java.util.Set<String> removed) {
        if (removed.isEmpty()) {
            onClassReloaded(className, type, structural, annotationsChanged, addedMethods, added, bytes, input, repositoryOperations);
        } else {
            applyClassReload(className, type, structural, annotationsChanged, addedMethods, added, bytes, input, repositoryOperations, removed);
        }
    }

    private void applyClassReload(String className, Class<?> type, boolean structural, boolean annotationsChanged,
                                  boolean addedMethods, java.util.Set<String> added, byte[] bytes,
                                  KeepBaseline.Input input, boolean repositoryOperations) {
        applyClassReload(className, type, structural, annotationsChanged, addedMethods, added, bytes, input, repositoryOperations, java.util.Set.of());
    }

    private void applyClassReload(String className, Class<?> reloadedClass,
                                  boolean isStructural, boolean annotationsChanged,
                                  boolean addedMethods, java.util.Set<String> addedMethodSigs,
                                  byte[] newBytecode, KeepBaseline.Input keepInput, boolean repositoryOperationsInstalled,
                                  java.util.Set<String> removedMethods) {
        if (reloadedClass == null) return;
        operationSourceReloader.beginReload(reloadedClass,isStructural||annotationsChanged);
        if (addedMethods) classesWithAddedMembers.add(className);

        SpringAddedBeanReloader.PreparedRawConfigs raw;
        try { raw = addedBeanReloader.prepareRaw(reloadedClass, addedMethodSigs, newBytecode); }
        catch (Throwable failure) {
            String reason = "Added @Bean needs a restart: " + com.onurkat.reclazz.ui.Failures.describe(failure);
            RestartLedger.note(className, reason); StatusReporter.warn(reason); return;
        }
        var security = securityReloader.prepare(reloadedClass);
        if (security != null && security.restart()) {
            securityReloader.publish(reloadedClass, security);
            return;
        }
        if(!isSpringBean(reloadedClass)) {
            if((isStructural||annotationsChanged)&&SpringProxyRecreation.annotated(reloadedClass))injectionMetadataReloader.reload();
            beanReloader.refreshPlainProxy(reloadedClass);
            operationSourceReloader.nativeRecreated(reloadedClass,beanReloader.nativeProxyReceipts());
        }
        JacksonMapperRefresh.NativeCapture nativeJackson = null;
        if (isSpringBean(reloadedClass)) {
            NativeFactoryRetirement retirement = null;
            if (java.util.Arrays.stream(reloadedClass.getDeclaredAnnotations()).anyMatch(a ->
                    a.annotationType().getName().equals("org.springframework.context.annotation.Configuration"))) {
                try {
                    retirement = NativeFactoryRetirement.prepare(reloadedClass, keepInput, removedMethods, newBytecode == null, platformContext);
                } catch (Exception | LinkageError failure) {
                    NativeFactoryRetirement.refuse(reloadedClass, failure);
                    return;
                }
                try {
                    nativeJackson = JacksonMapperRefresh.captureNative(reloadedClass,
                            newBytecode != null ? newBytecode : keepInput == null ? null : keepInput.newRaw(),
                            platformContext::getAllApplicationContexts);
                } catch (Exception | LinkageError refused) {
                    JacksonMapperRefresh.restart();
                    return;
                }
            }
            schedulerReloader.beforeBeanRefresh(reloadedClass);
            var lifecycle = lifecycleReloader.prepare(reloadedClass, addedMethodSigs, newBytecode);
            if (lifecycle == null) return;
            // 0. What the container thinks this class needs injected, before
            // anything re-creates it. Spring answers that once per bean and
            // keeps it, so adding @Autowired to a field that was already there
            // reloaded, refreshed the bean, and left the field null: measured
            // on Boot 3.3, with nothing anywhere saying why. The refresh below
            // is what asks the cache, so emptying it after would be a reload
            // too late.
            if (isStructural || annotationsChanged) {
                injectionMetadataReloader.reload();
            }

            // 1. Bean refresh, pass the actual Class object: its own
            // classloader is the only reliable way to match bean types
            // across contexts with different classloaders.
            boolean listenerOwner = jmsReloader.hasListeners(reloadedClass, newBytecode)
                    || kafkaReloader.hasListeners(reloadedClass, newBytecode)
                    || rabbitReloader.hasListeners(reloadedClass, newBytecode);
            // A proxied listener owner (say @KafkaListener plus @Transactional)
            // cannot be recreated here, and a body-only save does not need it
            // to be: the redefinition already made the new body live behind
            // the proxy the containers dispatch through. Keep it and its
            // consumers. Anything beyond method bodies takes the path below.
            java.util.List<String> keptListenerOwners = listenerOwner
                    ? ProxiedListenerOwnerKeep.keep(platformContext.getAllApplicationContexts(), reloadedClass,
                            keepInput, isStructural, annotationsChanged, addedMethodSigs)
                    : null;
            // Every broker validates its consumers of this bean before any of
            // them retires one, so a refusal on one broker leaves the bean's
            // consumers running on all of them.
            if (keptListenerOwners == null && !ListenerRetirement.retireAll(className, java.util.List.of(
                    ListenerRetirement.broker("Kafka", () -> kafkaReloader.prepareBeanRefresh(reloadedClass, newBytecode)),
                    ListenerRetirement.broker("JMS", () -> jmsReloader.prepareBeanRefresh(reloadedClass, newBytecode)),
                    ListenerRetirement.broker("Rabbit", () -> rabbitReloader.prepareBeanRefresh(reloadedClass, newBytecode, addedMethodSigs)))))
                return;
            if (!lifecycle.install()) return;
            if (retirement != null) {
                try {
                    retirement.apply();
                } catch (Exception | LinkageError failure) {
                    NativeFactoryRetirement.refuse(reloadedClass, failure);
                    return;
                }
            }
            // Repository products have one refresh owner, including when their
            // interface also carries the ordinary Spring @Repository stereotype.
            if (keptListenerOwners != null) {
                for (String name : keptListenerOwners) {
                    ReloadEffects.note("bean " + name + " kept, state preserved");
                    StatusReporter.detail("Proxied listener bean " + name
                            + " kept with its consumers: only method bodies changed");
                }
            } else if ((retirement == null || retirement.needsConfigurationRefresh()) && !SpringDataReloader.isRepository(reloadedClass)) {
                beanReloader.refreshBean(className, reloadedClass, raw, keepInput, listenerOwner, security == null);
                operationSourceReloader.nativeRecreated(reloadedClass,beanReloader.nativeProxyReceipts());
            }

            // 2. MVC re-scan. Structural changes need it because the set of
            // handler methods moved; annotation changes need it because the
            // mapping itself did, and that edit is not structural. Gating on
            // structural alone left a changed @RequestMapping live in the
            // class and stale in the registry.
            // Any reload of a controller, not just a structural one. On a JVM
            // with native enhanced redefinition the agent does not compute a
            // diff, because the JVM applies the change itself, so a method
            // added to a controller arrived with nothing marked structural and
            // the mapping was never re-scanned: the new endpoint answered 404
            // on a runtime that could have served it. Re-scanning a single
            // controller is cheap and produces the same registry twice over.
            if (isController(reloadedClass)) {
                // What Spring worked out about this handler's PARAMETERS, which
                // re-registering the mapping does not touch: the name, the
                // default and whether a parameter is required are cached per
                // MethodParameter, and that key compares the method and the
                // index, so a fresh one finds the stale answer. Measured on
                // Boot 3.3, changing a defaultValue changed nothing.
                SpringArgumentResolverCaches.flush(
                        platformContext.getAllApplicationContexts());

                java.util.Set<String> addedHandlers =
                        SpringMvcReloader.mappedMethodsAmong(addedMethodSigs, newBytecode);
                boolean mvcReloaded = mvcReloader.reloadMappings(reloadedClass, addedHandlers);

                // The scan runs on every controller reload and says so only
                // when the mapping could have moved. A body-only change
                // re-registers the same mappings, which is worth doing and not
                // worth a line in the log.
                boolean worthSaying = isStructural || annotationsChanged;
                if (mvcReloaded && worthSaying) {
                    ReloadEffects.note("mappings re-scanned");
                    StatusReporter.detail("Spring MVC mappings re-scanned for " + className);

                    // A re-scan reads the class through reflection, and a
                    // method this reload added is not there to be read: on a
                    // stock JDK it lives in the companion. Existing mappings
                    // are updated, a brand new one is not, and saying only
                    // that the scan ran would leave the developer refreshing a
                    // 404 wondering which of the two of us is wrong.
                    //
                    // Only the added methods that actually carry a mapping
                    // annotation count here. A reload that adds a private
                    // helper, or the lambda$ synthetics an edited body brings
                    // with it, used to end in "a handler method ... needs a
                    // restart" about handlers that never existed (measured:
                    // every lambda edit in a controller printed it).
                    if (isStructural && !addedHandlers.isEmpty()) {
                        // The scan cannot see a method that lives in the
                        // companion, so it is given a class that can be read.
                        boolean mapped = mvcReloader.registerAddedEndpoints(
                                reloadedClass, addedHandlers, newBytecode);
                        if (mapped) {
                            ReloadEffects.note("added handlers mapped");
                            StatusReporter.detail("Handler methods added by this reload are mapped.");
                        } else {
                            StatusReporter.warn("A handler method added by this reload is not visible "
                                    + "to the mapping scan and needs a restart. Existing mappings, "
                                    + "including changed ones, are live.");
                            RestartLedger.note(reloadedClass.getName(),
                                    "a handler method added by a reload that the mapping scan cannot see");
                        }
                    }
                }
            }
        }

        // A configurer that adds a @Bean and registers it in the same save (addInterceptors calling the new
        // factory) must replay after the factory is registered and routed: before that, the call reaches the
        // plain method body and the chain would hold an unmanaged object beside a different singleton.
        boolean configurer = SpringMvcInterceptors.isConfigurer(reloadedClass);
        boolean afterAddedFactories = configurer && AddedBeanAdapter.declaresAddedFactory(newBytecode, addedMethodSigs);
        if (configurer && !afterAddedFactories) {
            SpringMvcInterceptors.refresh(reloadedClass, platformContext.getAllApplicationContexts(), addedMethodSigs);
        }
        securityReloader.publish(reloadedClass, security);

        // Steps 3 to 9, each on its own. They share a shape (a class went in,
        // a framework was told) and they share a failure mode: every one asks
        // a class it did not compile against what it has, in an application
        // whose Spring version this agent has never seen. As a bare sequence
        // one of them throwing skipped all the ones after it.
        if (nativeJackson != null) nativeJackson.finish();
        ReloadSteps.runAll(afterTheBeanIsBack,
                new ReloadSteps.Reloaded(className, reloadedClass, isStructural, annotationsChanged,
                        addedMethodSigs, newBytecode, repositoryOperationsInstalled));
        if (afterAddedFactories)
            SpringMvcInterceptors.refresh(reloadedClass, platformContext.getAllApplicationContexts(), addedMethodSigs);
    }

    /**
     * What every reloaded bean goes through once its own refresh is done, in
     * order. A new framework integration is a name and a lambda here.
     *
     * <p>Built once rather than per reload: the reloaders are stateless about
     * the class and hold their own caches, and a save that touches twenty
     * classes should not build twenty of these.
     */
    private java.util.List<ReloadSteps.Step> buildSteps() {
        return java.util.List.of(
            new ReloadSteps.Step("Added Rabbit listeners",
                    r -> rabbitReloader.reloadRabbitListeners(r.type(), r.addedMethods(), r.bytecode())),
            new ReloadSteps.Step("Added JMS listeners",
                    r -> jmsReloader.reloadJmsListeners(r.type(), r.addedMethods(), r.bytecode())),
            new ReloadSteps.Step("Added Kafka listeners",
                    r -> kafkaReloader.reloadKafkaListeners(r.type(), r.addedMethods(), r.bytecode())),
            new ReloadSteps.Step("Added bean factories",
                    r -> addedBeanReloader.reloadBeanMethods(r.type(), r.addedMethods(), r.bytecode())),
            new ReloadSteps.Step("Cache eviction",
                    r -> cacheReloader.reloadCaches(r.type())),

            // Which exceptions a controller advice handles. Spring scans the
            // advice beans once at startup and caches each controller's
            // handlers on first use, so adding @ExceptionHandler to a method
            // that was already there reached nothing: measured on Boot 3.3,
            // the endpoint kept answering the default error body.
            new ReloadSteps.Step("Controller advice re-scan", r -> {
                if (com.onurkat.reclazz.bootstrap.ExceptionHandlerBridge.wasAdapted(r.type())
                        || com.onurkat.reclazz.bootstrap.MvcBindingBridge.wasAdapted(r.type())
                        || ((r.structural() || r.annotationsChanged())
                        && SpringControllerAdviceReloader.carriesAdvice(r.type()))) {
                    exceptionHandlerReloader.reload();
                }
            }),

            // Transaction/cache annotation metadata. Eviction above empties
            // the cached VALUES; this clears the cached ANSWER to "what does
            // the annotation on this method say", which redefinition changes
            // without changing the Method identity the answer is filed under.
            // Only when something beyond the body changed, or the class carries
            // added members: a body-only edit of a plain class does not touch
            // annotations, so the cached answer stays correct, and re-reading it
            // anyway would clear Spring's global annotation caches and every
            // context's whole transaction/cache attribute cache for nothing. A
            // class with a companion still runs it, because a removed added
            // @Transactional/@Cacheable method is invisible to the structural diff.
            new ReloadSteps.Step("Transaction and cache metadata", r -> {
                if (r.structural() || r.annotationsChanged() || classesWithAddedMembers.contains(r.className()))
                    operationSourceReloader.reloadOperationSources(r.type(), r.annotationsChanged(), previousOperationDescriptors, r.bytecode(), companionOperations(r));
            }),

            // The same cache, one framework over. Method security resolves
            // @PreAuthorize once per method and keeps the answer under a key
            // that redefinition does not change, so an edited expression keeps
            // being enforced as it was written. This runs for every class, not
            // only for security configurations: the edit that needs it is an
            // annotation on a service method, which never reaches the
            // filter-chain rebuild below because such a class is not one.
            new ReloadSteps.Step("Method security metadata",
                    r -> securityReloader.refreshMethodSecurity(r.type(), r.annotationsChanged())),

            new ReloadSteps.Step("Scheduler re-registration",
                    r -> {
                        if (isSpringBean(r.type()))
                            schedulerReloader.afterBeanRefresh(r.type(), r.addedMethods(), r.bytecode());
                        else schedulerReloader.reloadScheduledMethods(r.type(), r.addedMethods(), r.bytecode());
                    }),
            // Same relevance gate. An existing @EventListener adapter on an
            // original method holds a Method whose body redefinition updated in
            // place, so a body-only edit keeps dispatching through it with nothing
            // to re-register; running anyway means two full listener-registry
            // scans per context on every save. An added listener lives on the
            // companion, so the class is in classesWithAddedMembers and still runs
            // here: its removal is invisible to the structural diff and would
            // otherwise leave a stale adapter firing.
            new ReloadSteps.Step("Event listener re-registration", r -> {
                if (r.structural() || r.annotationsChanged() || classesWithAddedMembers.contains(r.className()))
                    eventReloader.reloadEventListeners(r.type(), r.addedMethods(), r.bytecode());
            }),
            new ReloadSteps.Step("AOP proxy refresh",
                    r -> aopReloader.reloadAopProxies(r.type())),
            new ReloadSteps.Step("Async re-processing",
                    r -> asyncReloader.reloadAsyncMethods(r.type())),
            new ReloadSteps.Step("Data repository refresh",
                    r -> { if (!r.repositoryOperationsInstalled()) dataReloader.reloadRepository(r.type()); }));
    }

    /**
     * Refresh only the bean singleton (used by legacy Hybris reloader delegation).
     */
    public void refreshBean(String className) {
        beanReloader.refreshBean(className);
    }

    private boolean isSpringBean(Class<?> clazz) {
        try {
            for (var annotation : clazz.getAnnotations()) {
                String name = annotation.annotationType().getName();
                if (name.contains("springframework")) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private boolean isController(Class<?> clazz) {
        try {
            for (var annotation : clazz.getAnnotations()) {
                String name = annotation.annotationType().getName();
                if (name.endsWith(".Controller") || name.endsWith(".RestController")) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }
}
