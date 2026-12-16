/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring.xml;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Walks every bean definition in a freshly-parsed XML and decides whether each
 * change can be applied live or whether it requires a server restart.
 *
 * Existing constructor/factory/lifecycle definitions first go through
 * {@link XmlBeanRecreator}. Rules for the remaining legacy property/addition path:
 * <ul>
 *   <li>{@code abstract="true"}, non-singleton scope, {@code factory-bean},
 *       {@code destroy-method}, {@code DisposableBean}, {@code BeanPostProcessor} →
 *       <b>unsafe for new or changed declarations</b>; a proven unchanged
 *       standard definition is a no-op</li>
 *   <li>New ordinary singleton initialization uses native creation; existing
 *       lifecycle properties retain their guards/recreation path.</li>
 *   <li>Bean not present in live factory → <b>NEW</b> (safe to add if shape OK)</li>
 *   <li>Bean exists, but {@code class}, {@code parent}, {@code scope}, or
 *       constructor-args differ → <b>unsafe</b> (would need destroy+recreate)</li>
 *   <li>Existing ordinary {@code depends-on}, {@code primary}, {@code autowire},
 *       or {@code autowire-candidate} changes → <b>unsafe</b> before property mutation</li>
 *   <li>Otherwise, per-property diff of {@code <property>} values, emit
 *       one {@link BeanDefinitionDiff.PropertyChange} per changed property</li>
 * </ul>
 *
 * Stateless: uses {@link SpringReflection} for all factory / BD access so the
 * agent stays free of a compile-time Spring dependency.
 */
final class XmlSafetyClassifier {

    private XmlSafetyClassifier() {}

    static void classify(Object liveFactory, Object tempFactory, Path xmlPath, BeanDefinitionDiff out) {
        classify(liveFactory, tempFactory, xmlPath, out, java.util.Map.of());
    }

    static void classify(Object liveFactory, Object tempFactory, Path xmlPath, BeanDefinitionDiff out,
                         Map<Object, Object[]> rawProperties) {
        classify(liveFactory, tempFactory, xmlPath, out, rawProperties, Map.of());
    }

