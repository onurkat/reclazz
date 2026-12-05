/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import java.lang.reflect.*;
import java.util.*;

/**
 * A created bean that holds a recreated bean only as an element of a mutable list (an SAP
 * Commerce converter holding a populator) keeps its instance: the element is replaced at the
 * same position, as a restart would build the list. Recreating the holder instead would lose
 * what was added to the list after it was built (a {@code modifyPopulatorList} directive adds
 * its populator once, at startup).
 *
 * Spring destroys a bean's dependents when its definition is replaced, so the dependency edge
 * between the two is taken out while the bean is recreated and registered again afterwards.
 */
final class XmlListHolders {
    private XmlListHolders() { }

    private static final Set<String> REPLACEABLE_LISTS = Set.of("java.util.ArrayList", "java.util.LinkedList",
            "java.util.Vector", "java.util.concurrent.CopyOnWriteArrayList");
    /** An initialization callback known not to read the list it is given. */
    private static final Set<String> LIST_BLIND_INIT = Set.of("de.hybris.platform.converters.impl.AbstractConverter");
    /**
     * Startup callbacks whose effect a replaced element does not change: SAP Commerce's converter
     * drops repeated populators, and replacing one element by a new bean adds no repetition.
     */
    private static final Set<String> NEUTRAL_POST_CONSTRUCT = Set.of(
            "de.hybris.platform.converters.impl.AbstractPopulatingConverter.removePopulatorsDuplicates");
    private static final Set<String> LIFECYCLE_ANNOTATIONS = Set.of("javax.annotation.PostConstruct",
            "jakarta.annotation.PostConstruct");
    /** The holders this applies to: SAP Commerce's converter, and subclasses that add no state or startup code. */
    private static final String CONVERTER = "de.hybris.platform.converters.impl.AbstractPopulatingConverter";
    /** Methods a subclass may not declare: each could build state from the list or replace it. */
    private static final Set<String> STARTUP_METHODS = Set.of("afterPropertiesSet", "setPopulators", "setApplicationContext",
            "setBeanFactory", "afterSingletonsInstantiated", "onApplicationEvent", "getObject");

    /** Whether {@code holderName} can keep its instance while {@code rootName} is recreated. */
    static boolean keepsInPlace(Object factory, String holderName, String rootName, Object root) {
        try {
            if (root == null) return false;
            Object holder = SpringReflection.getExistingSingleton(factory, holderName);
            if (holder == null || Proxy.isProxyClass(holder.getClass()) || holder.getClass().getName().contains("$$")) return false;
            if (!plainConverter(holder.getClass())) return false;
            if (!heldOnlyInLists(holder, root)) return false;
            Object definition = call(factory, "getMergedBeanDefinition", String.class, holderName);
            if ((int) call(definition, "getResolvedAutowireMode") != 0) return false;
            String[] dependsOn = (String[]) call(definition, "getDependsOn");
            if (dependsOn != null && Arrays.stream(dependsOn).anyMatch(name -> canonical(factory, name).equals(rootName))) return false;
            if (SpringReflection.hasConstructorArgs(definition) || nonempty(SpringReflection.getFactoryMethodName(definition))
                    || nonempty(SpringReflection.getInitMethodName(definition))) return false;
            boolean listed = false;
            for (Object pv : SpringReflection.getPropertyValueArray(SpringReflection.getPropertyValues(definition))) {
                Object value = SpringReflection.getPropertyValue(pv);
                if (value instanceof List<?> list && value.getClass().getName().equals("org.springframework.beans.factory.support.ManagedList")) {
                    for (Object element : list) {
                        if (refersTo(factory, element, rootName)) listed = true;
                        else if (mentions(factory, element, rootName)) return false;
                    }
                } else if (mentions(factory, value, rootName)) return false;
            }
            return listed && initIgnoresLists(holder.getClass());
        } catch (Exception | LinkageError unreadable) {
            return false;
        }
    }

