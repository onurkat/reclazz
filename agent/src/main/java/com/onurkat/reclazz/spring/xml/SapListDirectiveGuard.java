/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring.xml;

import java.util.List;

/** SDK list directives mutate other beans at initialization; setters cannot replay them safely. */
final class SapListDirectiveGuard {
    private SapListDirectiveGuard() { }

    static final java.util.Set<String> OTHER_DIRECTIVES = java.util.Set.of("de.hybris.platform.spring.config.MapMergeDirective",
            "de.hybris.platform.converters.config.ConfigurablePopulatorModification");

    static boolean classify(Object factory, String name, Object previous, Object candidate,
                            BeanDefinitionDiff diff) {
        return classify(factory, null, name, previous, candidate, diff);
    }

    static boolean classify(Object factory, Object parsed, String name, Object previous, Object candidate,
                            BeanDefinitionDiff diff) {
        if (previous == null) return false; // New directives retain their existing initialization path.
        try {
            Class<?> type = (Class<?>) factory.getClass().getMethod("getType", String.class, boolean.class)
                    .invoke(factory, name, false);
            boolean directive = false;
            // A configurable populator whose map modifications filled at startup: a new map from
            // its definition would drop what they added.
            Class<?> modifiable = type == null ? null : load("de.hybris.platform.converters.ModifiableConfigurablePopulator", type.getClassLoader());
            if (modifiable != null && modifiable.isAssignableFrom(type) && modified(factory, name)) {
                if (!unchanged(factory, parsed, name, previous, candidate))
                    diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(name, "configurable populator edit requires restart; "
                            + "a configurablePopulatorModification changed it at startup"));
                return true;
            }
            for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                // These change another bean once, at startup (a map, a configurable populator's
                // map); a setter on the directive itself would leave that bean as it is.
                if (OTHER_DIRECTIVES.contains(c.getName())) {
                    // Compared as the classifier compares an unchanged definition: placeholders, aliases
                    // and values Spring converted when the bean was created read as unchanged.
                    if (!unchanged(factory, parsed, name, previous, candidate))
                        diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(name, "SAP Commerce directive edit requires restart; the bean it "
                                + "changed at startup was not refreshed"));
                    return true;
                }
            }
            for (; type != null; type = type.getSuperclass()) {
                String className = type.getName();
                if (className.equals("de.hybris.platform.converters.impl.ModifyPopulatorList")
                        || className.equals("de.hybris.platform.spring.config.ListMergeDirective")) {
                    directive = true;
                    break;
                }
            }
            if (!directive) return false;
            if (!normalized(previous).equals(normalized(candidate))
                    && SapPopulatorDirectives.supported(factory, name, previous, candidate)) {
                // Applied after this save's new beans exist, so a new populator can be the add.
                diff.directiveEdits.add(new SapPopulatorDirectives.Edit(name, candidate));
                return true;
            }
            if (!normalized(previous).equals(normalized(candidate))) {
                String reason="SAP list directive edit requires restart; effective target lists were not refreshed";
                Object live=SpringReflection.getExistingSingleton(factory,name);
                if (live != null && (SapListMergeDirectives.TYPE.equals(live.getClass().getName())
                        || SapPopulatorDirectives.MODIFY.equals(live.getClass().getName()))) {
                    String sharedRefusal = SapSharedDirectives.refusal(factory, name, previous, live);
                    if (sharedRefusal != null) {
                        diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(name, sharedRefusal));
                        return true;
                    }
                    try {
                        String other=SapListMergeDirectives.sharedDirective(factory,name,previous,live);
                        if(other!=null)reason+="; shared target with directive "+other;
                    }catch(Exception unverifiable){/* Preserve the conservative restart fallback. */}
                }
                diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(name,reason));
            }
            return true;
        } catch (ReflectiveOperationException failure) {
            diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(name,
                    "cannot verify XML bean type/definition: " + SpringReflection.rootCause(failure)));
            return true;
        }
    }

    private static Class<?> load(String name, ClassLoader loader) {
        try { return Class.forName(name, false, loader); }
        catch (ClassNotFoundException | LinkageError absent) { return null; }
    }

    /** Whether a ConfigurablePopulatorModification in any visible context names this bean as its target. */
    private static boolean modified(Object factory, String name) throws ReflectiveOperationException {
        var factories = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Object, Boolean>());
        factories.add(factory);
        for (Object context : com.onurkat.reclazz.platform.ApplicationContextHolder.getAllContexts()) {
            Object other = SpringReflection.getBeanFactory(context);
            if (other != null) factories.add(other);
        }
        String modification = "de.hybris.platform.converters.config.ConfigurablePopulatorModification";
        for (Object other : factories)
            for (String bean : SpringReflection.getBeanDefinitionNames(other)) {
                Object definition;
                try { definition = other.getClass().getMethod("getMergedBeanDefinition", String.class).invoke(other, bean); }
                catch (ReflectiveOperationException unreadable) { continue; }
                String className = SpringReflection.getBeanClassName(definition);
                Class<?> declared = className == null ? null : load(className, (ClassLoader) other.getClass().getMethod("getBeanClassLoader").invoke(other));
                boolean isModification = false;
                for (Class<?> c = declared; c != null; c = c.getSuperclass()) if (c.getName().equals(modification)) isModification = true;
                if (!isModification) continue;
                for (Object pv : SpringReflection.getPropertyValueArray(SpringReflection.getPropertyValues(definition))) {
                    if (!"target".equals(SpringReflection.getPropertyName(pv))) continue;
                    Object value = SpringReflection.getPropertyValue(pv);
                    // An unreadable target counts as this one.
                    if (value == null || !value.getClass().getName().equals("org.springframework.beans.factory.config.RuntimeBeanReference")) return true;
                    String target = (String) value.getClass().getMethod("getBeanName").invoke(value);
                    if (name.equals(other.getClass().getMethod("canonicalName", String.class).invoke(other, target))) return true;
                }
            }
        return false;
    }

    private static boolean unchanged(Object factory, Object parsed, String name, Object previous, Object candidate) {
        try {
            // The live definition holds placeholder values resolved at startup; resolve a copy of the saved one too.
            Object resolved = candidate.getClass().getMethod("cloneBeanDefinition").invoke(candidate);
            XmlBeanRecreator.resolvePlaceholders(factory, resolved);
            var comparator = new XmlRawValueComparator(candidate.getClass().getClassLoader());
            for (Object saved : List.of(candidate, resolved)) {
                if (parsed != null && XmlSafetyClassifier.unchangedUnsupported(factory, parsed, name, previous, saved)) return true;
                if (comparator.semantic(previous).equals(comparator.semantic(saved))) return true;
            }
            return false;
        } catch (Exception | LinkageError unverifiable) {
            return false;
        }
    }

    private static Object normalized(Object definition) throws ReflectiveOperationException {
        Object copy = definition.getClass().getMethod("cloneBeanDefinition").invoke(definition);
        // Spring can resolve the original class name to Class during startup.
        copy.getClass().getMethod("setBeanClassName", String.class)
                .invoke(copy, SpringReflection.getBeanClassName(definition));
        return copy;
    }
}