    static void classify(Object liveFactory, Object tempFactory, Path xmlPath, BeanDefinitionDiff out,
                         Map<Object, Object[]> rawProperties, Map<String, SapXmlEventListeners.Admission> listeners) {
        String[] newNames = SpringReflection.getBeanDefinitionNames(tempFactory);
        Set<String> newNameSet = new HashSet<>();

        for (String beanName : newNames) {
            newNameSet.add(beanName);
            Object newBd = SpringReflection.getBeanDefinition(tempFactory, beanName);
            if (newBd == null) continue;

            Object existing = SpringReflection.getBeanDefinition(liveFactory, beanName);
            if (listeners.containsKey(beanName) && XmlBeanRecreator.changesClass(existing, newBd)) {
                out.removals.put(beanName, existing);
                continue;
            }
            if (SapConverterLists.classify(liveFactory, tempFactory, beanName, existing, newBd, out)) continue;
            if (XmlDefinitionTransaction.classifyColdPolicy(liveFactory,tempFactory,beanName,existing,newBd,xmlPath,out)) continue;
            if (XmlDefinitionTransaction.classifyPrototype(liveFactory,tempFactory,beanName,existing,newBd,xmlPath,out)) continue;
            if (existing == null && SpringReflection.isAbstract(newBd)) {
                // A new template is registered; nothing is created from it.
                String reason = isNonEmpty(SpringReflection.getDestroyMethodName(newBd)) ? "new abstract template with a destroy-method"
                        : isNonEmpty(SpringReflection.getFactoryBeanName(newBd)) || isNonEmpty(SpringReflection.getFactoryMethodName(newBd))
                        ? "new abstract template with factory construction" : null;
                if (reason == null) {
                    String extender = extenderOfNewName(liveFactory, beanName);
                    if (extender != null) reason = "bean '" + extender + "' extends this name with parent= and was merged over another definition of it";
                }
                if (reason != null) out.unsafe.add(new BeanDefinitionDiff.UnsafeChange(beanName, reason + "; restart required"));
                else out.added.add(new BeanDefinitionDiff.NewBean(beanName, newBd));
                continue;
            }
            if (existing != null && SpringReflection.isAbstract(existing) && SpringReflection.isAbstract(newBd)) {
                classifyTemplate(liveFactory, tempFactory, beanName, existing, newBd, out, rawProperties);
                continue;
            }
            String shapeReason = unsafeShapeReason(newBd, existing == null);
            boolean recreation = existing != null && XmlBeanRecreator.handles(existing, newBd);
            if (shapeReason != null && unchangedUnsupported(liveFactory, tempFactory, beanName, existing, newBd)) continue;
            if (existing != null && (shapeReason == null || recreation) && XmlFactoryBeanPropertyGuard.warm(liveFactory, beanName)
                    && XmlFactoryBeanPropertyGuard.classify(liveFactory, tempFactory, beanName, existing, newBd, xmlPath, out)) continue;
            if (shapeReason == null && !recreation) {
                if (XmlLifecyclePropertyGuard.classify(liveFactory, tempFactory, beanName, existing, newBd, out, listeners.get(beanName), xmlPath)) continue;
                if (XmlFactoryBeanPropertyGuard.classify(liveFactory, beanName, existing, newBd, out)) continue;
            }
            if (SapListDirectiveGuard.classify(liveFactory, tempFactory, beanName, existing, newBd, out)) continue;
            if (XmlCollectionMergeGuard.classify(beanName, existing, newBd, out)) continue;
            if (recreation) {
                try {
                    var replacement = XmlBeanRecreator.prepare(liveFactory, tempFactory, beanName, existing, newBd, xmlPath);
                    if (replacement != null) out.recreated.add(replacement);
                } catch (Exception failure) {
                    out.unsafe.add(new BeanDefinitionDiff.UnsafeChange(beanName, SpringReflection.rootCause(failure)));
                }
                continue;
            }

            if (shapeReason == null && XmlSelectionPolicy.classify(beanName, existing, newBd, xmlPath, out)) continue;
            if (shapeReason == null && XmlLazyPolicy.classify(beanName, existing, newBd, xmlPath, out)) continue;
            if (XmlDefinitionMetadataGuard.classify(beanName, existing, newBd, out)) continue;
            if (XmlLookupMethodGuard.classify(beanName, existing, newBd, out)) continue;

            if (XmlBeanRecreator.changesClass(existing,newBd)) {
                try {
                    out.recreated.add(XmlBeanRecreator.prepare(liveFactory,tempFactory,beanName,existing,newBd,xmlPath));
                } catch (Exception failure) {
                    out.unsafe.add(new BeanDefinitionDiff.UnsafeChange(beanName,
                            "class attribute changed; " + SpringReflection.rootCause(failure)));
                }
                continue;
            }

            if (shapeReason != null) {
                out.unsafe.add(new BeanDefinitionDiff.UnsafeChange(beanName, shapeReason));
                continue;
            }

            boolean exists = SpringReflection.containsBeanDefinition(liveFactory, beanName);
            if (!exists) {
                String extender = extenderOfNewName(liveFactory, beanName);
                if (extender != null) {
                    out.unsafe.add(new BeanDefinitionDiff.UnsafeChange(beanName, "bean '" + extender + "' extends this name with parent= "
                            + "and was merged over another definition of it; restart required"));
                    continue;
                }
                out.added.add(new BeanDefinitionDiff.NewBean(beanName, newBd));
                continue;
            }

            Object liveBd = SpringReflection.getBeanDefinition(liveFactory, beanName);
            String diffReason = unsafeDiffReason(liveBd, newBd);
            if (diffReason != null) {
                out.unsafe.add(new BeanDefinitionDiff.UnsafeChange(beanName, diffReason));
                continue;
            }

            int collected = out.propertyChanges.size();
            if (collectPropertyChanges(liveFactory, beanName, liveBd, newBd, out, rawProperties)) {
                // A restart builds the bean without the removed property; so does creating it again
                // from the saved definition. The setter edits collected for it are part of that.
                try {
                    var replacement = XmlBeanRecreator.prepare(liveFactory, tempFactory, beanName, liveBd, newBd, xmlPath);
                    out.propertyChanges.subList(collected, out.propertyChanges.size()).clear();
                    if (replacement != null) out.recreated.add(replacement);
                } catch (Exception | LinkageError refused) {
                    out.unsafe.add(new BeanDefinitionDiff.UnsafeChange(beanName,
                            "<property> removed, and the bean cannot be created again live ("
                                    + SpringReflection.rootCause(refused) + "); it keeps the old value until restart"));
                }
            }
        }

        detectRemovals(liveFactory, xmlPath, newNameSet, out);
    }

