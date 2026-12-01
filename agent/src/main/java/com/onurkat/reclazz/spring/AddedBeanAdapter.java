/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.bootstrap.InjectedNames;
import com.onurkat.reclazz.bootstrap.LookupCapture;
import com.onurkat.reclazz.transform.CallSiteAdapter;
import com.onurkat.reclazz.transform.SafeClassWriter;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/** A factory delegate for a method that reflection cannot see on a stock JDK. */
public final class AddedBeanAdapter {
    static final String BEAN = "Lorg/springframework/context/annotation/Bean;";
    static final String CONFIGURATION = "Lorg/springframework/context/annotation/Configuration;";
    private static final String DEPRECATED = "Ljava/lang/Deprecated;";
    static final String KOTLIN_METADATA = "Lkotlin/Metadata;";
    private static final String QUALIFIER = "Lorg/springframework/beans/factory/annotation/Qualifier;";
    private static final String PRIMARY = "Lorg/springframework/context/annotation/Primary;";
    private static final String VALUE = "Lorg/springframework/beans/factory/annotation/Value;";
    private static final String LAZY = "Lorg/springframework/context/annotation/Lazy;";
    private static final String SCOPE = "Lorg/springframework/context/annotation/Scope;";
    private static final String PROFILE = "Lorg/springframework/context/annotation/Profile;";
    private static final String CONDITIONAL = "Lorg/springframework/context/annotation/Conditional;";
    private static final String ON_PROPERTY = "Lorg/springframework/boot/autoconfigure/condition/ConditionalOnProperty;";
    private static final String ON_BEAN = "Lorg/springframework/boot/autoconfigure/condition/ConditionalOnBean;";
    private static final String ON_MISSING_BEAN = "Lorg/springframework/boot/autoconfigure/condition/ConditionalOnMissingBean;";
    static final Set<String> BOOT_CONDITIONS = Set.of(ON_PROPERTY, ON_BEAN, ON_MISSING_BEAN);
    private static final String PARAMETERS = InjectedNames.PREFIX + "parameters";
    private AddedBeanAdapter() { }

    record Factory(MethodNode method, List<String> names, String init, String destroy,
                   boolean primary, String qualifier, boolean lazy, String scope, String proxyMode, List<String> profiles) {
        String name() { return names.get(0); }
        List<String> aliases() { return names.subList(1, names.size()); }
        boolean prototype() { return "prototype".equals(scope); }
        boolean scoped() { return !prototype() && !"singleton".equals(scope); }
        boolean proxied() { return "TARGET_CLASS".equals(proxyMode) || "INTERFACES".equals(proxyMode); }
        String targetName() { return "scopedTarget." + name(); }
        List<String> registrationNames() {
            if (!proxied()) return names;
            var all = new ArrayList<>(names);
            all.add(targetName());
            return all;
        }
        boolean onDemand() { return lazy || (!proxied() && !"singleton".equals(scope)); }
        boolean conditional() {
            return method.visibleAnnotations != null && method.visibleAnnotations.stream()
                    .anyMatch(a -> a.desc.equals(CONDITIONAL) || BOOT_CONDITIONS.contains(a.desc));
        }
    }
    record Plan(List<Factory> factories, List<String> refused, boolean full) { }

