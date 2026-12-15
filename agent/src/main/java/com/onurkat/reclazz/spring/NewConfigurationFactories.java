/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Prepare just the newly compiled configuration with its own Spring's configuration parser. */
final class NewConfigurationFactories {
    private static final String CONTEXT = "org.springframework.context.annotation.";
    private static final String BEANS = "org.springframework.beans.factory.";
    private static final String BOOT = "org.springframework.boot.autoconfigure.condition.";

    private final ClassLoader spring;
    private final Method metadata;
    private final Class<?> definitions;

    private NewConfigurationFactories(ClassLoader spring) throws ReflectiveOperationException {
        this.spring = spring;
        metadata = type("org.springframework.core.annotation.AnnotatedElementUtils")
                .getMethod("getMergedAnnotationAttributes", AnnotatedElement.class, String.class);
        definitions = type(BEANS + "config.BeanDefinition");
    }

    static NewConfigurationFactories forType(Class<?> candidate, ClassLoader spring) throws ReflectiveOperationException {
        NewConfigurationFactories registration = new NewConfigurationFactories(spring);
        return registration.attributes(candidate, CONTEXT + "Configuration") != null
                && (registration.attributes(candidate, CONTEXT + "Profile") != null
                || registration.attributes(candidate, BOOT + "ConditionalOnProperty") != null
                || registration.attributes(candidate, BOOT + "ConditionalOnExpression") != null) ? registration : null;
    }

    static SpringNewBeanRegistrar.Outcome refuse(Class<?> owner, Throwable problem) {
        Throwable reason = problem;
        while (reason.getCause() != null && reason.getCause() != reason) reason = reason.getCause();
        String message = "New configuration " + owner.getName() + ": " + reason + "; restart required";
        RestartLedger.note(owner.getName(), message);
        StatusReporter.warn(message);
        return SpringNewBeanRegistrar.Outcome.CONFIGURATION_REFUSED;
    }

    SpringNewBeanRegistrar.Outcome apply(Class<?> owner, byte[] bytes, Object context, Object factory) {
        try {
            Object metadataDefinition = type(BEANS+"annotation.AnnotatedGenericBeanDefinition")
                    .getConstructor(Class.class).newInstance(owner);
            ClassLoader loader = (ClassLoader)factory.getClass().getMethod("getBeanClassLoader").invoke(factory);
            if (SpringComponentConditions.shouldSkip(metadataDefinition, context, factory, loader, spring)) {
                StatusReporter.info("New component " + owner.getName() + " conditions did not match; no definition registered.");
                return SpringNewBeanRegistrar.Outcome.FILTERED;
            }
            SpringNewBeanRegistrar.Stereotype config = SpringNewBeanRegistrar.resolveStereotype(owner,factory,spring);
            if (config == null) throw new IllegalArgumentException("configuration stereotype metadata unavailable");
            register(owner, bytes, config, context, factory);
            StatusReporter.success("New bean registered: '" + config.beanName() + "' (" + owner.getName()
                    + "), configuration and active factory products registered.");
            return SpringNewBeanRegistrar.Outcome.REGISTERED;
        } catch (Exception | LinkageError failure) {
            return refuse(owner, failure);
        }
    }

