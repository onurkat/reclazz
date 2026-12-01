/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.transform.AdmittedBytes;
import com.onurkat.reclazz.transform.CreationBaseline;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.*;

/**
 * Whether a configuration class still has the declaration Spring parsed at startup.
 *
 * <p>Class-level annotations ({@code @EnableScheduling}, {@code @Import}, {@code @Profile}, ...) and supertypes are
 * evaluated once, while the configuration is parsed. When they are exactly what was parsed, an added {@code @Bean}
 * asks nothing of them: the configuration exists, and the new factory is registered on its own, as after a restart.
 * When they changed, only a new parse gives them meaning, so the factory is refused with that reason.
 */
final class AddedBeanClassShape {
    private static final String BEAN = AddedBeanAdapter.BEAN;
    private AddedBeanClassShape() { }

    /** Null when the saved supertypes and class annotations are those recorded at first definition, else the reason. */
    static String changed(Class<?> live, byte[] saved, boolean annotationsOnly) {
        if (live == null) return "requires direct @Configuration, without inheritance or additional class annotations";
        CreationBaseline.Shape startup = CreationBaseline.startupShape(live);
        if (startup == null)
            return "the class annotations and supertypes Spring parsed at startup were not recorded";
        CreationBaseline.Shape current = CreationBaseline.shape(saved);
        if (!annotationsOnly && !startup.hierarchy().equals(current.hierarchy()))
            return "the superclass or implemented interfaces changed since startup (Spring parses them once)";
        if (!startup.annotations().equals(current.annotations()))
            return "the class-level annotations changed since startup (Spring evaluates them once, while parsing)";
        return null;
    }

    /**
     * Null when the added factory neither overrides nor hides an inherited method, else the reason. An inherited
     * {@code @Bean} of the same name is already a registered definition; an overridden method changes what the
     * startup-enhanced configuration dispatches. Unreloaded library ancestors are read through reflection; a project
     * ancestor also through its current class file, which can declare members reflection cannot show.
     */
    static String overrides(Class<?> live, MethodNode added) {
        Deque<Class<?>> pending = new ArrayDeque<>();
        Set<Class<?>> seen = new HashSet<>();
        for (Class<?> c = live.getSuperclass(); c != null && c != Object.class; c = c.getSuperclass()) pending.add(c);
        pending.addAll(Arrays.asList(live.getInterfaces()));
        while (!pending.isEmpty()) {
            Class<?> ancestor = pending.poll();
            if (!seen.add(ancestor)) continue;
            pending.addAll(Arrays.asList(ancestor.getInterfaces()));
            for (Method method : ancestor.getDeclaredMethods()) {
                if (!method.getName().equals(added.name) || method.isSynthetic()) continue;
                boolean bean = Arrays.stream(method.getDeclaredAnnotations()).anyMatch(a ->
                        a.annotationType().getName().equals("org.springframework.context.annotation.Bean"));
                boolean overridden = !Modifier.isPrivate(method.getModifiers()) && !Modifier.isStatic(method.getModifiers())
                        && org.objectweb.asm.Type.getMethodDescriptor(method).equals(added.desc);
                if (bean || overridden) return reason(ancestor, bean);
            }
            byte[] bytes = SpringConfigurationOwners.fileBytes(ancestor);
            if (bytes == null || !AdmittedBytes.matches(ancestor, bytes)) continue;
            ClassNode node = new ClassNode();
            new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            for (MethodNode method : node.methods) {
                if (!method.name.equals(added.name) || (method.access & Opcodes.ACC_SYNTHETIC) != 0) continue;
                boolean bean = method.visibleAnnotations != null
                        && method.visibleAnnotations.stream().anyMatch(a -> a.desc.equals(BEAN));
                boolean overridden = (method.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC)) == 0
                        && method.desc.equals(added.desc);
                if (bean || overridden) return reason(ancestor, bean);
            }
        }
        return null;
    }

    private static String reason(Class<?> ancestor, boolean bean) {
        return bean ? "it overrides or hides inherited @Bean " + ancestor.getName() + " of the same name"
                : "it overrides inherited " + ancestor.getName() + " method of the same signature";
    }
}
