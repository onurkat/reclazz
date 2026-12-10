/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.platform.ApplicationContextHolder;
import java.util.*;

/**
 * A property edited on a bean that others extend with {@code parent=} (an abstract template or a
 * concrete bean): Spring merged the old value into each child that does not set the property
 * itself when it created it, and a restart merges the new one. Each such child gets the new
 * value through its setter, after the parent's definition is published, and its merged
 * definition is built again from the current raw definitions.
 *
 * <p>Only a value the child takes as it is: a removed property, a collection the child merges
 * with its own, and children whose initialization depends on their values stay a restart.
 */
final class XmlInheritedUpdates {
    private XmlInheritedUpdates() { }

    /** One child to update: in {@code factory}, bean {@code child} takes {@code property} from the parent. */
    record Update(Object factory, String child, String property, Object raw, String parent) { }

    /**
     * Plans the updates for the edited properties of {@code parent}; returns a restart reason
     * when a child cannot take the new value live, else null with the updates in {@code out}.
     */
    static String plan(Object factory, String parent, List<BeanDefinitionDiff.PropertyChange> edits,
                       Set<String> removed, List<Update> out) {
        try {
            Map<String, Object> raw = new LinkedHashMap<>();
            for (var edit : edits) raw.put(edit.propertyName, edit.newRawValue);
            Set<String> properties = new LinkedHashSet<>(raw.keySet());
            properties.addAll(removed);
            String inner = innerExtender(factory, parent);
            if (inner != null) return inner;
            // A collection the parent merges over its own parent's: not resolved here as Spring merges it.
            for (var entry : raw.entrySet())
                if (entry.getValue() != null && mergeEnabled(entry.getValue()))
                    return "'" + entry.getKey() + "' merges with its own parent's elements";
            for (Object other : factories(factory)) {
                for (String name : SpringReflection.getBeanDefinitionNames(other)) {
                    if (other == factory && name.equals(parent)) continue;
                    Object definition = SpringReflection.getBeanDefinition(other, name);
                    if (definition == null || SpringReflection.isAbstract(definition)) continue;
                    for (String property : properties) {
                        Taken taken = taken(other, name, definition, factory, parent, property);
                        if (taken == Taken.NOT) continue;
                        String child = "bean '" + name + "' extends it with parent= and inherits '" + property + "'";
                        if (removed.contains(property)) return child + ", which this save removes";
                        if (taken == Taken.MERGED) return child + " merged with its own elements";
                        if (other != factory && raw.get(property) != null && String.valueOf(raw.get(property)).contains("${"))
                            return child + " in another context, which resolves ${...} placeholders itself";
                        String refusal = refusal(other, name, property);
                        if (refusal != null) return child + ", and " + refusal;
                        out.add(new Update(other, name, property, raw.get(property), parent));
                    }
                }
            }
            return null;
        } catch (Exception | LinkageError unreadable) {
            return "bean inheritance could not be inspected: " + SpringReflection.rootCause(unreadable);
        }
    }

