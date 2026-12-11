/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.reload;

import com.onurkat.reclazz.transform.RawClassSchema;
import com.onurkat.reclazz.util.ClassLookup;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import com.onurkat.reclazz.transform.InterfaceOperationCalls.Route;
import com.onurkat.reclazz.transform.TransformContext;
import com.onurkat.reclazz.spring.SpringAddedOperations;
import com.onurkat.reclazz.transform.VmClassShape;
import com.onurkat.reclazz.bootstrap.InterfaceCalls.ManagedOperation;
import com.onurkat.reclazz.spring.SpringJdkServiceReceiver;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.objectweb.asm.tree.ClassNode;

/** Admission for captured stock-VM saves. Never defines a method or loads an incoming class. */
public final class InterfaceBatchCheck {
    private InterfaceBatchCheck() { }

    public record Hold(String subject, String reason) { }

    public static Hold check(Map<String, byte[]> incoming, ClassLookup.LoadedClasses loaded) {
        return check(incoming, loaded, null, List::of, name -> true, null);
    }

    public static Hold check(Map<String, byte[]> incoming, ClassLookup.LoadedClasses loaded, TransformContext context,
                             Supplier<List<Object>> contexts, Predicate<String> excluded, Instrumentation instrumentation) {
        if (context != null) {
            String changed = context.interfaceOperations().changedJdkOperation(incoming);
            if (changed != null)
                return new Hold(changed, "Existing JDK proxy operation metadata changed: " + changed
                        + ". Restart to rebuild its native advisor chain. Held this save: "
                        + String.join(", ", new TreeSet<>(incoming.keySet())));
        }
        var interfaces = new TreeSet<String>();
        var staged = new HashMap<Class<?>, List<Route>>();
        var operations = new HashMap<Class<?>, Map<String, ManagedOperation>>();
        String refusal = null;
        CallerClassFiles files = null;
        for (var entry : incoming.entrySet()) {
            int flags = new ClassReader(entry.getValue()).getAccess();
            if ((flags & Opcodes.ACC_INTERFACE) == 0 || (flags & Opcodes.ACC_ANNOTATION) != 0) continue;
            var definitions = loaded.definitions(entry.getKey());
            if (definitions.isEmpty()) continue;
            var required = new TreeSet<String>();
            var incomingDeclarations = new HashSet<String>();
            for (var member : RawClassSchema.read(entry.getValue()).methods()) {
                incomingDeclarations.add(member.name() + member.descriptor());
                if ((member.access() & Opcodes.ACC_ABSTRACT) != 0)
                    required.add(member.name() + member.descriptor());
            }
            if (context != null) {
                for (Class<?> contract : definitions) {
                    for (Route route : context.interfaceOperations().routes(contract)) {
                        if (!required.contains(route.method() + route.descriptor()))
                            return new Hold(entry.getKey(), "Removing or retyping an admitted interface operation requires restart. Held this save: "
                                    + String.join(", ", new TreeSet<>(incoming.keySet())));
                    }
                }
            }
            if (required.isEmpty()) continue;
            // Another loader's copy cannot prove the target supports the method. Check each exact Class.
            for (Class<?> owner : definitions) {
                if (!owner.isInterface()) continue;
                var existing = new HashSet<String>();
                var removedNames = new HashSet<String>();
                try {
                    for (var method : owner.getDeclaredMethods()) {
                        String signature = method.getName() + Type.getMethodDescriptor(method);
                        existing.add(signature);
                        if (!incomingDeclarations.contains(signature)) removedNames.add(method.getName());
                    }
                } catch (LinkageError | SecurityException unavailable) {
                    interfaces.add(entry.getKey() + " (loaded methods unavailable)");
                    continue;
                }
                var additions = new TreeSet<>(required);
                additions.removeAll(existing);
                additions.removeIf(method -> removedNames.contains(method.substring(0, method.indexOf('('))));
                if (additions.isEmpty()) continue;
                if (files == null) files = new CallerClassFiles(incoming.keySet());
                try {
                    if (context == null || definitions.size() != 1 || !Modifier.isPublic(owner.getModifiers())
                            || excluded.test(Type.getInternalName(owner)) || !context.isWatched(Type.getInternalName(owner)))
                        throw new IllegalArgumentException("interface ownership unavailable");
                    if (com.onurkat.reclazz.spring.SpringDataReloader.isRepository(owner)) {
                        com.onurkat.reclazz.spring.SpringDataInterfaceCandidate.validateEdit(owner,
                                incoming.get(owner.getName()), additions, instrumentation);
                        var routes = additions.stream().map(key -> {
                            int parameters = key.indexOf('(');
                            return new Route(Type.getInternalName(owner), key.substring(0, parameters),
                                    key.substring(parameters), null, null);
                        }).toList();
                        var prior = context.interfaceOperations().routes(owner);
                        boolean sameRoutes = !prior.isEmpty() && prior.size() == routes.size()
                                && prior.containsAll(routes);
                        String scope = InterfaceCallerScope.check(incoming, loaded.all(), owner, routes, context, excluded, sameRoutes, files);
                        if (scope != null) throw new IllegalArgumentException(scope);
                        var repository = com.onurkat.reclazz.spring.SpringDataInterfaceCandidate.stage(
                                contexts.get(), owner, incoming.get(owner.getName()), additions, loaded.all());
                        RepositoryOperationSave.stage(context.interfaceOperations(), owner, repository, incoming.keySet());
                        operations.put(owner, repository.operations());
                        staged.put(owner, routes);
                        continue;
                    }
                    validateContract(owner, incoming.get(owner.getName()), additions, instrumentation);
                    var prior = context.interfaceOperations().routes(owner);
                    if (!prior.isEmpty() && prior.size() == additions.size()
                            && prior.stream().allMatch(r -> additions.contains(r.method() + r.descriptor()))) continue;
                    var routes = prepare(owner, additions, incoming, loaded, context, contexts, excluded, operations, files);
                    staged.put(owner, routes);
                } catch (Exception | LinkageError unsupported) {
                    refusal = com.onurkat.reclazz.ui.Failures.describe(unsupported);
                    for (String method : additions) interfaces.add(entry.getKey() + "." + method);
                }
            }
        }
        if (interfaces.isEmpty()) {
            if (!staged.isEmpty()) context.interfaceOperations().stage(staged, operations);
            return null;
        }
        String subject = String.join(", ", interfaces);
        return new Hold(subject, "New abstract interface method requires restart: " + subject
                + (refusal == null ? "" : " (" + refusal + ")") + ". Held this save: " + String.join(", ", new TreeSet<>(incoming.keySet())));
    }
    private static List<Route> prepare(Class<?> contract, Set<String> required, Map<String, byte[]> incoming,
                                       ClassLookup.LoadedClasses loaded, TransformContext context,
                                       Supplier<List<Object>> contexts, Predicate<String> excluded,
                                       Map<Class<?>, Map<String, ManagedOperation>> operations, CallerClassFiles files) throws Exception {
        Class<?> implementation = null;
        for (var entry : incoming.entrySet()) {
            var types = loaded.definitions(entry.getKey());
            for (Class<?> type : types) {
                if (!contract.isAssignableFrom(type) || type.isInterface() || Modifier.isAbstract(type.getModifiers())) continue;
                if (implementation != null || types.size() != 1 || type.getClassLoader() != contract.getClassLoader()
                        || !Modifier.isPublic(type.getModifiers()) || !context.isTransformed(type)
                        || excluded.test(Type.getInternalName(type)))
                    throw new IllegalArgumentException("ambiguous or unwatched implementation");
                implementation = type;
            }
        }
        if (implementation == null) throw new IllegalArgumentException("save the managed implementation with the interface");
        var impl = new ClassNode();
        new ClassReader(incoming.get(implementation.getName())).accept(impl, ClassReader.SKIP_CODE);
        var jdkReceivers = new ArrayList<SpringJdkServiceReceiver>();
        String reason = SpringAddedOperations.interfaceReceiverRefusal(contract, implementation, contexts.get(), jdkReceivers,
                stableTargetType(implementation, contract, impl, incoming));
        if (reason != null) throw new IllegalArgumentException(reason);
        for (Class<?> type : loaded.all()) {
            if (type != contract && contract.isAssignableFrom(type) && !implementation.isAssignableFrom(type)
                    && jdkReceivers.stream().noneMatch(binding -> binding.hasProxyClass(type)))
                throw new IllegalArgumentException("additional interface implementation or subinterface: " + type.getName());
        }
        var routes = new ArrayList<Route>();
        var targets = new HashMap<String, ManagedOperation>();
        for (String signature : required) {
            int parameters = signature.indexOf('(');
            String name = signature.substring(0, parameters);
            String descriptor = signature.substring(parameters);
            if (impl.methods.stream().noneMatch(m -> m.name.equals(name) && m.desc.equals(descriptor)
                    && (m.access & Opcodes.ACC_PUBLIC) != 0 && (m.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE | Opcodes.ACC_BRIDGE)) == 0))
                throw new IllegalArgumentException("matching public implementation method missing");
            routes.add(new Route(Type.getInternalName(contract), name, descriptor, impl.name, jdkReceivers.isEmpty() ? null
                    : com.onurkat.reclazz.transform.InterfaceOperationCalls.operationMetadata(impl, name, descriptor)));
            if (!jdkReceivers.isEmpty()) {
                targets.put(signature, SpringJdkServiceReceiver.operation(contract, implementation, name, descriptor, impl, jdkReceivers));
            }
        }
        reason = InterfaceCallerScope.check(incoming, loaded.all(), contract, routes, context, excluded, false, files);
        if (reason != null) throw new IllegalArgumentException(reason);
        operations.put(contract, Map.copyOf(targets));
        return List.copyOf(routes);
    }

    private static boolean stableTargetType(Class<?> owner, Class<?> contract, ClassNode incoming,
                                            Map<String, byte[]> save) {
        // A negative class filter on yesterday's type cannot prove exclusion after a concurrent type change.
        if (incoming.visibleAnnotations != null || incoming.visibleTypeAnnotations != null
                || owner.getDeclaredAnnotations().length != 0 || !Type.getInternalName(owner.getSuperclass()).equals(incoming.superName)
                || !Arrays.stream(owner.getInterfaces()).map(Type::getInternalName).toList().equals(incoming.interfaces))
            return false;
        var parents = new ArrayDeque<Class<?>>();
        parents.add(owner.getSuperclass());
        parents.addAll(List.of(owner.getInterfaces()));
        var seen = new HashSet<Class<?>>();
        while (!parents.isEmpty()) {
            Class<?> parent = parents.remove();
            if (!seen.add(parent)) continue;
            if (parent != contract && save.containsKey(parent.getName())) return false;
            if (parent.getSuperclass() != null) parents.add(parent.getSuperclass());
            parents.addAll(List.of(parent.getInterfaces()));
        }
        return true;
    }

    private static void validateContract(Class<?> contract, byte[] incoming, Set<String> additions,
                                         Instrumentation instrumentation) throws Exception {
        var api = new ClassNode();
        new ClassReader(incoming).accept(api, ClassReader.SKIP_CODE);
        if (api.visibleAnnotations != null || api.visibleTypeAnnotations != null || !api.interfaces.isEmpty())
            throw new IllegalArgumentException("annotated or inherited interface contract");
        for (var it = api.methods.iterator(); it.hasNext();) {
            var method = it.next();
            if (!additions.contains(method.name + method.desc)) continue;
            if (method.access != (Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT) || method.visibleAnnotations != null
                    || method.visibleTypeAnnotations != null || method.visibleParameterAnnotations != null)
                throw new IllegalArgumentException("interface operation has unsupported metadata");
            it.remove();
        }
        var physical = new ClassWriter(0);
        api.accept(physical);
        if (!RawClassSchema.read(physical.toByteArray()).equals(VmClassShape.read(contract, instrumentation)))
            throw new IllegalArgumentException("other interface shape changes in the same save");
    }
}
