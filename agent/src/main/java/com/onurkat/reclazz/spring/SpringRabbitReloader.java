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
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Lifecycle coordination for standard Spring Rabbit containers around bean recreation. */
public final class SpringRabbitReloader extends SpringMessagingReloader {
    private static final Broker BROKER = Broker.RABBIT;
    private static final String PROCESSOR = "org.springframework.amqp.rabbit.annotation.RabbitListenerAnnotationBeanPostProcessor";
    private static final String REGISTRY = "org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry";
    private static final String ADAPTER = "org.springframework.amqp.rabbit.listener.adapter.MessagingMessageListenerAdapter";
    // Spring builds the batch adapter from the factory and the method alone, like the single-message one.
    private static final Set<String> STANDARD_ADAPTERS = Set.of(ADAPTER,
            "org.springframework.amqp.rabbit.listener.adapter.BatchMessagingMessageListenerAdapter");
    private static final ListenerAccess LISTENERS = new ListenerAccess(BROKER,
            SpringRabbitReloader::messageListener, SpringRabbitReloader::listenerBean, AddedRabbitListenerAdapter::ownerOf,
            STANDARD_ADAPTERS, contexts -> BROKER.registryScopes(contexts, REGISTRY));

    private final long stopTimeoutMillis;
    // Completed FutureTask clears its callable, so finished work does not retain
    // a weak key. In-flight shutdown owns its container until resources close.
    private final Map<Object, FutureTask<Void>> retirements = new WeakHashMap<>();
    public SpringRabbitReloader(PlatformContext platform) { this(platform, 30_000); }
    SpringRabbitReloader(PlatformContext platform, long stopTimeoutMillis) {
        super(platform, BROKER);
        this.stopTimeoutMillis = stopTimeoutMillis;
    }
    private record Infrastructure(Object context, Object processor, Object registry) implements Scope { }

    @Override boolean ownsContainer(Class<?> type, Object container, Object processor) throws Exception {
        Object bean = registrationBean(container, processor);
        return AddedRabbitListenerAdapter.ownerOf(bean) == type || (bean != null && type.isInstance(bean));
    }

    public synchronized boolean beforeBeanRefresh(Class<?> type) {
        return beforeBeanRefresh(type, null);
    }

    public synchronized boolean beforeBeanRefresh(Class<?> type, byte[] bytes) {
        return beforeBeanRefresh(type, bytes, Set.of());
    }

    public synchronized boolean beforeBeanRefresh(Class<?> type, byte[] bytes, Set<String> added) {
        return prepareBeanRefresh(type, bytes, added).commit();
    }

