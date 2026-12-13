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

/** Lifecycle coordination for standard Spring JMS containers around bean recreation. */
public final class SpringJmsReloader extends SpringMessagingReloader {
    private static final Broker BROKER = Broker.JMS;
    private static final String PROCESSOR = "org.springframework.jms.annotation.JmsListenerAnnotationBeanPostProcessor";
    private static final String REGISTRY = "org.springframework.jms.config.JmsListenerEndpointRegistry";
    private static final String ADAPTER = "org.springframework.jms.listener.adapter.MessagingMessageListenerAdapter";
    private static final ListenerAccess LISTENERS = new ListenerAccess(BROKER,
            SpringJmsReloader::messageListener, SpringJmsReloader::listenerBean, AddedJmsListenerAdapter::ownerOf,
            Set.of(ADAPTER), SpringJmsReloader::infrastructures);

    private final long stopTimeoutMillis;
    // Completed FutureTask clears its callable, so finished work does not retain
    // a weak key. In-flight shutdown owns its container until resources close.
    private final Map<Object, FutureTask<Void>> retirements = new WeakHashMap<>();
    public SpringJmsReloader(PlatformContext platform) { this(platform, 30_000); }
    SpringJmsReloader(PlatformContext platform, long stopTimeoutMillis) {
        super(platform, BROKER);
        this.stopTimeoutMillis = stopTimeoutMillis;
    }
    private record Infrastructure(Object context, Object processor, Object registry) implements Scope { }