    /** A Boot application is a meta-configuration, outside the direct factory registration contract. */
    static List<String> addedBootApplicationFactories(byte[] bytes, Set<String> added) {
        if (bytes == null || added.isEmpty()) return List.of();
        ClassNode source = new ClassNode();
        new ClassReader(bytes).accept(source, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (annotation(source.visibleAnnotations, "Lorg/springframework/boot/autoconfigure/SpringBootApplication;") == null)
            return List.of();
        List<String> factories = new ArrayList<>();
        for (MethodNode method : source.methods) {
            if (added.contains(method.name + ":" + method.desc) && annotation(method.visibleAnnotations, BEAN) != null)
                factories.add(method.name + method.desc);
        }
        return factories;
    }

    /** Whether this save adds a {@code @Bean} method, whatever its fate. */
    static boolean declaresAddedFactory(byte[] bytes, Set<String> added) {
        if (bytes == null || added == null || added.isEmpty()) return false;
        ClassNode source = new ClassNode();
        new ClassReader(bytes).accept(source, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        for (MethodNode method : source.methods)
            if (added.contains(method.name + ":" + method.desc) && annotation(method.visibleAnnotations, BEAN) != null) return true;
        return false;
    }

    static Plan inspect(byte[] bytes, Set<String> added) {
        return inspect(bytes, added, false);
    }

    static Plan inspect(byte[] bytes, Set<String> added, boolean inheritedLite) {
        return inspect(bytes, added, inheritedLite, null);
    }

    /**
     * {@code live} is the loaded class the bytes were saved for. Without it only the plain shape (a direct
     * {@code @Configuration} with no supertypes and no other class annotation) is accepted; with it, any shape whose
     * class annotations and supertypes are those Spring parsed at startup.
     */
    static Plan inspect(byte[] bytes, Set<String> added, boolean inheritedLite, Class<?> live) {
        return inspect(bytes, added, inheritedLite, live, live, bytes);
    }

    /**
     * {@code owner} is the concrete configuration whose singleton the factory runs on, with its saved bytes (null when
     * none are available). For an inherited factory it differs from the declaring {@code live} type: Spring applies the
     * owner's class-level annotations (a class-level {@code @Lazy}) to every factory it registers, inherited or not.
     */
    static Plan inspect(byte[] bytes, Set<String> added, boolean inheritedLite, Class<?> live,
                        Class<?> owner, byte[] ownerBytes) {
        List<Factory> factories = new ArrayList<>();
        List<String> refused = new ArrayList<>();
        if (bytes == null) return new Plan(factories, refused, false);
        ClassNode source = new ClassNode();
        // Preserve debug argument names just as the added event adapter does.
        new ClassReader(bytes).accept(source, ClassReader.SKIP_FRAMES);
        AnnotationNode config = annotation(source.visibleAnnotations, CONFIGURATION);
        boolean full = config != null && !Boolean.FALSE.equals(value(config, "proxyBeanMethods", true));
        boolean plainAnnotations = !extraAnnotations(source.visibleAnnotations, CONFIGURATION);
        boolean plain = "java/lang/Object".equals(source.superName) && source.interfaces.isEmpty() && plainAnnotations;
        String classProblem = null;
        if (inheritedLite) {
            if (full) classProblem = "requires direct @Configuration, without inheritance or additional class annotations";
            // Supertypes are compared with the live hierarchy by the inherited selection itself.
            else if (!plainAnnotations) classProblem = AddedBeanClassShape.changed(live, bytes, true);
        } else if (config == null) {
            classProblem = "requires direct @Configuration, without inheritance or additional class annotations";
        } else if (!plain) classProblem = AddedBeanClassShape.changed(live, bytes, false);
        // Spring makes every @Bean of a class-level @Lazy configuration lazy unless the method says otherwise.
        // The configuration is the concrete owner, never the ancestor that declares the method.
        boolean classLazy;
        if (owner == live || owner == null) classLazy = lazyFlag(annotation(source.visibleAnnotations, LAZY));
        else if (ownerBytes != null) {
            ClassNode ownerNode = new ClassNode();
            new ClassReader(ownerBytes).accept(ownerNode, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            if (classProblem == null && extraAnnotations(ownerNode.visibleAnnotations, CONFIGURATION))
                classProblem = AddedBeanClassShape.changed(owner, ownerBytes, true);
            classLazy = lazyFlag(annotation(ownerNode.visibleAnnotations, LAZY));
        } else classLazy = loadedLazy(owner);
        boolean inherits = !inheritedLite && live != null && !plain;
        for (MethodNode method : source.methods) {
            if (!added.contains(method.name + ":" + method.desc)) continue;
            AnnotationNode bean = annotation(method.visibleAnnotations, BEAN);
            if (bean == null) continue;
            try {
                if (classProblem != null) throw new IllegalArgumentException(classProblem);
                if (inherits) {
                    String hidden = AddedBeanClassShape.overrides(live, method);
                    if (hidden != null) throw new IllegalArgumentException(hidden);
                }
                Type signature = Type.getMethodType(method.desc);
                if (signature.getReturnType().getSort() != Type.OBJECT
                        || (method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE | Opcodes.ACC_SYNTHETIC)) != 0)
                    throw new IllegalArgumentException("only concrete, object-returning factories are supported");
                requireConcreteParameters(method.signature);
                Type[] arguments = signature.getArgumentTypes();
                if (full && (method.access & Opcodes.ACC_STATIC) == 0
                        && (method.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL)) != 0)
                    throw new IllegalArgumentException("full Configuration instance factories must be overridable");
                for (int i = 0; i < arguments.length; i++)
                    if (arguments[i].getSort() < Type.ARRAY && (method.visibleParameterAnnotations == null
                            || annotation(method.visibleParameterAnnotations[i], VALUE) == null))
                        throw new IllegalArgumentException("primitive factory parameters require direct @Value");
                if (method.visibleParameterAnnotations != null)
                    for (var annotations : method.visibleParameterAnnotations)
                        if (annotations != null && annotations.stream().anyMatch(a -> !a.desc.equals(QUALIFIER) && !a.desc.equals(VALUE)))
                            throw new IllegalArgumentException("only direct @Qualifier and @Value are supported on factory parameters");
                if (signature.getArgumentTypes().length > 0
                        && method.visibleTypeAnnotations != null && !method.visibleTypeAnnotations.isEmpty())
                    throw new IllegalArgumentException("factory type annotations are not supported");
                if (extraAnnotations(method.visibleAnnotations, BEAN, PRIMARY, QUALIFIER, LAZY, SCOPE, PROFILE,
                        CONDITIONAL, ON_PROPERTY, ON_BEAN, ON_MISSING_BEAN))
                    throw new IllegalArgumentException("additional method annotations cannot be applied to the factory delegate");
                AnnotationNode conditional = annotation(method.visibleAnnotations, CONDITIONAL);
                if (conditional != null) {
                    Object conditions = value(conditional, "value", null);
                    if (!(conditions instanceof List<?> types) || types.stream().anyMatch(
                            t -> !(t instanceof Type type) || type.getSort() != Type.OBJECT))
                        throw new IllegalArgumentException("@Conditional requires an explicit condition class array");
                }
                if (bean.values != null) for (int i = 0; i < bean.values.size(); i += 2)
                    if (!Set.of("name", "value", "initMethod", "destroyMethod").contains(bean.values.get(i)))
                        throw new IllegalArgumentException("unsupported @Bean option " + bean.values.get(i));
                List<?> names = (List<?>) value(bean, "name", List.of());
                List<?> aliases = (List<?>) value(bean, "value", List.of());
                if (!names.isEmpty() && !aliases.isEmpty() && !names.equals(aliases))
                    throw new IllegalArgumentException("conflicting @Bean name/value aliases");
                if (names.isEmpty()) names = aliases;
                List<String> beanNames = names.isEmpty() ? List.of(method.name) : names.stream().map(String.class::cast).toList();
                for (String name : beanNames)
                    if (name.isBlank() || name.startsWith("&")) throw new IllegalArgumentException("unsupported bean name or alias");
                if (new HashSet<>(beanNames).size() != beanNames.size())
                    throw new IllegalArgumentException("duplicate bean name or alias in one factory");
                AnnotationNode qualifier = annotation(method.visibleAnnotations, QUALIFIER);
                factories.add(new Factory(method, beanNames, (String) value(bean, "initMethod", ""),
                        (String) value(bean, "destroyMethod", "(inferred)"),
                        annotation(method.visibleAnnotations, PRIMARY) != null,
                        qualifier == null ? null : (String) value(qualifier, "value", ""),
                        annotation(method.visibleAnnotations, LAZY) != null
                                ? lazyFlag(annotation(method.visibleAnnotations, LAZY)) : classLazy,
                        scopeName(annotation(method.visibleAnnotations, SCOPE)),
                        proxyMode(annotation(method.visibleAnnotations, SCOPE)),
                        profileList(annotation(method.visibleAnnotations, PROFILE))));
            } catch (IllegalArgumentException failure) {
                refused.add(method.name + method.desc + ": " + failure.getMessage());
            }
        }
        Map<String, Long> counts = new HashMap<>();
        for (Factory factory : factories) for (String name : factory.registrationNames()) counts.merge(name, 1L, Long::sum);
        factories.removeIf(factory -> {
            String conflict = factory.registrationNames().stream().filter(name -> counts.get(name) > 1).findFirst().orElse(null);
            if (conflict == null) return false;
            refused.add(factory.method().name + factory.method().desc + ": duplicate added bean name or alias '" + conflict + "'");
            return true;
        });
        return new Plan(factories, refused, full);
    }

    private static AnnotationNode annotation(List<AnnotationNode> annotations, String descriptor) {
        return annotations == null ? null : annotations.stream().filter(a -> a.desc.equals(descriptor)).findFirst().orElse(null);
    }

    private static void requireConcreteParameters(String signature) {
        if (signature == null) return;
        new org.objectweb.asm.signature.SignatureReader(signature).accept(new org.objectweb.asm.signature.SignatureVisitor(Opcodes.ASM9) {
            @Override public void visitFormalTypeParameter(String name) { throw new IllegalArgumentException("generic factory methods are unsupported"); }
            @Override public org.objectweb.asm.signature.SignatureVisitor visitParameterType() { return type(false); }
            @Override public org.objectweb.asm.signature.SignatureVisitor visitReturnType() { return type(true); }
            @Override public org.objectweb.asm.signature.SignatureVisitor visitExceptionType() { return type(false); }
            private org.objectweb.asm.signature.SignatureVisitor type(boolean result) {
                return new org.objectweb.asm.signature.SignatureVisitor(Opcodes.ASM9) {
                    @Override public void visitTypeVariable(String name) { throw new IllegalArgumentException("unresolved factory type variable: " + name); }
                    @Override public void visitTypeArgument() { throw new IllegalArgumentException("wildcard factory types are unsupported"); }
                    // A concrete parameterized return (KafkaTemplate<String, Order>) is registered with
                    // its full generic target type; wildcards and type variables have no single meaning.
                    @Override public org.objectweb.asm.signature.SignatureVisitor visitTypeArgument(char wildcard) {
                        if (wildcard != '=') throw new IllegalArgumentException("wildcard factory types are unsupported");
                        return this;
                    }
                    @Override public org.objectweb.asm.signature.SignatureVisitor visitArrayType() { return this; }
                };
            }
        });
    }

    private static boolean extraAnnotations(List<AnnotationNode> annotations, String... allowed) {
        Set<String> supported = Set.of(allowed);
        // Kotlin's compiler metadata describes the members, not the bean, and changes with every added method.
        return annotations != null && annotations.stream().anyMatch(a -> !supported.contains(a.desc)
                && !a.desc.equals(DEPRECATED) && !a.desc.equals(KOTLIN_METADATA));
    }

    private static boolean loadedLazy(Class<?> owner) {
        for (var annotation : owner.getDeclaredAnnotations()) {
            if (!annotation.annotationType().getName().equals("org.springframework.context.annotation.Lazy")) continue;
            try { return !Boolean.FALSE.equals(annotation.annotationType().getMethod("value").invoke(annotation)); }
            catch (ReflectiveOperationException unreadable) { throw new IllegalArgumentException("unreadable class-level @Lazy"); }
        }
        return false;
    }

    private static Object value(AnnotationNode annotation, String key, Object fallback) {
        if (annotation.values != null) for (int i = 0; i < annotation.values.size(); i += 2)
            if (annotation.values.get(i).equals(key)) return annotation.values.get(i + 1);
        return fallback;
    }

    // @Lazy defaults to true; @Lazy(false) turns eager creation back on.
    private static boolean lazyFlag(AnnotationNode lazy) {
        return lazy != null && !Boolean.FALSE.equals(value(lazy, "value", Boolean.TRUE));
    }

    private static String scopeName(AnnotationNode scope) {
        if (scope == null) return "singleton";
        String value = (String) value(scope, "value", "");
        String alias = (String) value(scope, "scopeName", "");
        if (!value.isEmpty() && !alias.isEmpty() && !value.equals(alias))
            throw new IllegalArgumentException("conflicting @Scope value and scopeName");
        String name = value.isEmpty() ? alias : value;
        return name.isEmpty() ? "singleton" : name;
    }

    private static String proxyMode(AnnotationNode scope) {
        if (scope == null) return "NO";
        String[] mode = (String[]) value(scope, "proxyMode", null);
        if (mode == null || mode[1].equals("DEFAULT") || mode[1].equals("NO")) return "NO";
        if (!Set.of("TARGET_CLASS", "INTERFACES").contains(mode[1])
                || Set.of("singleton", "prototype").contains(scopeName(scope)))
            throw new IllegalArgumentException("scoped-proxy mode requires a web or custom scope");
        return mode[1];
    }

    @SuppressWarnings("unchecked")
    private static List<String> profileList(AnnotationNode profile) {
        if (profile == null) return List.of();
        List<String> values = (List<String>) value(profile, "value", List.of());
        for (String expression : values)
            if (expression == null || expression.isBlank())
                throw new IllegalArgumentException("blank @Profile expression");
        return List.copyOf(values);
    }

    // The captured lookup is a capability; this entry point stays package-private.
    static Supplier<?> create(Class<?> owner, Supplier<?> currentConfig, Factory factory) throws Throwable {
        if (Type.getArgumentTypes(factory.method().desc).length != 0)
            throw new IllegalArgumentException("parameterized factory requires an argument resolver");
        return create(owner, currentConfig, factory, (ignored, constructor) -> () -> new Object[0]);
    }

    static Supplier<?> create(Class<?> owner, Supplier<?> currentConfig, Factory factory,
                              BiFunction<Method, MethodHandle, Supplier<Object[]>> argumentResolver) throws Throwable {
        MethodHandles.Lookup lookup = LookupCapture.get(owner);
        if (lookup == null) throw new IllegalStateException("no captured lookup for " + owner.getName());
        String internal = Type.getInternalName(owner);
        String adapter = internal + "$$ReclazzBean";
        String supplier = "Ljava/util/function/Supplier;";
        String target = InjectedNames.PREFIX + "target";
        String arguments = InjectedNames.PREFIX + "arguments";
        Type[] argumentTypes = Type.getArgumentTypes(factory.method().desc);
        boolean isStatic = (factory.method().access & Opcodes.ACC_STATIC) != 0;
        ClassWriter writer = new SafeClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC, adapter, null,
                "java/lang/Object", new String[]{"java/util/function/Supplier"});
        writer.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, target, supplier, null, null).visitEnd();
        writer.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, arguments, supplier, null, null).visitEnd();
        MethodVisitor ctor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(" + supplier + supplier + ")V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitVarInsn(Opcodes.ALOAD, 1);
        ctor.visitFieldInsn(Opcodes.PUTFIELD, adapter, target, supplier);
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitVarInsn(Opcodes.ALOAD, 2);
        ctor.visitFieldInsn(Opcodes.PUTFIELD, adapter, arguments, supplier);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
        MethodVisitor mv = writer.visitMethod(Opcodes.ACC_PUBLIC, "get", "()Ljava/lang/Object;", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, adapter, arguments, supplier);
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/function/Supplier", "get", "()Ljava/lang/Object;", true);
        mv.visitTypeInsn(Opcodes.CHECKCAST, "[Ljava/lang/Object;");
        mv.visitVarInsn(Opcodes.ASTORE, 1);
        if (!isStatic) {
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.GETFIELD, adapter, target, supplier);
            mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/function/Supplier", "get", "()Ljava/lang/Object;", true);
            mv.visitTypeInsn(Opcodes.CHECKCAST, internal);
        }
        for (int i = 0; i < argumentTypes.length; i++) {
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitLdcInsn(i);
            mv.visitInsn(Opcodes.AALOAD);
            Type argument = argumentTypes[i];
            if (argument.getSort() >= Type.ARRAY) mv.visitTypeInsn(Opcodes.CHECKCAST, argument.getInternalName());
            else {
                String wrapper = switch (argument.getSort()) {
                    case Type.BOOLEAN -> "Boolean"; case Type.BYTE -> "Byte"; case Type.CHAR -> "Character";
                    case Type.SHORT -> "Short"; case Type.INT -> "Integer"; case Type.LONG -> "Long";
                    case Type.FLOAT -> "Float"; case Type.DOUBLE -> "Double";
                    default -> throw new IllegalArgumentException("unsupported primitive parameter");
                };
                mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/" + wrapper);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/" + wrapper,
                        argument.getClassName() + "Value", "()" + argument.getDescriptor(), false);
            }
        }
        Handle bootstrap = new Handle(Opcodes.H_INVOKESTATIC,
                "com/onurkat/reclazz/bootstrap/ReclazzBootstrap", isStatic ? "bootstrapStaticMethod" : "bootstrapBody",
                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;"
                        + "Ljava/lang/invoke/MethodType;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/invoke/CallSite;", false);
        mv.visitInvokeDynamicInsn(factory.method().name,
                isStatic ? factory.method().desc : "(" + Type.getDescriptor(owner) + factory.method().desc.substring(1),
                bootstrap, internal, CallSiteAdapter.descHash(factory.method().desc));
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        MethodVisitor metadata = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC,
                PARAMETERS, factory.method().desc, factory.method().signature, null);
        int parameterSlot = isStatic ? 0 : 1;
        for (int i = 0; i < argumentTypes.length; i++) {
            String name = null;
            int access = 0;
            if (factory.method().parameters != null && i < factory.method().parameters.size()) {
                var parameter = factory.method().parameters.get(i);
                name = parameter.name;
                access = parameter.access;
            } else if (factory.method().localVariables != null) {
                int slot = parameterSlot;
                name = factory.method().localVariables.stream().filter(v -> v.index == slot)
                        .map(v -> v.name).findFirst().orElse(null);
            }
            metadata.visitParameter(name, access);
            parameterSlot += argumentTypes[i].getSize();
            if (factory.method().visibleParameterAnnotations != null
                    && i < factory.method().visibleParameterAnnotations.length
                    && factory.method().visibleParameterAnnotations[i] != null)
                for (var annotation : factory.method().visibleParameterAnnotations[i])
                    annotation.accept(metadata.visitParameterAnnotation(i, annotation.desc, true));
        }
        // Read only for parameter metadata; never used to invoke application code.
        metadata.visitCode();
        metadata.visitInsn(Opcodes.ACONST_NULL);
        metadata.visitInsn(Opcodes.ARETURN);
        metadata.visitMaxs(0, 0);
        metadata.visitEnd();
        writer.visitEnd();
        MethodHandles.Lookup hidden = lookup.defineHiddenClass(writer.toByteArray(), true, MethodHandles.Lookup.ClassOption.NESTMATE);
        Class<?>[] parameters = MethodType.fromMethodDescriptorString(factory.method().desc, owner.getClassLoader()).parameterArray();
        Method reflected = hidden.lookupClass().getDeclaredMethod(PARAMETERS, parameters);
        MethodHandle descriptor = argumentTypes.length == 0 ? null : AddedBeanDependencyDescriptor.constructor(lookup,
                Class.forName("org.springframework.core.MethodParameter", false, owner.getClassLoader()));
        Supplier<Object[]> resolved = argumentResolver.apply(reflected, descriptor);
        return (Supplier<?>) hidden.findConstructor(hidden.lookupClass(), MethodType.methodType(void.class, Supplier.class, Supplier.class))
                .invoke(currentConfig, resolved);
    }
}
