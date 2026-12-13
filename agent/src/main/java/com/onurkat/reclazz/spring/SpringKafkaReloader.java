/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.bootstrap.NativeListenerSetup;
import com.onurkat.reclazz.platform.PlatformContext;
import com.onurkat.reclazz.ui.Failures;
import com.onurkat.reclazz.ui.ReloadEffects;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.util.Reflect;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Lifecycle coordination for standard Spring Kafka containers around bean recreation. */
public final class SpringKafkaReloader extends SpringMessagingReloader {
    private static final Broker BROKER = Broker.KAFKA;
    private static final String PROCESSOR = "org.springframework.kafka.annotation.KafkaListenerAnnotationBeanPostProcessor";
    private static final String REGISTRY = "org.springframework.kafka.config.KafkaListenerEndpointRegistry";
    private static final String RECORD_ADAPTER = "org.springframework.kafka.listener.adapter.RecordMessagingMessageListenerAdapter";
    private static final String ADAPTER_PACKAGE = "org.springframework.kafka.listener.adapter.";
    private static final Set<String> FACTORY_WRAPPERS = Set.of(
            ADAPTER_PACKAGE + "FilteringMessageListenerAdapter", ADAPTER_PACKAGE + "FilteringBatchMessageListenerAdapter",
            ADAPTER_PACKAGE + "RetryingMessageListenerAdapter");
    private static final Set<String> STANDARD_ADAPTERS = Set.of(RECORD_ADAPTER,
            "org.springframework.kafka.listener.adapter.BatchMessagingMessageListenerAdapter");
    private static final ListenerAccess LISTENERS = new ListenerAccess(BROKER,
            SpringKafkaReloader::messageListener, SpringKafkaReloader::listenerBean, AddedKafkaListenerAdapter::ownerOf,
            STANDARD_ADAPTERS, contexts -> BROKER.registryScopes(contexts, REGISTRY));

    public SpringKafkaReloader(PlatformContext platform) { super(platform, BROKER); }
    private record Infrastructure(Object context, Object processor, Object registry) implements Scope { }

    @Override boolean ownsContainer(Class<?> type, Object container, Object processor) throws Exception {
        Object bean = registrationBean(container, messageListener(container), processor);
        return AddedKafkaListenerAdapter.ownerOf(bean) == type || (bean != null && type.isInstance(bean));
    }

    public synchronized boolean beforeBeanRefresh(Class<?> type) {
        return beforeBeanRefresh(type, null);
    }

    public synchronized boolean beforeBeanRefresh(Class<?> type, byte[] bytes) {
        return prepareBeanRefresh(type, bytes).commit();
    }

    /** Validates this broker's part of a bean refresh; nothing retires until commit. */
    synchronized ListenerRetirement prepareBeanRefresh(Class<?> type, byte[] bytes) {
        boolean relevant = owners.get(type).registered;
        try {
            relevant |= BROKER.declares(type, bytes);
            List<Infrastructure> scopes = infrastructures();
            List<Container> selected = new ArrayList<>();
            List<SpringKafkaRetryRegistration> retryGroups = new ArrayList<>();
            for (var scope : scopes) {
                for (var group : SpringKafkaRetryRegistration.groups(SpringBeans.getBeanFactory(scope.context())))
                    if (group.ownerType == type) {
                        relevant = true;
                        group.verifyOwnership();
                        retryGroups.add(group);
                    }
                Object cache = Reflect.readField(scope.processor(), "nonAnnotatedClasses");
                if (!(cache instanceof Set<?>)) throw new IllegalStateException("Kafka negative scan cache is inaccessible");
                for (var c : BROKER.containers(scope.registry())) {
                    Object listener = messageListener(c.instance());
                    boolean ownedRetry = retryGroups.stream().anyMatch(group -> group.containers().contains(c));
                    // Retry/DLT infrastructure can replace the endpoint receiver with its DLT handler.
                    Object bean = ownedRetry ? listenerBean(listener) : registrationBean(c.instance(), listener, scope.processor());
                    if (AddedKafkaListenerAdapter.ownerOf(bean) != type && (bean == null || !type.isInstance(bean))) continue;
                    relevant = true;
                    owners.get(type).registered = true;
                    if (callbackAdapter(scope, c.instance(), listener, bean, ownedRetry) == null)
                        throw unsupportedAdapter(listener, c.id());
                    if (AddedKafkaListenerAdapter.ownerOf(bean) != type)
                        throw new IllegalStateException("proxy or subclass Kafka listener receiver for " + c.id());
                    // Validate every selected entry before stopping any of them.
                    requireLifecycle(c);
                    selected.add(c);
                }
            }
            for (var group : retryGroups)
                for (var container : group.containers()) if (!selected.contains(container)) {
                    requireLifecycle(container);
                    selected.add(container);
                }
            boolean owning = relevant;
            return ListenerRetirement.of(!selected.isEmpty(), () -> commitBeanRefresh(type, scopes, owning, () -> {
                stopAndRemove(selected);
                removeRetryProducts(retryGroups);
            }));
        } catch (Throwable failure) {
            // An optional unsupported Kafka stack must not stop an unrelated
            // controller/service from following its ordinary reload path.
            if (!relevant) return ListenerRetirement.NONE;
            BROKER.report(type, "bean recreation deferred: " + Failures.describe(failure));
            return ListenerRetirement.REFUSED;
        }
    }