    /** Only proven standard declaration equality suppresses an existing shape warning. */
    static boolean unchangedUnsupported(Object liveFactory, Object parsedFactory, String name,
                                                 Object previous, Object candidate) {
        if (previous == null) return false;
        Set<String> standard = Set.of("org.springframework.beans.factory.support.GenericBeanDefinition",
                "org.springframework.beans.factory.support.RootBeanDefinition",
                "org.springframework.beans.factory.support.ChildBeanDefinition");
        if (!standard.contains(previous.getClass().getName()) || !standard.contains(candidate.getClass().getName())) return false;
        try {
            // Native definition equality is not a proof of custom construction callback equality.
            if (previous.getClass().getMethod("getInstanceSupplier").invoke(previous) != null
                    || candidate.getClass().getMethod("getInstanceSupplier").invoke(candidate) != null) return false;
            Set<String> liveAliases = new HashSet<>(java.util.Arrays.asList((String[]) liveFactory.getClass()
                    .getMethod("getAliases", String.class).invoke(liveFactory, name)));
            Set<String> parsedAliases = new HashSet<>(java.util.Arrays.asList((String[]) parsedFactory.getClass()
                    .getMethod("getAliases", String.class).invoke(parsedFactory, name)));
            if (!liveAliases.equals(parsedAliases)) return false;
            XmlRawValueComparator comparator = new XmlRawValueComparator(candidate.getClass().getClassLoader());
            Object live = XmlScannedInfrastructure.withoutRuntimeLiteMark(previous, candidate);
            return comparator.verifiedStandardDefinition(live).equals(comparator.verifiedStandardDefinition(candidate));
        } catch (Exception | LinkageError unavailable) {
            // Keep the prior diagnostic/recreation path when equality cannot be verified.
            return false;
        }
    }

    /** Hand possible removals to the owner-aware transaction. A basename match can only produce a diagnostic. */
    private static void detectRemovals(Object liveFactory, Path xmlPath,
                                        Set<String> newNameSet, BeanDefinitionDiff out) {
        String absPath = xmlPath.toAbsolutePath().toString();
        String fileNameMarker = xmlPath.getFileName().toString() + "]";

        for (String liveName : SpringReflection.getBeanDefinitionNames(liveFactory)) {
            if (newNameSet.contains(liveName)) continue;
            Object liveBd = SpringReflection.getBeanDefinition(liveFactory, liveName);
            if (liveBd == null) continue;

            String res = SpringReflection.getResourceDescription(liveBd);
            if (res == null) continue;

            // Spring formats resourceDescription as e.g. "file [<path>]" or
            // "class path resource [<path>]". Match by absolute path (robust
            // against same-named files in different directories) with a
            // filename-suffix fallback for class-path resources whose
            // recorded path isn't absolute.
            if (!res.contains(absPath) && !res.endsWith(fileNameMarker)) continue;

            try {
                if (XmlBeanRecreator.owns(liveBd, xmlPath)) {
                    out.removals.put(liveName, liveBd);
                    continue;
                }
            } catch (Exception unavailable) { /* Keep a diagnostic when exact ownership cannot be established. */ }
            out.unsafe.add(new BeanDefinitionDiff.UnsafeChange(liveName, "bean removed from XML; resource ownership unverified, restart required"));
        }
    }

