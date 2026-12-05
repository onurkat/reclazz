/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import static com.onurkat.reclazz.spring.xml.XmlAliasPublication.call;
import static com.onurkat.reclazz.spring.xml.XmlAliasPublication.require;
import com.onurkat.reclazz.util.Reflect;
import com.onurkat.reclazz.platform.XmlBeanLifecycle;
import java.lang.reflect.*;
import java.util.*;

/** Builds a consumer repair list before publishing an alias in a captured owner. */
final class XmlAliasRepairs {
    private final Object context, factory, before, after;
    private final String alias, previous, target;
    private final Map<String, XmlBeanRecreator.Replacement> replacements = new LinkedHashMap<>();
    private final Map<Site, Write> writes = new LinkedHashMap<>();
    private final List<Write> attempted = new ArrayList<>();
    private final Map<String, ConverterDependencySnapshot> dependencies = new LinkedHashMap<>();
    private final Set<String> injectionMetadata = new LinkedHashSet<>();
    private boolean recreating;
    private final XmlBeanLifecycle lifecycle;

    private record Site(String bean, Member member) { }
    private record Write(String bean, Member member, Object holder, Object oldValue, Object newValue) {
        void set(Object value) throws ReflectiveOperationException {
            if (member instanceof Field field) field.set(holder, value);
            else ((Method)member).invoke(holder, value);
        }
    }

    XmlAliasRepairs(Object context, Object factory, String alias, String previous, String target, XmlBeanLifecycle lifecycle) throws Exception {
        this.lifecycle = lifecycle;
        this.context = context;
        this.factory = factory;
        this.alias = alias;
        this.previous = previous;
        this.target = target;
        before = singletonTarget(previous);
        after = singletonTarget(target);
        if (alias != null) {
            require(before == call(factory, "getBean", alias), "alias no longer resolves to its previous target");
            require(!((Map<?,?>)Reflect.readField(factory, "aliasMap")).containsValue(alias),
                    "another alias chains through the edited alias");
        }
    }

    private Object singletonTarget(String name) throws Exception {
        require(Boolean.TRUE.equals(call(factory, "containsBeanDefinition", name)), "target has no local definition");
        Object value = call(factory, "getSingleton", name);
        require(value != null && !Boolean.TRUE.equals(call(factory, "isFactoryBean", name)), "target is not an established singleton");
        return value;
    }

    void inspect() throws Exception {
        XmlAliasReferences.inspectRepairs(factory, alias, this);
        if (!replacements.isEmpty()) XmlBeanRecreator.preflight(factory, List.copyOf(replacements.values()));

    }

    /**
     * SAP Commerce beans that change another bean once, at startup (a list, a map, a configurable
     * populator's map). Pointing one at a new bean now would leave the changed bean as it is.
     */
    private static final Set<String> STARTUP_MODIFICATIONS = Set.of(SapPopulatorDirectives.MODIFY, SapListMergeDirectives.TYPE,
            "de.hybris.platform.spring.config.MapMergeDirective",
            "de.hybris.platform.converters.config.ConfigurablePopulatorModification");

    private Object holder(String bean) throws Exception {
        Object definition = call(factory, "getMergedBeanDefinition", bean);
        require(Boolean.TRUE.equals(call(definition, "isSingleton")), "non-singleton consumer " + bean);
        // An SAP Commerce list directive changed its target list at startup; changing the directive
        // now would leave that list as it is, unlike a restart.
        String declared = SpringReflection.getBeanClassName(definition);
        ClassLoader loader = (ClassLoader) factory.getClass().getMethod("getBeanClassLoader").invoke(factory);
        if (declared != null) try {
            for (Class<?> c = Class.forName(declared, false, loader); c != null; c = c.getSuperclass())
                require(!STARTUP_MODIFICATIONS.contains(c.getName()),
                        "SAP Commerce directive " + bean + " applied the alias at startup");
        } catch (ClassNotFoundException unavailable) {
            throw new IllegalStateException("consumer class unavailable for " + bean);
        }
        Object instance = call(factory, "getSingleton", bean);
        if (instance != null) {
            Class<?> type = instance.getClass();
            require(!Proxy.isProxyClass(type) && !type.getName().contains("$$")
                    && !Boolean.TRUE.equals(call(factory, "isFactoryBean", bean)), "proxy or factory consumer " + bean);
        }
        return instance;
    }

