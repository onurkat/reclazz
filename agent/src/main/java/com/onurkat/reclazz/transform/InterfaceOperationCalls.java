/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.transform;

import java.util.*;
import com.onurkat.reclazz.bootstrap.InterfaceCalls.ManagedOperation;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/** Rewrites an admitted public interface operation to the existing external singleton call site. */
public final class InterfaceOperationCalls {
    InterfaceOperationCalls() { }
    public record Route(String contract, String method, String descriptor, String implementation, String jdkMetadata) { }
    private final Map<ClassLoader, Map<String, List<Route>>> active = new WeakHashMap<>();
    private final ThreadLocal<Map<Class<?>, List<Route>>> preparing = new ThreadLocal<>();
    private final ThreadLocal<Map<Class<?>, Map<String, ManagedOperation>>> managed = new ThreadLocal<>();
    private static final Handle INTERFACE_BOOTSTRAP = new Handle(Opcodes.H_INVOKESTATIC,
            "com/onurkat/reclazz/bootstrap/InterfaceCalls", "link",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/Class;I)Ljava/lang/invoke/CallSite;", false);
    private volatile boolean published;
    private static final Handle BOOTSTRAP = new Handle(Opcodes.H_INVOKESTATIC,
            "com/onurkat/reclazz/bootstrap/ReclazzBootstrap", "bootstrapMethod",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/invoke/CallSite;", false);

    public void stage(Map<Class<?>, List<Route>> routes, Map<Class<?>, Map<String, ManagedOperation>> operations) {
        managed.set(Map.copyOf(operations));
        preparing.set(Map.copyOf(routes));
    }
    public void finish() {
        preparing.remove();
        managed.remove();
    }

    public Map<String, ManagedOperation> pendingManagedOperations(Class<?> contract) {
        var staged = managed.get();
        return staged == null ? null : staged.get(contract);
    }

    public synchronized List<Route> routes(Class<?> contract) {
        var staged = preparing.get();
        if (staged != null && staged.containsKey(contract)) return staged.get(contract);
        return active.getOrDefault(contract.getClassLoader(), Map.of()).getOrDefault(Type.getInternalName(contract), List.of());
    }

    /** Ignore the executable body. The saved declaration determines which native advice must run. */
    public static String operationMetadata(ClassNode owner, String name, String descriptor) {
        for (MethodNode method : owner.methods) {
            if (!method.name.equals(name) || !method.desc.equals(descriptor)) continue;
            var writer = new ClassWriter(0);
            writer.visit(owner.version, owner.access, owner.name, owner.signature, owner.superName,
                    owner.interfaces.toArray(String[]::new));
            if (owner.visibleAnnotations != null) {
                for (var annotation : owner.visibleAnnotations) annotation.accept(writer.visitAnnotation(annotation.desc, true));
            }
            // Both callers parse with SKIP_CODE. Only the saved declaration reaches the writer.
            method.accept(writer);
            writer.visitEnd();
            return Base64.getEncoder().encodeToString(writer.toByteArray());
        }
        return null;
    }

    public synchronized String changedJdkOperation(Map<String, byte[]> incoming) {
        if (!published) return null;
        for (var loader : active.values()) for (var group : loader.values()) for (Route route : group) {
            if (route.jdkMetadata() == null) continue;
            String implementation = route.implementation().replace('/', '.');
            byte[] bytes = incoming.get(implementation);
            if (bytes == null) continue;
            var node = new ClassNode();
            new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE);
            if (!route.jdkMetadata().equals(operationMetadata(node, route.method(), route.descriptor())))
                return implementation + "." + route.method() + route.descriptor();
        }
        return null;
    }

    public synchronized void installed(Class<?> contract) {
        var staged = preparing.get();
        if (staged == null || !staged.containsKey(contract)) return;
        active.computeIfAbsent(contract.getClassLoader(), ignored -> new HashMap<>())
                .put(Type.getInternalName(contract), List.copyOf(staged.get(contract)));
        published = true;
    }

    private synchronized List<Route> forLoader(ClassLoader loader) {
        var routes = new LinkedHashSet<Route>();
        var staged = preparing.get();
        if (staged != null) staged.forEach((type, entries) -> {
            if (type.getClassLoader() == loader) routes.addAll(entries);
        });
        active.getOrDefault(loader, Map.of()).values().forEach(routes::addAll);
        return List.copyOf(routes);
    }

    public byte[] rewrite(byte[] bytes, ClassLoader loader) {
        if (!published && preparing.get() == null) return bytes;
        var routes = forLoader(loader);
        if (routes.isEmpty()) return bytes;
        var source = new ClassNode();
        new ClassReader(bytes).accept(source, 0);
        boolean changed = false;
        for (MethodNode method : source.methods) {
            for (var insn : method.instructions.toArray()) {
                if (!(insn instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKEINTERFACE) continue;
                for (Route route : routes) {
                    if (route.contract().equals(call.owner) && route.method().equals(call.name)
                            && route.descriptor().equals(call.desc)) {
                        replaceCall(method, call, route);
                        changed = true;
                        break;
                    }
                }
            }
        }
        if (!changed) return bytes;
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        source.accept(writer);
        return writer.toByteArray();
    }

    private static void replaceCall(MethodNode caller, MethodInsnNode call, Route route) {
        if (route.implementation() == null || route.jdkMetadata() != null) {
            String descriptor = "(L" + route.contract() + ";" + call.desc.substring(1);
            caller.instructions.set(call, new InvokeDynamicInsnNode(call.name, descriptor, INTERFACE_BOOTSTRAP,
                    Type.getObjectType(route.contract()), 0));
            return;
        }
        // Preserve argument evaluation order; the native operation site expects the concrete receiver.
        var code = new InsnList();
        Type[] args = Type.getArgumentTypes(call.desc);
        int[] locals = new int[args.length];
        for (int i = args.length - 1; i >= 0; i--) {
            locals[i] = caller.maxLocals;
            caller.maxLocals += args[i].getSize();
            code.add(new VarInsnNode(args[i].getOpcode(Opcodes.ISTORE), locals[i]));
        }
        code.add(new TypeInsnNode(Opcodes.CHECKCAST, route.implementation()));
        for (int i = 0; i < args.length; i++)
            code.add(new VarInsnNode(args[i].getOpcode(Opcodes.ILOAD), locals[i]));
        String descriptor = "(L" + route.implementation() + ";" + call.desc.substring(1);
        code.add(new InvokeDynamicInsnNode(call.name, descriptor, BOOTSTRAP, route.implementation(),
                CallSiteAdapter.descHash(call.desc)));
        caller.instructions.insertBefore(call, code);
        caller.instructions.remove(call);
    }
}
