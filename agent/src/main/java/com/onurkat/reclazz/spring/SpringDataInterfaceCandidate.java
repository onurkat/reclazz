/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.util.Reflect;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

/** A private copy of the application's native repository recipe, owned by its own factory. */
public final class SpringDataInterfaceCandidate implements AutoCloseable {
    private static final String BEANS = "org.springframework.beans.factory.";
    private static final ClassValue<Map<String, Class<?>>> TYPES = new ClassValue<>() {
        @Override protected Map<String, Class<?>> computeValue(Class<?> contract) { return new HashMap<>(); }
    };
    private final Object child;
    private final Class<?> declaration;
    private final Object repository;

    private SpringDataInterfaceCandidate(Object child, Class<?> declaration, Object repository) {
        this.child = child;
        this.declaration = declaration;
        this.repository = repository;
    }

    public Object repository() { return repository; }
    public Class<?> declaration() { return declaration; }

    public static void validateEdit(Class<?> contract, byte[] incoming, Set<String> additions,
                                    java.lang.instrument.Instrumentation instrumentation) throws Exception {
        byte[] physical = com.onurkat.reclazz.transform.VmClassShape.capture(contract, instrumentation);
        if (!java.util.Arrays.equals(declarations(physical, Set.of()), declarations(incoming, additions)))
            throw new IllegalArgumentException("The edit also changes the existing repository contract " + contract.getName());
    }

