/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.transform;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A reloaded web application defines the same class names again in a new
 * loader. Here the new definition of demo/web/Shape extends another parent;
 * the super call target must come from the new loader's bytes, not from what
 * the old loader answered first.
 */
class SuperCallTargetLoaderTest {

    private static byte[] type(String name, String superName, boolean declaresM) {
        ClassWriter w = new ClassWriter(0);
        w.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, superName, null);
        if (declaresM) w.visitMethod(Opcodes.ACC_PUBLIC, "m", "()V", null, null).visitEnd();
        w.visitEnd();
        return w.toByteArray();
    }

    /** Serves class files as resources only, the way SuperCallTarget reads them. */
    private static ClassLoader serving(Map<String, byte[]> classes) {
        return new ClassLoader(null) {
            @Override public InputStream getResourceAsStream(String name) {
                byte[] bytes = classes.get(name);
                return bytes == null ? null : new ByteArrayInputStream(bytes);
            }
        };
    }

    @Test
    void eachLoaderAnswersFromItsOwnDefinition() {
        ClassLoader before = serving(Map.of(
                "demo/web/Shape.class", type("demo/web/Shape", "demo/web/ParentOne", false),
                "demo/web/ParentOne.class", type("demo/web/ParentOne", "java/lang/Object", true)));
        ClassLoader after = serving(Map.of(
                "demo/web/Shape.class", type("demo/web/Shape", "demo/web/ParentTwo", false),
                "demo/web/ParentTwo.class", type("demo/web/ParentTwo", "java/lang/Object", true)));
        assertEquals("demo/web/ParentOne", SuperCallTarget.declaringClass(before, "demo/web/Shape", "m", "()V"));
        assertEquals("demo/web/ParentTwo", SuperCallTarget.declaringClass(after, "demo/web/Shape", "m", "()V"));
    }
}
