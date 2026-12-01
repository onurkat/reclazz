/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.transform.CreationBaseline;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Added factories on configurations whose class annotations and supertypes are those parsed at startup. */
class AddedBeanClassShapeTest {
    public interface Callbacks { default void callback() { } }
    public static class Base { @Bean public Object inherited() { return new Object(); } }

    @Configuration @EnableScheduling
    public static class Scheduled implements Callbacks {
        public Object added() { return new Object(); }
        public List<String> names() { return List.of(); }
        public List<? extends CharSequence> wildcard() { return List.of(); }
    }
    @Configuration
    public static class Derived extends Base {
        public Object inherited(int ignored) { return new Object(); }
        public Object fresh() { return new Object(); }
    }
    @Configuration @Lazy
    public static class LazyOwner { public Object added() { return new Object(); } }
    public static class PlainBase { public Object inheritedFactory() { return new Object(); } }
    @Configuration(proxyBeanMethods = false) @Lazy
    public static class LiteLazyOwner extends PlainBase { }
    @Configuration @EnableScheduling
    public static class Unrecorded { public Object added() { return new Object(); } }

    static {
        for (Class<?> type : List.of(Scheduled.class, Derived.class, LazyOwner.class, LiteLazyOwner.class))
            CreationBaseline.defined(type.getClassLoader(), type.getName().replace('.', '/'), original(type));
    }

    @Test void unchangedClassAnnotationsAndInterfacesAcceptTheAddedFactory() {
        var plan = inspect(Scheduled.class, saved(Scheduled.class, null, "added"));
        assertEquals(List.of(), plan.refused());
        assertEquals(List.of("added"), plan.factories().stream().map(AddedBeanAdapter.Factory::name).toList());
    }

    @Test void aChangedClassAnnotationIsNamed() {
        var plan = inspect(Scheduled.class, saved(Scheduled.class,
                node -> node.visibleAnnotations.add(new AnnotationNode("Lorg/springframework/context/annotation/Lazy;")), "added"));
        assertTrue(plan.factories().isEmpty());
        assertTrue(plan.refused().get(0).contains("class-level annotations changed since startup"), plan.refused().toString());
    }

    @Test void aChangedInterfaceListIsNamed() {
        var plan = inspect(Scheduled.class, saved(Scheduled.class, node -> node.interfaces.clear(), "added"));
        assertTrue(plan.refused().get(0).contains("superclass or implemented interfaces changed"), plan.refused().toString());
    }

    @Test void withoutAStartupRecordTheShapeIsRefused() {
        var plan = inspect(Unrecorded.class, saved(Unrecorded.class, null, "added"));
        assertTrue(plan.refused().get(0).contains("were not recorded"), plan.refused().toString());
    }

    @Test void anUnchangedSuperclassIsFineUnlessTheFactoryHidesAnInheritedBean() {
        var plan = inspect(Derived.class, saved(Derived.class, null, "fresh", "inherited"));
        assertEquals(List.of("fresh"), plan.factories().stream().map(AddedBeanAdapter.Factory::name).toList());
        assertEquals(1, plan.refused().size());
        assertTrue(plan.refused().get(0).contains("inherited @Bean"), plan.refused().toString());
    }

    @Test void aClassLevelLazyMakesTheAddedFactoryLazy() {
        var plan = inspect(LazyOwner.class, saved(LazyOwner.class, null, "added"));
        assertTrue(plan.factories().get(0).lazy());
    }

    @Test void concreteParameterizedResultsAreAcceptedAndWildcardsAreNot() {
        var plan = inspect(Scheduled.class, saved(Scheduled.class, null, "names", "wildcard"));
        assertEquals(List.of("names"), plan.factories().stream().map(AddedBeanAdapter.Factory::name).toList());
        assertTrue(plan.refused().get(0).contains("wildcard"), plan.refused().toString());
    }

    @Test void kotlinMetadataIsNotAClassAnnotationChange() {
        var plan = inspect(Scheduled.class, saved(Scheduled.class,
                node -> node.visibleAnnotations.add(new AnnotationNode(AddedBeanAdapter.KOTLIN_METADATA)), "added"));
        assertEquals(List.of(), plan.refused());
    }

    @Test void anInheritedFactoryTakesClassLevelLazyFromTheConcreteOwner() {
        byte[] base = saved(PlainBase.class, null, "inheritedFactory");
        var plan = AddedBeanAdapter.inspect(base, Set.of("inheritedFactory:()Ljava/lang/Object;"), true,
                PlainBase.class, LiteLazyOwner.class, original(LiteLazyOwner.class));
        assertEquals(List.of(), plan.refused());
        assertTrue(plan.factories().get(0).lazy());
        byte[] changedOwner = saved(LiteLazyOwner.class, node -> node.visibleAnnotations.add(
                new AnnotationNode("Lorg/springframework/scheduling/annotation/EnableScheduling;")));
        var refused = AddedBeanAdapter.inspect(base, Set.of("inheritedFactory:()Ljava/lang/Object;"), true,
                PlainBase.class, LiteLazyOwner.class, changedOwner);
        assertTrue(refused.refused().get(0).contains("class-level annotations changed"), refused.refused().toString());
    }

    private static AddedBeanAdapter.Plan inspect(Class<?> live, byte[] bytes) {
        Set<String> added = new HashSet<>();
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        for (MethodNode method : node.methods) added.add(method.name + ":" + method.desc);
        return AddedBeanAdapter.inspect(bytes, added, false, live);
    }

    private static byte[] saved(Class<?> type, java.util.function.Consumer<ClassNode> edit, String... factories) {
        ClassNode node = new ClassNode();
        new ClassReader(original(type)).accept(node, 0);
        Set<String> names = Set.of(factories);
        for (MethodNode method : node.methods) if (names.contains(method.name))
            method.visibleAnnotations = new ArrayList<>(List.of(new AnnotationNode(AddedBeanAdapter.BEAN)));
        if (edit != null) edit.accept(node);
        ClassWriter writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static byte[] original(Class<?> type) {
        try (var stream = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            return Objects.requireNonNull(stream).readAllBytes();
        } catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
    }
}