    /**
     * SAP Commerce's converter or a subclass of it that declares no object fields, no startup
     * callbacks and no list setter of its own: then nothing derived from the list outlives a
     * replaced element.
     */
    private static boolean plainConverter(Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if (c.getName().equals(CONVERTER)) return true;
            for (Field field : c.getDeclaredFields())
                if (!Modifier.isStatic(field.getModifiers()) && !field.getType().isPrimitive() && field.getType() != String.class) return false;
            for (Method method : c.getDeclaredMethods()) if (STARTUP_METHODS.contains(method.getName())) return false;
            for (Class<?> contract : c.getInterfaces()) {
                String name = contract.getName();
                if (name.startsWith("org.springframework.")) return false;
            }
        }
        return false;
    }

    private static boolean heldOnlyInLists(Object holder, Object root) throws IllegalAccessException {
        boolean listed = false;
        for (Class<?> c = holder.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                if (!field.trySetAccessible()) return false;
                Object value = field.get(holder);
                if (value == null) continue;
                if (value == root) return false;
                if (value instanceof List<?> list && REPLACEABLE_LISTS.contains(list.getClass().getName())) {
                    if (list.stream().anyMatch(element -> element == root)) listed = true;
                } else if (value instanceof Collection<?> collection) {
                    if (collection.stream().anyMatch(element -> element == root)) return false;
                } else if (value instanceof Map<?, ?> map) {
                    if (map.keySet().stream().anyMatch(key -> key == root) || map.values().stream().anyMatch(v -> v == root)) return false;
                } else if (value instanceof Object[] array) {
                    if (Arrays.stream(array).anyMatch(element -> element == root)) return false;
                }
            }
        }
        return listed;
    }

    /** No initialization, or one that does not read what the holder was given. */
    private static boolean initIgnoresLists(Class<?> type) throws ClassNotFoundException {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass())
            for (Method method : c.getDeclaredMethods())
                for (var annotation : method.getDeclaredAnnotations())
                    if (LIFECYCLE_ANNOTATIONS.contains(annotation.annotationType().getName())
                            && !NEUTRAL_POST_CONSTRUCT.contains(c.getName() + "." + method.getName())) return false;
        Class<?> initializing = Class.forName("org.springframework.beans.factory.InitializingBean", false, type.getClassLoader());
        if (!initializing.isAssignableFrom(type)) return true;
        try {
            return LIST_BLIND_INIT.contains(type.getMethod("afterPropertiesSet").getDeclaringClass().getName());
        } catch (NoSuchMethodException absent) {
            return false;
        }
    }

    private static boolean refersTo(Object factory, Object value, String rootName) throws Exception {
        if (value == null || !value.getClass().getName().equals("org.springframework.beans.factory.config.RuntimeBeanReference")) return false;
        return canonical(factory, (String) call(value, "getBeanName")).equals(rootName);
    }

    /** Any other way a value could reach the bean: a direct reference, a nested structure, an inner bean. */
    private static boolean mentions(Object factory, Object value, String rootName) throws Exception {
        if (value == null || value instanceof String || value instanceof Number || value instanceof Boolean) return false;
        String type = value.getClass().getName();
        if (type.equals("org.springframework.beans.factory.config.TypedStringValue")) return false;
        if (type.equals("org.springframework.beans.factory.config.RuntimeBeanReference")) return refersTo(factory, value, rootName);
        if (type.equals("org.springframework.beans.factory.config.RuntimeBeanNameReference"))
            return canonical(factory, (String) call(value, "getBeanName")).equals(rootName);
        if (value instanceof Collection<?> collection) {
            for (Object element : collection) if (mentions(factory, element, rootName)) return true;
            return false;
        }
        if (value instanceof Map<?, ?> map) {
            for (var entry : map.entrySet())
                if (mentions(factory, entry.getKey(), rootName) || mentions(factory, entry.getValue(), rootName)) return true;
            return false;
        }
        return true; // inner beans and anything unrecognised count as a reference
    }

    /** Takes out the edges from each kept holder to the bean it depends on, before that bean's definition is replaced. */
    static void detach(Object factory, Map<String, Set<String>> kept) throws ReflectiveOperationException {
        if (kept.isEmpty()) return;
        Map<String, Set<String>> dependents = registryMap(factory, "dependentBeanMap");
        Map<String, Set<String>> dependencies = registryMap(factory, "dependenciesForBeanMap");
        synchronized (dependents) {
            for (var entry : kept.entrySet()) {
                for (String root : entry.getValue()) {
                    Set<String> holders = dependents.get(root);
                    if (holders != null) holders.remove(entry.getKey());
                    Set<String> roots = dependencies.get(entry.getKey());
                    if (roots != null) roots.remove(root);
                }
            }
        }
    }

    /** Registers the edges again, as resolving the holder's list at a restart would. */
    static void reattach(Object factory, Map<String, Set<String>> kept) throws ReflectiveOperationException {
        for (var entry : kept.entrySet())
            for (String root : entry.getValue())
                factory.getClass().getMethod("registerDependentBean", String.class, String.class).invoke(factory, root, entry.getKey());
    }

    /** Fails before anything changes when the registry cannot be reached. */
    static void requireRegistry(Object factory) throws ReflectiveOperationException {
        registryMap(factory, "dependentBeanMap");
        registryMap(factory, "dependenciesForBeanMap");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Set<String>> registryMap(Object factory, String name) throws ReflectiveOperationException {
        for (Class<?> c = factory.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField(name);
                if (!field.trySetAccessible()) throw new IllegalAccessException(name + " is not accessible");
                return (Map<String, Set<String>>) field.get(factory);
            } catch (NoSuchFieldException next) {
                // declared further up
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static String canonical(Object factory, String name) {
        try {
            return (String) factory.getClass().getMethod("canonicalName", String.class).invoke(factory, name);
        } catch (ReflectiveOperationException unreadable) {
            return name;
        }
    }

    private static Object call(Object target, String method, Class<?> type, Object value) throws ReflectiveOperationException {
        return target.getClass().getMethod(method, type).invoke(target, value);
    }

    private static Object call(Object target, String method) throws ReflectiveOperationException {
        return target.getClass().getMethod(method).invoke(target);
    }

    private static boolean nonempty(String value) { return value != null && !value.isEmpty(); }
}