    private Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, false, spring);
    }

    private Map<?, ?> attributes(AnnotatedElement member, String annotation) throws ReflectiveOperationException {
        return (Map<?, ?>) metadata.invoke(null, member, annotation);
    }

    private void preflightScope(AnnotatedElement element) throws ReflectiveOperationException {
        Map<?, ?> scope = attributes(element, CONTEXT + "Scope");
        if (scope == null) return;
        if (!Set.of("", "singleton").contains(scope.get("scopeName"))
                || !Set.of("NO","DEFAULT").contains(scope.get("proxyMode").toString()))
            throw new IllegalArgumentException("unsupported scope on " + element);
    }

    private void preflightConditions(AnnotatedElement element) throws ReflectiveOperationException {
        Map<?, ?> conditional = attributes(element, CONTEXT + "Conditional");
        if (conditional == null) return;
        // Inspect each annotation separately: a method can carry both a property and a registry condition.
        for (var annotation : element.getAnnotations()) {
            Class<?> tag = annotation.annotationType();
            if (tag.getName().equals(CONTEXT + "Conditional"))
                throw new IllegalArgumentException("custom @Conditional on " + element);
            Map<?, ?> condition = attributes(tag, CONTEXT + "Conditional");
            if (condition == null) continue;
            for (Class<?> evaluator : (Class<?>[]) condition.get("value")) {
                if (!Set.of(CONTEXT+"ProfileCondition",BOOT+"OnPropertyCondition",BOOT+"OnExpressionCondition")
                        .contains(evaluator.getName()))
                    throw new IllegalArgumentException("unsupported @" + tag.getSimpleName() + " on " + element);
            }
        }
    }

    private boolean nestedConfiguration(Class<?> member) throws ReflectiveOperationException {
        if (SpringNewBeanRegistrar.hasStereotype(member, spring)) return true;
        for (String name : List.of("Import", "ImportResource", "ComponentScan", "ComponentScans"))
            if (attributes(member, CONTEXT + name) != null) return true;
        for (Method method : member.getDeclaredMethods())
            if (attributes(method, CONTEXT + "Bean") != null) return true;
        return false;
    }

    private record Product(String method, List<String> aliases) {}

    private Map<String, Product> preflight(Class<?> owner, byte[] bytes, Object context, Object factory,
                                            String configName) throws ReflectiveOperationException {
        for (String directive : List.of("Import","ImportResource","ComponentScan","ComponentScans","PropertySource","PropertySources")) {
            if (attributes(owner, CONTEXT + directive) != null) throw new IllegalArgumentException("@"+directive+" on "+owner.getName());
        }
        if (owner.getSuperclass() != Object.class || owner.getInterfaces().length != 0)
            throw new IllegalArgumentException("configuration inheritance on " + owner.getName());
        for (Class<?> nested : owner.getDeclaredClasses()) {
            if (nestedConfiguration(nested))
                throw new IllegalArgumentException("nested component " + nested.getName());
        }
        SpringAddedBeanReloader.rejectInfrastructure(owner, spring);
        preflightScope(owner);
        preflightConditions(owner);
        Set<String> factoryMethods = new HashSet<>();
        Map<String, Product> products = new LinkedHashMap<>();
        Set<String> names = new HashSet<>(Set.of(configName));
        ClassNode saved = new ClassNode();
        new ClassReader(bytes).accept(saved, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        for (Method method : owner.getDeclaredMethods()) {
            if (method.isSynthetic() || method.isBridge()) continue;
            Map<?, ?> bean = attributes(method, CONTEXT + "Bean");
            if (bean == null) continue;
            if (!factoryMethods.add(method.getName())) throw new IllegalArgumentException("overloaded factory " + method.getName());
            preflightScope(method);
            preflightConditions(method);
            try {
                SpringAddedBeanReloader.rejectInfrastructure(method.getReturnType(), spring);
            } catch (IllegalArgumentException infrastructure) {
                throw new IllegalArgumentException(method.getName() + ": " + infrastructure.getMessage());
            }
            if (attributes(method, CONTEXT + "Conditional") != null) {
                MethodNode exact = saved.methods.stream()
                        .filter(m -> m.name.equals(method.getName()) && m.desc.equals(Type.getMethodDescriptor(method)))
                        .findFirst().orElseThrow(() -> new IllegalArgumentException("missing factory " + method.getName()));
                if (SpringBeanConditions.shouldSkip(bytes, exact, context, factory, spring)) continue;
            }
            String[] declared = (String[]) bean.get("name");
            List<String> bindings = declared.length == 0 ? List.of(method.getName()) : List.of(declared);
            for (String name : bindings)
                if (!names.add(name)) throw new IllegalArgumentException("duplicate configuration binding " + name);
            products.put(bindings.get(0), new Product(method.getName(), bindings.subList(1, bindings.size())));
        }
        return products;
    }

    private record Entry(String name, Object definition, List<String> aliases, boolean eager) {}

    private void register(Class<?> owner, byte[] bytes, SpringNewBeanRegistrar.Stereotype config, Object context, Object factory)
            throws Exception {
        Map<String, Product> products = preflight(owner, bytes, context, factory, config.beanName());
        Class<?> registry = type(BEANS+"support.BeanDefinitionRegistry");
        Class<?> listable = type(BEANS+"config.ConfigurableListableBeanFactory");
        Class<?> stageType = type(BEANS+"support.DefaultListableBeanFactory");
        if (!stageType.isInstance(factory)) throw new IllegalArgumentException("unsupported owning bean factory");
        Object stage = stageType.getConstructor(type(BEANS+"BeanFactory")).newInstance(factory);
        ClassLoader application = (ClassLoader)stageType.getMethod("getBeanClassLoader").invoke(factory);
        stageType.getMethod("setBeanClassLoader",ClassLoader.class).invoke(stage,application);
        stageType.getMethod("setAllowBeanDefinitionOverriding",boolean.class).invoke(stage,false);
        Method add = registry.getMethod("registerBeanDefinition",String.class,definitions);
        // Native component scanning reads the compiler's file. Reflection on a watched
        // class can also expose synthetic copies of the annotated factory methods.
        Class<?> readers = type("org.springframework.core.type.classreading.SimpleMetadataReaderFactory");
        Object readerFactory = readers.getConstructor(ClassLoader.class).newInstance(application);
        Object resource = type("org.springframework.core.io.ByteArrayResource").getConstructor(byte[].class).newInstance((Object)bytes);
        Object reader = readers.getMethod("getMetadataReader", type("org.springframework.core.io.Resource")).invoke(readerFactory,resource);
        Object scanned = type(CONTEXT+"ScannedGenericBeanDefinition")
                .getConstructor(type("org.springframework.core.type.classreading.MetadataReader")).newInstance(reader);
        type(CONTEXT+"AnnotationConfigUtils").getMethod("processCommonDefinitionAnnotations",type(BEANS+"annotation.AnnotatedBeanDefinition"))
                .invoke(null,scanned);
        add.invoke(stage,config.beanName(),scanned);
        Class<?> parserType = type(CONTEXT+"ConfigurationClassPostProcessor");
        Object parser = parserType.getConstructor().newInstance();
        parserType.getMethod("setBeanClassLoader",ClassLoader.class).invoke(parser,application);
        parserType.getMethod("setEnvironment",type("org.springframework.core.env.Environment"))
                .invoke(parser,context.getClass().getMethod("getEnvironment").invoke(context));
        parserType.getMethod("setResourceLoader",type("org.springframework.core.io.ResourceLoader")).invoke(parser,context);
        parserType.getMethod("postProcessBeanDefinitionRegistry",registry).invoke(parser,stage);
        parserType.getMethod("postProcessBeanFactory",listable).invoke(parser,stage);

        List<Entry> entries = new ArrayList<>();
        for (String name : (String[])registry.getMethod("getBeanDefinitionNames").invoke(stage)) {
            Object def = registry.getMethod("getBeanDefinition",String.class).invoke(stage,name);
            Product expected = products.get(name);
            if (!name.equals(config.beanName()) && (expected == null ||
                    !expected.method().equals(definitions.getMethod("getFactoryMethodName").invoke(def))))
                throw new IllegalArgumentException("unexpected staged definition " + name);
            boolean singleton = (boolean)definitions.getMethod("isSingleton").invoke(def);
            if (!singleton) throw new IllegalArgumentException("unsupported scope for "+name);
            boolean eager = !(boolean)definitions.getMethod("isLazyInit").invoke(def);
            String[] aliases = (String[])registry.getMethod("getAliases",String.class).invoke(stage,name);
            if (expected != null && !new HashSet<>(Arrays.asList(aliases)).equals(new HashSet<>(expected.aliases())))
                throw new IllegalArgumentException("staged aliases differ for " + name);
            entries.add(new Entry(name,def,List.of(aliases),eager));
        }
        if (entries.size() != products.size() + 1)
            throw new IllegalArgumentException("staged factory products differ from active factory methods");
        if (entries.stream().noneMatch(e->e.name().equals(config.beanName())))
            throw new IllegalArgumentException("staged configuration condition differs from the owning context");
        SpringProxyRecreation.locked(factory, () -> publish(entries, factory, stageType, add));
    }

    private static void publish(List<Entry> entries, Object factory, Class<?> factoryType, Method add) throws Exception {
        Method inUse = factoryType.getMethod("isBeanNameInUse",String.class);
        Method inherited = factoryType.getMethod("containsBean",String.class);
        for (Entry entry : entries) {
            List<String> names = new ArrayList<>(entry.aliases());
            names.add(entry.name());
            for (String name : names) {
                if ((boolean)inUse.invoke(factory,name) || (boolean)inherited.invoke(factory,name))
                    throw new IllegalArgumentException("bean name or alias already in use: " + name);
            }
        }
        Method alias = factoryType.getMethod("registerAlias",String.class,String.class);
        List<Entry> installed = new ArrayList<>();
        try {
            for (Entry entry : entries) {
                add.invoke(factory,entry.name(),entry.definition());
                installed.add(entry);
                for (String a : entry.aliases()) alias.invoke(factory,entry.name(),a);
            }
            Method get = factoryType.getMethod("getBean",String.class);
            for (Entry entry : installed) if (entry.eager()) get.invoke(factory,entry.name());
        } catch (Exception | LinkageError failure) {
            for (int i=installed.size()-1;i>=0;i--) {
                Entry entry = installed.get(i);
                try {
                    if ((boolean)factoryType.getMethod("containsBeanDefinition",String.class).invoke(factory,entry.name())
                            && factoryType.getMethod("getBeanDefinition",String.class).invoke(factory,entry.name())==entry.definition())
                        SpringAddedBeanReloader.removeDefinition(factory,entry.name(),entry.aliases(),null,null);
                } catch (Exception recovery) {failure.addSuppressed(recovery);}
            }
            throw failure;
        }
    }
}