    /** Validates this broker's part of a bean refresh; nothing retires until commit. */
    synchronized ListenerRetirement prepareBeanRefresh(Class<?> type, byte[] bytes, Set<String> added) {
        boolean relevant = owners.get(type).registered;
        try {
            relevant |= BROKER.declares(type, bytes);
            List<Infrastructure> scopes = infrastructures();
            List<Container> selected = new ArrayList<>();
            for (var scope : scopes) {
                Object cache = Reflect.readField(scope.processor(), "typeCache");
                if (!(cache instanceof Map<?,?>)) throw new IllegalStateException("Rabbit negative scan cache is inaccessible");
                for (var c : BROKER.containers(scope.registry())) {
                    Object listener = messageListener(c.instance());
                    Object bean = registrationBean(c.instance(), scope.processor());
                    if (AddedRabbitListenerAdapter.ownerOf(bean) != type && (bean == null || !type.isInstance(bean))) continue;
                    relevant = true;
                    owners.get(type).registered = true;
                    if (!nativeAdapter(scope, c.instance(), listener, bean))
                        throw new IllegalStateException("custom Rabbit listener adapter for " + c.id());
                    if (AddedRabbitListenerAdapter.ownerOf(bean) != type)
                        throw new IllegalStateException("proxy or subclass Rabbit listener receiver for " + c.id());
                    // Validate every selected entry before stopping any of them.
                    requireLifecycle(c);
                    selected.add(c);
                }
            }
            if (relevant) {
                requireTracking(type.getClassLoader());
                if (bytes != null) {
                    // Spring re-scans original methods itself, including generated
                    // IDs and options that the added-method delegate cannot carry.
                    // Apply that delegate's subset only to the supplied additions.
                    var metadata = AddedRabbitListenerAdapter.inspect(bytes, added);
                    if (!metadata.refused().isEmpty()) throw new IllegalStateException(String.join("; ", metadata.refused()));
                    for (var scope : scopes) {
                        if (SpringBeans.beanNamesForType(scope.context(), type).length == 0) continue;
                        for (var method : metadata.methods()) requireFactory(scope, method);
                        for (String id : metadata.ids()) {
                            Object existing = container(scope.registry(), id);
                            if (existing != null && selected.stream().noneMatch(c -> c.instance() == existing))
                                throw new IllegalStateException("listener id already belongs to an existing container: " + id);
                        }
                    }
                }
            }
            boolean owning = relevant;
            return ListenerRetirement.of(!selected.isEmpty(), () -> commitBeanRefresh(type, scopes, owning, () -> stopAndRemove(selected)));
        } catch (Throwable failure) {
            // An optional unsupported Rabbit stack must not stop an unrelated
            // controller/service from following its ordinary reload path.
            if (!relevant) return ListenerRetirement.NONE;
            BROKER.report(type, "bean recreation deferred: " + Failures.describe(failure));
            return ListenerRetirement.REFUSED;
        }
    }

    public synchronized boolean reloadRabbitListeners(Class<?> type, Set<String> added, byte[] bytes) {
        var plan = AddedRabbitListenerAdapter.inspect(bytes, added);
        if (!plan.refused().isEmpty()) {
            for (String reason : plan.refused()) BROKER.report(type, reason);
            return false;
        }
        if (plan.methods().isEmpty()) {
            owners.get(type).registered = false;
            return false;
        }
        boolean changed = false, found = false;
        List<Container> created = new ArrayList<>();
        try {
            requireTracking(type.getClassLoader());
            for (var scope : infrastructures()) {
                String[] names = SpringBeans.beanNamesForType(scope.context(), type);
                if (names.length == 0) continue;
                found = true;
                if (names.length != 1) throw new IllegalStateException("literal listener IDs require one matching bean per context");
                Object factory = SpringBeans.getBeanFactory(scope.context());
                String name = names[0];
                if (!(Boolean) factory.getClass().getMethod("isSingleton", String.class).invoke(factory, name))
                    throw new IllegalStateException("only singleton Rabbit listener beans are supported");
                Supplier<Object> current = BROKER.currentSingleton(factory, name, type);
                current.get();
                if (type.getSuperclass() != Object.class || type.getInterfaces().length != 0)
                    throw new IllegalStateException("listener inheritance/interfaces are unsupported");
                for (String id : plan.ids()) if (container(scope.registry(), id) != null)
                    throw new IllegalStateException("listener id already belongs to an existing container: " + id);
                for (var method : plan.methods()) requireFactory(scope, method);
                var delegate = AddedRabbitListenerAdapter.create(type, current, plan);
                Class<?> annotation = Class.forName("org.springframework.amqp.rabbit.annotation.RabbitListener", false, type.getClassLoader());
                Method process = Reflect.findMethod(scope.processor().getClass(), "processAmqpListener", annotation, Method.class, Object.class, String.class);
                if (process == null) throw new IllegalStateException("Rabbit listener processor method is inaccessible");
                for (int i = 0; i < delegate.methods().size(); i++) {
                    Method method = delegate.methods().get(i);
                    Object metadata = Arrays.stream(method.getDeclaredAnnotations()).filter(a -> a.annotationType() == annotation).findFirst().orElseThrow();
                    String id = plan.ids().get(i);
                    try (var guard = NativeListenerSetup.beforeStart(scope.processor(), delegate.bean(), (endpoint, candidate, adapter) -> {
                        if (!nativeAdapter(scope, candidate, adapter, delegate.bean()))
                            throw new IllegalStateException("custom Rabbit listener adapter lost its registered receiver");
                        Object nativeFactory = NativeListenerSetup.factory(candidate);
                        // Spring itself sets this flag during initialization. At factory return it distinguishes
                        // an explicit per-container replacement from the default SimpleAsyncTaskExecutor.
                        if (Reflect.readField(nativeFactory, "taskExecutor") == null
                                && Boolean.TRUE.equals(Reflect.readField(candidate, "taskExecutorSet")))
                            throw new IllegalStateException("Rabbit custom task executor is unsupported");
                        requireLifecycle(new Container(scope.registry(), id, candidate));
                    })) {
                        process.invoke(scope.processor(), metadata, method, delegate.bean(), name);
                    } finally {
                        Object registered = container(scope.registry(), plan.ids().get(i));
                        if (registered != null && (NativeListenerSetup.produced(registered, scope.processor(), delegate.bean())
                                || listenerBean(messageListener(registered)) == delegate.bean())) {
                            created.add(new Container(scope.registry(), plan.ids().get(i), registered));
                            owners.get(type).registered = true;
                        }
                    }
                    Object registered = container(scope.registry(), plan.ids().get(i));
                    if (registered == null) throw new IllegalStateException("Rabbit processor did not register " + plan.ids().get(i));
                    if (!nativeAdapter(scope, registered, messageListener(registered), delegate.bean()))
                        throw new IllegalStateException("custom listener adapters require a restart");
                    requireLifecycle(new Container(scope.registry(), plan.ids().get(i), registered));
                    changed = true;
                }
            }
            if (!found) throw new IllegalStateException("no matching singleton with a Rabbit listener processor was found");
        } catch (Throwable failure) {
            try { stopAndRemove(created); } catch (Throwable cleanup) { failure.addSuppressed(cleanup); }
            BROKER.report(type, Failures.describe(failure));
            return false;
        }
        if (changed) ReloadEffects.note("added @RabbitListener registered");
        return changed;
    }