    private static byte[] declarations(byte[] bytes, Set<String> additions) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_FRAMES);
        node.sourceFile = null;
        node.sourceDebug = null;
        node.methods.removeIf(method -> additions.contains(method.name + method.desc));
        for (var method : node.methods) {
            method.localVariables = null;
            for (var instruction : method.instructions.toArray()) {
                if (instruction instanceof org.objectweb.asm.tree.LineNumberNode) method.instructions.remove(instruction);
            }
        }
        node.methods.sort(java.util.Comparator.comparing(method -> method.name + method.desc));
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static Class<?> generate(Class<?> contract, byte[] bytes, Set<String> additions) throws Exception {
        if (!contract.isInterface() || !Modifier.isPublic(contract.getModifiers()) || contract.isSealed()
                || contract.getTypeParameters().length != 0 || !SpringDataReloader.isRepository(contract))
            throw new IllegalArgumentException("Unsupported repository declaration " + contract.getName());
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
        if (!Type.getInternalName(contract).equals(node.name) || additions.isEmpty())
            throw new IllegalArgumentException("Repository definition differs from its loaded contract");
        var writer = new ClassWriter(0);
        var selected = node.methods.stream().filter(m -> additions.contains(m.name + m.desc)).toList();
        if (selected.size() != additions.size() || selected.stream().anyMatch(
                m -> m.access != (Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT)))
            throw new IllegalArgumentException("Unsupported repository operation declaration");
        for (var method : selected) {
            if (method.visibleAnnotations != null) for (var annotation : method.visibleAnnotations) {
                if (!Set.of("Lorg/springframework/data/jpa/repository/Query;",
                        "Lorg/springframework/transaction/annotation/Transactional;").contains(annotation.desc))
                    throw new IllegalArgumentException("Unsupported repository annotation on " + method.name + ": " + annotation.desc);
            }
            if (method.visibleParameterAnnotations != null) for (var annotations : method.visibleParameterAnnotations) {
                if (annotations != null && annotations.stream().anyMatch(a -> !a.desc.equals("Lorg/springframework/data/repository/query/Param;")))
                    throw new IllegalArgumentException("Unsupported parameter annotations on " + method.name);
            }
            if (method.visibleTypeAnnotations != null)
                throw new IllegalArgumentException("Unsupported type annotations on " + method.name);
        }
        // Hash the emitted declarations. A caller-only compile or unrelated debug metadata need not use a generation.
        writer.visit(node.version, Opcodes.ACC_INTERFACE | Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                node.name + "$__reclazz$Repository", null, "java/lang/Object", new String[]{node.name});
        selected.forEach(m -> m.accept(writer));
        writer.visitEnd();
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(writer.toByteArray()));
        var types = TYPES.get(contract);
        synchronized (types) {
            Class<?> prior = types.get(hash);
            if (prior != null) return prior;
            if (types.size() >= 32) throw new IllegalStateException("Restart to release repository interface generations");
            var named = new ClassWriter(0);
            named.visit(node.version, Opcodes.ACC_INTERFACE | Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                    node.name + "$__reclazz$Repository$" + hash, null, "java/lang/Object", new String[]{node.name});
            selected.forEach(m -> m.accept(named));
            named.visitEnd();
            var generated = MethodHandles.privateLookupIn(contract, MethodHandles.lookup()).defineClass(named.toByteArray());
            types.put(hash, generated);
            return generated;
        }
    }

    private static SpringDataInterfaceCandidate prepare(Object owner, String name, Class<?> contract,
            Object registered, byte[] incoming, Set<String> additions) throws Exception {
        var loader = contract.getClassLoader();
        Class<?> factory = Class.forName(BEANS + "support.DefaultListableBeanFactory", false, loader);
        if (!factory.isInstance(owner) || !contract.isInstance(registered)
                || required(owner, "getCachedObjectForFactoryBean", String.class).invoke(owner, name) != registered)
            throw new IllegalStateException("Expected the active cached repository " + name);
        RepositoryAdvice.verifyFactory(owner, name, contract);
        var originalAdvice = RepositoryAdvice.chain(registered, loader);
        Object source = required(owner, "getBeanDefinition", String.class).invoke(owner, name);
        if (required(source, "getInstanceSupplier").invoke(source) != null
                || required(source, "getFactoryMethodName").invoke(source) != null
                || !Boolean.TRUE.equals(required(source, "isSingleton").invoke(source)))
            throw new IllegalArgumentException("Unsupported repository creation recipe: " + name);
        Object recipe = required(source, "cloneBeanDefinition").invoke(source);
        Object args = required(recipe, "getConstructorArgumentValues").invoke(recipe);
        if (!Integer.valueOf(1).equals(required(args, "getArgumentCount").invoke(args)))
            throw new IllegalArgumentException("Unsupported constructor recipe for " + name);
        Object holder = required(args, "getIndexedArgumentValue", int.class, Class.class).invoke(args, 0, null);
        Object argument = holder == null ? null : required(holder, "getValue").invoke(holder);
        if (argument != contract && !contract.getName().equals(argument))
            throw new IllegalArgumentException("Repository recipe does not identify " + contract.getName());
        Class<?> generated = generate(contract, incoming, additions);
        required(args, "clear").invoke(args);
        required(args, "addIndexedArgumentValue", int.class, Object.class).invoke(args, 0, generated);
        String typeKey = (String)Class.forName(BEANS + "FactoryBean", false, loader)
                .getField("OBJECT_TYPE_ATTRIBUTE").get(null);
        required(recipe, "setAttribute", String.class, Object.class).invoke(recipe, typeKey, generated);
        Object child = factory.getConstructor(Class.forName(BEANS + "BeanFactory", false, loader)).newInstance(owner);
        boolean prepared = false;
        try {
            required(child, "copyConfigurationFrom", Class.forName(BEANS + "config.ConfigurableBeanFactory", false, loader))
                    .invoke(child, owner);
            required(child, "registerBeanDefinition", String.class, Class.forName(BEANS + "config.BeanDefinition", false, loader))
                    .invoke(child, name, recipe);
            Object value;
            try {
                value = generated.cast(required(child, "getBean", String.class).invoke(child, name));
            } catch (java.lang.reflect.InvocationTargetException invalid) {
                Throwable root = invalid.getCause();
                while (root.getCause() != null && root.getCause() != root) root = root.getCause();
                throw new IllegalArgumentException("Repository " + name + ": " + root.getClass().getSimpleName()
                        + ": " + root.getMessage(), invalid);
            }
            if (!originalAdvice.equals(RepositoryAdvice.chain(value, loader)))
                throw new IllegalArgumentException("Repository advice differs for " + name);
            var candidate = new SpringDataInterfaceCandidate(child, generated, value);
            prepared = true;
            return candidate;
        } finally {
            if (!prepared) required(child, "destroySingletons").invoke(child);
        }
    }

    public static RepositoryGeneration.Prepared stage(
            java.util.List<Object> contexts, Class<?> contract, byte[] bytes, Set<String> additions, Class<?>[] loaded) throws Exception {
        if (StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).getCallerClass()
                != com.onurkat.reclazz.reload.InterfaceBatchCheck.class)
            throw new IllegalStateException("Repository staging belongs to the reload engine");
        Object owner = null, parentContext = null;
        String bean = null;
        for (Object context : contexts) {
            Object factory = SpringBeans.getBeanFactory(context);
            if (factory == null) throw new IllegalStateException("Unknown application context");
            var names = (String[]) required(factory, "getBeanNamesForType", Class.class, boolean.class, boolean.class)
                    .invoke(factory, contract, true, false);
            for (String name : names) {
                if (owner == factory && name.equals(bean)) continue;
                if (owner != null) throw new IllegalStateException("Multiple repository owners for " + contract.getName());
                owner = factory;
                parentContext = context;
                bean = name;
            }
        }
        if (owner == null) throw new IllegalStateException("No repository owner for " + contract.getName());
        Object receiver = required(owner, "getCachedObjectForFactoryBean", String.class).invoke(owner, bean);
        if (receiver == null) throw new IllegalArgumentException("Repository has no established singleton: " + bean);
        var known = TYPES.get(contract);
        synchronized (known) {
            for (var type : loaded) {
                if (type == contract || !contract.isAssignableFrom(type) || type == receiver.getClass() || known.containsValue(type)) continue;
                if (java.lang.reflect.Proxy.isProxyClass(type) && java.util.Arrays.stream(type.getInterfaces()).anyMatch(known::containsValue)) continue;
                throw new IllegalArgumentException("Additional repository receiver or subinterface: " + type.getName());
            }
        }
        var next = prepare(owner, bean, contract, receiver, bytes, additions);
        try {
            return new RepositoryGeneration.Prepared(contract, parentContext, owner, bean, receiver, next);
        } catch (Exception | LinkageError failure) {
            next.close();
            throw failure;
        }
    }

    static Method required(Object target, String name, Class<?>... parameters) throws NoSuchMethodException {
        var method = Reflect.findMethod(target.getClass(), name, parameters);
        if (method == null) throw new NoSuchMethodException(target.getClass().getName() + "." + name);
        return method;
    }

    @Override public void close() throws ReflectiveOperationException {
        required(child, "destroySingletons").invoke(child);
    }
}