    public synchronized boolean reloadKafkaListeners(Class<?> type, Set<String> added, byte[] bytes) {
        var plan = AddedKafkaListenerAdapter.inspect(bytes, added);
        if (!plan.refused().isEmpty()) {
            for (String reason : plan.refused()) BROKER.report(type, reason);
            return false;
        }
        if (plan.methods().isEmpty()) {
            owners.get(type).registered = false;
            return false;
        }
        boolean changed = false, found = false;
        List<SpringKafkaRetryRegistration> groups = new ArrayList<>();
        List<Container> created = new ArrayList<>();
        try {
            for (var scope : infrastructures()) {
                String[] names = SpringBeans.beanNamesForType(scope.context(), type);
                if (names.length == 0) continue;
                found = true;
                if (names.length != 1) throw new IllegalStateException("literal listener IDs require one matching bean per context");
                Object factory = SpringBeans.getBeanFactory(scope.context());
                String name = names[0];
                if (!(Boolean) factory.getClass().getMethod("isSingleton", String.class).invoke(factory, name))
                    throw new IllegalStateException("only singleton Kafka listener beans are supported");
                Supplier<Object> current = BROKER.currentSingleton(factory, name, type);
                Object owner = current.get();
                if (type.getSuperclass() != Object.class || type.getInterfaces().length != 0)
                    throw new IllegalStateException("listener inheritance/interfaces are unsupported");
                for (var method : plan.methods()) requireFactory(scope, method);
                var delegate = AddedKafkaListenerAdapter.create(type, current, plan);
                Class<?> annotation = Class.forName("org.springframework.kafka.annotation.KafkaListener", false, type.getClassLoader());
                record Addition(Method method, Object metadata, SpringKafkaListenerExpressions.RetryProbe probe) { }
                var additions = new java.util.LinkedHashMap<String, Addition>();
                boolean hasRetryBeans = SpringKafkaListenerExpressions.hasRetryConfigurationBeans(annotation, factory);
                for (int i = 0; i < delegate.methods().size(); i++) {
                    Method method = delegate.methods().get(i);
                    Object original = Arrays.stream(method.getDeclaredAnnotations()).filter(a -> a.annotationType() == annotation).findFirst().orElseThrow();
                    Object metadata = SpringKafkaListenerExpressions.enhance(scope.processor(), annotation, original, method);
                    String invalid = AddedKafkaListenerAdapter.validateEnhancement(original, metadata);
                    if (invalid != null) throw new IllegalStateException(invalid);
                    String id = (String) annotation.getMethod("id").invoke(metadata);
                    if (additions.containsKey(id)) throw new IllegalStateException("annotation enhancer produced duplicate listener id " + id);
                    if (container(scope.registry(), id) != null)
                        throw new IllegalStateException("listener id already belongs to an existing container: " + id);
                    var probe = hasRetryBeans ? SpringKafkaListenerExpressions.probeRetryTopicConfiguration(
                            scope.processor(), annotation, metadata, method, owner, factory) : null;
                    additions.put(id, new Addition(method, metadata, probe));
                }
                for (var entry : additions.entrySet()) {
                    String id = entry.getKey();
                    Addition addition = entry.getValue();
                    boolean retry = addition.probe() != null && addition.probe().matching();
                    try (var guard = NativeListenerSetup.beforeStart(scope.processor(), delegate.bean(), (endpoint, candidate, adapter) -> {
                        // Retry configuration can assign a separate handler to the dead-letter endpoint.
                        Object receiver = retry ? endpoint.getClass().getMethod("getBean").invoke(endpoint) : delegate.bean();
                        if (nativeCallback(adapter, receiver, true) == null)
                            throw new IllegalStateException("custom Kafka listener adapter lost its registered receiver");
                        var nativeFactory = NativeListenerSetup.factory(candidate);
                        requireContainerTransactions(scope, candidate, nativeFactory, true);
                    })) {
                        var group = SpringKafkaListenerExpressions.register(scope.processor(), annotation, addition.metadata(), addition.method(),
                                delegate.bean(), owner, name, addition.probe());
                        if (group != null) {
                            groups.add(group);
                            owners.get(type).registered = true;
                        }
                    } finally {
                        Object registered = container(scope.registry(), id);
                        if ((addition.probe() == null || !addition.probe().matching()) && registered != null
                                && (NativeListenerSetup.produced(registered, scope.processor(), delegate.bean())
                                || listenerBean(messageListener(registered)) == delegate.bean())) {
                            var item = new Container(scope.registry(), id, registered);
                            if (!created.contains(item)) created.add(item);
                            owners.get(type).registered = true;
                        }
                    }
                    Object registered = container(scope.registry(), id);
                    if (registered == null) throw new IllegalStateException("Kafka processor did not register " + id);
                    if (callbackAdapter(scope, registered, messageListener(registered), delegate.bean(),
                            addition.probe() != null && addition.probe().matching()) == null)
                        throw new IllegalStateException("custom Kafka listener adapters require a restart");
                    changed = true;
                }
            }
            if (!found) throw new IllegalStateException("no matching singleton with a Kafka listener processor was found");
        } catch (Throwable failure) {
            rollbackRegistrations(created, groups, failure);
            BROKER.report(type, Failures.describe(failure));
            return false;
        }
        if (changed) ReloadEffects.note("added @KafkaListener registered");
        return changed;
    }