    private static void requireFactory(Infrastructure scope, org.objectweb.asm.tree.MethodNode method) throws Exception {
        Object defaultName = Reflect.readField(scope.processor(), "defaultContainerFactoryBeanName");
        if (!(defaultName instanceof String name)) throw new IllegalStateException("Rabbit default container factory is inaccessible");
        for (var a : method.visibleAnnotations) if (a.desc.equals(AddedRabbitListenerAdapter.RABBIT) && a.values != null)
            for (int i = 0; i < a.values.size(); i += 2)
                if (a.values.get(i).equals("containerFactory")) name = (String) a.values.get(i + 1);
        requireFactory(scope, name);
    }
    private static Object requireFactory(Infrastructure scope, String name) throws Exception {
        if (name.isEmpty()) {
            Object defaultName = Reflect.readField(scope.processor(), "defaultContainerFactoryBeanName");
            if (!(defaultName instanceof String value)) throw new IllegalStateException("Rabbit default factory inaccessible");
            name = value;
        }
        if (name.isBlank() || name.contains("${") || name.contains("#{"))
            throw new IllegalStateException("literal Rabbit factory required");
        Object factory = SpringBeans.getBean(scope.context(), name);
        if (factory == null || !factory.getClass().getName().equals("org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory"))
            throw new IllegalStateException("standard SimpleRabbitListenerContainerFactory required: " + name);
        for (String field : List.of("transactionManager", "taskExecutor", "containerCustomizer")) {
            var property = Reflect.findField(factory.getClass(), field);
            if (property == null || property.get(factory) != null && !NativeListenerSetup.observed(scope.processor(), factory))
                throw new IllegalStateException("Rabbit " + field + " is unsupported without observed native setup");
        }
        requireBrokerManager(Reflect.readField(factory, "transactionManager"));
        Object executor = Reflect.readField(factory, "taskExecutor");
        if (executor != null && !asyncExecutor(executor))
            throw new IllegalStateException("Rabbit taskExecutor requires a native asynchronous executor");
        requireNoAdvice(factory);
        var ack = Reflect.findField(factory.getClass(), "acknowledgeMode");
        if (ack == null || (ack.get(factory) != null && !ack.get(factory).toString().equals("AUTO")))
            throw new IllegalStateException("Rabbit AUTO acknowledgment required");
        return factory;
    }
    private static void requireEmpty(Object target, String field) throws Exception {
        var metadata = Reflect.findField(target.getClass(), field);
        if (metadata == null || metadata.get(target) != null)
            throw new IllegalStateException("Rabbit " + field + " is unsupported");
    }
    private static void requireNoAdvice(Object target) throws Exception {
        var field = Reflect.findField(target.getClass(), "adviceChain");
        if (field == null || (field.get(target) != null && java.lang.reflect.Array.getLength(field.get(target)) != 0))
            throw new IllegalStateException("Rabbit container advice requires a restart");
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
            if (names.length != 1) throw new IllegalStateException("multiple Rabbit listener processors are unsupported");
            Object processor = SpringBeans.getBean(context, names[0]);
            if (processor == null || !processor.getClass().getName().equals(PROCESSOR))
                throw new IllegalStateException("custom Rabbit listener processors are unsupported");
            Object registrar = Reflect.readField(processor, "registrar");
            if (registrar == null) throw new IllegalStateException("Rabbit registrar is inaccessible");
            Object registry = registrar.getClass().getMethod("getEndpointRegistry").invoke(registrar);
            if (registry == null || !registry.getClass().getName().equals(REGISTRY))
                throw new IllegalStateException("standard Rabbit endpoint registry is required");
            if (seen.add(registry)) result.add(new Infrastructure(context, processor, registry));
        }
        return result;
    }
    private static Object messageListener(Object container) throws Exception {
        return container.getClass().getMethod("getMessageListener").invoke(container);
    }
    /**
     * Whether a Rabbit consumer in these contexts is received by one of these beans or by an
     * added delegate of one. A consumer whose receiver cannot be read counts as one.
     */
    static boolean listensFor(List<Object> contexts, List<Object> beans) throws Exception {
        return LISTENERS.listensFor(infrastructures(contexts), beans);
    }

    private static Object registrationBean(Object container, Object processor) throws Exception {
        Object bean = NativeListenerSetup.originBean(container, processor);
        return bean == null ? listenerBean(messageListener(container)) : bean;
    }

    private static boolean nativeAdapter(Infrastructure scope, Object container, Object adapter, Object receiver) throws Exception {
        if (receiver == null || listenerBean(adapter) != receiver) return false;
        if (NativeListenerSetup.originBean(container, scope.processor()) == null)
            return STANDARD_ADAPTERS.contains(adapter.getClass().getName());
        return NativeListenerSetup.originalAdapter(container, adapter, scope.processor(), receiver);
    }

    private static Object listenerBean(Object listener) throws Exception {
        if (listener == null) return null;
        Object handler = handlerAdapter(listener);
        return handler == null ? null : handler.getClass().getMethod("getBean").invoke(handler);
    }
    private static Object handlerAdapter(Object listener) throws Exception {
        Class<?> base = listener == null ? null : listener.getClass();
        while (base != null && !base.getName().equals(ADAPTER)) base = base.getSuperclass();
        if (base == null) return null;
        var field = Reflect.findField(base, "handlerAdapter");
        return field == null ? null : field.get(listener);
    }

    private static Map<?,?> registryMap(Object registry) {
        Object value = Reflect.readField(registry, "listenerContainers");
        if (!(value instanceof Map<?,?> map)) throw new IllegalStateException("Rabbit registry map is inaccessible");
        return map;
    }
    private static void requireLifecycle(Container c) throws Exception {
        requireShutdown(c);
        // A consumer batch that is still being collected is unacknowledged; AUTO requeues it when the
        // retiring channel closes, so batch containers keep the single-message delivery guarantee.
        if (!c.instance().getClass().getMethod("getAcknowledgeMode").invoke(c.instance()).toString().equals("AUTO"))
            throw new IllegalStateException("Rabbit AUTO acknowledgment containers required");
        Object factory = NativeListenerSetup.factory(c.instance());
        Object executor = Reflect.readField(c.instance(), "taskExecutor");
        Object configured = Reflect.readField(factory, "taskExecutor");
        if (configured == null ? executor == null || !executor.getClass().getName().equals("org.springframework.core.task.SimpleAsyncTaskExecutor")
                : executor != configured || !asyncExecutor(executor))
            throw new IllegalStateException("Rabbit custom task executor is unsupported");
        requireNoAdvice(c.instance());
        var manager = Reflect.findField(c.instance().getClass(), "transactionManager");
        if (manager == null || manager.get(c.instance()) != Reflect.readField(factory, "transactionManager"))
            throw new IllegalStateException("Rabbit transactionManager differs from its native factory");
        requireBrokerManager(manager.get(c.instance()));
    }

    private static void requireBrokerManager(Object manager) throws ClassNotFoundException {
        if (manager != null && !Class.forName("org.springframework.amqp.rabbit.transaction.RabbitTransactionManager",
                false, manager.getClass().getClassLoader()).isInstance(manager))
            throw new IllegalStateException("Rabbit callback requires a RabbitTransactionManager");
    }

    private static boolean asyncExecutor(Object executor) {
        // Unknown executors may run the listener loop on the registering thread.
        return executor != null && Set.of("org.springframework.core.task.SimpleAsyncTaskExecutor",
                "org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor").contains(executor.getClass().getName());
    }

    private static void requireShutdown(Container c) throws Exception {
        if (!c.instance().getClass().getName().equals("org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer"))
            throw new IllegalStateException("standard SimpleMessageListenerContainer required: " + c.id());
        requireTracking(c.instance().getClass().getClassLoader());
        registryMap(c.registry());
        for (String method : List.of("destroy", "isRunning", "isActive", "getActiveConsumerCount"))
            c.instance().getClass().getMethod(method);
    }
    private static void requireTracking(ClassLoader loader) throws Exception {
        Class<?> worker = Class.forName("org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer$AsyncMessageProcessingConsumer", true, loader);
        if (!com.onurkat.reclazz.bootstrap.RabbitConsumerBridge.isHooked(worker))
            throw new IllegalStateException("Rabbit worker tracking unavailable; start with -javaagent");
    }
    private void stopAndRemove(List<Container> selected) throws Exception {
        for (var c : selected) requireShutdown(c);
        for (var c : selected) com.onurkat.reclazz.bootstrap.RabbitConsumerBridge.retire(c.instance());
        for (var c : selected) {
            FutureTask<Void> work = retirements.get(c.instance());
            if (work == null) {
                Object instance = c.instance();
                work = new FutureTask<>(() -> {
                    // Spring can return after force-closing the channel while
                    // work still runs. The separately tracked worker must also finish.
                    instance.getClass().getMethod("destroy").invoke(instance);
                    return null;
                });
                retirements.put(instance, work);
                var thread = new Thread(work, "reclazz-rabbit-shutdown");
                thread.setDaemon(true);
                thread.start();
            }
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(stopTimeoutMillis);
        for (var c : selected) {
            try {
                retirements.get(c.instance()).get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                if (!com.onurkat.reclazz.bootstrap.RabbitConsumerBridge.awaitStopped(c.instance(), deadline))
                    throw new java.util.concurrent.TimeoutException("Rabbit worker still executing");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            } catch (java.util.concurrent.TimeoutException timeout) {
                throw new IllegalStateException("Rabbit consumer shutdown unfinished; registry ownership retained for retry", timeout);
            }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Rabbit shutdown wait interrupted");
            if ((Boolean) c.instance().getClass().getMethod("isRunning").invoke(c.instance())
                    || (Boolean) c.instance().getClass().getMethod("isActive").invoke(c.instance())
                    || ((Number) c.instance().getClass().getMethod("getActiveConsumerCount").invoke(c.instance())).intValue() != 0)
                throw new IllegalStateException("Rabbit consumer resources remain active: " + c.id());
        }
        for (var c : selected) {
            Map<?,?> map = registryMap(c.registry());
            synchronized (map) {
                if (!map.remove(c.id(), c.instance()))
                    throw new IllegalStateException("Rabbit container ownership changed during shutdown: " + c.id());
            }
            retirements.remove(c.instance());
        }
    }
    /** A direct property target is not a consumer lifecycle transaction. */
    static void requireNoPropertyConsumer(List<Object> contexts, Object context, String name) throws Exception {
        LISTENERS.requireNoPropertyConsumer(contexts, context, name);
    }

    /**
     * A bounded helper -> leaf Rabbit owner refresh. Read the native edges and every
     * callback before Spring's recursive destruction removes that information.
     * Null means no owned Rabbit dependent; unsupported affected shapes throw.
     */
    static DependencyRefresh prepareDependencyRefresh(List<Object> contexts, Object context, String root) throws Exception {
        try { return inspectDependencyRefresh(contexts, context, root); }
        catch (Exception failure) {
            RestartLedger.note(root, "Rabbit dependency refresh refused before singleton destruction: " + Failures.describe(failure));
            throw failure;
        }
    }

    private static DependencyRefresh inspectDependencyRefresh(List<Object> contexts, Object context, String root) throws Exception {
        Object factory = SpringBeans.getBeanFactory(context);
        if (factory == null) return null;
        if (!LISTENERS.hasDependentConsumers(contexts, root)) return null;
        List<Infrastructure> scopes = infrastructures(contexts);
        if (scopes.isEmpty()) throw new IllegalStateException("owned Rabbit dependency has no standard processor");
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
                    if (bean != null && (receiver == bean || AddedRabbitListenerAdapter.ownerOf(receiver) == bean.getClass()))
                        throw new IllegalStateException("nonlocal Rabbit dependent requires a restart");
                }
            }
        }
        if (dependents.length == 0) return null;
        List<DependencyOwner> owners = new ArrayList<>();
        List<Container> selected = new ArrayList<>();
        List<SavedCallback> callbacks = new ArrayList<>();
        for (String name : dependents) {
            Object bean = factory.getClass().getMethod("getSingleton", String.class).invoke(factory, name);
            if (bean == null) continue;
            Class<?> type = bean.getClass();
            List<Container> owned = new ArrayList<>();
            for (var scope : scopes) for (var c : BROKER.containers(scope.registry())) {
                Object adapter = messageListener(c.instance());
                Object receiver = registrationBean(c.instance(), scope.processor());
                if (receiver != bean && AddedRabbitListenerAdapter.ownerOf(receiver) != type) continue;
                if (!nativeAdapter(scope, c.instance(), adapter, receiver))
                    throw new IllegalStateException("custom dependent Rabbit adapter requires a restart");
                requireLifecycle(c);
                if (!c.instance().getClass().getName().equals("org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer"))
                    throw new IllegalStateException("standard simple Rabbit container required");
                if (!Boolean.TRUE.equals(c.instance().getClass().getMethod("isRunning").invoke(c.instance())))
                    throw new IllegalStateException("dependent Rabbit consumer is inactive or shutting down: " + c.id());
                Object handler = handlerAdapter(adapter);
                Object invoker = Reflect.readField(handler, "invokerHandlerMethod");
                if (invoker == null || Reflect.readField(handler, "delegatingHandler") != null)
                    throw new IllegalStateException("single-method Rabbit callback required");
                Method method = (Method) invoker.getClass().getMethod("getMethod").invoke(invoker);
                Object metadata = Arrays.stream(method.getDeclaredAnnotations())
                        .filter(a -> a.annotationType().getName().equals("org.springframework.amqp.rabbit.annotation.RabbitListener"))
                        .findFirst().orElseThrow(() -> new IllegalStateException("literal Rabbit callback metadata required"));
                String id = (String) ((java.lang.annotation.Annotation) metadata).annotationType().getMethod("id").invoke(metadata);
                if (!id.equals(c.id()) || id.isBlank() || id.contains("${") || id.contains("#{"))
                    throw new IllegalStateException("dependent Rabbit callback requires a stable literal id");
                if (method.getReturnType() != void.class) throw new IllegalStateException("void dependent Rabbit callbacks required");
                String factoryName = (String) ((java.lang.annotation.Annotation) metadata).annotationType().getMethod("containerFactory").invoke(metadata);
                Object dependencyFactory = requireFactory(scope, factoryName);
                boolean transacted = Boolean.TRUE.equals(c.instance().getClass().getMethod("isChannelTransacted").invoke(c.instance()));
                // Spring coerces channelTransacted to true during initialization when a manager is configured.
                boolean configured = Boolean.TRUE.equals(Reflect.readField(dependencyFactory, "channelTransacted"))
                        || Reflect.readField(dependencyFactory, "transactionManager") != null;
                if (transacted != configured || transacted && !NativeListenerSetup.installed(
                        c.instance(), adapter, scope.processor(), receiver, dependencyFactory))
                    throw new IllegalStateException("transacted Rabbit callback/factory requires matching native registration");
                var annotation = (java.lang.annotation.Annotation) metadata;
                for (Method option : annotation.annotationType().getDeclaredMethods())
                    if (!Set.of("id", "queues", "containerFactory", "concurrency").contains(option.getName())
                            && !Objects.deepEquals(option.getDefaultValue(), option.invoke(metadata)))
                        throw new IllegalStateException("dependent Rabbit option requires separate research: " + option.getName());
                boolean added = receiver != bean;
                if (added && (!receiver.getClass().isHidden()
                        || !(Reflect.readField(receiver, com.onurkat.reclazz.bootstrap.InjectedNames.PREFIX + "target") instanceof Supplier<?> current)
                        || current.get() != bean))
                    throw new IllegalStateException("dependent Rabbit delegate does not own the current singleton");
                if (!added && method.getDeclaringClass() != type)
                    throw new IllegalStateException("inherited dependent Rabbit callback requires a restart");
                callbacks.add(new SavedCallback(scope, c, name, type, receiver, method, metadata, added));
                owned.add(c);
            }
            if (!owned.isEmpty()) {
                owners.add(BROKER.prepareOwner(contexts, context, factory, root, name, bean));
                selected.addAll(owned);
            }
        }
        if (owners.isEmpty()) return null;
        for (var scope : scopes) {
            if (!Set.of("2.4.17", "3.1.7").contains(scope.processor().getClass().getPackage().getImplementationVersion()))
                throw new IllegalStateException("unverified Rabbit processor version");
        }
        if (owners.size() != 1 || selected.size() != 1) throw new IllegalStateException("one Rabbit leaf owner/callback required in this stage");
        Object rootBean = BROKER.requireRoot(contexts, context, factory, root, scopes, owners, dependents.length);
        // Other brokers in the same context are independent of this transaction.
        // A helper or owner that also receives JMS or Kafka messages would need
        // those consumers retired too, which this transaction does not do.
        var involved = new ArrayList<Object>();
        involved.add(rootBean);
        for (var owner : owners) involved.add(owner.bean());
        if (SpringJmsReloader.listensFor(contexts, involved) || SpringKafkaReloader.listensFor(contexts, involved))
            throw new IllegalStateException("a Rabbit dependency owner that also listens on another broker requires a restart");
        for (var scope : scopes) for (var c : BROKER.containers(scope.registry())) {
            if (AddedRabbitListenerAdapter.ownerOf(listenerBean(messageListener(c.instance()))) == rootBean.getClass())
                throw new IllegalStateException("a Rabbit consumer cannot also be the dependency root");
        }
        Object merged = factory.getClass().getMethod("getMergedBeanDefinition", String.class).invoke(factory, root);
        if (!(Reflect.readField(scopes.get(0).processor(), "typeCache") instanceof Map<?,?>))
            throw new IllegalStateException("Rabbit negative scan cache is inaccessible");
        return new DependencyRefresh(contexts, context, factory, root, rootBean, merged, owners, selected, callbacks);
    }

    private record SavedCallback(Infrastructure scope, Container container, String name, Class<?> type,
                                 Object receiver, Method method, Object metadata, boolean added) implements Callback { }

    static final class DependencyRefresh extends PreparedRefresh<SavedCallback> {
        private final SpringRabbitReloader coordinator = new SpringRabbitReloader(null);

        private DependencyRefresh(List<Object> contexts, Object context, Object factory, String root, Object rootBean,
                Object merged, List<DependencyOwner> owners, List<Container> selected, List<SavedCallback> callbacks) {
            super(BROKER, contexts, context, factory, root, rootBean, merged, owners, selected, callbacks);
        }

        @Override DependencyRefresh inspectAgain() throws Exception {
            return prepareDependencyRefresh(contexts, context, root);
        }

        @Override void retireSelected() throws Exception {
            coordinator.stopAndRemove(selected);
        }

        @Override Object[] restoreCallbacks() throws Exception {
            try {
                Object[] result = recreateSingletons();
                for (var callback : callbacks) if (callback.added()) {
                    Class<?> annotation = Class.forName("org.springframework.amqp.rabbit.annotation.RabbitListener", false, callback.type().getClassLoader());
                    Method process = Reflect.findMethod(callback.scope().processor().getClass(), "processAmqpListener", annotation, Method.class, Object.class, String.class);
                    if (process == null) throw new IllegalStateException("Rabbit processor replay method inaccessible");
                    process.invoke(callback.scope().processor(), callback.metadata(), callback.method(), callback.receiver(), callback.name());
                }
                for (var callback : callbacks) {
                    Object container = container(callback.scope().registry(), callback.container().id());
                    Object current = factory.getClass().getMethod("getSingleton", String.class).invoke(factory, callback.name());
                    if (container == null || container == callback.container().instance()
                            || !Boolean.TRUE.equals(container.getClass().getMethod("isRunning").invoke(container))
                            || current == null
                            || current.getClass() != callback.type()
                            || listenerBean(messageListener(container)) != (callback.added() ? callback.receiver() : current))
                        throw new IllegalStateException("Rabbit dependent callback was not restored: " + callback.container().id());
                }
                ReloadEffects.note("dependent Rabbit consumers re-created");
                return result;
            } catch (Exception | LinkageError failure) {
                // No rollback of application work. Retire only this attempt's known
                // callback IDs; unrelated registry entries are never cleared.
                List<Container> created = new ArrayList<>();
                for (var callback : callbacks) {
                    Object value = container(callback.scope().registry(), callback.container().id());
                    if (value != null && value != callback.container().instance()
                            && AddedRabbitListenerAdapter.ownerOf(listenerBean(messageListener(value))) == callback.type())
                        created.add(new Container(callback.scope().registry(), callback.container().id(), value));
                }
                try { coordinator.stopAndRemove(created); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
                RestartLedger.note(root, "dependent Rabbit refresh partially applied; restart required");
                throw failure;
            }
        }
    }
}
