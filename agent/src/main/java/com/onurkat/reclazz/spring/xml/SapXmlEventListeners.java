/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.platform.XmlBeanLifecycle;
import com.onurkat.reclazz.util.Reflect;
import java.lang.ref.WeakReference;
import java.lang.reflect.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/** Narrow new SAP listener creation; native Spring remains the only publisher. */
final class SapXmlEventListeners {
    private static final String BASE = "de.hybris.platform.servicelayer.event.impl.AbstractEventListener";
    private static final String DETECTOR = "org.springframework.context.support.ApplicationListenerDetector";
    private SapXmlEventListeners() { }

    record Admission(Object owner, Object factory, Object definition, Class<?> type) { }

    private record Published(WeakReference<Object> owner, WeakReference<Object> definition,
                             WeakReference<Object> listener) { }
    // Weak keys and values allow tenant shutdown without retaining its factory, classes or listeners.
    private static final Map<Object, Map<String, Published>> published = new WeakHashMap<>();

    private static synchronized void remember(String name, Admission admission, Object listener) {
        published.computeIfAbsent(admission.factory(), key -> new HashMap<>()).put(name,
                new Published(new WeakReference<>(admission.owner()), new WeakReference<>(admission.definition()),
                        new WeakReference<>(listener)));
    }

    static synchronized ListenerRemoval prepareRemoval(Object owner, Object factory, String name, Object definition,
                                                        Object listener, Path startupXml) throws Exception {
        Published record = published.getOrDefault(factory, Map.of()).get(name);
        if (listener == null) return null;
        if (record == null) {
            Class<?> parent = listener.getClass().getSuperclass();
            if (startupXml == null || parent == null || !BASE.equals(parent.getName())) return null;
            Object caster = singleton(factory, "applicationEventMulticaster");
            if (caster == null || !caster.getClass().getName().equals(
                    "de.hybris.platform.servicelayer.event.impl.HybrisApplicationEventMulticaster")) return null;
            Admission startup = admit(owner, factory, definition, startupXml);
            if (startup == null || startup.type() != listener.getClass()
                    || Boolean.TRUE.equals(call(XmlAliasPublication.call(factory, "getMergedBeanDefinition", name), "isLazyInit"))) return null;
        } else if (record.owner().get() != owner || record.definition().get() != definition
                || record.listener().get() != listener) return null;
        // Spring's listener collection uses equality. Removal must only match this instance.
        if (!identityEquality(listener.getClass())) return null;
        Object multicaster = singleton(factory, "applicationEventMulticaster");
        if (multicaster == null) return null;
        return new ListenerRemoval(owner, factory, name, definition, record, listener, multicaster);
    }

    private static boolean identityEquality(Class<?> type) throws NoSuchMethodException {
        return type.getMethod("equals", Object.class).getDeclaringClass() == Object.class
                && type.getMethod("hashCode").getDeclaringClass() == Object.class;
    }

    static final class ListenerRemoval implements XmlBeanLifecycle.Removal {
        private final Object owner, factory, definition, listener, multicaster, disposable;
        private final String[] dependencies;
        private boolean registeredByName;
        private final String name;
        private final Published record;
        private final Method remove, add;
        private boolean attempted;

        ListenerRemoval(Object owner, Object factory, String name, Object definition, Published record, Object listener,
                        Object multicaster) throws Exception {
            this.owner = owner;
            this.factory = factory;
            this.name = name;
            this.definition = definition;
            Object callbacks = Reflect.readField(factory, "disposableBeans");
            if (!(callbacks instanceof Map<?,?> map)) throw new IllegalStateException("disposal registry unavailable");
            synchronized (map) { disposable = map.get(name); }
            dependencies = (String[]) XmlAliasPublication.call(factory, "getDependenciesForBean", name);
            this.record = record;
            this.listener = listener;
            this.multicaster = multicaster;
            Class<?> contract = Class.forName("org.springframework.context.ApplicationListener", false,
                    factory.getClass().getClassLoader());
            remove = owner.getClass().getMethod("removeApplicationListener", contract);
            add = owner.getClass().getMethod("addApplicationListener", contract);
        }

