/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.platform.PlatformContext;
import com.onurkat.reclazz.ui.Failures;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;
import com.onurkat.reclazz.util.Reflect;
import java.lang.reflect.Method;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;

/** Common Spring listener discovery and dependency ownership checks. */
abstract class SpringMessagingReloader {
    private final Broker broker;
    final PlatformContext platform;
    static final class OwnerState { volatile boolean registered; }
    final ClassValue<OwnerState> owners = new ClassValue<>() {
        @Override protected OwnerState computeValue(Class<?> type) { return new OwnerState(); }
    };

    SpringMessagingReloader(PlatformContext platform, Broker broker) {
        this.broker = broker;
        this.platform = platform;
    }

    abstract List<? extends Scope> infrastructures() throws Exception;
    abstract boolean ownsContainer(Class<?> type, Object container, Object processor) throws Exception;

    final synchronized boolean hasListeners(Class<?> type, byte[] bytes) {
        if (owners.get(type).registered || broker.declares(type, bytes)) return true;
        try {
            for (var scope : infrastructures()) for (var c : broker.containers(scope.registry())) {
                if (ownsContainer(type, c.instance(), scope.processor())) return true;
            }
            return false;
        } catch (Throwable unavailable) {
            // Unreadable ownership requires the listener-owner refresh path.
            return true;
        }
    }

    @FunctionalInterface
    interface RetireContainers {
        void run() throws Exception;
    }

    final synchronized boolean commitBeanRefresh(Class<?> type, List<? extends Scope> scopes,
                                                  boolean relevant, RetireContainers retire) {
        try {
            retire.run();
            for (var scope : scopes) broker.clearScanCache(scope.processor(), type);
            return true;
        } catch (Throwable failure) {
            if (!relevant) return true;
            broker.report(type, "bean recreation deferred: " + Failures.describe(failure));
            return false;
        }
    }

    interface Registry {
        Object registry();
    }

    interface Scope extends Registry {
        Object context();
        Object processor();
    }

    record Container(Object registry, String id, Object instance) { }
    record RegistryScope(Object context, Object registry) implements Registry { }
    record DependencyOwner(String name, Object bean, SpringConstructorDependencies.Prepared cache) { }

    interface Callback {
        Scope scope();
        Class<?> type();
    }

    static Object container(Object registry, String id) throws ReflectiveOperationException {
        return registry.getClass().getMethod("getListenerContainer", String.class).invoke(registry, id);
    }

    @FunctionalInterface
    interface ListenerLookup {
        Object read(Object source) throws Exception;
    }

    @FunctionalInterface
    interface RegistryLookup {
        List<? extends Registry> find(List<Object> contexts) throws Exception;
    }

    record ListenerAccess(Broker broker, ListenerLookup listener, ListenerLookup receiver,
                          Function<Object, Class<?>> owner, Set<String> standardAdapters, RegistryLookup registries) {
        boolean belongsTo(Object receiverBean, Object bean) {
            return bean != null && (receiverBean == bean || owner.apply(receiverBean) == bean.getClass());
        }

        boolean listensFor(List<? extends Scope> scopes, List<Object> beans) throws Exception {
            for (var scope : scopes) for (var c : broker.containers(scope.registry())) {
                Object adapter = listener.read(c.instance());
                Object receiverBean = receiver.read(adapter);
                if (receiverBean == null) {
                    // A listener this broker cannot read could call one of these
                    // beans, so it counts as one that does.
                    String name = adapter == null ? null : adapter.getClass().getName();
                    if (name == null || !standardAdapters.contains(name)) return true;
                    continue;
                }
                for (Object bean : beans)
                    if (belongsTo(receiverBean, bean)) return true;
            }
            return false;
        }

        void requireNoPropertyConsumer(List<Object> contexts, Object context, String name) throws Exception {
            Object factory = SpringBeans.getBeanFactory(context);
            if (factory == null) return;
            Object bean = factory.getClass().getMethod("getSingleton", String.class).invoke(factory, name);
            if (bean == null) return;
            boolean owned = broker.declares(bean.getClass(), null);
            if (!owned) for (var scope : registries.find(contexts)) for (var container : broker.containers(scope.registry())) {
                Object receiverBean = receiver.read(listener.read(container.instance()));
                if (belongsTo(receiverBean, bean)) owned = true;
            }
            if (owned) {
                RestartLedger.note(name, "direct " + broker.label + " constructor-property refresh needs a coordinated helper or restart");
                throw new IllegalStateException("direct " + broker.label + " property consumer refused before singleton destruction: " + name);
            }
        }

        boolean hasDependentConsumers(List<Object> contexts, String root) throws Exception {
            for (Object context : contexts) {
                Object factory = SpringBeans.getBeanFactory(context);
                if (factory == null) continue;
                String[] dependents = (String[]) factory.getClass().getMethod("getDependentBeans", String.class).invoke(factory, root);
                if (dependents.length == 0) continue;
                for (var scope : registries.find(List.of(context))) for (var container : broker.containers(scope.registry())) {
                    Object receiverBean = receiver.read(listener.read(container.instance()));
                    for (String name : dependents) {
                        Object bean = factory.getClass().getMethod("getSingleton", String.class).invoke(factory, name);
                        if (belongsTo(receiverBean, bean)) return true;
                    }
                }
            }
            return false;
        }
    }