    @Override boolean ownsContainer(Class<?> type, Object container, Object processor) throws Exception {
        Object bean = registrationBean(container, processor);
        return AddedJmsListenerAdapter.ownerOf(bean) == type || (bean != null && type.isInstance(bean));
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
            for (var scope : scopes) {
                Object cache = Reflect.readField(scope.processor(), "nonAnnotatedClasses");
                if (!(cache instanceof Set<?>)) throw new IllegalStateException("JMS negative scan cache is inaccessible");
                for (var c : BROKER.containers(scope.registry())) {
                    Object listener = messageListener(c.instance());
                    Object bean = registrationBean(c.instance(), scope.processor());
                    if (AddedJmsListenerAdapter.ownerOf(bean) != type && (bean == null || !type.isInstance(bean))) continue;
                    relevant = true;
                    owners.get(type).registered = true;
                    requireAdapter(scope, c.instance(), listener, bean);
                    if (AddedJmsListenerAdapter.ownerOf(bean) != type)
                        throw new IllegalStateException("proxy or subclass JMS listener receiver for " + c.id());
                    // Validate every selected entry before stopping any of them.
                    requireLifecycle(c);
                    selected.add(c);
                }
            }
            boolean owning = relevant;
            return ListenerRetirement.of(!selected.isEmpty(), () -> commitBeanRefresh(type, scopes, owning, () -> stopAndRemove(selected)));
        } catch (Throwable failure) {
            // An optional unsupported JMS stack must not stop an unrelated
            // controller/service from following its ordinary reload path.
            if (!relevant) return ListenerRetirement.NONE;
            BROKER.report(type, "bean recreation deferred: " + Failures.describe(failure));
            return ListenerRetirement.REFUSED;
        }
    }

    public synchronized boolean reloadJmsListeners(Class<?> type, Set<String> added, byte[] bytes) {
        var plan = AddedJmsListenerAdapter.inspect(bytes, added);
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
            for (var scope : infrastructures()) {
                String[] names = SpringBeans.beanNamesForType(scope.context(), type);
                if (names.length == 0) continue;
                found = true;
                if (names.length != 1) throw new IllegalStateException("literal listener IDs require one matching bean per context");
                Object factory = SpringBeans.getBeanFactory(scope.context());
                String name = names[0];
                if (!(Boolean) factory.getClass().getMethod("isSingleton", String.class).invoke(factory, name))
                    throw new IllegalStateException("only singleton JMS listener beans are supported");
                Supplier<Object> current = BROKER.currentSingleton(factory, name, type);
                current.get();
                if (type.getSuperclass() != Object.class || type.getInterfaces().length != 0)
                    throw new IllegalStateException("listener inheritance/interfaces are unsupported");
                for (String id : plan.ids()) if (container(scope.registry(), id) != null)
                    throw new IllegalStateException("listener id already belongs to an existing container: " + id);
                for (var method : plan.methods()) requireFactory(scope, method);
                var delegate = AddedJmsListenerAdapter.create(type, current, plan);
                Class<?> annotation = Class.forName("org.springframework.jms.annotation.JmsListener", false, type.getClassLoader());
                Method process = Reflect.findMethod(scope.processor().getClass(), "processJmsListener", annotation, Method.class, Object.class);
                if (process == null) throw new IllegalStateException("JMS listener processor method is inaccessible");
                for (int i = 0; i < delegate.methods().size(); i++) {
                    Method method = delegate.methods().get(i);
                    Object metadata = Arrays.stream(method.getDeclaredAnnotations()).filter(a -> a.annotationType() == annotation).findFirst().orElseThrow();
                    try (var guard = NativeListenerSetup.beforeStart(scope.processor(), delegate.bean(),
                            (endpoint, candidate, adapter) -> requireAdapter(scope, candidate, adapter, delegate.bean()))) {
                        process.invoke(scope.processor(), metadata, method, delegate.bean());
                    } finally {
                        Object registered = container(scope.registry(), plan.ids().get(i));
                        if (registered != null && (NativeListenerSetup.produced(registered, scope.processor(), delegate.bean())
                                || listenerBean(messageListener(registered)) == delegate.bean())) {
                            created.add(new Container(scope.registry(), plan.ids().get(i), registered));
                            owners.get(type).registered = true;
                        }
                    }
                    Object registered = container(scope.registry(), plan.ids().get(i));
                    if (registered == null) throw new IllegalStateException("JMS processor did not register " + plan.ids().get(i));
                    requireAdapter(scope, registered, messageListener(registered), delegate.bean());
                    changed = true;
                }
            }
            if (!found) throw new IllegalStateException("no matching singleton with a JMS listener processor was found");
        } catch (Throwable failure) {
            try { stopAndRemove(created); } catch (Throwable cleanup) { failure.addSuppressed(cleanup); }
            BROKER.report(type, Failures.describe(failure));
            return false;
        }
        if (changed) ReloadEffects.note("added @JmsListener registered");
        return changed;
    }

    private static void requireFactory(Infrastructure scope, org.objectweb.asm.tree.MethodNode method) throws Exception {
        Object defaultName = Reflect.readField(scope.processor(), "containerFactoryBeanName");
        if (!(defaultName instanceof String name)) throw new IllegalStateException("JMS default container factory is inaccessible");
        for (var a : method.visibleAnnotations) if (a.desc.equals(AddedJmsListenerAdapter.JMS) && a.values != null)
            for (int i = 0; i < a.values.size(); i += 2)
                if (a.values.get(i).equals("containerFactory")) name = (String) a.values.get(i + 1);
        requireFactory(scope, name);
    }
    private static Object requireFactory(Infrastructure scope, String name) throws Exception {
        if (name.isEmpty()) {
            Object configured = Reflect.readField(scope.processor(), "containerFactoryBeanName");
            if (!(configured instanceof String)) throw new IllegalStateException("JMS default factory inaccessible");
            name = (String) configured;
        }
        Object factory = SpringBeans.getBean(scope.context(), name);
        if (factory == null || !factory.getClass().getName().equals("org.springframework.jms.config.DefaultJmsListenerContainerFactory"))
            throw new IllegalStateException("standard DefaultJmsListenerContainerFactory required: " + name);
        if (!scope.processor().getClass().getName().equals(PROCESSOR) && !NativeListenerSetup.observed(scope.processor(), factory))
            throw new IllegalStateException("custom JMS listener setup was not observed at construction");
        for (String field : List.of("transactionManager", "taskExecutor")) {
            var metadata = Reflect.findField(factory.getClass(), field);
            if (metadata == null || metadata.get(factory) != null)
                throw new IllegalStateException("JMS factory " + field + " is unsupported for added listeners");
        }
        return factory;
    }

    // Spring owns the registrar and scanner. Only endpoint creation is an application extension here.
    private static boolean nativeProcessor(Object processor) throws ClassNotFoundException {
        if (processor == null) return false;
        Class<?> type = processor.getClass();
        Class<?> base = Class.forName(PROCESSOR, false, type.getClassLoader());
        if (type == base) return true;
        if (!base.isAssignableFrom(type)) return false;
        boolean createsEndpoint = false;
        for (Class<?> current = type; current != base; current = current.getSuperclass()) {
            for (var field : current.getDeclaredFields()) {
                if (Set.of("registrar", "containerFactoryBeanName", "nonAnnotatedClasses").contains(field.getName())) return false;
            }
            for (Method method : current.getDeclaredMethods()) {
                if (method.isBridge() || method.isSynthetic()) continue;
                if (method.getName().equals("createMethodJmsListenerEndpoint") && method.getParameterCount() == 0) {
                    createsEndpoint = true;
                } else if (Reflect.findMethod(base, method.getName(), method.getParameterTypes()) != null) {
                    return false;
                }
            }
        }
        return createsEndpoint;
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
            if (names.length != 1) throw new IllegalStateException("multiple JMS listener processors are unsupported");
            Object processor = SpringBeans.getBean(context, names[0]);
            if (!nativeProcessor(processor))
                throw new IllegalStateException("custom JMS listener processors are unsupported");
            Object registrar = Reflect.readField(processor, "registrar");
            if (registrar == null) throw new IllegalStateException("JMS registrar is inaccessible");
            Object registry = registrar.getClass().getMethod("getEndpointRegistry").invoke(registrar);
            if (registry == null || !registry.getClass().getName().equals(REGISTRY))
                throw new IllegalStateException("standard JMS endpoint registry is required");
            if (seen.add(registry)) result.add(new Infrastructure(context, processor, registry));
        }
        return result;
    }
    private static Object messageListener(Object container) throws Exception {
        return container.getClass().getMethod("getMessageListener").invoke(container);
    }
    /**
     * Whether a JMS consumer in these contexts is received by one of these beans or by an
     * added delegate of one. A consumer whose receiver cannot be read counts as one.
     */
    static boolean listensFor(List<Object> contexts, List<Object> beans) throws Exception {
        return LISTENERS.listensFor(infrastructures(contexts), beans);
    }

    private static Object registrationBean(Object container, Object processor) throws Exception {
        Object original = NativeListenerSetup.originBean(container, processor);
        return original != null ? original : listenerBean(messageListener(container));
    }

    private static Object handlerMethod(Object adapter) throws Exception {
        if (adapter == null) return null;
        Class<?> base = adapter.getClass();
        while (base != null && !ADAPTER.equals(base.getName())) base = base.getSuperclass();
        if (base == null) return null;
        var field = Reflect.findField(base, "handlerMethod");
        return field == null ? null : field.get(adapter);
    }

    private static void requireAdapter(Infrastructure scope, Object container, Object adapter, Object receiver) throws Exception {
        Object handler = handlerMethod(adapter);
        if (handler == null || receiver == null || handler.getClass().getMethod("getBean").invoke(handler) != receiver)
            throw new IllegalStateException("custom JMS listener adapter has no matching native callback");
        if (adapter.getClass().getName().equals(ADAPTER)
                && (NativeListenerSetup.originBean(container, scope.processor()) == null
                || NativeListenerSetup.originalAdapter(container, adapter, scope.processor(), receiver))) return;
        Method method = (Method) handler.getClass().getMethod("getMethod").invoke(handler);
        for (var annotation : method.getDeclaredAnnotations()) {
            if (!annotation.annotationType().getName().equals("org.springframework.jms.annotation.JmsListener")) continue;
            String name = (String) annotation.annotationType().getMethod("containerFactory").invoke(annotation);
            if (NativeListenerSetup.installed(container, adapter, scope.processor(), receiver, requireFactory(scope, name)))
                return;
        }
        throw new IllegalStateException("custom JMS listener adapter does not match its native factory registration");
    }

    private static Object listenerBean(Object listener) throws Exception {
        Object handler = handlerMethod(listener);
        return handler == null ? null : handler.getClass().getMethod("getBean").invoke(handler);
    }
    private static Map<?,?> registryMap(Object registry) {
        Object value = Reflect.readField(registry, "listenerContainers");
        if (!(value instanceof Map<?,?> map)) throw new IllegalStateException("JMS registry map is inaccessible");
        return map;
    }
    private static void requireLifecycle(Container c) throws Exception {
        if (!c.instance().getClass().getName().equals("org.springframework.jms.listener.DefaultMessageListenerContainer"))
            throw new IllegalStateException("standard DefaultMessageListenerContainer required: " + c.id());
        registryMap(c.registry());
        for (String method : List.of("destroy", "isRunning", "isActive", "getActiveConsumerCount", "getScheduledConsumerCount"))
            c.instance().getClass().getMethod(method);
    }
    private void stopAndRemove(List<Container> selected) throws Exception {
        for (var c : selected) requireLifecycle(c);
        for (var c : selected) {
            FutureTask<Void> work = retirements.get(c.instance());
            if (work == null) {
                Object instance = c.instance();
                work = new FutureTask<>(() -> {
                    // destroy() disables delivery, waits for invokers and closes
                    // sessions/consumers/connection. stop() alone retains resources.
                    instance.getClass().getMethod("destroy").invoke(instance);
                    return null;
                });
                retirements.put(instance, work);
                var thread = new Thread(work, "reclazz-jms-shutdown");
                thread.setDaemon(true);
                thread.start();
            }
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(stopTimeoutMillis);
        for (var c : selected) {
            try {
                retirements.get(c.instance()).get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            } catch (java.util.concurrent.TimeoutException timeout) {
                throw new IllegalStateException("JMS consumer shutdown unfinished; registry ownership retained for retry", timeout);
            }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("JMS shutdown wait interrupted");
            if ((Boolean) c.instance().getClass().getMethod("isRunning").invoke(c.instance())
                    || (Boolean) c.instance().getClass().getMethod("isActive").invoke(c.instance())
                    || ((Number) c.instance().getClass().getMethod("getActiveConsumerCount").invoke(c.instance())).intValue() != 0
                    || ((Number) c.instance().getClass().getMethod("getScheduledConsumerCount").invoke(c.instance())).intValue() != 0)
                throw new IllegalStateException("JMS consumer resources remain active: " + c.id());
        }
        for (var c : selected) {
            Map<?,?> map = registryMap(c.registry());
            synchronized (map) {
                if (!map.remove(c.id(), c.instance()))
                    throw new IllegalStateException("JMS container ownership changed during shutdown: " + c.id());
            }
            retirements.remove(c.instance());
        }
    }
    /** A direct property target is not a consumer lifecycle transaction. */
    static void requireNoPropertyConsumer(List<Object> contexts, Object context, String name) throws Exception {
        LISTENERS.requireNoPropertyConsumer(contexts, context, name);
    }

    /**
     * A bounded helper -> leaf JMS owner refresh. Read the native edges and every
     * callback before Spring's recursive destruction removes that information.
     * Null means no owned JMS dependent; unsupported affected shapes throw.
     */
    static DependencyRefresh prepareDependencyRefresh(List<Object> contexts, Object context, String root) throws Exception {
        try { return inspectDependencyRefresh(contexts, context, root); }
        catch (Exception failure) {
            RestartLedger.note(root, "JMS dependency refresh refused before singleton destruction: " + Failures.describe(failure));
            throw failure;
        }
    }

    private static DependencyRefresh inspectDependencyRefresh(List<Object> contexts, Object context, String root) throws Exception {
        Object factory = SpringBeans.getBeanFactory(context);
        if (factory == null) return null;
        List<Infrastructure> scopes = infrastructures(contexts);
        if (scopes.isEmpty()) return null;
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
                    if (bean != null && (receiver == bean || AddedJmsListenerAdapter.ownerOf(receiver) == bean.getClass()))
                        throw new IllegalStateException("nonlocal JMS dependent requires a restart");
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
                if (receiver != bean && AddedJmsListenerAdapter.ownerOf(receiver) != type) continue;
                requireAdapter(scope, c.instance(), adapter, receiver);
                requireLifecycle(c);
                if (!Boolean.TRUE.equals(c.instance().getClass().getMethod("isActive").invoke(c.instance()))
                        || !Boolean.TRUE.equals(c.instance().getClass().getMethod("isRunning").invoke(c.instance())))
                    throw new IllegalStateException("dependent JMS consumer is inactive or shutting down: " + c.id());
                Object handler = handlerMethod(adapter);
                Method method = (Method) handler.getClass().getMethod("getMethod").invoke(handler);
                Object metadata = Arrays.stream(method.getDeclaredAnnotations())
                        .filter(a -> a.annotationType().getName().equals("org.springframework.jms.annotation.JmsListener"))
                        .findFirst().orElseThrow(() -> new IllegalStateException("literal JMS callback metadata required"));
                String id = (String) ((java.lang.annotation.Annotation) metadata).annotationType().getMethod("id").invoke(metadata);
                if (!id.equals(c.id()) || id.isBlank() || id.contains("${") || id.contains("#{"))
                    throw new IllegalStateException("dependent JMS callback requires a stable literal id");
                requireFactory(scope, (String) ((java.lang.annotation.Annotation) metadata).annotationType().getMethod("containerFactory").invoke(metadata));
                boolean added = receiver != bean;
                if (added && (!receiver.getClass().isHidden()
                        || !(Reflect.readField(receiver, com.onurkat.reclazz.bootstrap.InjectedNames.PREFIX + "target") instanceof Supplier<?> current)
                        || current.get() != bean))
                    throw new IllegalStateException("dependent JMS delegate does not own the current singleton");
                if (!added && method.getDeclaringClass() != type)
                    throw new IllegalStateException("inherited dependent JMS callback requires a restart");
                callbacks.add(new SavedCallback(scope, c, name, type, receiver, method, metadata, added));
                owned.add(c);
            }
            if (!owned.isEmpty()) {
                owners.add(BROKER.prepareOwner(contexts, context, factory, root, name, bean));
                selected.addAll(owned);
            }
        }
        if (owners.isEmpty()) return null;
        Object rootBean = BROKER.requireRoot(contexts, context, factory, root, scopes, owners, dependents.length);
        // Other brokers in the same context are independent of this transaction.
        // A helper or owner that also receives Kafka or Rabbit messages would need
        // those consumers retired too, which this transaction does not do.
        var involved = new ArrayList<Object>();
        involved.add(rootBean);
        for (var owner : owners) involved.add(owner.bean());
        if (SpringKafkaReloader.listensFor(contexts, involved) || SpringRabbitReloader.listensFor(contexts, involved))
            throw new IllegalStateException("a JMS dependency owner that also listens on another broker requires a restart");
        for (var scope : scopes) for (var c : BROKER.containers(scope.registry())) {
            if (AddedJmsListenerAdapter.ownerOf(listenerBean(messageListener(c.instance()))) == rootBean.getClass())
                throw new IllegalStateException("a JMS consumer cannot also be the dependency root");
        }
        Object merged = factory.getClass().getMethod("getMergedBeanDefinition", String.class).invoke(factory, root);
        if (!(Reflect.readField(scopes.get(0).processor(), "nonAnnotatedClasses") instanceof Set<?>))
            throw new IllegalStateException("JMS negative scan cache is inaccessible");
        return new DependencyRefresh(contexts, context, factory, root, rootBean, merged, owners, selected, callbacks);
    }

    private record SavedCallback(Infrastructure scope, Container container, String name, Class<?> type,
                                 Object receiver, Method method, Object metadata, boolean added) implements Callback { }

    static final class DependencyRefresh extends PreparedRefresh<SavedCallback> {
        private final SpringJmsReloader coordinator = new SpringJmsReloader(null);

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
                    Method process = Reflect.findMethod(callback.scope().processor().getClass(), "processJmsListener",
                            Class.forName("org.springframework.jms.annotation.JmsListener", false, callback.type().getClassLoader()),
                            Method.class, Object.class);
                    process.invoke(callback.scope().processor(), callback.metadata(), callback.method(), callback.receiver());
                }
                for (var callback : callbacks) {
                    Object container = container(callback.scope().registry(), callback.container().id());
                    Object current = factory.getClass().getMethod("getSingleton", String.class).invoke(factory, callback.name());
                    if (container == null || container == callback.container().instance()
                            || !Boolean.TRUE.equals(container.getClass().getMethod("isRunning").invoke(container))
                            || !Boolean.TRUE.equals(container.getClass().getMethod("isActive").invoke(container)) || current == null
                            || current.getClass() != callback.type()
                            || listenerBean(messageListener(container)) != (callback.added() ? callback.receiver() : current))
                        throw new IllegalStateException("JMS dependent callback was not restored: " + callback.container().id());
                    requireAdapter(callback.scope(), container, messageListener(container), callback.added() ? callback.receiver() : current);
                }
                ReloadEffects.note("dependent JMS consumers re-created");
                return result;
            } catch (Exception | LinkageError failure) {
                // No rollback of application work. Retire only this attempt's known
                // callback IDs; unrelated registry entries are never cleared.
                List<Container> created = new ArrayList<>();
                for (var callback : callbacks) {
                    Object value = container(callback.scope().registry(), callback.container().id());
                    if (value != null && value != callback.container().instance()
                            && AddedJmsListenerAdapter.ownerOf(registrationBean(value, callback.scope().processor())) == callback.type())
                        created.add(new Container(callback.scope().registry(), callback.container().id(), value));
                }
                try { coordinator.stopAndRemove(created); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
                RestartLedger.note(root, "dependent JMS refresh partially applied; restart required");
                throw failure;
            }
        }
    }
}
