/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring.xml;

/** Ordinary property updates cannot replay initialization or infrastructure registration. */
final class XmlLifecyclePropertyGuard {
    private XmlLifecyclePropertyGuard() { }

    private static final java.util.Set<String> LIFECYCLE_ANNOTATIONS = java.util.Set.of(
            "javax.annotation.PostConstruct", "jakarta.annotation.PostConstruct",
            "javax.annotation.PreDestroy", "jakarta.annotation.PreDestroy");
    /** Callbacks whose effect does not depend on the values a property edit changes. */
    private static final java.util.Set<String> NEUTRAL_CALLBACKS = java.util.Set.of(
            "de.hybris.platform.converters.impl.AbstractPopulatingConverter.removePopulatorsDuplicates");

    /** "@PostConstruct" or "@PreDestroy" when the class chain declares one, else null. */
    static String annotatedLifecycle(Class<?> type) {
        // SAP Commerce directives have their own guard, which names what they changed at startup.
        for (Class<?> c = type; c != null; c = c.getSuperclass())
            if (SapListDirectiveGuard.OTHER_DIRECTIVES.contains(c.getName()) || c.getName().equals(SapPopulatorDirectives.MODIFY)
                    || c.getName().equals(SapListMergeDirectives.TYPE)) return null;
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass())
            for (java.lang.reflect.Method method : c.getDeclaredMethods())
                for (var annotation : method.getDeclaredAnnotations()) {
                    String name = annotation.annotationType().getName();
                    if (LIFECYCLE_ANNOTATIONS.contains(name) && !NEUTRAL_CALLBACKS.contains(c.getName() + "." + method.getName()))
                        return "@" + annotation.annotationType().getSimpleName();
                }
        return null;
    }

    /**
     * Owners of an afterPropertiesSet that only derives state from injected values and
     * does not need to run again when a property changes. SAP Commerce's AbstractService
     * copies currentTenant into tenant, nothing else; its AbstractConverter, the base of every
     * converter, only checks that targetClass is set or createTarget is overridden.
     */
    private static final java.util.Set<String> IDEMPOTENT_INITIALIZERS = java.util.Set.of(
            "de.hybris.platform.servicelayer.internal.service.AbstractService",
            "de.hybris.platform.converters.impl.AbstractConverter");

    /** True when the most-derived afterPropertiesSet of {@code type} is declared by a known owner. */
    static boolean idempotentInitialization(Class<?> type) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            for (java.lang.reflect.Method method : current.getDeclaredMethods()) {
                if (method.getName().equals("afterPropertiesSet") && method.getParameterCount() == 0
                        && !method.isBridge() && !method.isSynthetic()
                        && !java.lang.reflect.Modifier.isStatic(method.getModifiers()))
                    return IDEMPOTENT_INITIALIZERS.contains(current.getName());
            }
        }
        return false;
    }

    static boolean classify(Object factory, Object parsedFactory, String name, Object previous,
                            Object candidate, BeanDefinitionDiff diff) {
        return classify(factory, parsedFactory, name, previous, candidate, diff, null, null);
    }

    static boolean classify(Object factory, Object parsedFactory, String name, Object previous,
                            Object candidate, BeanDefinitionDiff diff, SapXmlEventListeners.Admission admission, java.nio.file.Path xml) {
        try {
            Object instance = previous == null ? null : factory.getClass()
                    .getMethod("getSingleton", String.class).invoke(factory, name);
            // Never getBean/getType: even a type query can create or query a factory product.
            // A JDK proxy may hide the target's lifecycle interface, so retain the declared
            // merged type check even when an actual singleton is already available.
            Object definitions = previous == null ? parsedFactory : factory;
            Object merged = definitions.getClass().getMethod("getMergedBeanDefinition", String.class)
                    .invoke(definitions, name);
            Class<?> declared;
            if ((Boolean) merged.getClass().getMethod("hasBeanClass").invoke(merged)) {
                // Native metadata can hold a Class from a different loader than the
                // factory's default. Re-resolving its name would lose that identity.
                declared = (Class<?>) merged.getClass().getMethod("getBeanClass").invoke(merged);
            } else {
                String className = (String) merged.getClass().getMethod("getBeanClassName").invoke(merged);
                ClassLoader applicationLoader = (ClassLoader) factory.getClass().getMethod("getBeanClassLoader").invoke(factory);
                if (className == null) throw new IllegalArgumentException("bean class unavailable");
                declared = Class.forName(className, false, applicationLoader);
            }
            // Spring can live in a parent which cannot see application types. Resolve each
            // marker from the factory's Spring loader, not the watcher TCCL or agent loader.
            ClassLoader springLoader = factory.getClass().getClassLoader();
            String reason = null;
            boolean ordinaryNewInitialization = false;
            Class<?> initializing = Class.forName("org.springframework.beans.factory.InitializingBean", false, springLoader);
            String initMethod = SpringReflection.getInitMethodName(candidate);
            if (previous == null && admission == null && (initializing.isAssignableFrom(declared) || (initMethod != null && !initMethod.isEmpty()))) {
                // Native getBean initializes an ordinary new singleton. Infrastructure
                // and disposal roles still need a dedicated registration policy.
                for (String marker : new String[]{"org.springframework.beans.factory.config.BeanPostProcessor",
                        "org.springframework.beans.factory.config.BeanFactoryPostProcessor",
                        "org.springframework.beans.factory.FactoryBean", "org.springframework.context.SmartLifecycle",
                        "org.springframework.beans.factory.DisposableBean", "org.springframework.context.ApplicationListener"}) {
                    if (Class.forName(marker, false, springLoader).isAssignableFrom(declared)) {
                        reason = marker.substring(marker.lastIndexOf('.') + 1); break;
                    }
                }
                ordinaryNewInitialization = reason == null;
            }
            for (String marker : new String[]{"org.springframework.beans.factory.config.BeanPostProcessor",
                    "org.springframework.beans.factory.config.BeanFactoryPostProcessor",
                    "org.springframework.beans.factory.InitializingBean", "org.springframework.beans.factory.DisposableBean"}) {
                if (reason != null) break;
                if (marker.equals("org.springframework.beans.factory.InitializingBean") && ordinaryNewInitialization) continue;
                if (marker.equals("org.springframework.beans.factory.InitializingBean") && previous == null
                        && admission != null && admission.factory() == factory
                        && admission.definition() == candidate && admission.type() == declared) continue;
                if (marker.equals("org.springframework.beans.factory.InitializingBean") && previous != null
                        && idempotentInitialization(declared)
                        && (instance == null || !initializing.isInstance(instance) || idempotentInitialization(instance.getClass()))) continue;
                Class<?> contract = Class.forName(marker, false, springLoader);
                if (contract.isAssignableFrom(declared) || (instance != null && contract.isInstance(instance))) {
                    reason = marker.substring(marker.lastIndexOf('.') + 1);
                    break;
                }
            }
            // An annotated startup callback derives state from the injected values as
            // afterPropertiesSet does; a setter alone would leave that state as it was.
            if (reason == null) reason = annotatedLifecycle(declared);
            if (reason == null && instance != null) reason = annotatedLifecycle(instance.getClass());
            if (reason == null) return false;
            if (!XmlSafetyClassifier.unchangedUnsupported(factory, parsedFactory, name, previous, candidate)
                    && (xml == null || !XmlScannedInfrastructure.unchanged(factory, parsedFactory, name, previous, candidate, xml)))
                diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(name,
                        (reason.startsWith("@") ? "has a " + reason + " method" : "implements " + reason)
                                + "; lifecycle/infrastructure state was not refreshed, "
                                + "restart required, bean and definition were not updated"));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(name,
                    "cannot verify XML lifecycle type safety; restart required, bean and definition were not updated: "
                            + SpringReflection.rootCause(unavailable)));
        }
        return true;
    }
}