    enum Broker {
        KAFKA("Kafka", "org.springframework.kafka.annotation.", "KafkaListener", true),
        RABBIT("Rabbit", "org.springframework.amqp.rabbit.annotation.", "RabbitListener", false),
        JMS("JMS", "org.springframework.jms.annotation.", "JmsListener", true);

        final String label;
        private final String prefix, descriptor, listenerName, annotation;
        private final boolean allowSendTo;

        Broker(String label, String prefix, String listenerName, boolean allowSendTo) {
            this.label = label;
            this.prefix = prefix;
            this.descriptor = "L" + prefix.replace('.', '/');
            this.listenerName = listenerName;
            this.annotation = prefix + listenerName;
            this.allowSendTo = allowSendTo;
        }

        boolean declares(Class<?> type, byte[] bytes) {
            if (bytes == null) {
                for (var a : type.getDeclaredAnnotations()) if (a.annotationType().getName().startsWith(prefix)) return true;
                for (var m : type.getDeclaredMethods()) for (var a : m.getDeclaredAnnotations())
                    if (a.annotationType().getName().startsWith(prefix)) return true;
                return false;
            }
            var node = new org.objectweb.asm.tree.ClassNode();
            new org.objectweb.asm.ClassReader(bytes).accept(node, org.objectweb.asm.ClassReader.SKIP_CODE | org.objectweb.asm.ClassReader.SKIP_DEBUG);
            if (node.visibleAnnotations != null) for (var a : node.visibleAnnotations) if (a.desc.startsWith(descriptor)) return true;
            for (var m : node.methods) if (m.visibleAnnotations != null)
                for (var a : m.visibleAnnotations) if (a.desc.startsWith(descriptor)) return true;
            return false;
        }

        List<Container> containers(Object registry) throws Exception {
            Object ids = registry.getClass().getMethod("getListenerContainerIds").invoke(registry);
            if (!(ids instanceof Set<?> set)) throw new IllegalStateException(label + " container IDs are inaccessible");
            List<Container> result = new ArrayList<>();
            for (Object id : new ArrayList<>(set)) {
                Object value = container(registry, (String) id);
                if (value != null) result.add(new Container(registry, (String) id, value));
            }
            return result;
        }

        Supplier<Object> currentSingleton(Object factory, String name, Class<?> type) throws Exception {
            Method get = factory.getClass().getMethod("getSingleton", String.class);
            return () -> {
                try {
                    Object bean = get.invoke(factory, name);
                    if (bean == null || bean.getClass() != type)
                        throw new IllegalStateException(label + " callback requires current plain singleton " + name + "; missing/proxy/subclass receiver refused");
                    return bean;
                } catch (ReflectiveOperationException failure) { throw new IllegalStateException("Cannot read " + label + " singleton " + name, failure); }
            };
        }

