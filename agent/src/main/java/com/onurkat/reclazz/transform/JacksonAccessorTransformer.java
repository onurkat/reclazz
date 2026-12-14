/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.transform;

import com.onurkat.reclazz.ui.StatusReporter;
import org.objectweb.asm.*;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;

/** Logical member access for Jackson databind and Spring Boot JavaBean binding. */
public final class JacksonAccessorTransformer implements ClassFileTransformer {
    private static final String BRIDGE = "com/onurkat/reclazz/bootstrap/JacksonBridge";

    private static final String BINDER = "org/springframework/boot/context/properties/bind/JavaBeanBinder$";

    private static final String HV = "org/hibernate/validator/internal/";

    @Override
    public byte[] transform(ClassLoader loader, String name, Class<?> redefining,
                            ProtectionDomain domain, byte[] bytes) {
        if (name == null || (!name.startsWith("com/fasterxml/jackson/databind/")
                && !name.startsWith("tools/jackson/databind/")
                && !name.equals(BINDER + "Bean") && !name.equals(BINDER + "BeanProperties")
                && !name.equals(BINDER + "BeanProperty")
                && !name.equals(HV + "util/privilegedactions/GetDeclaredFields")
                && !name.equals(HV + "util/actions/GetDeclaredFields")
                && !name.equals(HV + "properties/javabean/JavaBeanField")
                && !name.equals(HV + "util/ReflectionHelper"))) return null;
        try {
            ClassReader reader = new ClassReader(bytes);
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            boolean[] changed = {false};
            reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override public MethodVisitor visitMethod(int access, String name, String desc,
                                                           String signature, String[] exceptions) {
                    return new MethodVisitor(Opcodes.ASM9, super.visitMethod(access, name, desc, signature, exceptions)) {
                        @Override public void visitInvokeDynamicInsn(String call, String desc, Handle bootstrap, Object... args) {
                            if (reader.getClassName().startsWith(BINDER)) {
                                // Boot sorts fields through the method reference Class::getDeclaredFields.
                                for (int i = 0; i < args.length; i++) {
                                    if (args[i] instanceof Handle h && h.getTag() == Opcodes.H_INVOKEVIRTUAL
                                            && h.getOwner().equals("java/lang/Class") && h.getName().equals("getDeclaredFields")
                                            && h.getDesc().equals("()[Ljava/lang/reflect/Field;")) {
                                        args[i] = new Handle(Opcodes.H_INVOKESTATIC, BRIDGE, h.getName(),
                                                "(Ljava/lang/Class;)[Ljava/lang/reflect/Field;", false);
                                        changed[0] = true;
                                    }
                                }
                            }
                            super.visitInvokeDynamicInsn(call, desc, bootstrap, args);
                        }
                        @Override public void visitInsn(int opcode) {
                            if (opcode == Opcodes.RETURN && name.equals("<init>")
                                    && (reader.getClassName().equals("com/fasterxml/jackson/databind/ObjectMapper")
                                    || reader.getClassName().equals("tools/jackson/databind/ObjectMapper"))) {
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                        "com/onurkat/reclazz/bootstrap/JacksonMapperRegistry", "track",
                                        "(Ljava/lang/Object;)V", false);
                                changed[0] = true;
                            }
                            super.visitInsn(opcode);
                        }
                        @Override public void visitMethodInsn(int opcode, String owner, String method,
                                                              String descriptor, boolean isInterface) {
                            String replacement = null;
                            String bridgeMethod = method;
                            boolean validator = reader.getClassName().startsWith(HV);
                            if (validator && owner.equals("java/lang/Class") && method.equals("getDeclaredFields")) {
                                bridgeMethod = "getValidationFields";
                            }
                            // Hibernate retrieves a fresh accessible Field from the metadata carrier in getAccessible.
                            if (validator && !(bridgeMethod.equals("getValidationFields")
                                    || (owner.equals("java/lang/reflect/Field") && (method.equals("get")
                                    || (method.equals("getDeclaringClass") && !name.equals("getAccessible")))))) {
                                super.visitMethodInsn(opcode, owner, method, descriptor, isInterface);
                                return;
                            }
                            if (opcode == Opcodes.INVOKEVIRTUAL
                                    && reader.getClassName().startsWith("tools/jackson/databind/")
                                    && owner.equals("java/lang/invoke/MethodHandles$Lookup")) {
                                if (method.equals("unreflect")
                                        && descriptor.equals("(Ljava/lang/reflect/Method;)Ljava/lang/invoke/MethodHandle;"))
                                    replacement = "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/reflect/Method;)Ljava/lang/invoke/MethodHandle;";
                                if ((method.equals("unreflectGetter") || method.equals("unreflectSetter"))
                                        && descriptor.equals("(Ljava/lang/reflect/Field;)Ljava/lang/invoke/MethodHandle;"))
                                    replacement = "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/reflect/Field;)Ljava/lang/invoke/MethodHandle;";
                            }
                            if (opcode == Opcodes.INVOKEVIRTUAL) {
                                if (owner.equals("java/lang/Class") && method.equals("getDeclaredMethods")
                                        && descriptor.equals("()[Ljava/lang/reflect/Method;"))
                                    replacement = "(Ljava/lang/Class;)[Ljava/lang/reflect/Method;";
                                if (owner.equals("java/lang/Class") && method.equals("getDeclaredFields")
                                        && descriptor.equals("()[Ljava/lang/reflect/Field;"))
                                    replacement = "(Ljava/lang/Class;)[Ljava/lang/reflect/Field;";
                                if (owner.equals("java/lang/reflect/Method")) {
                                    if (method.equals("invoke") && descriptor.equals("(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"))
                                        replacement = "(Ljava/lang/reflect/Method;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;";
                                    if (method.equals("getDeclaringClass") && descriptor.equals("()Ljava/lang/Class;"))
                                        replacement = "(Ljava/lang/reflect/Method;)Ljava/lang/Class;";
                                }
                                if (owner.equals("java/lang/reflect/Field")) {
                                    if (method.equals("get") && descriptor.equals("(Ljava/lang/Object;)Ljava/lang/Object;"))
                                        replacement = "(Ljava/lang/reflect/Field;Ljava/lang/Object;)Ljava/lang/Object;";
                                    if (method.equals("set") && descriptor.equals("(Ljava/lang/Object;Ljava/lang/Object;)V"))
                                        replacement = "(Ljava/lang/reflect/Field;Ljava/lang/Object;Ljava/lang/Object;)V";
                                    if (method.equals("getDeclaringClass") && descriptor.equals("()Ljava/lang/Class;"))
                                        replacement = "(Ljava/lang/reflect/Field;)Ljava/lang/Class;";
                                }
                            }
                            if (opcode == Opcodes.INVOKEINTERFACE && owner.equals("java/lang/reflect/Member")
                                    && method.equals("getDeclaringClass") && descriptor.equals("()Ljava/lang/Class;"))
                                replacement = "(Ljava/lang/reflect/Member;)Ljava/lang/Class;";
                            if (replacement == null) super.visitMethodInsn(opcode, owner, method, descriptor, isInterface);
                            else {
                                changed[0] = true;
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, BRIDGE, bridgeMethod, replacement, false);
                            }
                        }
                    };
                }
            }, 0);
            return changed[0] ? writer.toByteArray() : null;
        } catch (Throwable failure) {
            StatusReporter.warn("Jackson property hook could not transform " + name + ": " + failure.getClass().getSimpleName());
            return null;
        }
    }
}
