/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import static com.onurkat.reclazz.spring.xml.XmlAliasPublication.call;
import static com.onurkat.reclazz.spring.xml.XmlAliasPublication.require;
import com.onurkat.reclazz.ui.StatusReporter;
import com.onurkat.reclazz.util.Reflect;
import java.util.*;

/** Removes only unused, file-owned singleton definitions across the observed owner set. */
final class XmlBeanRemoval {
    private XmlBeanRemoval() { }
    private record Entry(SpringXmlReloader.OwnerChange owner, Object definition) { }

    static void apply(List<SpringXmlReloader.OwnerChange> owners, int captured, List<Object> contexts) {
        var names = new TreeSet<String>();
        owners.forEach(owner -> names.addAll(owner.diff.removals.keySet()));
        for (String name : names) {
            var entries = new ArrayList<Entry>();
            var removed = new ArrayList<Entry>();
            try {
                require(captured == owners.size(), "one or more owners could not parse this save");
                Set<Object> inspected = Collections.newSetFromMap(new IdentityHashMap<>());
                for (var owner : owners) {
                    owner.activate();
                    Object definition = owner.diff.removals.get(name);
                    require(owner.observed && definition != null, "removal ownership differs across contexts");
                    Entry entry = new Entry(owner, definition);
                    eligibleShape(entry, name);
                    for (Object related : XmlAliasPublication.hierarchy(owner.factory, contexts)) {
                        if (!inspected.add(related)) continue;
                        boolean visible = XmlAliasPublication.ancestors(related).contains(owner.factory);
                        if (!visible) {
                            require(!Boolean.TRUE.equals(call(related, "containsLocalBean", name)), "parent name would become visible");
                            continue;
                        }
                        references(related, name);
                    }
                    references(owner.temporary, name);
                    requireUnused(entry, name);
                    entries.add(entry);
                }
                for (Entry entry : entries) {
                    entry.owner.activate();
                    fenced(entry.owner.factory, () -> {
                        requireUnused(entry, name);
                        removed.add(entry);
                        call(entry.owner.factory, "removeBeanDefinition", name);
                        require(!Boolean.TRUE.equals(call(entry.owner.factory, "containsBeanDefinition", name)),
                                "definition remained registered");
                    });
                }
                owners.forEach(o -> o.applied++);
                StatusReporter.info("Spring XML removed unused singleton definition '" + name + "'");
            } catch (Exception | LinkageError failure) {
                String reason = SpringReflection.rootCause(failure);
                for (int i = removed.size()-1; i >= 0; i--) {
                    Entry entry = removed.get(i);
                    try {
                        entry.owner.activate();
                        fenced(entry.owner.factory, () -> {
                            Object current = SpringReflection.getBeanDefinition(entry.owner.factory, name);
                            if (current != entry.definition) {
                                require(current == null, "another definition now owns the name");
                                SpringReflection.registerBeanDefinition(entry.owner.factory, name, entry.definition);
                            }
                        });
                    } catch (Exception | LinkageError rollback) {
                        reason += "; restoration failed: " + SpringReflection.rootCause(rollback);
                    }
                }
                for (var owner : owners)
                    owner.diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(name, "bean removed from XML; " + reason + ", restart required"));
            }
        }
    }

    private static void references(Object factory, String name) throws Exception {
        require(((String[])call(factory, "getAliases", name)).length == 0, "name has aliases");
        for (String other : (String[])call(factory, "getBeanDefinitionNames")) {
            Object raw = call(factory, "getBeanDefinition", other);
            require(!name.equals(call(raw, "getParentName")), "parent of " + other);
        }
        XmlAliasReferences.checkRemoval(factory, name);
    }

    private static void eligibleShape(Entry entry, String name) throws Exception {
        Object factory = entry.owner.factory;
        Object definition = call(factory, "getMergedBeanDefinition", name);
        require(Boolean.TRUE.equals(call(definition, "isSingleton")), "scope is not singleton");
        require(!Boolean.TRUE.equals(call(definition, "isAbstract")) && Integer.valueOf(0).equals(call(definition, "getRole"))
                && !Boolean.TRUE.equals(call(definition, "isSynthetic")), "framework or template definition");
        require(call(definition, "getFactoryBeanName") == null && call(definition, "getFactoryMethodName") == null
                && call(definition, "getInstanceSupplier") == null, "custom construction");
        require(SpringReflection.getInitMethodName(definition) == null && SpringReflection.getDestroyMethodName(definition) == null,
                "lifecycle method");
        ClassLoader loader = (ClassLoader)call(factory, "getBeanClassLoader");
        Class<?> type = Class.forName(Objects.requireNonNull(SpringReflection.getBeanClassName(definition)), false, loader);
        for (String role : List.of("org.springframework.beans.factory.FactoryBean", "org.springframework.beans.factory.config.BeanPostProcessor",
                "org.springframework.beans.factory.config.BeanFactoryPostProcessor", "org.springframework.context.Lifecycle",
                "org.springframework.context.ApplicationListener", "org.springframework.beans.factory.InitializingBean",
                "org.springframework.beans.factory.DisposableBean", "java.lang.AutoCloseable")) {
            require(!Class.forName(role, false, loader).isAssignableFrom(type), "infrastructure or lifecycle role");
        }
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass())
            for (var method : c.getDeclaredMethods()) for (var annotation : method.getDeclaredAnnotations())
                require(!Set.of("javax.annotation.PostConstruct", "javax.annotation.PreDestroy", "jakarta.annotation.PostConstruct",
                        "jakarta.annotation.PreDestroy").contains(annotation.annotationType().getName()), "lifecycle annotation");
    }

    private static void requireUnused(Entry entry, String name) throws Exception {
        Object factory = entry.owner.factory;
        require(SpringReflection.getBeanDefinition(factory, name) == entry.definition, "definition changed during the save");
        require(!Boolean.TRUE.equals(call(factory, "containsSingleton", name)) && !Boolean.TRUE.equals(call(factory, "isCurrentlyInCreation", name))
                && !XmlDefinitionTransaction.created(factory, name), "bean has been created or is being created");
        require(((String[])call(factory, "getDependentBeans", name)).length == 0
                && ((String[])call(factory, "getAliases", name)).length == 0, "bean has dependents or aliases");
    }

    private static void fenced(Object factory, XmlDefinitionTransaction.Action operation) throws Exception {
        Object definitions = Reflect.readField(factory, "mergedBeanDefinitions");
        require(definitions instanceof Map<?, ?>, "native creation-admission monitor unavailable");
        Object lock = Reflect.readField(factory, "singletonLock");
        require(lock instanceof java.util.concurrent.locks.Lock ||
                (Reflect.findField(factory.getClass(), "singletonLock") == null &&
                 call(factory, "getSingletonMutex") == Reflect.readField(factory, "singletonObjects")),
                "unverified singleton creation lock");
        XmlDefinitionTransaction.locked(factory, () -> {
            // markBeanAsCreated admits a first lookup under this monitor before it obtains a singleton.
            synchronized (definitions) { operation.run(); }
        });
    }
}
