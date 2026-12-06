/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring.xml;

import java.util.LinkedHashMap;
import java.util.Map;

import java.util.ArrayList;
import java.util.List;

/**
 * Classification result produced by {@link XmlSafetyClassifier} when diffing
 * a newly parsed *-spring.xml against the live bean factory.
 *
 * Outcomes per bean (including native recreation of selected definitions):
 * <ul>
 *   <li>{@link NewBean}, absent in the live factory, safe to register + instantiate</li>
 *   <li>{@link PropertyChange}, exists live, only {@code <property>} value differs,
 *       apply in place via reflection setter (no destroy / recreate, autowired
 *       consumers keep the same instance and see the new value on next call)</li>
 *   <li>{@link UnsafeChange}, requires a server restart (class changed, init-method,
 *       BeanPostProcessor, constructor-arg change, etc.)</li>
 * </ul>
 *
 * Bean removals are detected from resource ownership and remain report-only.
 */
final class BeanDefinitionDiff {

    final List<SapConverterLists.Edit> converterEdits = new ArrayList<>();
    final java.util.Map<String,Object> removals = new java.util.LinkedHashMap<>();
    /** {@code removed}: this file no longer declares it; target is what remains declared elsewhere, or null. */
    record AliasChange(String previous, String target, boolean removed) {
        AliasChange(String previous, String target) { this(previous, target, false); }
    }
    final java.util.Map<String, AliasChange> aliases = new java.util.LinkedHashMap<>();
    final java.util.Map<String, XmlLazyPolicy.Edit> lazyPolicies = new java.util.LinkedHashMap<>();
    final java.util.Map<String,XmlSelectionPolicy.Edit> selections = new java.util.LinkedHashMap<>();
    final List<NewBean> added = new ArrayList<>();
    final List<PropertyChange> propertyChanges = new ArrayList<>();
    final List<UnsafeChange> unsafe = new ArrayList<>();
    final List<XmlBeanRecreator.Replacement> recreated = new ArrayList<>();
    /** Removals refused for an injection in a class whose Java save is not compiled yet: retried when it is. */
    final Map<String, Class<?>> heldRemovals = new LinkedHashMap<>();
    /** Every bean this save adds, including those registered early for a reference to them. */
    final java.util.Set<String> addedNames = new java.util.HashSet<>();
    /** Beans that extend an edited bean with parent= and take an edited property from it. */
    final List<XmlInheritedUpdates.Update> inheritedUpdates = new ArrayList<>();
    final List<XmlDefinitionTransaction.Edit> definitionEdits = new ArrayList<>();
    final List<SapPopulatorDirectives.Edit> directiveEdits = new ArrayList<>();

    boolean hasChanges() {
        return !converterEdits.isEmpty() || !added.isEmpty() || !propertyChanges.isEmpty() || !unsafe.isEmpty() || !recreated.isEmpty() || !directiveEdits.isEmpty() || !definitionEdits.isEmpty();
    }

    static final class NewBean {
        final String beanName;
        final Object newBeanDefinition;

        NewBean(String beanName, Object newBeanDefinition) {
            this.beanName = beanName;
            this.newBeanDefinition = newBeanDefinition;
        }
    }

    static final class PropertyChange {
        final String beanName;
        final String propertyName;
        /** Raw (unresolved) value, may be a {@code TypedStringValue}, {@code RuntimeBeanReference}, etc. */
        final Object newRawValue;
        /** Needed by {@code BeanDefinitionValueResolver} to resolve the raw value in context. */
        final Object newBeanDefinition;

        PropertyChange(String beanName, String propertyName, Object newRawValue, Object newBeanDefinition) {
            this.beanName = beanName;
            this.propertyName = propertyName;
            this.newRawValue = newRawValue;
            this.newBeanDefinition = newBeanDefinition;
        }
    }

    static final class UnsafeChange {
        final String beanName;
        final String reason;

        UnsafeChange(String beanName, String reason) {
            this.beanName = beanName;
            this.reason = reason;
        }
    }
}
