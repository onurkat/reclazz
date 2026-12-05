/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.platform.ApplicationContextHolder;
import java.util.*;

/**
 * Beans that take a property from a bean they extend with {@code parent=}. Spring merges the
 * parent's properties into the child once, when it creates the child, so a child that does not
 * set the property itself keeps the value it got at startup when only the parent is updated.
 * A restart would give it the new one.
 */
final class XmlInheritedProperties {
    private XmlInheritedProperties() { }

    /**
     * A description of the first concrete bean, in this factory or one that sees it, whose parent
     * chain reaches {@code beanName} and that inherits one of {@code properties}; null when none.
     */
    static String inheritor(Object factory, String beanName, Set<String> properties) {
        if (properties.isEmpty()) return null;
        try {
            Set<Object> factories = Collections.newSetFromMap(new IdentityHashMap<>());
            factories.add(factory);
            for (Object context : ApplicationContextHolder.getAllContexts()) {
                Object other = SpringReflection.getBeanFactory(context);
                if (other != null) factories.add(other);
            }
            for (Object other : factories) {
                for (String name : SpringReflection.getBeanDefinitionNames(other)) {
                    if (other == factory && name.equals(beanName)) continue;
                    Object definition = SpringReflection.getBeanDefinition(other, name);
                    if (definition == null || Boolean.TRUE.equals(call(definition, "isAbstract"))) continue;
                    String inherited = inherited(other, name, definition, factory, beanName, properties);
                    if (inherited != null)
                        return "bean '" + name + "' extends it with parent= and inherits " + inherited;
                }
            }
            return null;
        } catch (ReflectiveOperationException | RuntimeException unreadable) {
            return "bean inheritance could not be inspected: " + SpringReflection.rootCause(unreadable);
        }
    }

    /** The first property the chain from {@code start} takes from {@code target} without setting it, or null. */
    private static String inherited(Object startFactory, String startName, Object startDefinition,
                                    Object targetFactory, String target, Set<String> properties) throws ReflectiveOperationException {
        Set<String> set = new HashSet<>();
        Object at = startFactory, definition = startDefinition;
        String current = startName;
        for (int depth = 0; definition != null && depth < 32; depth++) {
            for (Object pv : SpringReflection.getPropertyValueArray(SpringReflection.getPropertyValues(definition))) {
                Object value = SpringReflection.getPropertyValue(pv);
                // A collection merged with the parent's still takes the parent's elements.
                boolean merged = value != null && hasMerge(value);
                if (!merged) set.add(SpringReflection.getPropertyName(pv));
            }
            String parent = SpringReflection.getParentName(definition);
            if (parent == null) return null;
            Object found = null;
            String canonical = parent;
            // id="x" parent="x" names the definition one level up.
            for (Object f = parent.equals(current) ? parentFactory(at) : at; f != null && found == null; f = parentFactory(f)) {
                canonical = (String) f.getClass().getMethod("canonicalName", String.class).invoke(f, parent);
                if (Boolean.TRUE.equals(f.getClass().getMethod("containsBeanDefinition", String.class).invoke(f, canonical))) found = f;
            }
            if (found == null) return null;
            if (found == targetFactory && canonical.equals(target)) {
                for (String property : properties) if (!set.contains(property)) return "'" + property + "'";
                return null;
            }
            at = found;
            current = canonical;
            definition = SpringReflection.getBeanDefinition(found, canonical);
        }
        return null;
    }

    private static boolean hasMerge(Object value) {
        try {
            return Boolean.TRUE.equals(value.getClass().getMethod("isMergeEnabled").invoke(value));
        } catch (ReflectiveOperationException absent) {
            return false;
        }
    }

    private static Object parentFactory(Object factory) {
        try {
            Object parent = factory.getClass().getMethod("getParentBeanFactory").invoke(factory);
            if (parent != null && com.onurkat.reclazz.util.Reflect.findMethod(parent.getClass(), "getBeanFactory") != null
                    && com.onurkat.reclazz.util.Reflect.findMethod(parent.getClass(), "getBeanDefinitionNames") != null
                    && com.onurkat.reclazz.util.Reflect.findMethod(parent.getClass(), "containsBeanDefinition", String.class) == null)
                parent = parent.getClass().getMethod("getBeanFactory").invoke(parent);
            return parent;
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return null;
        }
    }

    private static Object call(Object target, String method) throws ReflectiveOperationException {
        return target.getClass().getMethod(method).invoke(target);
    }
}
