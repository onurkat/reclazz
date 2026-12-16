/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.transform;

import com.onurkat.reclazz.ui.StatusReporter;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

import java.lang.instrument.ClassFileTransformer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.ProtectionDomain;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.objectweb.asm.Opcodes.*;

/** Keep Spring's cache hits and uncached queries native. Guard only a frozen miss's final put. */
public final class SpringTypeNameCacheTransformer implements ClassFileTransformer {
    static final String FACTORY = "org/springframework/beans/factory/support/DefaultListableBeanFactory";
    static final String CACHE = "com/onurkat/reclazz/bootstrap/SpringTypeNameCache";
    private static final String NATIVE_MAP = "java/util/concurrent/ConcurrentHashMap";
    private static final String MAP = "Ljava/util/Map;";
    private static final String LOOKUP = "(Ljava/lang/Class;ZZ)[Ljava/lang/String;";
    private static final Set<String> FIELDS = Set.of("allBeanNamesByType", "singletonBeanNamesByType");
    // Reviewed instructions, including branch targets, local slots and method descriptors.
    // 5.3.39 calls the native scan with invokespecial; 6.1.14, 6.2.11 and 7.0.10 use invokevirtual.
    private static final Set<String> LOOKUP_BODIES = Set.of(
            "84b70e23dd97e242fddc63dc6ecda8ba532ef5b1bc36150ebc31424281757775",
            "8e511960bac58d985f3ba3807650c32e439dabb4ab9898d8fc80df82f3b11d12");
    private static final String CLEAR_BODY = "68a3626c154b473355c35a0679015b0661a8256c48d138adf15c7f139e370a2c";
    private final AtomicBoolean reported = new AtomicBoolean();

    @Override public byte[] transform(ClassLoader loader, String name, Class<?> redefining,
                                      ProtectionDomain domain, byte[] bytes) {
        if (!FACTORY.equals(name) || redefining != null) return null;
        ClassReader reader = new ClassReader(bytes);
        ClassNode factory = new ClassNode();
        reader.accept(factory, 0);
        MethodNode lookup = method(factory, "getBeanNamesForType", LOOKUP);
        MethodNode clear = method(factory, "clearByTypeCache", "()V");
        if (!FACTORY.equals(factory.name) || !LOOKUP_BODIES.contains(body(lookup)) || !CLEAR_BODY.equals(body(clear))
                || !prepareCacheAllocations(factory)) {
            if (reported.compareAndSet(false, true))
                StatusReporter.info("Spring type-name cache layout is unrecognized; retaining native lookup.");
            return null;
        }

        int generationSlot = lookup.maxLocals;
        lookup.maxLocals += 2;
        boolean cacheRead = false;
        for (AbstractInsnNode instruction : lookup.instructions.toArray()) {
            if (!(instruction instanceof MethodInsnNode call)) continue;
            if (call.owner.equals("java/util/Map") && call.name.equals("get")) cacheRead = true;
            if (cacheRead && call.owner.equals(FACTORY) && call.name.equals("doGetBeanNamesForType")) {
                InsnList capture = new InsnList();
                capture.add(new VarInsnNode(ALOAD, 4)); // Selected native map in both reviewed bodies.
                capture.add(new MethodInsnNode(INVOKESTATIC, CACHE, "generation", "(" + MAP + ")J", false));
                capture.add(new VarInsnNode(LSTORE, generationSlot));
                lookup.instructions.insertBefore(call, capture);
            } else if (call.owner.equals("java/util/Map") && call.name.equals("put")) {
                lookup.instructions.insertBefore(call, new VarInsnNode(LLOAD, generationSlot));
                lookup.instructions.set(call, new MethodInsnNode(INVOKESTATIC, CACHE, "publish",
                        "(" + MAP + "Ljava/lang/Class;[Ljava/lang/String;J)Ljava/lang/Object;", false));
            }
        }
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        factory.accept(writer);
        return writer.toByteArray();
    }

    private static MethodNode method(ClassNode type, String name, String desc) {
        return type.methods.stream().filter(m -> name.equals(m.name) && desc.equals(m.desc)).findFirst().orElse(null);
    }

    // Canonicalize executable instructions independently of constant pool indexes and debug tables.
    private static String body(MethodNode method) {
        if (method == null || !method.tryCatchBlocks.isEmpty() || (method.access & ACC_STATIC) != 0) return "";
        ClassWriter out = new ClassWriter(0);
        out.visit(V17, ACC_PUBLIC, "Profile", null, "java/lang/Object", null);
        MethodVisitor code = out.visitMethod(ACC_PUBLIC, "body", method.desc, null, null);
        code.visitCode();
        for (AbstractInsnNode i : method.instructions) {
            if (!(i instanceof FrameNode) && !(i instanceof LineNumberNode)) i.accept(code);
        }
        code.visitMaxs(0, 0);
        code.visitEnd();
        out.visitEnd();
        method.instructions.resetLabels(); // The profile writer resolved labels at the original offsets.
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(out.toByteArray()));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static boolean prepareCacheAllocations(ClassNode type) {
        Set<String> fields = new HashSet<>();
        for (FieldNode field : type.fields) {
            if (FIELDS.contains(field.name) && MAP.equals(field.desc) &&
                    (field.access & (ACC_PRIVATE | ACC_FINAL | ACC_STATIC)) == (ACC_PRIVATE | ACC_FINAL)) fields.add(field.name);
        }
        if (!fields.equals(FIELDS)) return false;
        int constructors = 0;
        for (MethodNode method : type.methods) {
            boolean constructor = method.name.equals("<init>");
            Set<String> initialized = new HashSet<>();
            for (AbstractInsnNode i : method.instructions) {
                if (!(i instanceof FieldInsnNode field) || i.getOpcode() != PUTFIELD ||
                        !field.owner.equals(FACTORY) || !FIELDS.contains(field.name)) continue;
                if (!constructor || !MAP.equals(field.desc) || !initialized.add(field.name)) return false;
                var invoke = previous(i);
                var capacity = previous(invoke);
                var dup = previous(capacity);
                var allocation = previous(dup);
                var receiver = previous(allocation);
                if (!(invoke instanceof MethodInsnNode init) || init.getOpcode() != INVOKESPECIAL ||
                        !NATIVE_MAP.equals(init.owner) || !"<init>".equals(init.name) || !"(I)V".equals(init.desc) ||
                        !(capacity instanceof IntInsnNode size) || size.getOpcode() != BIPUSH || size.operand != 64 ||
                        dup == null || dup.getOpcode() != DUP || !(allocation instanceof TypeInsnNode newMap) ||
                        newMap.getOpcode() != NEW || !NATIVE_MAP.equals(newMap.desc) ||
                        !(receiver instanceof VarInsnNode load) || load.getOpcode() != ALOAD || load.var != 0) return false;
                newMap.desc = CACHE;
                init.owner = CACHE;
            }
            if (constructor) {
                if (!initialized.equals(FIELDS)) return false;
                constructors++;
            }
        }
        return constructors != 0;
    }

    private static AbstractInsnNode previous(AbstractInsnNode i) {
        if (i == null) return null;
        do { i = i.getPrevious(); } while (i != null && i.getOpcode() < 0);
        return i;
    }
}