    private static void rollbackRegistrations(List<Container> ordinary, List<SpringKafkaRetryRegistration> groups,
                                              Throwable failure) {
        for (var group : groups) group.rollback(failure);
        try { stopAndRemove(ordinary); }
        catch (Exception | LinkageError cleanup) { failure.addSuppressed(cleanup); }
    }

    private static void removeRetryProducts(List<SpringKafkaRetryRegistration> groups) throws Exception {
        Exception incomplete = null;
        for (var group : groups) {
            try { group.removeProducts(); }
            catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                group.quarantine(failure);
                if (incomplete == null) incomplete = new IllegalStateException("Kafka retry cleanup incomplete; restart required");
                incomplete.addSuppressed(failure);
            }
        }
        if (incomplete != null) throw incomplete;
    }

    private static void requireFactory(Infrastructure scope, org.objectweb.asm.tree.MethodNode method) throws Exception {
        Object defaultName = Reflect.readField(scope.processor(), "defaultContainerFactoryBeanName");
        if (!(defaultName instanceof String name)) throw new IllegalStateException("Kafka default container factory is inaccessible");
        for (var a : method.visibleAnnotations) if (a.desc.equals(AddedKafkaListenerAdapter.KAFKA) && a.values != null)
            for (int i = 0; i < a.values.size(); i += 2)
                if (a.values.get(i).equals("containerFactory")) name = (String) a.values.get(i + 1);
        requireFactory(scope, name);
    }

    private static Object requireFactory(Infrastructure scope, String name) throws Exception {
        if (name.isEmpty()) {
            Object defaultName = Reflect.readField(scope.processor(), "defaultContainerFactoryBeanName");
            if (!(defaultName instanceof String value)) throw new IllegalStateException("Kafka default factory inaccessible");
            name = value;
        }
        if (name.isBlank() || name.contains("${") || name.contains("#{"))
            throw new IllegalStateException("literal Kafka factory required");
        Object factory = SpringBeans.getBean(scope.context(), name);
        if (factory == null || !factory.getClass().getName().equals("org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory"))
            throw new IllegalStateException("standard ConcurrentKafkaListenerContainerFactory required: " + name);
        for (String field : List.of("recordFilterStrategy", "retryTemplate", "containerCustomizer", "batchToRecordAdapter")) {
            var metadata = Reflect.findField(factory.getClass(), field);
            // Kafka 3.2.4 removed this field; unknown or inaccessible shapes still refuse.
            if (metadata == null && field.equals("retryTemplate")
                    && "3.2.4".equals(factory.getClass().getPackage().getImplementationVersion())) {
                try { factory.getClass().getSuperclass().getDeclaredField(field); }
                catch (NoSuchFieldException absentOnVerifiedVersion) { continue; }
            }
            if (metadata == null || metadata.get(factory) != null && !NativeListenerSetup.observed(scope.processor(), factory))
                throw new IllegalStateException("Kafka factory " + field + " is unsupported without observed native setup");
        }
        return factory;
    }

    @Override List<Infrastructure> infrastructures() throws Exception {
        return infrastructures(platform.getAllApplicationContexts());
    }
    private static List<Infrastructure> infrastructures(List<Object> contexts) throws Exception {
        List<Infrastructure> result = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Object context : contexts) {
            String[] names = SpringBeans.beanNamesForType(context, PROCESSOR);
            if (names.length == 0) continue;
            if (names.length != 1) throw new IllegalStateException("multiple Kafka listener processors are unsupported");
            Object processor = SpringBeans.getBean(context, names[0]);
            if (processor == null || !processor.getClass().getName().equals(PROCESSOR))
                throw new IllegalStateException("custom Kafka listener processors are unsupported");
            Object registrar = processor.getClass().getMethod("getEndpointRegistrar").invoke(processor);
            Object registry = registrar.getClass().getMethod("getEndpointRegistry").invoke(registrar);
            if (registry == null || !registry.getClass().getName().equals(REGISTRY))
                throw new IllegalStateException("standard Kafka endpoint registry is required");
            if (seen.add(registry)) result.add(new Infrastructure(context, processor, registry));
        }
        return result;
    }
    private static Object messageListener(Object container) throws Exception {
        Object properties = container.getClass().getMethod("getContainerProperties").invoke(container);
        return properties.getClass().getMethod("getMessageListener").invoke(properties);
    }
    /**
     * Whether a Kafka consumer in these contexts is received by one of these beans or by an
     * added delegate of one. A consumer whose receiver cannot be read counts as one.
     */
    static boolean listensFor(List<Object> contexts, List<Object> beans) throws Exception {
        return LISTENERS.listensFor(infrastructures(contexts), beans);
    }

    private static Object registrationBean(Object container, Object adapter, Object processor) throws Exception {
        Object origin = NativeListenerSetup.originBean(container, processor);
        return origin != null ? origin : listenerBean(adapter);
    }

    private static Object callbackAdapter(Infrastructure scope, Object container, Object installed,
                                          Object receiver, boolean ownedRetry) throws Exception {
        Object current = ownedRetry ? unwrapBackoffAdapter(installed) : installed;
        if (current == null) return null;
        boolean observed = NativeListenerSetup.originBean(container, scope.processor()) != null;
        if (observed && !NativeListenerSetup.originalAdapter(container, current, scope.processor(), receiver)) return null;
        return nativeCallback(current, receiver, observed);
    }

    private static Object nativeCallback(Object current, Object receiver, boolean observed) throws Exception {
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (current != null && !STANDARD_ADAPTERS.contains(current.getClass().getName())) {
            // A native factory may install an application subclass of a measured filter/retry adapter.
            // Read Spring's original delegate field to avoid dispatching to application overrides.
            Class<?> base = current.getClass();
            while (base != null && !FACTORY_WRAPPERS.contains(base.getName())) base = base.getSuperclass();
            if (base == null || !observed || !visited.add(current)) return null;
            var delegate = Reflect.findField(base, "delegate");
            if (delegate == null) return null;
            current = delegate.get(current);
        }
        if (current == null || !STANDARD_ADAPTERS.contains(current.getClass().getName())
                || receiver == null || Reflect.readField(current, "bean") != receiver) return null;
        return current;
    }

    private static void requireContainerTransactions(Infrastructure scope, Object container, Object factory,
                                                     boolean nativeSetup) throws Exception {
        Object actual = container.getClass().getMethod("getContainerProperties").invoke(container);
        Object template = factory.getClass().getMethod("getContainerProperties").invoke(factory);
        requireTransactionManager(actual, template, "getTransactionManager", nativeSetup);
        if ("3.2.4".equals(scope.processor().getClass().getPackage().getImplementationVersion()))
            requireTransactionManager(actual, template, "getKafkaAwareTransactionManager", nativeSetup);
    }

    private static void requireTransactionManager(Object actual, Object template, String getter, boolean nativeSetup) throws Exception {
        Method method = actual.getClass().getMethod(getter);
        Object live = method.invoke(actual);
        Object configured = method.invoke(template);
        if (live != configured || live != null && !nativeSetup)
            throw new IllegalStateException("transactional Kafka callback/factory requires matching native transaction manager");
        if (live != null && !Class.forName("org.springframework.kafka.transaction.KafkaTransactionManager", false,
                template.getClass().getClassLoader()).isInstance(live))
            throw new IllegalStateException("Kafka callback requires a KafkaTransactionManager");
    }

    private static boolean isBackoffAdapter(Object adapter) {
        return adapter != null && adapter.getClass().getName().equals(
                "org.springframework.kafka.listener.adapter.KafkaBackoffAwareMessageListenerAdapter");
    }

    private static IllegalStateException unsupportedAdapter(Object adapter, String id) {
        if (isBackoffAdapter(adapter))
            return new IllegalStateException("Kafka retry registration ownership unavailable for " + id
                    + "; its startup destinations and generated bean identities cannot be verified; restart required");
        return new IllegalStateException("custom Kafka listener adapter for " + id);
    }

    private static Object unwrapBackoffAdapter(Object adapter) throws ReflectiveOperationException {
        return isBackoffAdapter(adapter) ? adapter.getClass().getMethod("getDelegate").invoke(adapter) : adapter;
    }

    private static Object listenerBean(Object listener) throws Exception {
        if (listener == null) return null;
        Class<?> delegating = Class.forName("org.springframework.kafka.listener.DelegatingMessageListener", false, listener.getClass().getClassLoader());
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (delegating.isInstance(listener)) {
            if (!visited.add(listener)) throw new IllegalStateException("cyclic Kafka listener wrapper");
            listener = delegating.getMethod("getDelegate").invoke(listener);
        }
        return Reflect.readField(listener, "bean");
    }
    private static void requireLifecycle(Container c) throws Exception {
        c.registry().getClass().getMethod("unregisterListenerContainer", String.class);
        c.instance().getClass().getMethod("stop", Runnable.class);
        c.instance().getClass().getMethod("isRunning");
    }
    static void stopAndRemove(List<Container> selected) throws Exception {
        CountDownLatch stopped = new CountDownLatch(selected.size());
        for (var c : selected) requireLifecycle(c);
        for (var c : selected) c.instance().getClass().getMethod("stop", Runnable.class).invoke(c.instance(), (Runnable) stopped::countDown);
        try {
            if (!stopped.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("Kafka consumers did not finish stopping within 30 seconds; registry entries retained");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        }
        for (var c : selected) {
            if ((Boolean) c.instance().getClass().getMethod("isRunning").invoke(c.instance()))
                throw new IllegalStateException("Kafka container is still running: " + c.id());
            Object registry = c.registry();
            String version = registry.getClass().getPackage().getImplementationVersion();
            if (REGISTRY.equals(registry.getClass().getName()) && ("2.9.13".equals(version) || "3.2.4".equals(version))
                    && Reflect.readField(registry, "listenerContainers") instanceof java.util.concurrent.ConcurrentMap<?,?> registrations) {
                // Native unregister is a single map.remove(id). Compare and remove in one
                // operation so a concurrent replacement remains registered under its ID.
                if (!registrations.remove(c.id(), c.instance()))
                    throw new IllegalStateException("Kafka container ownership changed during shutdown: " + c.id());
            } else {
                if (container(registry, c.id()) != c.instance())
                    throw new IllegalStateException("Kafka container ownership changed during shutdown: " + c.id());
                registry.getClass().getMethod("unregisterListenerContainer", String.class).invoke(registry, c.id());
            }
        }
    }
    /** A direct property target is not a consumer lifecycle transaction. */
    static void requireNoPropertyConsumer(List<Object> contexts, Object context, String name) throws Exception {
        LISTENERS.requireNoPropertyConsumer(contexts, context, name);
    }

    /**
     * A bounded helper -> leaf Kafka owner refresh. Read the native edges and every
     * callback before Spring's recursive destruction removes that information.
     * Null means no owned Kafka dependent; unsupported affected shapes throw.
     */
    static DependencyRefresh prepareDependencyRefresh(List<Object> contexts, Object context, String root) throws Exception {
        try { return inspectDependencyRefresh(contexts, context, root); }
        catch (Exception failure) {
            RestartLedger.note(root, "Kafka dependency refresh refused before singleton destruction: " + Failures.describe(failure));
            throw failure;
        }
    }

    private static DependencyRefresh inspectDependencyRefresh(List<Object> contexts, Object context, String root) throws Exception {
        Object factory = SpringBeans.getBeanFactory(context);
        if (factory == null) return null;
        if (!LISTENERS.hasDependentConsumers(contexts, root)) return null;
        List<Infrastructure> scopes = infrastructures(contexts);
        if (scopes.isEmpty()) throw new IllegalStateException("owned Kafka dependency has no standard processor");
        String[] dependents = (String[]) factory.getClass().getMethod("getDependentBeans", String.class).invoke(factory, root);
        // A child factory records its own dependency on a parent helper. Do not
        // miss that ownership merely because the root factory has no such edge.
        for (var scope : scopes) if (scope.context() != context) {
            Object foreign = SpringBeans.getBeanFactory(scope.context());
            String[] names = (String[]) foreign.getClass().getMethod("getDependentBeans", String.class).invoke(foreign, root);
            for (String name : names) {
                Object bean = foreign.getClass().getMethod("getSingleton", String.class).invoke(foreign, name);
                for (var c : BROKER.containers(scope.registry())) {
                    Object receiver = listenerBean(messageListener(c.instance()));
                    if (bean != null && (receiver == bean || AddedKafkaListenerAdapter.ownerOf(receiver) == bean.getClass()))
                        throw new IllegalStateException("nonlocal Kafka dependent requires a restart");
                }
            }
        }
        if (dependents.length == 0) return null;
        List<DependencyOwner> owners = new ArrayList<>();
        List<Container> selected = new ArrayList<>();
        List<SavedCallback> callbacks = new ArrayList<>();
        var retryGroups = SpringKafkaRetryRegistration.groups(factory);
        for (String name : dependents) {
            Object bean = factory.getClass().getMethod("getSingleton", String.class).invoke(factory, name);
            if (bean == null) continue;
            Class<?> type = bean.getClass();
            List<Container> owned = new ArrayList<>();
            for (var scope : scopes) for (var c : BROKER.containers(scope.registry())) {
                Object adapter = messageListener(c.instance());
                var retryGroup = retryGroups.stream().filter(group -> group.containers().contains(c)).findFirst().orElse(null);
                Object receiver = retryGroup != null ? listenerBean(adapter) : registrationBean(c.instance(), adapter, scope.processor());
                if (receiver != bean && AddedKafkaListenerAdapter.ownerOf(receiver) != type) continue;
                if (retryGroup != null && retryGroup.ownerType != type)
                    throw new IllegalStateException("Kafka retry callback belongs to another listener owner: " + c.id());
                if (retryGroup != null && !retryGroup.mainId.equals(c.id())) continue;
                Object callback = callbackAdapter(scope, c.instance(), adapter, receiver, retryGroup != null);
                if (callback == null) {
                    if (isBackoffAdapter(adapter)) throw unsupportedAdapter(adapter, c.id());
                    throw new IllegalStateException("custom dependent Kafka adapter requires a restart");
                }
                if (retryGroup != null) retryGroup.verifyOwnership();
                requireLifecycle(c);
                if (!c.instance().getClass().getName().equals("org.springframework.kafka.listener.ConcurrentMessageListenerContainer"))
                    throw new IllegalStateException("standard concurrent Kafka container required");
                if (!Boolean.TRUE.equals(c.instance().getClass().getMethod("isRunning").invoke(c.instance())))
                    throw new IllegalStateException("dependent Kafka consumer is inactive or shutting down: " + c.id());
                Object handler = Reflect.readField(callback, "handlerMethod");
                Object invoker = Reflect.readField(handler, "invokerHandlerMethod");
                if (invoker == null || Reflect.readField(handler, "delegatingHandler") != null)
                    throw new IllegalStateException("single-method Kafka callback required");
                Method method = (Method) invoker.getClass().getMethod("getMethod").invoke(invoker);
                Object metadata = Arrays.stream(method.getDeclaredAnnotations())
                        .filter(a -> a.annotationType().getName().equals("org.springframework.kafka.annotation.KafkaListener"))
                        .findFirst().orElseThrow(() -> new IllegalStateException("literal Kafka callback metadata required"));
                Object enhanced = SpringKafkaListenerExpressions.enhance(scope.processor(),
                        Class.forName("org.springframework.kafka.annotation.KafkaListener", false, type.getClassLoader()),
                        metadata, method);
                String invalid = AddedKafkaListenerAdapter.validateEnhancement(metadata, enhanced);
                if (invalid != null) throw new IllegalStateException(invalid);
                metadata = enhanced;
                String id = (String) ((java.lang.annotation.Annotation) metadata).annotationType().getMethod("id").invoke(metadata);
                if (!id.equals(c.id()) || id.isBlank() || id.contains("${") || id.contains("#{"))
                    throw new IllegalStateException("dependent Kafka callback requires a stable literal id");
                if (retryGroup == null && SpringKafkaListenerExpressions.probeRetryTopicConfiguration(scope.processor(),
                        ((java.lang.annotation.Annotation) metadata).annotationType(),
                        metadata, method, bean, factory).matching())
                    throw new IllegalStateException("matching Kafka retry-topic configuration requires a restart; Spring Kafka does not expose a retry-destination unregister operation");
                String factoryName = (String) ((java.lang.annotation.Annotation) metadata).annotationType().getMethod("containerFactory").invoke(metadata);
                Object dependencyFactory = requireFactory(scope, factoryName);
                if (method.getReturnType() != void.class) throw new IllegalStateException("void dependent Kafka callbacks required");
                Object actual = c.instance().getClass().getMethod("getContainerProperties").invoke(c.instance());
                Object template = dependencyFactory.getClass().getMethod("getContainerProperties").invoke(dependencyFactory);
                for (Object properties : List.of(actual, template)) {
                    if (!Set.of("RECORD", "BATCH").contains(String.valueOf(properties.getClass().getMethod("getAckMode").invoke(properties))))
                        throw new IllegalStateException("RECORD or BATCH acknowledgment required for Kafka callback/factory");
                }
                Object factoryAdapter = retryGroup == null ? adapter : unwrapBackoffAdapter(adapter);
                boolean nativeSetup = NativeListenerSetup.installed(c.instance(), factoryAdapter, scope.processor(), receiver, dependencyFactory);
                if (NativeListenerSetup.originBean(c.instance(), scope.processor()) != null && !nativeSetup)
                    throw new IllegalStateException("Kafka callback factory changed after native registration");
                requireContainerTransactions(scope, c.instance(), dependencyFactory, nativeSetup);
                boolean added = receiver != bean;
                if (added && (!receiver.getClass().isHidden()
                        || !(Reflect.readField(receiver, com.onurkat.reclazz.bootstrap.InjectedNames.PREFIX + "target") instanceof Supplier<?> current)
                        || current.get() != bean))
                    throw new IllegalStateException("dependent Kafka delegate does not own the current singleton");
                if (!added && method.getDeclaringClass() != type)
                    throw new IllegalStateException("inherited dependent Kafka callback requires a restart");
                callbacks.add(new SavedCallback(scope, c, name, type, receiver, method, metadata, added, retryGroup));
                if (retryGroup == null) {
                    owned.add(c);
                } else {
                    for (var member : retryGroup.containers()) {
                        requireLifecycle(member);
                        if (container(scope.registry(), member.id()) != member.instance()
                                || !Boolean.TRUE.equals(member.instance().getClass().getMethod("isRunning").invoke(member.instance())))
                            throw new IllegalStateException("dependent Kafka retry container changed or stopped: " + member.id());
                        owned.add(member);
                    }
                }
            }
            if (!owned.isEmpty()) {
                owners.add(BROKER.prepareOwner(contexts, context, factory, root, name, bean));
                selected.addAll(owned);
            }
        }
        if (owners.isEmpty()) return null;
        for (var scope : scopes) {
            if (!Set.of("2.9.13", "3.2.4").contains(scope.processor().getClass().getPackage().getImplementationVersion()))
                throw new IllegalStateException("unverified Kafka processor version");
        }
        if (owners.size() != 1 || callbacks.size() != 1) throw new IllegalStateException("one Kafka leaf owner/callback required in this stage");
        Object rootBean = BROKER.requireRoot(contexts, context, factory, root, scopes, owners, dependents.length);
        // Other brokers in the same context are independent of this transaction.
        // A helper or owner that also receives JMS or Rabbit messages would need
        // those consumers retired too, which this transaction does not do.
        var involved = new ArrayList<Object>();
        involved.add(rootBean);
        for (var owner : owners) involved.add(owner.bean());
        if (SpringJmsReloader.listensFor(contexts, involved) || SpringRabbitReloader.listensFor(contexts, involved))
            throw new IllegalStateException("a Kafka dependency owner that also listens on another broker requires a restart");
        for (var scope : scopes) for (var c : BROKER.containers(scope.registry())) {
            if (AddedKafkaListenerAdapter.ownerOf(listenerBean(messageListener(c.instance()))) == rootBean.getClass())
                throw new IllegalStateException("a Kafka consumer cannot also be the dependency root");
        }
        Object merged = factory.getClass().getMethod("getMergedBeanDefinition", String.class).invoke(factory, root);
        if (!(Reflect.readField(scopes.get(0).processor(), "nonAnnotatedClasses") instanceof Set<?>))
            throw new IllegalStateException("Kafka negative scan cache is inaccessible");
        return new DependencyRefresh(contexts, context, factory, root, rootBean, merged, owners, selected, callbacks);
    }

    private record SavedCallback(Infrastructure scope, Container container, String name, Class<?> type,
                                 Object receiver, Method method, Object metadata, boolean added, SpringKafkaRetryRegistration retryGroup) implements Callback { }

    static final class DependencyRefresh extends PreparedRefresh<SavedCallback> {

        private DependencyRefresh(List<Object> contexts, Object context, Object factory, String root, Object rootBean,
                Object merged, List<DependencyOwner> owners, List<Container> selected, List<SavedCallback> callbacks) {
            super(BROKER, contexts, context, factory, root, rootBean, merged, owners, selected, callbacks);
        }

        @Override DependencyRefresh inspectAgain() throws Exception {
            return prepareDependencyRefresh(contexts, context, root);
        }

        @Override void retireSelected() throws Exception {
            stopAndRemove(selected);
            removeRetryProducts(callbacks.stream().map(SavedCallback::retryGroup).filter(Objects::nonNull).distinct().toList());
        }

        @Override Object[] restoreCallbacks() throws Exception {
            var restoredGroups = new ArrayList<SpringKafkaRetryRegistration>();
            try {
                Object[] result = recreateSingletons();
                for (var callback : callbacks) if (callback.added()) {
                    Object current = factory.getClass().getMethod("getSingleton", String.class).invoke(factory, callback.name());
                    var annotation = Class.forName("org.springframework.kafka.annotation.KafkaListener", false, callback.type().getClassLoader());
                    var probe = SpringKafkaListenerExpressions.hasRetryConfigurationBeans(annotation, factory)
                            ? SpringKafkaListenerExpressions.probeRetryTopicConfiguration(callback.scope().processor(), annotation,
                                    callback.metadata(), callback.method(), current, factory) : null;
                    var group = SpringKafkaListenerExpressions.register(callback.scope().processor(), annotation,
                            callback.metadata(), callback.method(), callback.receiver(), current, callback.name(), probe);
                    if (group != null) restoredGroups.add(group);
                }
                for (var callback : callbacks) {
                    Object container = container(callback.scope().registry(), callback.container().id());
                    Object current = factory.getClass().getMethod("getSingleton", String.class).invoke(factory, callback.name());
                    if (container == null || container == callback.container().instance()
                            || !Boolean.TRUE.equals(container.getClass().getMethod("isRunning").invoke(container))
                            || current == null
                            || current.getClass() != callback.type()
                            || listenerBean(messageListener(container)) != (callback.added() ? callback.receiver() : current))
                        throw new IllegalStateException("Kafka dependent callback was not restored: " + callback.container().id());
                }
                ReloadEffects.note("dependent Kafka consumers re-created");
                return result;
            } catch (Exception | LinkageError failure) {
                // No rollback of application work. Retire only this attempt's known
                // callback IDs; unrelated registry entries are never cleared.
                List<Container> created = new ArrayList<>();
                for (var callback : callbacks) {
                    Object value = container(callback.scope().registry(), callback.container().id());
                    if (value != null && value != callback.container().instance()
                            && AddedKafkaListenerAdapter.ownerOf(listenerBean(messageListener(value))) == callback.type())
                        created.add(new Container(callback.scope().registry(), callback.container().id(), value));
                }
                try {
                    for (var callback : callbacks) {
                        if (callback.added() || callback.retryGroup() == null) continue;
                        for (var group : SpringKafkaRetryRegistration.groups(factory))
                            if (group != callback.retryGroup() && callback.method().equals(group.nativeCallback)
                                    && group.mainId.equals(callback.container().id())) restoredGroups.add(group);
                    }
                    for (var group : restoredGroups) created.removeAll(group.containers());
                    rollbackRegistrations(created, restoredGroups, failure);
                } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
                RestartLedger.note(root, "dependent Kafka refresh partially applied; restart required");
                throw failure;
            }
        }
    }
}
