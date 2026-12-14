/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.platform.PlatformContext;
import com.onurkat.reclazz.transform.KeepBaseline;
import com.onurkat.reclazz.ui.Failures;
import com.onurkat.reclazz.ui.ReloadEffects;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.lang.reflect.Method;
import java.util.*;

import static com.onurkat.reclazz.spring.PropertyChangeCheck.call;

/** Retire startup instance factories while Spring still has their original dependency graph. */
final class NativeFactoryRetirement {
    private static final String BEAN = "Lorg/springframework/context/annotation/Bean;";
    private static final String ATTRIBUTE = NativeFactoryRetirement.class.getName();
    // Strings only. Remember a refused removal even if another save advances the class baseline.
    private static final ClassValue<Map<String, String>> tracked = new ClassValue<>() {
        protected Map<String, String> computeValue(Class<?> type) { return new java.util.concurrent.ConcurrentHashMap<>(); }
    };
    private record Binding(String name, String signature, Object definition, List<String> aliases) {}
    private record Change(Object factory, Object owner, Binding binding) {}
    private record Product(Object factory, String name) {}
    private final List<Object> factories = new ArrayList<>();
    private final List<Change> remove = new ArrayList<>();
    private final List<Change> restore = new ArrayList<>();
    private final List<Product> refresh = new ArrayList<>();
    private final Map<String,String> trackedMethods;
    private final Set<String> present;
    private final boolean refreshConfiguration;

    private NativeFactoryRetirement(Map<String,String> trackedMethods, Set<String> present, boolean refreshConfiguration) {
        this.trackedMethods = trackedMethods;
        this.present = present;
        this.refreshConfiguration = refreshConfiguration;
    }

    boolean needsConfigurationRefresh() { return refreshConfiguration; }