        private boolean plainCallbacks(Class<?> type) {
            for (var field : type.getDeclaredFields()) for (var annotation : field.getDeclaredAnnotations())
                if (!annotation.annotationType().getName().equals("java.lang.Deprecated")) return false;
            for (var a : type.getDeclaredAnnotations())
                if (!Set.of("org.springframework.stereotype.Component", "org.springframework.stereotype.Service").contains(a.annotationType().getName())) return false;
            for (var method : type.getDeclaredMethods()) for (var a : method.getDeclaredAnnotations()) {
                String name = a.annotationType().getName();
                if (!name.equals(annotation)
                        && !(allowSendTo && name.equals("org.springframework.messaging.handler.annotation.SendTo"))
                        && !name.equals("java.lang.Deprecated")) return false;
            }
            return true;
        }

        private boolean plainRoot(Object definition, Object bean) throws Exception {
            Class<?> type = bean.getClass();
            if (type.getSuperclass() != Object.class || type.getInterfaces().length != 0
                    || type.getDeclaredConstructors().length != 1 || !plainCallbacks(type) || declares(type, null)) return false;
            if (!Set.of("org.springframework.beans.factory.support.RootBeanDefinition",
                    "org.springframework.beans.factory.support.GenericBeanDefinition",
                    "org.springframework.beans.factory.annotation.AnnotatedGenericBeanDefinition",
                    "org.springframework.context.annotation.ScannedGenericBeanDefinition",
                    "org.springframework.context.support.GenericApplicationContext$ClassDerivedBeanDefinition")
                    .contains(definition.getClass().getName())) return false;
            if (!type.getName().equals(definition.getClass().getMethod("getBeanClassName").invoke(definition))) return false;
            for (String getter : List.of("getParentName", "getFactoryBeanName", "getFactoryMethodName", "getInstanceSupplier",
                    "getInitMethodName", "getDestroyMethodName"))
                if (definition.getClass().getMethod(getter).invoke(definition) != null) return false;
            for (String getter : List.of("isAbstract", "hasConstructorArgumentValues", "hasMethodOverrides"))
                if (!Boolean.FALSE.equals(definition.getClass().getMethod(getter).invoke(definition))) return false;
            return Boolean.TRUE.equals(definition.getClass().getMethod("isSingleton").invoke(definition))
                    && definition.getClass().getMethod("getQualifiers").invoke(definition) instanceof Set<?> set && set.isEmpty();
        }

        void report(Class<?> type, String reason) {
            StatusReporter.warn("@" + listenerName + " reload for " + type.getName() + " could not apply: " + reason);
            RestartLedger.note(type.getName(), label + " listener declaration not applied: " + reason);
        }

        List<RegistryScope> registryScopes(List<Object> contexts, String registryClass) throws Exception {
            List<RegistryScope> result = new ArrayList<>();
            for (Object context : contexts) {
                Object factory = SpringBeans.getBeanFactory(context);
                if (factory == null) continue;
                Class<?> registryType;
                try { registryType = Class.forName(registryClass, false, context.getClass().getClassLoader()); }
                catch (ClassNotFoundException absent) { continue; }
                String[] names = (String[]) factory.getClass().getMethod("getBeanNamesForType", Class.class, boolean.class, boolean.class)
                        .invoke(factory, registryType, true, false);
                for (String name : names) {
                    Object registry = factory.getClass().getMethod("getBean", String.class).invoke(factory, name);
                    if (registry == null) throw new IllegalStateException(label + " registry ownership is inaccessible");
                    result.add(new RegistryScope(context, registry));
                }
            }
            return result;
        }

        DependencyOwner prepareOwner(List<Object> contexts, Object context, Object factory, String root,
                                     String name, Object bean) throws Exception {
            Class<?> type = bean.getClass();
            var cache = SpringConstructorDependencies.prepare(contexts, context, name);
            if (cache == null || type.getSuperclass() != Object.class || type.getInterfaces().length != 0
                    || !plainCallbacks(type)
                    || !Arrays.equals(new String[]{name}, SpringBeans.beanNamesForType(context, type))
                    || ((String[]) factory.getClass().getMethod("getDependentBeans", String.class).invoke(factory, name)).length != 0
                    || !Set.of((String[]) factory.getClass().getMethod("getDependenciesForBean", String.class).invoke(factory, name)).equals(Set.of(root)))
                throw new IllegalStateException("dependent " + label + " owner requires one plain local leaf constructor: " + name);
            return new DependencyOwner(name, bean, cache);
        }