    /**
     * Reasons that disqualify a bean regardless of the live factory state.
     * Applied to both new beans and existing ones, if a user starts setting
     * an init-method on an existing bean, that counts as an unsafe change.
     */
    private static String unsafeShapeReason(Object bd, boolean added) {
        if (SpringReflection.isAbstract(bd)) {
            return "abstract bean (template, nothing to instantiate)";
        }
        String scope = SpringReflection.getScope(bd);
        if (scope != null && !scope.isEmpty() && !"singleton".equals(scope)) {
            return "scope=" + scope + " (only singleton beans are reloadable)";
        }
        if (!added && isNonEmpty(SpringReflection.getInitMethodName(bd))) {
            return "has init-method (side effects cannot be rolled back)";
        }
        if (isNonEmpty(SpringReflection.getDestroyMethodName(bd))) {
            return "has destroy-method";
        }
        if (isNonEmpty(SpringReflection.getFactoryBeanName(bd))
                || isNonEmpty(SpringReflection.getFactoryMethodName(bd))) {
            return "factory-bean / factory-method construction";
        }
        // A new bean has no state to keep: Spring resolves its constructor arguments on getBean
        // exactly as at startup. Editing the arguments of an existing bean is decided elsewhere.
        if (!added && SpringReflection.hasConstructorArgs(bd)) {
            return "has constructor-arg (not reloadable, restart to apply)";
        }
        return null;
    }

    /**
     * Reasons that disqualify a change where the bean already exists in the
     * live factory. These would require destroy + recreate, which is exactly
     * what this reloader is designed to avoid.
     */
    private static String unsafeDiffReason(Object liveBd, Object newBd) {
        if (liveBd == null) return null;

        if (!nullSafeEquals(SpringReflection.getBeanClassName(liveBd),
                            SpringReflection.getBeanClassName(newBd))) {
            return "class attribute changed";
        }
        if (!nullSafeEquals(SpringReflection.getParentName(liveBd),
                            SpringReflection.getParentName(newBd))) {
            return "parent changed";
        }
        if (!nullSafeEquals(normalizeScope(SpringReflection.getScope(liveBd)),
                            normalizeScope(SpringReflection.getScope(newBd)))) {
            return "scope changed";
        }
        // Conservatively reject any constructor-arg. Comparing resolved
        // arg values accurately is expensive and mistakes produce broken
        // beans; users can restart instead.
        if (SpringReflection.hasConstructorArgs(newBd) || SpringReflection.hasConstructorArgs(liveBd)) {
            return "constructor-arg present (not reloadable, restart to apply)";
        }
        return null;
    }