        void requireSingleContext(List<Object> contexts) throws Exception {
            for (Object context : contexts) {
                if (context == owner) continue;
                Object otherFactory = SpringReflection.getBeanFactory(context);
                Object caster = singleton(otherFactory, "applicationEventMulticaster");
                if (caster != null) {
                    Object retriever = Reflect.readField(caster, "defaultRetriever");
                    if (retriever == null) throw new IllegalStateException("cannot verify another multicaster's listeners");
                    synchronized (retriever) {
                        Object instances = Reflect.readField(retriever, "applicationListeners");
                        Object names = Reflect.readField(retriever, "applicationListenerBeans");
                        if (!(instances instanceof Set<?> receivers) || !(names instanceof Set<?> beanNames))
                            throw new IllegalStateException("cannot verify another multicaster's registrations");
                        if (receivers.stream().anyMatch(receiver -> receiver == listener)
                                || (beanNames.contains(name) && (singleton(otherFactory, name) == listener
                                || !Boolean.TRUE.equals(XmlAliasPublication.call(otherFactory, "containsLocalBean", name)))))
                            throw new IllegalStateException("listener is registered on another multicaster");
                    }
                }
                if (call(context, "getApplicationListeners") instanceof Collection<?> listeners
                        && listeners.stream().anyMatch(other -> other == listener))
                    throw new IllegalStateException("listener is also registered in another context");
            }
        }

        @Override public boolean manages(Object receiver) { return receiver == multicaster; }

        @Override public void apply() throws Exception {
            Object listeners = call(owner, "getApplicationListeners");
            if (!(listeners instanceof Collection<?> registered) || !registered.contains(listener))
                throw new IllegalStateException("listener is no longer registered on its original context");
            synchronized (SapXmlEventListeners.class) {
                if (published.getOrDefault(factory, Map.of()).get(name) != record
                        || singleton(factory, name) != listener || SpringReflection.getBeanDefinition(factory, name) != definition
                        || singleton(factory, "applicationEventMulticaster") != multicaster)
                    throw new IllegalStateException("listener registration changed during removal");
                Object retriever = Reflect.readField(multicaster, "defaultRetriever");
                if (retriever == null) throw new IllegalStateException("listener registry unavailable");
                synchronized (retriever) {
                    Object names = Reflect.readField(retriever, "applicationListenerBeans");
                    Object instances = Reflect.readField(retriever, "applicationListeners");
                    if (!(names instanceof Set<?> beanNames) || !(instances instanceof Set<?> registeredInstances)
                            || !registeredInstances.contains(listener))
                        throw new IllegalStateException("listener registration no longer matches the multicaster");
                    registeredByName = beanNames.contains(name);
                }
                if (record != null) published.get(factory).remove(name);
                attempted = true;
            }
            remove.invoke(owner, listener);
            if (registeredByName) XmlAliasPublication.call(multicaster, "removeApplicationListenerBean", name);
        }

        @Override public void restore() throws Exception {
            if (!attempted) return;
            if (singleton(factory, name) != listener || SpringReflection.getBeanDefinition(factory, name) != definition)
                throw new IllegalStateException("listener definition or singleton changed during rollback");
            if (disposable != null) {
                Class<?> callback = Class.forName("org.springframework.beans.factory.DisposableBean", false,
                        factory.getClass().getClassLoader());
                factory.getClass().getMethod("registerDisposableBean", String.class, callback).invoke(factory, name, disposable);
            }
            for (String dependency : dependencies) XmlAliasPublication.call(factory, "registerDependentBean", dependency, name);
            if (registeredByName) XmlAliasPublication.call(multicaster, "addApplicationListenerBean", name);
            add.invoke(owner, listener);
            synchronized (SapXmlEventListeners.class) {
                if (record != null) published.computeIfAbsent(factory, key -> new HashMap<>()).put(name, record);
            }
        }
    }