        Object requireRoot(List<Object> contexts, Object context, Object factory, String root,
                           List<? extends Scope> scopes, List<DependencyOwner> owners, int dependents) throws Exception {
            if (contexts.size() != 1 || contexts.get(0) != context || scopes.size() != 1
                    || scopes.get(0).context() != context || owners.size() != dependents)
                throw new IllegalStateException(label + " dependency refresh requires one root context and only direct " + label + " leaf owners");
            Object rootBean = factory.getClass().getMethod("getSingleton", String.class).invoke(factory, root);
            Object raw = factory.getClass().getMethod("getBeanDefinition", String.class).invoke(factory, root);
            if (rootBean == null || !plainRoot(raw, rootBean)
                    || ((String[]) factory.getClass().getMethod("getDependenciesForBean", String.class).invoke(factory, root)).length != 0)
                throw new IllegalStateException(label + " dependency refresh requires a plain directly constructed helper");
            return rootBean;
        }

        void clearScanCache(Object processor, Class<?> type) {
            if (this == RABBIT) ((Map<?, ?>) Reflect.readField(processor, "typeCache")).remove(type);
            else ((Set<?>) Reflect.readField(processor, "nonAnnotatedClasses")).remove(type);
        }
    }

    abstract static class PreparedRefresh<C extends Callback> {
        private final Broker broker;
        final List<Object> contexts;
        final Object context, factory, rootBean, merged;
        final String root;
        final List<DependencyOwner> owners;
        final List<Container> selected;
        final List<C> callbacks;

        PreparedRefresh(Broker broker, List<Object> contexts, Object context, Object factory, String root,
                        Object rootBean, Object merged, List<DependencyOwner> owners, List<Container> selected,
                        List<C> callbacks) {
            this.broker = broker;
            this.contexts = List.copyOf(contexts);
            this.context = context;
            this.factory = factory;
            this.root = root;
            this.rootBean = rootBean;
            this.merged = merged;
            this.owners = List.copyOf(owners);
            this.selected = List.copyOf(selected);
            this.callbacks = List.copyOf(callbacks);
        }

        Set<String> refreshedNames() {
            var names = new LinkedHashSet<String>();
            names.add(root);
            for (var owner : owners) names.add(owner.name());
            return Set.copyOf(names);
        }

        abstract PreparedRefresh<C> inspectAgain() throws Exception;
        abstract void retireSelected() throws Exception;
        abstract Object[] restoreCallbacks() throws Exception;

        final Object[] recreate() throws Exception {
            revalidate();
            try {
                retireSelected();
            } catch (Exception failure) {
                RestartLedger.note(root, "dependent " + broker.label + " shutdown incomplete; helper and owner singletons retained; restart required");
                throw failure;
            }
            return restoreCallbacks();
        }

        private void revalidate() throws Exception {
            var fresh = inspectAgain();
            if (fresh == null || fresh.factory != factory || fresh.rootBean != rootBean || fresh.merged != merged
                    || !fresh.selected.equals(selected) || fresh.owners.size() != owners.size())
                throw new IllegalStateException(broker.label + " dependency ownership changed after preflight");
            for (int i = 0; i < owners.size(); i++) {
                var a = owners.get(i); var b = fresh.owners.get(i);
                if (!a.name().equals(b.name()) || a.bean() != b.bean() || a.cache().merged() != b.cache().merged())
                    throw new IllegalStateException(broker.label + " dependent singleton changed after preflight");
            }
        }

        final Object[] recreateSingletons() throws Exception {
            for (var owner : owners) owner.cache().apply();
            for (var callback : callbacks) broker.clearScanCache(callback.scope().processor(), callback.type());
            Object[] result = SpringBeanReloader.destroyAndRefreshBean(context, root);
            for (var owner : owners) context.getClass().getMethod("getBean", String.class).invoke(context, owner.name());
            return result;
        }
    }
}