    /**
     * An abstract template: nothing is created from it, but the beans that extend it took its
     * values at startup. A save that only edits or adds its property values updates them;
     * anything else about it, or a removed property, asks for a restart.
     */
    private static void classifyTemplate(Object liveFactory, Object tempFactory, String beanName, Object existing, Object newBd,
                                         BeanDefinitionDiff out, Map<Object, Object[]> rawProperties) {
        if (unchangedUnsupported(liveFactory, tempFactory, beanName, existing, newBd)) return;
        String reason = null;
        try {
            // Everything but the property values must verifiably be what it was.
            Set<String> standard = Set.of("org.springframework.beans.factory.support.GenericBeanDefinition",
                    "org.springframework.beans.factory.support.RootBeanDefinition",
                    "org.springframework.beans.factory.support.ChildBeanDefinition");
            if (!standard.contains(existing.getClass().getName()) || !standard.contains(newBd.getClass().getName())
                    || existing.getClass().getMethod("getInstanceSupplier").invoke(existing) != null
                    || newBd.getClass().getMethod("getInstanceSupplier").invoke(newBd) != null)
                reason = "abstract bean (template) with custom construction";
            else {
                Object probe = existing.getClass().getMethod("cloneBeanDefinition").invoke(existing);
                Class<?> mutable = Class.forName("org.springframework.beans.MutablePropertyValues", false, newBd.getClass().getClassLoader());
                probe.getClass().getMethod("setPropertyValues", mutable).invoke(probe, newBd.getClass().getMethod("getPropertyValues").invoke(newBd));
                XmlRawValueComparator comparator = new XmlRawValueComparator(newBd.getClass().getClassLoader());
                Object live = XmlScannedInfrastructure.withoutRuntimeLiteMark(probe, newBd);
                if (!comparator.verifiedStandardDefinition(live).equals(comparator.verifiedStandardDefinition(newBd)))
                    reason = "abstract bean (template): only its property values can change live";
            }
        } catch (Exception | LinkageError unverified) {
            reason = "abstract bean (template) could not be verified: " + SpringReflection.rootCause(unverified);
        }
        int before = out.propertyChanges.size(), unsafe = out.unsafe.size(), inherited = out.inheritedUpdates.size();
        if (reason == null && collectPropertyChanges(liveFactory, beanName, existing, newBd, out, rawProperties))
            reason = "abstract bean (template): a removed property changes what the beans extending it are created from";
        // Not provably unchanged, yet no edit found: what changed cannot be applied.
        if (reason == null && out.propertyChanges.size() == before && out.unsafe.size() == unsafe)
            reason = "abstract bean (template): the change could not be identified";
        if (reason != null) {
            out.propertyChanges.subList(before, out.propertyChanges.size()).clear();
            out.inheritedUpdates.subList(inherited, out.inheritedUpdates.size()).clear();
            out.unsafe.add(new BeanDefinitionDiff.UnsafeChange(beanName, reason + "; restart required"));
        }
    }

    /** Collects setter edits; true when a property was removed, which a setter cannot undo. */
    private static boolean collectPropertyChanges(Object liveFactory, String beanName, Object liveBd, Object newBd,
                                                BeanDefinitionDiff out, Map<Object, Object[]> rawProperties) {
        Object[] newPvs = SpringReflection.getPropertyValueArray(SpringReflection.getPropertyValues(newBd));
        Object[] livePvs = rawProperties.get(liveBd);
        if (livePvs == null) livePvs = SpringReflection.getPropertyValueArray(SpringReflection.getPropertyValues(liveBd));

        Map<String, Object> liveByName = new HashMap<>();
        Set<String> postProcessed = new HashSet<>();
        boolean overrides = propertyOverrides(liveFactory);
        for (Object pv : livePvs) {
            Object value = SpringReflection.getPropertyValue(pv);
            // XML gives a property a TypedStringValue, a reference or a managed collection; a plain
            // String was put there by a post-processor at startup (PropertyOverrideConfigurer), which
            // a restart applies again over whatever the XML says.
            if (overrides && value instanceof String) { postProcessed.add(SpringReflection.getPropertyName(pv)); continue; }
            liveByName.put(SpringReflection.getPropertyName(pv), value);
        }

        Set<String> newNames = new HashSet<>();
        java.util.List<BeanDefinitionDiff.PropertyChange> pending = new java.util.ArrayList<>();
        try {
            ClassLoader applicationLoader = (ClassLoader) liveFactory.getClass().getMethod("getBeanClassLoader").invoke(liveFactory);
            XmlRawValueComparator comparator = new XmlRawValueComparator(newBd.getClass().getClassLoader());
            for (Object pv : newPvs) {
                String name = SpringReflection.getPropertyName(pv);
                newNames.add(name);
                if (postProcessed.contains(name)) continue;
                Object newRaw = SpringReflection.getPropertyValue(pv);
                Object liveRaw = liveByName.get(name);
                if (!comparator.same(liveRaw, newRaw, applicationLoader))
                    pending.add(new BeanDefinitionDiff.PropertyChange(beanName, name, newRaw, newBd));
            }
            // Removing a resource-owning composition must not partially mutate its owner.
            for (var entry : liveByName.entrySet()) if (!newNames.contains(entry.getKey()))
                comparator.same(entry.getValue(), null, applicationLoader);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            out.unsafe.add(new BeanDefinitionDiff.UnsafeChange(beanName,
                    "cannot safely compare/apply raw property values; restart required, bean and definition were not updated: "
                            + SpringReflection.rootCause(failure)));
            return false;
        }
        // A bean that extends this one with parent= and does not set the property itself got the
        // old value at startup and would get the new one at a restart; it is not updated here.
        if (!pending.isEmpty() || !newNames.containsAll(liveByName.keySet())) {
            java.util.Set<String> changed = new java.util.LinkedHashSet<>();
            for (var change : pending) changed.add(change.propertyName);
            for (String name : liveByName.keySet()) if (!newNames.contains(name)) changed.add(name);
            java.util.Set<String> removed = new java.util.LinkedHashSet<>(liveByName.keySet());
            removed.removeAll(newNames);
            java.util.List<XmlInheritedUpdates.Update> updates = new java.util.ArrayList<>();
            String inheritor = XmlInheritedUpdates.plan(liveFactory, beanName, pending, removed, updates);
            if (inheritor != null) {
                out.unsafe.add(new BeanDefinitionDiff.UnsafeChange(beanName, inheritor
                        + "; restart required, bean and definition were not updated"));
                return false;
            }
            out.inheritedUpdates.addAll(updates);
        }
        out.propertyChanges.addAll(pending);
        // A removed property cannot be applied by a setter: do not guess the bean's default.
        return !newNames.containsAll(liveByName.keySet());
    }