    static Map<String, Admission> inspect(Object owner, Object factory, Object parsed, Path path) {
        Map<String, Admission> result = new HashMap<>();
        for (String name : SpringReflection.getBeanDefinitionNames(parsed)) {
            try {
                Object bd = SpringReflection.getBeanDefinition(parsed, name);
                Object existing = SpringReflection.getBeanDefinition(factory, name);
                if (existing != null && (!XmlBeanRecreator.changesClass(existing, bd)
                        || !XmlBeanRecreator.owns(existing, path) || Boolean.TRUE.equals(call(bd, "isLazyInit")))) continue;
                if (existing == null && singleton(factory, name) != null) continue;
                Admission admission = admit(owner, factory, bd, path);
                if (admission != null && (existing == null || identityEquality(admission.type()))) result.put(name, admission);
            } catch (Exception | LinkageError unavailable) {
                // Keep the original lifecycle refusal when any evidence is unavailable.
            }
        }
        return result;
    }

    // All owners must agree before a missing owner can take the ordinary addition path.
    static void preflightReplacements(List<SpringXmlReloader.OwnerChange> owners, int expectedOwners) {
        Set<String> swaps = new HashSet<>();
        for (var owner : owners)
            for (String name : owner.diff.removals.keySet())
                if (owner.listeners.containsKey(name)) swaps.add(name);
        for (String name : swaps) {
            if (owners.size() == expectedOwners && owners.stream().allMatch(owner ->
                    owner.listeners.containsKey(name) && owner.diff.removals.containsKey(name))) continue;
            for (var owner : owners) {
                owner.diff.removals.remove(name);
                owner.diff.added.removeIf(add -> add.beanName.equals(name));
                owner.diff.addedNames.remove(name);
                owner.diff.recreated.removeIf(change -> change.name().equals(name));
                owner.diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(name,
                        "listener replacement differs between owning contexts; restart required"));
            }
        }
    }

    private static Admission admit(Object owner, Object factory, Object bd, Path path) throws Exception {
        if (!XmlBeanRecreator.owns(bd, path)) return null;
        if (!Set.of("org.springframework.beans.factory.support.GenericBeanDefinition",
                "org.springframework.beans.factory.support.RootBeanDefinition").contains(bd.getClass().getName())) return null;
        String parent = (String) call(bd, "getParentName");
        if (!(Boolean) call(bd, "isSingleton") || (Boolean) call(bd, "isAbstract")
                || (parent != null && !listenerTemplate(factory, parent)) || (Integer) call(bd, "getRole") != 0
                || (Boolean) call(bd, "isSynthetic") || (Integer) call(bd, "getAutowireMode") != 0
                || call(bd, "getDependsOn") != null || call(bd, "getInstanceSupplier") != null
                || !(Boolean) call(call(bd, "getMethodOverrides"), "isEmpty")
                || XmlBeanRecreator.handles(null, bd)) return null;
        ClassLoader loader = (ClassLoader) call(factory, "getBeanClassLoader");
        String className = SpringReflection.getBeanClassName(bd);
        if (className == null) return null;
        Class<?> type = Class.forName(className, false, loader);
        Class<?> nativeBase = Class.forName(BASE, false, loader);
        if (type.getSuperclass() != nativeBase || !Modifier.isPublic(type.getModifiers())
                || Modifier.isAbstract(type.getModifiers()) || type.getInterfaces().length != 0
                || !plainConstructor(type)) return null;
        // Inherited callbacks only; extra methods/annotations/field initialization
        // are rejected by the bytecode check rather than guessed safe.
        if (type.getMethod("afterPropertiesSet").getDeclaringClass() != nativeBase) return null;
        Set<String> properties = new HashSet<>();
        boolean services = true;
        // The platform's abstractEventListener template supplies the two services; a
        // project listener adds its own properties next to them.
        List<Object> values = new ArrayList<>();
        if (parent != null) values.addAll(List.of(SpringReflection.getPropertyValueArray(SpringReflection.getPropertyValues(
                XmlAliasPublication.call(factory, "getMergedBeanDefinition", parent)))));
        for (Object pv : SpringReflection.getPropertyValueArray(SpringReflection.getPropertyValues(bd))) {
            String property = SpringReflection.getPropertyName(pv);
            values.removeIf(v -> SpringReflection.getPropertyName(v).equals(property));
            values.add(pv);
        }
        for (Object pv : values) {
            String property = SpringReflection.getPropertyName(pv);
            if (!Set.of("tenantService", "clusterService").contains(property)) {
                if (!plainValue(factory, SpringReflection.getPropertyValue(pv))) { services = false; break; }
                continue;
            }
            Object value = SpringReflection.getPropertyValue(pv);
            if (!value.getClass().getName().equals("org.springframework.beans.factory.config.RuntimeBeanReference")
                    || (Boolean) call(value, "isToParent")) { services = false; break; }
            String reference = (String) call(value, "getBeanName");
            if (!reference.equals(property)) { services = false; break; }
            Object service = singleton(factory, reference);
            String contract = property.equals("tenantService")
                    ? "de.hybris.platform.servicelayer.tenant.TenantService"
                    : "de.hybris.platform.servicelayer.cluster.ClusterService";
            if (service == null || !Class.forName(contract, false, loader).isInstance(service)) { services = false; break; }
            properties.add(property);
        }
        if (!services || !properties.equals(Set.of("tenantService", "clusterService"))) return null;
        // Verify rollback/publication APIs without resolving any listener bean.
        processors(factory);
        Class<?> listener = Class.forName("org.springframework.context.ApplicationListener", false, factory.getClass().getClassLoader());
        owner.getClass().getMethod("removeApplicationListener", listener);
        return new Admission(owner, factory, bd, type);
    }

    /** The platform's abstract listener template: AbstractEventListener with only its two services. */
    private static boolean listenerTemplate(Object factory, String parent) throws Exception {
        Object template = XmlAliasPublication.call(factory, "getMergedBeanDefinition", parent);
        if (!(Boolean) call(template, "isAbstract") || !BASE.equals(SpringReflection.getBeanClassName(template))) return false;
        for (Object pv : SpringReflection.getPropertyValueArray(SpringReflection.getPropertyValues(template)))
            if (!Set.of("tenantService", "clusterService").contains(SpringReflection.getPropertyName(pv))) return false;
        return call(template, "getInitMethodName") == null && call(template, "getDependsOn") == null
                && Boolean.TRUE.equals(call(template, "isSingleton")) && !XmlBeanRecreator.handles(null, template)
                && Boolean.TRUE.equals(call(call(template, "getConstructorArgumentValues"), "isEmpty"));
    }

    /** A literal, or a reference to a singleton that already exists, as at startup. */
    private static boolean plainValue(Object factory, Object value) throws Exception {
        String type = value == null ? "" : value.getClass().getName();
        if (type.equals("org.springframework.beans.factory.config.TypedStringValue")) {
            Object text = call(value, "getValue");
            return !(text instanceof String s) || (!s.contains("${") && !s.contains("#{"));
        }
        if (type.equals("org.springframework.beans.factory.config.RuntimeBeanReference"))
            return !(Boolean) call(value, "isToParent") && singleton(factory, (String) call(value, "getBeanName")) != null;
        return value instanceof String s && !s.contains("${") && !s.contains("#{");
    }

    private static Object singleton(Object factory, String name) throws Exception {
        String canonical = (String) factory.getClass().getMethod("canonicalName", String.class).invoke(factory, name);
        return factory.getClass().getMethod("getSingleton", String.class).invoke(factory, canonical);
    }

    private static boolean plainConstructor(Class<?> type) throws Exception {
        type.getConstructor();
        try (var stream = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            if (stream == null) return false;
            ClassNode node = new ClassNode();
            new ClassReader(stream).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            // Fields and helper methods are fine: only the constructor and the setters run when
            // the listener is created. Annotations could add callbacks or registrations.
            if (!node.name.equals(type.getName().replace('.', '/'))
                    || (node.visibleAnnotations != null && !node.visibleAnnotations.isEmpty())) return false;
            for (var field : node.fields)
                if (field.visibleAnnotations != null && !field.visibleAnnotations.isEmpty()) return false;
            int constructors = 0;
            for (MethodNode method : node.methods) {
                if (method.visibleAnnotations != null && !method.visibleAnnotations.isEmpty()) return false;
                if (method.name.equals("<init>")) {
                    if (!method.desc.equals("()V") || method.tryCatchBlocks.size() != 0) return false;
                    List<AbstractInsnNode> code = new ArrayList<>();
                    for (var instruction : method.instructions) if (instruction.getOpcode() >= 0) code.add(instruction);
                    if (code.size() != 3 || !(code.get(0) instanceof VarInsnNode load)
                            || load.getOpcode() != Opcodes.ALOAD || load.var != 0
                            || !(code.get(1) instanceof MethodInsnNode init)
                            || init.getOpcode() != Opcodes.INVOKESPECIAL || !init.owner.equals(node.superName)
                            || !init.name.equals("<init>") || !init.desc.equals("()V")
                            || code.get(2).getOpcode() != Opcodes.RETURN) return false;
                    constructors++;
                }
                // A static initializer (a logger) runs on first use of the class, at restart too.
            }
            return constructors == 1;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Object> processors(Object factory) throws Exception {
        Object value = call(factory, "getBeanPostProcessors");
        if (!(value instanceof List<?> list) || list.stream().filter(p -> p.getClass().getName().equals(DETECTOR)).count() != 1)
            throw new IllegalStateException("native listener detector unavailable");
        return (List<Object>) list;
    }

    static void create(String name, Admission admission, com.onurkat.reclazz.platform.XmlBeanLifecycle lifecycle) throws Exception {
        Object factory = admission.factory(), owner = admission.owner();
        if (SpringReflection.containsBeanDefinition(factory, name) || singleton(factory, name) != null)
            throw new IllegalStateException("new listener name is no longer absent");
        List<Object> processors = processors(factory);
        ClassLoader springLoader = factory.getClass().getClassLoader();
        Class<?> processorType = Class.forName("org.springframework.beans.factory.config.BeanPostProcessor", false, springLoader);
        Class<?> listenerType = Class.forName("org.springframework.context.ApplicationListener", false, springLoader);
        AtomicReference<Object> captured = new AtomicReference<>();
        Object capture = Proxy.newProxyInstance(springLoader, new Class<?>[]{processorType}, (proxy, method, args) -> {
            return switch (method.getName()) {
                case "postProcessAfterInitialization" -> {
                    if (name.equals(args[1])) {
                        if (!listenerType.isInstance(args[0]) || !captured.compareAndSet(null, args[0]))
                            throw new IllegalStateException("listener publication shape changed");
                    }
                    yield args[0];
                }
                case "postProcessBeforeInitialization" -> args[0];
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                case "toString" -> "Reclazz new XML listener capture";
                default -> throw new UnsupportedOperationException(method.getName());
            };
        });
        int position = 0;
        while (!processors.get(position).getClass().getName().equals(DETECTOR)) position++;
        boolean introduced = false;
        try {
            processors.add(position, capture);
            if (processors.get(position) != capture || !processors.get(position + 1).getClass().getName().equals(DETECTOR))
                throw new IllegalStateException("native listener publication boundary changed");
            SpringReflection.registerBeanDefinition(factory, name, admission.definition());
            introduced = true;
            var pending = lifecycle.before(owner, name, null);
            Object created = null;
            try {
                created = SpringReflection.getBean(owner, name);
                if (created == null || created.getClass() != admission.type() || captured.get() != created)
                    throw new IllegalStateException("proxied or changed listener construction requires restart");
            } catch (Exception | LinkageError failure) {
                pending.complete(null, false);
                throw failure;
            }
            pending.complete(created, true);
            remember(name, admission, created);
        } catch (Exception | LinkageError failure) {
            if (introduced) {
                Object published = captured.get();
                if (published != null) {
                    try { owner.getClass().getMethod("removeApplicationListener", listenerType).invoke(owner, published); }
                    catch (Exception cleanup) { failure.addSuppressed(cleanup); }
                }
                SpringReflection.destroySingleton(factory, name);
                SpringReflection.removeBeanDefinition(factory, name);
            }
            throw failure;
        } finally {
            processors.remove(capture);
        }
    }

    private static Object call(Object target, String method) throws Exception {
        return target.getClass().getMethod(method).invoke(target);
    }
}