    /** Applies the planned updates of one save; failures are returned as restart reasons by child. */
    static int apply(List<Update> updates, com.onurkat.reclazz.platform.XmlBeanLifecycle lifecycle, BeanDefinitionDiff diff,
                     java.util.function.Consumer<String> success) {
        int applied = 0;
        Set<String> refreshed = new HashSet<>(), done = new HashSet<>();
        for (Update update : updates) {
            String label = update.child() + "." + update.property();
            // Two edited parents up one chain plan the same child: it gets what its merged
            // definition now says, once.
            if (!done.add(System.identityHashCode(update.factory()) + "/" + label)) continue;
            try {
                if (refreshed.add(System.identityHashCode(update.factory()) + "/" + update.child()))
                    refresh(update.factory(), update.child());
                Object instance = SpringReflection.getExistingSingleton(update.factory(), update.child());
                // A child not created yet is created later from the merged definition just rebuilt.
                if (instance == null) { applied++; continue; }
                Object merged = update.factory().getClass().getMethod("getMergedBeanDefinition", String.class)
                        .invoke(update.factory(), update.child());
                Object context = contextOf(update.factory());
                var pending = context == null ? null : lifecycle.before(context, update.child(), instance);
                boolean ok = false;
                try {
                    // The value Spring merges from the published definitions, as a restart merges it
                    // (collections a parent merges with its own parent's included).
                    Object pvs = merged.getClass().getMethod("getPropertyValues").invoke(merged);
                    Object pv = pvs.getClass().getMethod("getPropertyValue", String.class).invoke(pvs, update.property());
                    if (pv == null) throw new IllegalStateException("the merged definition no longer sets it");
                    Object raw = SpringReflection.getPropertyValue(pv);
                    var binding = XmlNativePropertyBinding.prepare(update.factory(), instance, update.property(), raw);
                    Object resolved = SpringReflection.resolveValue(update.factory(), update.child(), merged, update.property(), raw);
                    binding.setter().invoke(instance, binding.convert(resolved));
                    ok = true;
                } finally {
                    if (pending != null) pending.complete(SpringReflection.getExistingSingleton(update.factory(), update.child()), ok);
                }
                applied++;
                success.accept("Spring property updated: " + label + " (inherited from " + update.parent() + ")");
            } catch (Exception | LinkageError failure) {
                diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(label,
                        "inherited from " + update.parent() + ", not updated: " + SpringReflection.rootCause(failure)));
            }
        }
        return applied;
    }

    private enum Taken { NOT, PLAIN, MERGED }

    /** How the chain from {@code start} takes {@code property} from {@code target}. */
    private static Taken taken(Object startFactory, String startName, Object startDefinition,
                               Object targetFactory, String target, String property) throws Exception {
        boolean merged = false;
        Object at = startFactory, definition = startDefinition;
        String current = startName;
        for (int depth = 0; definition != null && depth < 32; depth++) {
            for (Object pv : SpringReflection.getPropertyValueArray(SpringReflection.getPropertyValues(definition))) {
                if (!property.equals(SpringReflection.getPropertyName(pv))) continue;
                Object value = SpringReflection.getPropertyValue(pv);
                if (value != null && mergeEnabled(value)) merged = true;
                else return Taken.NOT;
            }
            String parent = SpringReflection.getParentName(definition);
            if (parent == null) return Taken.NOT;
            Object found = null;
            String canonical = parent;
            for (Object f = parent.equals(current) ? outer(at) : at; f != null && found == null; f = outer(f)) {
                canonical = (String) f.getClass().getMethod("canonicalName", String.class).invoke(f, parent);
                if (Boolean.TRUE.equals(f.getClass().getMethod("containsBeanDefinition", String.class).invoke(f, canonical))) found = f;
            }
            if (found == null) return Taken.NOT;
            if (found == targetFactory && canonical.equals(target)) return merged ? Taken.MERGED : Taken.PLAIN;
            at = found;
            current = canonical;
            definition = SpringReflection.getBeanDefinition(found, canonical);
        }
        return Taken.NOT;
    }

    /** Why a child cannot take a new value through its setter, or null. */
    private static String refusal(Object factory, String name, String property) throws Exception {
        Object definition = SpringReflection.getBeanDefinition(factory, name);
        Object merged = XmlBeanRecreator.merged(factory, name, definition);
        String scope = SpringReflection.getScope(merged);
        if (scope != null && !scope.isEmpty() && !"singleton".equals(scope)) return "is scope=" + scope;
        if (nonempty(SpringReflection.getInitMethodName(merged))) return "has an init-method";
        if (nonempty(SpringReflection.getFactoryBeanName(merged)) || nonempty(SpringReflection.getFactoryMethodName(merged)))
            return "is made by a factory";
        Object instance = SpringReflection.getExistingSingleton(factory, name);
        String className = SpringReflection.getBeanClassName(merged);
        ClassLoader loader = (ClassLoader) factory.getClass().getMethod("getBeanClassLoader").invoke(factory);
        Class<?> declared = className == null ? null : Class.forName(className, false, loader);
        if (declared == null) return "its class is unknown";
        if (instance != null && instance.getClass() != declared) return "is a proxy or a replaced instance";
        ClassLoader spring = factory.getClass().getClassLoader();
        for (String marker : new String[]{"org.springframework.beans.factory.config.BeanPostProcessor",
                "org.springframework.beans.factory.config.BeanFactoryPostProcessor", "org.springframework.beans.factory.FactoryBean",
                "org.springframework.beans.factory.InitializingBean", "org.springframework.beans.factory.DisposableBean"}) {
            // SAP Commerce's AbstractService derives its tenant from currentTenant only.
            if (marker.endsWith("InitializingBean") && XmlLifecyclePropertyGuard.idempotentInitialization(declared)
                    && !property.equals("currentTenant")) continue;
            if (Class.forName(marker, false, spring).isAssignableFrom(declared))
                return "implements " + marker.substring(marker.lastIndexOf('.') + 1);
        }
        if (instance != null && SapFieldSetRefresher.isMapping(instance)) return "is an OCC field-set mapping";
        String annotated = XmlLifecyclePropertyGuard.annotatedLifecycle(declared);
        if (annotated != null) return "has " + annotated;
        return null;
    }

    /**
     * A bean nested in another's property, constructor argument or collection that extends
     * {@code name} with parent=, in this factory or one below it; null when none. Nested beans
     * are created from their parent once, with their holder, and cannot be updated here.
     */
    static String innerExtender(Object factory, String name) {
        try {
            for (Object other : factories(factory))
                for (String holder : SpringReflection.getBeanDefinitionNames(other)) {
                    Object definition = SpringReflection.getBeanDefinition(other, holder);
                    for (Object value : SpringXmlReloader.definitionValues(definition))
                        if (nestedExtends(value, name, 0)) return "a bean nested in '" + holder + "' extends it with parent=";
                }
            return null;
        } catch (RuntimeException unreadable) {
            return "nested beans could not be inspected: " + SpringReflection.rootCause(unreadable);
        }
    }

    private static boolean nestedExtends(Object value, String name, int depth) {
        if (value == null || depth > 32) return false;
        String type = value.getClass().getName();
        Object definition = null;
        try {
            if (type.equals("org.springframework.beans.factory.config.BeanDefinitionHolder"))
                definition = value.getClass().getMethod("getBeanDefinition").invoke(value);
            else if (hasMethod(value, "getParentName") && hasMethod(value, "getPropertyValues")) definition = value;
        } catch (ReflectiveOperationException unreadable) {
            return true;
        }
        if (definition != null) {
            if (name.equals(SpringReflection.getParentName(definition))) return true;
            for (Object nested : SpringXmlReloader.definitionValues(definition)) if (nestedExtends(nested, name, depth + 1)) return true;
            return false;
        }
        if (value instanceof Map<?, ?> map) {
            for (var entry : map.entrySet()) if (nestedExtends(entry.getKey(), name, depth + 1) || nestedExtends(entry.getValue(), name, depth + 1)) return true;
        } else if (value instanceof Collection<?> items) {
            for (Object item : items) if (nestedExtends(item, name, depth + 1)) return true;
        }
        return false;
    }

    private static boolean hasMethod(Object value, String method) {
        try { value.getClass().getMethod(method); return true; } catch (NoSuchMethodException absent) { return false; }
    }

    /** Marks the child's merged definition and its parents' stale, so Spring merges the current ones. */
    private static void refresh(Object factory, String name) throws Exception {
        var clear = com.onurkat.reclazz.util.Reflect.findMethod(factory.getClass(), "clearMergedBeanDefinition", String.class);
        if (clear == null) throw new IllegalStateException("merged definition cache unavailable");
        clear.invoke(factory, name);
        XmlBeanRecreator.refreshParents(factory, name, SpringReflection.getBeanDefinition(factory, name));
    }

    static List<Object> factories(Object factory) {
        List<Object> out = new ArrayList<>();
        out.add(factory);
        for (Object context : ApplicationContextHolder.getAllContexts()) {
            Object other = SpringReflection.getBeanFactory(context);
            if (other == null || out.contains(other)) continue;
            for (Object f = outer(other); f != null; f = outer(f))
                if (f == factory) { out.add(other); break; }
        }
        return out;
    }

    private static Object contextOf(Object factory) {
        for (Object context : ApplicationContextHolder.getAllContexts())
            if (SpringReflection.getBeanFactory(context) == factory) return context;
        return null;
    }

    private static Object outer(Object factory) {
        try {
            Object parent = factory.getClass().getMethod("getParentBeanFactory").invoke(factory);
            if (parent != null && com.onurkat.reclazz.util.Reflect.findMethod(parent.getClass(), "containsBeanDefinition", String.class) == null
                    && com.onurkat.reclazz.util.Reflect.findMethod(parent.getClass(), "getBeanFactory") != null)
                parent = parent.getClass().getMethod("getBeanFactory").invoke(parent);
            return parent;
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return null;
        }
    }

    private static boolean mergeEnabled(Object value) {
        try {
            return Boolean.TRUE.equals(value.getClass().getMethod("isMergeEnabled").invoke(value));
        } catch (ReflectiveOperationException absent) {
            return false;
        }
    }

    private static boolean nonempty(String value) { return value != null && !value.isEmpty(); }
}