    static NativeFactoryRetirement prepare(Class<?> type, KeepBaseline.Input input, Set<String> removed, boolean nativeSave, PlatformContext platform) throws Exception {
        if (input == null || input.old() == null || input.newRaw() == null) return null;
        var known = tracked.get(type);
        if (!nativeSave && removed.isEmpty() && known.isEmpty()) return null;
        var saved = KeepBaseline.fingerprint(input.newRaw());
        Set<String> deletions = removed;
        if (nativeSave) {
            deletions = new LinkedHashSet<>(input.old().methods().keySet());
            deletions.removeAll(saved.methods().keySet());
        }
        for (String sig : deletions) {
            String annotations = input.old().memberAnnotations().get(sig);
            if (annotations != null && annotations.contains(BEAN)) known.putIfAbsent(sig, annotations);
        }
        if (known.isEmpty()) return null;
        // A helper can build several surviving products. Preserve the normal configuration refresh for that save.
        boolean changedHelper = saved.methods().entrySet().stream().anyMatch(e ->
                input.old().methods().containsKey(e.getKey()) && !e.getValue().equals(input.old().methods().get(e.getKey()))
                        && !saved.memberAnnotations().getOrDefault(e.getKey(), "").contains(BEAN));
        var plan = new NativeFactoryRetirement(known, saved.methods().keySet(), changedHelper);
        var declaration = new ClassNode();
        new ClassReader(input.newRaw()).accept(declaration, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        List<Object> factories = plan.factories;
        for (Object context : platform.getAllApplicationContexts()) {
            Object factory = SpringBeans.getBeanFactory(context);
            if (factory == null || factories.stream().anyMatch(other -> factory == other)) continue;
            factories.add(factory);
            plan.inspect(type, context, factory, input, saved, declaration);
        }
        if (plan.remove.isEmpty() && plan.restore.isEmpty()) {
            known.keySet().removeIf(plan.present::contains);
            return null;
        }
        require(input.old().constructors().equals(saved.constructors()) && input.old().fields().equals(saved.fields())
                        && input.old().annotations().equals(saved.annotations()) && input.old().injection().equals(saved.injection())
                        && input.old().lifecycle().equals(saved.lifecycle()),
                "configuration creation metadata changed in the same save");
        plan.validate(null);
        return plan;
    }

    private void inspect(Class<?> type, Object context, Object factory, KeepBaseline.Input input,
                         KeepBaseline.Fingerprint saved, ClassNode declaration) throws Exception {
        var old = input.old();
        String[] owners = (String[])call(factory, "getBeanNamesForType", type, true, false);
        for (String ownerName : owners) {
            if (!type.isInstance(call(factory, "getSingleton", ownerName))) continue;
            Object owner = call(factory, "getBeanDefinition", ownerName);
            for (Binding binding : retired(owner).values()) {
                if (!present.contains(binding.signature)) continue;
                require(Objects.equals(trackedMethods.get(binding.signature), saved.memberAnnotations().get(binding.signature)),
                        binding.name + " factory metadata changed on restoration");
                MethodNode method = declaration.methods.stream()
                        .filter(m -> binding.signature.equals(m.name + ":" + m.desc)).findFirst().orElseThrow();
                require(!SpringBeanConditions.shouldSkip(input.newRaw(), method, context, factory, factory.getClass().getClassLoader()),
                        binding.name + " no longer matches its startup condition");
                restore.add(new Change(factory, owner, binding));
            }
            for (String name : (String[])call(factory, "getBeanDefinitionNames")) {
                Object definition = call(factory, "getBeanDefinition", name);
                if (!ownerName.equals(call(definition, "getFactoryBeanName"))) continue;
                String methodName = (String)call(definition, "getFactoryMethodName");
                if (methodName == null) continue;
                String prefix = methodName + ":";
                boolean candidate = trackedMethods.keySet().stream().anyMatch(s -> s.startsWith(prefix) && !present.contains(s));
                boolean bodyChanged = saved.methods().entrySet().stream().anyMatch(e -> e.getKey().startsWith(prefix)
                        && old.methods().containsKey(e.getKey()) && !e.getValue().equals(old.methods().get(e.getKey())));
                if (!candidate && !bodyChanged) continue;
                // Exclude programmatic, XML and reload-added definitions even if their factory names coincide.
                Class<?> annotated = Class.forName("org.springframework.beans.factory.annotation.AnnotatedBeanDefinition", false, factory.getClass().getClassLoader());
                if (!annotated.isInstance(definition) || call(definition, "getFactoryMethodMetadata") == null) continue;
                Object merged = call(factory, "getMergedBeanDefinition", name);
                Method method = SpringAddedBeanReloader.startupFactoryMethod(factory, name, merged, type);
                require(method != null, name + " factory declaration is ambiguous");
                if (method.getDeclaringClass() != type) continue;
                String signature = method.getName()+":"+Type.getMethodDescriptor(method);
                if (candidate) {
                    require(present.stream().noneMatch(s -> s.startsWith(prefix)), name + " has a surviving factory overload " + methodName);
                    require(trackedMethods.containsKey(signature), name + " factory signature is ambiguous");
                    require(!name.startsWith("scopedTarget.") && (Boolean.TRUE.equals(call(merged, "isSingleton")) || Boolean.TRUE.equals(call(merged, "isPrototype"))),
                            name + " has a scoped product");
                    SpringAddedBeanReloader.rejectInfrastructure(method.getReturnType(), type.getClassLoader());
                    Object product = call(factory, "getSingleton", name);
                    if (product != null) SpringAddedBeanReloader.rejectInfrastructure(product.getClass(), type.getClassLoader());
                    var aliases = List.of((String[])call(factory, "getAliases", name));
                    var bindings = SpringAddedBeanReloader.aliasBindings(factory);
                    for (String alias : aliases) require(name.equals(bindings.get(alias)), name + " has an indirect alias " + alias);
                    remove.add(new Change(factory, owner, new Binding(name, signature, definition, aliases)));
                } else if (!refreshConfiguration && call(factory, "getSingleton", name) != null) {
                    refresh.add(new Product(factory, name));
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String,Binding> retired(Object owner) throws Exception {
        Object bindings = call(owner, "getAttribute", ATTRIBUTE);
        return bindings == null ? Map.of() : (Map<String,Binding>)bindings;
    }

    private void validate(Object current) throws Exception {
        for (Change c : remove) {
            if (current != null && c.factory != current) continue;
            Binding b = c.binding;
            for (Object factory : factories) {
                if (current != null && factory != current) continue;
                if (factory != c.factory && Boolean.TRUE.equals(call(factory, "containsLocalBean", b.name)))
                    throw new IllegalStateException(b.name + " also belongs to another context");
                for (String dependent : (String[])call(factory, "getDependentBeans", b.name)) {
                    require(remove.stream().anyMatch(other -> other.factory == factory && other.binding.name.equals(dependent)),
                            b.name + " is used by " + dependent);
                }
            }
        }
        for (Change c : restore) {
            if (current != null && c.factory != current) continue;
            checkFree(c.factory,c.binding.name);
            for (String alias : c.binding.aliases) checkFree(c.factory,alias);
        }
        for (Product p : refresh) {
            if (current != null && p.factory != current) continue;
            String[] dependents = (String[])call(p.factory, "getDependentBeans", p.name);
            require(dependents.length == 0, p.name + " is used by " + Arrays.toString(dependents));
        }
    }

    private static void checkFree(Object factory, String name) throws Exception {
        require(!Boolean.TRUE.equals(call(factory, "containsBean", name)) && !Boolean.TRUE.equals(call(factory, "isAlias", name)),
                name + " is already bound");
    }

    void apply() throws Exception {
        validate(null);
        for (Object factory : factories) {
            if (remove.stream().noneMatch(c -> c.factory == factory) && restore.stream().noneMatch(c -> c.factory == factory)
                    && refresh.stream().noneMatch(p -> p.factory == factory)) continue;
            SpringProxyRecreation.locked(factory, () -> applyIn(factory));
        }
        trackedMethods.keySet().removeIf(present::contains);
    }

    private void applyIn(Object factory) throws Exception {
        validate(factory);
        for (Change c : remove) {
            if (c.factory != factory) continue;
            Binding b = c.binding;
            require(call(c.factory, "getBeanDefinition", b.name) == b.definition, b.name + " definition changed");
            SpringAddedBeanReloader.removeDefinition(factory, b.name, b.aliases, null, null);
            var remembered = new LinkedHashMap<>(retired(c.owner));
            remembered.put(b.name,b);
            call(c.owner,"setAttribute",ATTRIBUTE,remembered);
            ReloadEffects.note("original bean " + b.name + " removed");
        }
        for (Change c : restore) {
            if (c.factory != factory) continue;
            Binding b = c.binding;
            checkFree(c.factory,b.name);
            for (String alias : b.aliases) checkFree(c.factory,alias);
            call(c.factory,"registerBeanDefinition",b.name,b.definition);
            for (String alias : b.aliases) call(c.factory,"registerAlias",b.name,alias);
            var remaining = new LinkedHashMap<>(retired(c.owner));
            remaining.remove(b.name);
            if (remaining.isEmpty()) call(c.owner,"removeAttribute",ATTRIBUTE);
            else call(c.owner,"setAttribute",ATTRIBUTE,remaining);
            ReloadEffects.note("original bean " + b.name + " restored");
        }
        for (Change c : restore) {
            if (c.factory == factory && Boolean.TRUE.equals(call(c.binding.definition, "isSingleton"))
                    && !Boolean.TRUE.equals(call(c.binding.definition, "isLazyInit"))) {
                call(factory, "getBean", c.binding.name);
            }
        }
        // Destroying the configuration itself would also destroy unchanged inherited products.
        for (Product p : refresh) {
            if (p.factory != factory) continue;
            call(p.factory,"destroySingleton",p.name);
            call(p.factory,"getBean",p.name);
        }
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalStateException(reason);
    }

    static void refuse(Class<?> type, Throwable cause) {
        String reason = "Original @Bean edit needs a restart: " + Failures.describe(cause);
        RestartLedger.note(type.getName(), reason);
        StatusReporter.warn(reason);
    }
}
