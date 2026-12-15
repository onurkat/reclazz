/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.transform;

import java.lang.annotation.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.springframework.context.annotation.*;
import static org.junit.jupiter.api.Assertions.*;

class ConditionSnapshotTest {
    @Retention(RetentionPolicy.RUNTIME)
    @interface Options { String value() default "default"; }

    @Retention(RetentionPolicy.RUNTIME)
    @Conditional({})
    @interface Decision {}

    @Decision
    @Retention(RetentionPolicy.RUNTIME)
    @Repeatable(Switches.class)
    @interface Switch {
        Options options() default @Options;
        String[] names() default {};
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Decision
    @interface Switches { Switch[] value(); }

    private static AnnotationNode tag(Class<? extends Annotation> annotation, Object... pairs) {
        var node = new AnnotationNode(Type.getDescriptor(annotation));
        if (pairs.length != 0) node.values = List.of(pairs);
        return node;
    }

    private static ClassNode config(AnnotationNode... conditions) {
        var cls = new ClassNode();
        cls.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "app/Config", null, "java/lang/Object", null);
        cls.visitAnnotation(Type.getDescriptor(Configuration.class), true).visitEnd();
        cls.visibleAnnotations.addAll(List.of(conditions));
        return cls;
    }

    private static ConditionSnapshot snapshot(ClassNode node) {
        return ConditionSnapshot.from(ConditionSnapshotTest.class.getClassLoader(), node);
    }

    private static List<String> changes(AnnotationNode before, AnnotationNode after) {
        return snapshot(config(before)).changes("app.Config", snapshot(config(after)));
    }

    @Test void composedAnnotationIncludesNestedValuesAndDefaults() {
        var omitted = tag(Switch.class);
        var explicit = tag(Switch.class, "options", tag(Options.class, "value", "default"), "names", List.of());
        assertEquals(List.of(), changes(omitted, explicit));
        var reordered = tag(Switch.class, "names", List.of(), "options", tag(Options.class, "value", "default"));
        assertEquals(List.of(), changes(explicit, reordered));
        var changed = tag(Switch.class, "options", tag(Options.class, "value", "other"));
        assertEquals(List.of("@Switch changed on app.Config: restart to apply"), changes(explicit, changed));
    }

    @Test void repeatableContainerAndSingleAnnotationDenoteTheSameCondition() {
        var first = tag(Switch.class, "names", List.of("a,b", "c"));
        var second = tag(Switch.class, "names", List.of("a", "b,c"));
        assertEquals(List.of(), changes(first, tag(Switches.class, "value", List.of(first))));
        assertEquals(List.of("@Switch changed on app.Config: restart to apply"),
                changes(tag(Switches.class, "value", List.of(first)), tag(Switches.class, "value", List.of(first, second))));
        assertFalse(changes(first, second).isEmpty());
    }

    @Test void directConditionClassArrayAndUnrelatedMetadataAreDistinct() {
        assertFalse(changes(tag(Conditional.class, "value", List.of(Type.getType("Lapp/First;"))),
                tag(Conditional.class, "value", List.of(Type.getType("Lapp/Other;")))).isEmpty());
        assertTrue(changes(tag(Deprecated.class), tag(Deprecated.class, "since", "17")).isEmpty());
        assertNull(snapshot(new ClassNode()));
    }

    @Test void onlyTheSurvivingOverloadGetsTheReason() {
        var before = config();
        var after = config();
        for (var owner : List.of(before, after)) {
            for (String desc : List.of("()Ljava/lang/Object;", "(I)Ljava/lang/Object;")) {
                var m = owner.visitMethod(Opcodes.ACC_PUBLIC,"item",desc,null,null);
                m.visitAnnotation(Type.getDescriptor(Bean.class), true).visitEnd();
                if (owner==before && desc.startsWith("(I")) m.visitAnnotation(Type.getDescriptor(Switch.class),true).visitEnd();
                m.visitEnd();
            }
        }
        assertEquals(List.of("@Switch changed on app.Config#item(I)Ljava/lang/Object;: restart to apply"),
                snapshot(before).changes("app.Config",snapshot(after)));
        after.methods.remove(1);
        assertEquals(List.of(),snapshot(before).changes("app.Config",snapshot(after)));
    }
}