    void recreate(String bean) throws Exception {
        require(!previous.equals(bean) && !target.equals(bean), "alias target would itself be recreated");
        if (holder(bean) != null && !replacements.containsKey(bean))
            replacements.put(bean, XmlBeanRecreator.forAlias(factory, bean));
    }

    void property(String bean, String property, Object raw) throws Exception {
        Object instance = holder(bean);
        if (instance == null) return;
        var binding = XmlNativePropertyBinding.prepare(factory, instance, property, raw);
        require(binding.convert(after) == after && binding.convert(before) == before,
                "incompatible property " + bean + "." + property);
        add(bean, binding.setter(), instance);
    }

    /**
     * A map, list or set property with the alias among its values. The consumer gets the same
     * collection a restart would build: resolved from its merged definition with the alias
     * entries naming the new target and every other entry unchanged. It is refused unless one
     * field of the consumer still holds exactly what that definition resolves to today, so a
     * collection the bean copied, filtered or changed after injection keeps the restart.
     */
    void collection(String bean, String property, Object raw) throws Exception {
        Object instance = holder(bean);
        if (instance == null) return;
        require(plainEntries(raw), "collection " + bean + "." + property
                + " holds inner beans, expressions or uncreated beans");
        // Before resolving: resolution registers dependent-bean edges that a rollback must undo.
        if (!dependencies.containsKey(bean))
            dependencies.put(bean, new ConverterDependencySnapshot(factory, bean, Set.of(target)));
        Object definition = call(factory, "getMergedBeanDefinition", bean);
        var binding = XmlNativePropertyBinding.prepare(factory, instance, property, raw);
        Object current = binding.convert(SpringReflection.resolveValue(factory, bean, definition, property, raw));
        Object next = binding.convert(SpringReflection.resolveValue(factory, bean, definition, property, retargeted(raw)));
        Field held = null;
        for (Class<?> type = instance.getClass(); type != null && type != Object.class; type = type.getSuperclass())
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || !field.getType().isInstance(current)) continue;
                if (field.trySetAccessible() && sameEntries(field.get(instance), current)) {
                    require(held == null, "more than one field of " + bean + " holds " + property);
                    held = field;
                }
            }
        require(held != null, "collection " + bean + "." + property + " no longer matches its definition");
        // Restore with the separate copy resolved now: a setter that refills the held collection
        // in place would otherwise be handed the very collection it is about to clear.
        writes.putIfAbsent(new Site(bean, binding.setter()), new Write(bean, binding.setter(), instance, current, next));
    }

    /** Only bean references to created singletons and literal values: resolving them creates nothing. */
    private boolean plainEntries(Object raw) throws Exception {
        Collection<?> values = raw instanceof Map<?, ?> map ? map.values() : (Collection<?>) raw;
        List<Object> all = new ArrayList<>(values);
        if (raw instanceof Map<?, ?> map) all.addAll(map.keySet());
        for (Object value : all) {
            String type = value == null ? "" : value.getClass().getName();
            if (type.equals("org.springframework.beans.factory.config.TypedStringValue")) {
                Object text = call(value, "getValue");
                if (text instanceof String s && (s.contains("#{") || s.contains("${"))) return false;
            } else if (type.equals("org.springframework.beans.factory.config.RuntimeBeanReference")) {
                if (Boolean.TRUE.equals(call(value, "isToParent"))) return false;
                String name = (String) call(factory, "canonicalName", (String) call(value, "getBeanName"));
                if (!Boolean.TRUE.equals(call(factory, "containsSingleton", name))
                        || Boolean.TRUE.equals(call(factory, "isFactoryBean", name))) return false;
            } else if (!(value instanceof String)) return false;
        }
        return true;
    }

    /** A copy of the raw collection with each direct reference to the alias naming the new target. */
    private Object retargeted(Object raw) throws Exception {
        ClassLoader spring = raw.getClass().getClassLoader();
        Class<?> referenceType = Class.forName("org.springframework.beans.factory.config.RuntimeBeanReference", false, spring);
        Object replacement = referenceType.getConstructor(String.class).newInstance(target);
        Object copy = raw.getClass().getConstructor().newInstance();
        for (String property : List.of("ElementTypeName", "KeyTypeName", "ValueTypeName")) {
            Method get = Reflect.findMethod(raw.getClass(), "get" + property);
            if (get != null) raw.getClass().getMethod("set" + property, String.class).invoke(copy, get.invoke(raw));
        }
        raw.getClass().getMethod("setMergeEnabled", boolean.class).invoke(copy, call(raw, "isMergeEnabled"));
        if (raw instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked") Map<Object, Object> target = (Map<Object, Object>) copy;
            for (var entry : map.entrySet()) target.put(entry.getKey(), alias(entry.getValue()) ? replacement : entry.getValue());
        } else {
            @SuppressWarnings("unchecked") Collection<Object> target = (Collection<Object>) copy;
            for (Object value : (Collection<?>) raw) target.add(alias(value) ? replacement : value);
        }
        return copy;
    }

    private boolean alias(Object value) throws Exception {
        return value != null && value.getClass().getName().equals("org.springframework.beans.factory.config.RuntimeBeanReference")
                && alias.equals(call(value, "getBeanName"));
    }

    /** Same keys and, by identity, the same values in the same order. */
    private static boolean sameEntries(Object held, Object resolved) {
        if (held instanceof Map<?, ?> a && resolved instanceof Map<?, ?> b) {
            if (a.size() != b.size() || !new ArrayList<>(a.keySet()).equals(new ArrayList<>(b.keySet()))) return false;
            for (var entry : b.entrySet()) if (a.get(entry.getKey()) != entry.getValue()) return false;
            return true;
        }
        if (held instanceof Collection<?> a && resolved instanceof Collection<?> b) {
            if (a.size() != b.size()) return false;
            var left = a.iterator();
            for (Object value : b) if (left.next() != value) return false;
            return true;
        }
        return false;
    }

    private void add(String bean, Member member, Object holder) throws Exception {
        writes.putIfAbsent(new Site(bean, member), new Write(bean, member, holder, before, after));
        if (!dependencies.containsKey(bean))
            dependencies.put(bean, new ConverterDependencySnapshot(factory, bean, Set.of(target)));
    }

    void injection(String bean, AnnotatedElement site, boolean resource) throws Exception {
        Object instance = holder(bean);
        if (instance == null) return;
        if (site instanceof Method method && resource && method.getParameterCount() == 1) {
            require(method.trySetAccessible() && method.getParameterTypes()[0].isInstance(after), "unsupported resource setter");
            add(bean, method, instance);
            return;
        }
        Field field = site instanceof Field f ? f : null;
        Parameter parameter = site instanceof Parameter p ? p : null;
        require(field != null || parameter != null, "unsupported name-sensitive injection on " + bean);
        Class<?> type = field != null ? field.getType() : parameter.getType();
        if (type.getName().equals("org.springframework.beans.factory.ObjectProvider") && !resource) {
            Type generic=field!=null ? field.getGenericType() : parameter.getParameterizedType();
            require(generic instanceof ParameterizedType,"unresolved ObjectProvider element on "+bean);
            Type item=((ParameterizedType)generic).getActualTypeArguments()[0];
            require(item instanceof Class<?>,"unresolved ObjectProvider element on "+bean);
            var probe=new XmlAliasResolution(factory,(Class<?>)item,previous,target,alias);
            probe.checkProvider(factory,site,bean,instance.getClass());
            return;
        }
        require(type.isInstance(before) && type.isInstance(after), "incompatible injection type on " + bean);
        Object current = field == null ? null : read(field, instance);
        if (!resource) {
            var probe = new XmlAliasResolution(factory, type, previous, target, alias);
            Object old = probe.resolve(site, bean, instance.getClass(), false);
            Object next = probe.resolve(site, bean, instance.getClass(), true);
            require(field == null || current == old, "injection value changed on " + bean);
            if (next == old) return;
            require(old == before && next == after, "unsupported dependency change on " + bean);
        }
        injectionMetadata.add(bean);
        if (field != null) {
            require(current == before && !Modifier.isFinal(field.getModifiers()) && !Modifier.isStatic(field.getModifiers()),
                    "immutable or changed field " + bean + "." + field.getName());
            add(bean, field, instance);
        } else recreate(bean);
    }

    void selection(String bean, Member member) throws Exception {
        Object instance = holder(bean);
        require(instance != null, "unavailable injection consumer " + bean);
        if (member instanceof Field field) {
            require(!Modifier.isFinal(field.getModifiers()) && !Modifier.isStatic(field.getModifiers())
                    && read(field, instance) == before, "changed or immutable injection field on " + bean);
        } else {
            Method setter = (Method) member;
            require(!Modifier.isStatic(setter.getModifiers()) && setter.getName().startsWith("set")
                    && setter.getParameterCount() == 1 && setter.getReturnType() == void.class && setter.trySetAccessible(),
                    "unsupported injected method on " + bean);
        }
        injectionMetadata.add(bean);
        add(bean, member, instance);
    }

    private static Object read(Field field, Object instance) throws IllegalAccessException {
        require(field.trySetAccessible(), "unreadable injection field");
        return field.get(instance);
    }

    void apply() throws Exception {
        for (Write write : writes.values()) {
            if (replacements.containsKey(write.bean)) continue;
            attempted.add(write);
            set(write, write.newValue);
            call(factory, "registerDependentBean", target, write.bean);
        }
        resetInjectionMetadata();
        if (!replacements.isEmpty()) {
            recreating = true;
            XmlBeanRecreator.apply(context, factory, List.copyOf(replacements.values()), lifecycle);
        }
    }

    private void set(Write write, Object value) throws Exception {
        var pending = lifecycle.before(context, write.bean, write.holder);
        boolean applied = false;
        try {
            write.set(value);
            applied = true;
        } finally {
            pending.complete(write.holder, applied);
        }
    }

    private void resetInjectionMetadata() throws Exception {
        if (injectionMetadata.isEmpty()) return;
        for (Object processor : (List<?>)call(factory, "getBeanPostProcessors")) {
            String name = processor.getClass().getName();
            if (name.equals("org.springframework.context.annotation.CommonAnnotationBeanPostProcessor") ||
                    name.equals("org.springframework.beans.factory.annotation.AutowiredAnnotationBeanPostProcessor"))
                for (String bean : injectionMetadata) call(processor, "resetBeanDefinition", bean);
        }
    }

    void restore() throws Exception {
        try {
            if (recreating) {
                var reverse = new ArrayList<XmlBeanRecreator.Replacement>();
                for (String name : replacements.keySet()) reverse.add(XmlBeanRecreator.forAlias(factory, name));
                XmlBeanRecreator.apply(context, factory, reverse, lifecycle);
            }
        } finally {
            resetInjectionMetadata();
            for (var dependency : dependencies.values()) dependency.undoResolution();
            Exception first = null;
            for (int i = attempted.size() - 1; i >= 0; i--) {
                Write write = attempted.get(i);
                try { set(write, write.oldValue); }
                catch (Exception failure) {
                    if (first == null) first = failure;
                    else first.addSuppressed(failure);
                }
            }
            if (first != null) throw first;
        }
    }
}
