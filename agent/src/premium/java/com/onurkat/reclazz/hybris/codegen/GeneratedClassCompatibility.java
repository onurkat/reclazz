/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.hybris.codegen;

import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import java.util.Set;
import java.util.stream.Collectors;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

/** Checks the declarations visible to a compiler. The caller checks consumer resolution separately. */
final class GeneratedClassCompatibility {
    private GeneratedClassCompatibility() { }

    static boolean preservesDeclarations(byte[] previous, byte[] candidate) {
        ClassNode before = declarations(previous);
        ClassNode after = declarations(candidate);
        if (hasUnknownAttributes(before) || hasUnknownAttributes(after)) return false;

        return preservesRemaining(before, after);
    }

    // Called only for a changed source from the verified native DTO inventory. The ordinary
    // additive check above stays strict for its other callers and for every surviving member.
    record RemovedMember(String name, String descriptor) { }

    static Set<RemovedMember> removedMembers(byte[] previous, byte[] candidate) {
        ClassNode before = declarations(previous);
        ClassNode after = declarations(candidate);
        if (hasUnknownAttributes(before) || hasUnknownAttributes(after)
                || !"java/lang/Object".equals(before.superName)
                || !List.of("java/io/Serializable").containsAll(before.interfaces)
                || (before.access & (Opcodes.ACC_INTERFACE | Opcodes.ACC_ENUM | Opcodes.ACC_ABSTRACT)) != 0) return Set.of();
        ClassNode bodies = new ClassNode();
        new ClassReader(previous).accept(bodies, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        Set<String> fields = new HashSet<>();
        Set<String> methods = new HashSet<>();
        Set<RemovedMember> removed = new HashSet<>();
        for (FieldNode f : before.fields) {
            if (after.fields.stream().anyMatch(n -> n.name.equals(f.name))) continue;
            if (f.access != Opcodes.ACC_PRIVATE || f.name.isEmpty()) return Set.of();
            String suffix = Character.toUpperCase(f.name.charAt(0)) + f.name.substring(1);
            var accessors = bodies.methods.stream().filter(m -> m.name.equals("get" + suffix)
                    || m.name.equals("set" + suffix) || m.name.equals("is" + suffix)).toList();
            if (accessors.size() != 2) return Set.of();
            boolean getter = false, setter = false;
            for (var m : accessors) {
                if (after.methods.stream().anyMatch(n -> n.name.equals(m.name))) return Set.of();
                boolean write = m.name.equals("set" + suffix);
                if (m.name.equals("is" + suffix) && !f.desc.equals("Z")) return Set.of();
                if (!directAccessor(bodies.name, f, m, write) || !methods.add(m.name)) return Set.of();
                removed.add(new RemovedMember(m.name, m.desc));
                if (write) setter = true;
                else getter = true;
            }
            if (!getter || !setter) return Set.of();
            fields.add(f.name);
            removed.add(new RemovedMember(f.name, f.desc));
        }
        if (fields.isEmpty()) return Set.of();
        before.fields.removeIf(f -> fields.contains(f.name));
        before.methods.removeIf(m -> methods.contains(m.name));
        if (!preservesRemaining(before, after)) return Set.of();
        return Set.copyOf(removed);
    }

    private static boolean directAccessor(String owner, FieldNode field, MethodNode method, boolean write) {
        String descriptor = write ? "(" + field.desc + ")V" : "()" + field.desc;
        if (method.access != Opcodes.ACC_PUBLIC || !method.desc.equals(descriptor)
                || !method.tryCatchBlocks.isEmpty()) return false;
        AbstractInsnNode[] code = method.instructions.toArray();
        if (code.length != (write ? 4 : 3) || !(code[0] instanceof VarInsnNode self)
                || self.getOpcode() != Opcodes.ALOAD || self.var != 0) return false;
        Type type = Type.getType(field.desc);
        if (write && (!(code[1] instanceof VarInsnNode value) || value.var != 1
                || value.getOpcode() != type.getOpcode(Opcodes.ILOAD))) return false;
        return code[code.length - 2] instanceof FieldInsnNode member
                && member.owner.equals(owner) && member.name.equals(field.name) && member.desc.equals(field.desc)
                && member.getOpcode() == (write ? Opcodes.PUTFIELD : Opcodes.GETFIELD)
                && code[code.length - 1].getOpcode() == (write ? Opcodes.RETURN : type.getOpcode(Opcodes.IRETURN));
    }

    private static boolean preservesRemaining(ClassNode before, ClassNode after) {
        Set<String> fields = before.fields.stream().map(f -> f.name).collect(Collectors.toSet());
        Set<String> methods = before.methods.stream().map(m -> m.name).collect(Collectors.toSet());
        // Retain every old name, including added overloads that could change source resolution.
        after.fields.removeIf(f -> !fields.contains(f.name));
        after.methods.removeIf(m -> !methods.contains(m.name));
        return Arrays.equals(encode(before), encode(after));
    }

    static Set<String> newNames(byte[] previous, byte[] candidate) {
        ClassNode next = declarations(candidate);
        Set<String> names = new java.util.HashSet<>();
        if (previous == null) {
            names.add(next.name.substring(next.name.lastIndexOf('/') + 1));
        } else {
            ClassNode old = declarations(previous);
            Set<String> fields = old.fields.stream().map(f -> f.name).collect(Collectors.toSet());
            Set<String> methods = old.methods.stream().map(m -> m.name).collect(Collectors.toSet());
            next.fields.stream().filter(f -> !fields.contains(f.name)).forEach(f -> names.add(f.name));
            next.methods.stream().filter(m -> !methods.contains(m.name)).forEach(m -> names.add(m.name));
        }
        return names;
    }

    private static ClassNode declarations(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
        node.sourceFile = null;
        node.sourceDebug = null;
        node.fields.sort(Comparator.comparing((FieldNode f) -> f.name).thenComparing(f -> f.desc));
        node.methods.sort(Comparator.comparing((MethodNode m) -> m.name).thenComparing(m -> m.desc));
        return node;
    }

    private static boolean hasUnknownAttributes(ClassNode node) {
        return node.module != null || node.recordComponents != null || node.attrs != null
                || node.methods.stream().anyMatch(m -> m.attrs != null)
                || node.fields.stream().anyMatch(f -> f.attrs != null);
    }

    private static byte[] encode(ClassNode node) {
        ClassWriter writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }
}