    /**
     * Whether a PropertyOverrideConfigurer (as {@code <context:property-override>} declares) is in
     * this factory: it sets plain String property values on definitions at startup, over the XML.
     */
    static boolean propertyOverrides(Object factory) {
        try {
            ClassLoader loader = (ClassLoader) factory.getClass().getMethod("getBeanClassLoader").invoke(factory);
            Class<?> configurer = Class.forName("org.springframework.beans.factory.config.PropertyOverrideConfigurer", false, factory.getClass().getClassLoader());
            for (String name : SpringReflection.getBeanDefinitionNames(factory)) {
                String type = SpringReflection.getBeanClassName(SpringReflection.getBeanDefinition(factory, name));
                if (type != null && configurer.isAssignableFrom(Class.forName(type, false, loader))) return true;
            }
            return false;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unknown) {
            return false;
        }
    }

    private static boolean isNonEmpty(String s) {
        return s != null && !s.isEmpty();
    }

    private static String normalizeScope(String scope) {
        return (scope == null || scope.isEmpty()) ? "singleton" : scope;
    }

    private static boolean nullSafeEquals(Object a, Object b) {
        return a == null ? b == null : a.equals(b);
    }


    /**
     * A bean, in this factory or one whose parent it is, that names {@code name} as its parent and
     * was merged over a definition of that name from a parent factory. After a restart it is
     * merged over the bean this save adds.
     */
    static String extenderOfNewName(Object factory, String name) {
        try {
            java.util.List<Object> factories = new java.util.ArrayList<>();
            factories.add(factory);
            for (Object context : com.onurkat.reclazz.platform.ApplicationContextHolder.getAllContexts()) {
                Object other = SpringReflection.getBeanFactory(context);
                if (other == null || other == factory) continue;
                for (Object f = other; f != null; f = parentOf(f))
                    if (f == factory) { factories.add(other); break; }
            }
            String inner = XmlInheritedUpdates.innerExtender(factory, name);
            if (inner != null) return inner;
            for (Object f : factories)
                for (String candidate : SpringReflection.getBeanDefinitionNames(f)) {
                    Object definition = SpringReflection.getBeanDefinition(f, candidate);
                    if (definition != null && name.equals(SpringReflection.getParentName(definition))) return candidate;
                }
            return null;
        } catch (RuntimeException unreadable) {
            return "(unreadable: " + SpringReflection.rootCause(unreadable) + ")";
        }
    }

    private static Object parentOf(Object factory) {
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
}
