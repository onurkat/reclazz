/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring.xml;

import static com.onurkat.reclazz.spring.xml.XmlAliasPublication.call;
import static com.onurkat.reclazz.spring.xml.XmlAliasPublication.require;

import com.onurkat.reclazz.util.Reflect;
import java.beans.Introspector;
import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.util.*;

/** Inspect unresolved metadata without initializing lazy beans or invoking application setters. */
final class XmlAliasReferences {
    private static final String SUPPORT = "org.springframework.beans.factory.support.";
    private static final String ANNOTATION = "org.springframework.beans.factory.annotation.";
    private static final Set<String> RESOLVERS = Set.of(SUPPORT + "SimpleAutowireCandidateResolver",
            SUPPORT + "GenericTypeAwareAutowireCandidateResolver", ANNOTATION + "QualifierAnnotationAutowireCandidateResolver",
            "org.springframework.context.annotation.ContextAnnotationAutowireCandidateResolver");

    private static final Set<String> LOOKUPS = Set.of("getBean", "containsBean", "containsBeanDefinition",
            "isTypeMatch", "getType", "getAliases", "getBeansOfType", "getBeanNamesForType",
            "getBeanProvider", "isSingleton", "isPrototype");
    // Spring Integration 6.4.4 uses this fixed bean lookup for channel, scheduler and header defaults.
    private static final String INTEGRATION_CONTEXT = "T(org.springframework.integration.context.IntegrationContextUtils)";
    private final Set<String> checkedExpressions = new HashSet<>();
    private Object parser;
    private Object template;
    private Method parseTemplate;

    private final Object factory;
    private final String alias;
    private final ClassLoader loader;
    private final Set<Class<?>> inspected = new HashSet<>();
    private final boolean visible;
    private String bean;
    private Map<Class<?>, List<InjectionCheck>> declarations;
    private List<InjectionCheck> recording;

    /** Shared only by the scanners in one removal save. Factories resolve annotations through their own loader. */
    static final class RemovalMetadata {
        final XmlAliasPublication.RemovalMethods methods = new XmlAliasPublication.RemovalMethods();
        private final Map<ClassLoader, Map<Class<?>, List<InjectionCheck>>> loaders = new IdentityHashMap<>();
    }

    @FunctionalInterface
    private interface InjectionCheck {
        void apply(XmlAliasReferences scan) throws Exception;
    }
    private XmlClassConsumers classChange;
    private boolean rawDefinitions;
    private XmlAliasPublication.RemovalMethods rawMethods;
    private XmlAliasRepairs repairs;

    private XmlAliasReferences(Object factory, String alias, boolean visible) {
        this.factory = factory;
        this.alias = alias;
        this.visible = visible;
        this.loader = factory.getClass().getClassLoader();
    }

    static void check(Object factory, String alias) throws Exception {
        check(factory, alias, true);
    }

    static void check(Object factory, String alias, boolean visible) throws Exception {
        new XmlAliasReferences(factory, alias, visible).check();
    }

    static void checkRemoval(Object factory, String name) throws Exception {
        checkRemoval(factory, name, null);
    }

    static void checkRemoval(Object factory, String name, RemovalMetadata metadata) throws Exception {
        var scan = new XmlAliasReferences(factory, name, true);
        if (metadata != null) {
            scan.rawMethods = metadata.methods;
            scan.declarations = metadata.loaders.computeIfAbsent(scan.loader, ignored -> new IdentityHashMap<>());
        }
        // Raw definitions: a created bean whose property this save edited keeps its cached merged
        // definition, which still shows the old value. Every raw definition, abstract parents
        // included, is scanned, so an inherited reference is found in its parent.
        scan.rawDefinitions = true;
        scan.check();
        Method getType = Reflect.findMethod(factory.getClass(), "getType", String.class, boolean.class);
        require(getType != null, "non-initializing type inspection unavailable");
        for (String candidate : (String[])call(factory, "getBeanDefinitionNames")) {
            if (candidate.equals(name) || Boolean.TRUE.equals(call(factory, "containsSingleton", candidate))) continue;
            scan.bean = candidate;
            scan.inspect((Class<?>)getType.invoke(factory, candidate, false));
        }
    }

    static void checkClass(Object factory, String name, XmlClassConsumers change) throws Exception {
        var scan = new XmlAliasReferences(factory,name,true);
        scan.classChange = change;
        scan.check();
    }

    static void inspectRepairs(Object factory, String alias, XmlAliasRepairs repairs) throws Exception {
        var scan = new XmlAliasReferences(factory, alias, true);
        scan.repairs = repairs;
        scan.check();
    }

    static boolean standardResolver(Object factory) throws Exception {
        return RESOLVERS.contains(call(factory, "getAutowireCandidateResolver").getClass().getName());
    }

    private void check() throws Exception {
        if (classChange == null) require(standardResolver(factory),
                "custom autowire candidate resolver");
        for (String name : (String[])rawCall(factory, "getBeanDefinitionNames")) {
            bean = name;
            Object definition = rawCall(factory, rawDefinitions ? "getBeanDefinition" : "getMergedBeanDefinition", name);
            definition(definition, Collections.newSetFromMap(new IdentityHashMap<>()), name);
        }
        rawMethods = null;
        if (classChange != null) return;
        for (String name : (String[])call(factory, "getSingletonNames")) {
            bean = name;
            Object singleton = call(factory, "getSingleton", name);
            require(singleton != null, "singleton changed while inspecting " + name);
            if (repairs != null) inspected.clear();
            inspectInstance(singleton);
            if (is(singleton, "org.springframework.beans.factory.FactoryBean")) {
                Object cached = call(factory, "getCachedObjectForFactoryBean", name);
                if (cached != null) inspectInstance(cached);
            }
        }
    }

    private void inspectInstance(Object instance) throws Exception {
        Class<?> type = instance.getClass();
        try {
            Class<?> aop = Class.forName("org.springframework.aop.support.AopUtils", false, loader);
            type = (Class<?>)aop.getMethod("getTargetClass", Object.class).invoke(null, instance);
        } catch (ClassNotFoundException standaloneFactory) { /* No Spring AOP on this classpath. */ }
        inspect(type);
    }

    private Object rawCall(Object object, String name, String... arguments) throws ReflectiveOperationException {
        return XmlAliasPublication.invoke(rawMethods, object, name, arguments);
    }

    private void definition(Object def, Set<Object> seen, String registeredName) throws Exception {
        String consumer = registeredName == null ? bean : registeredName;
        referenced(rawCall(def, "getFactoryBeanName"));
        String[] depends = (String[])rawCall(def, "getDependsOn");
        if (depends != null) for (String dependency : depends) referenced(dependency);
        Object props = rawCall(def, "getPropertyValues");
        for (Object entry : (Object[])rawCall(props, "getPropertyValues")) {
            Object raw = rawCall(entry, "getValue");
            if (classChange != null && classChange.matchesReference(raw,alias)) {
                classChange.checkNamedConsumer(def,registeredName,consumer);
                classChange.setter(def,consumer,(String)rawCall(entry,"getName"));
            } else if (classChange != null && classChange.listElementReference(raw,alias)) {
                // A list element (a converter's populator): a restart builds the list with the new
                // bean, and the setter's element type must take it.
                classChange.checkNamedConsumer(def,registeredName,consumer);
                classChange.listSetter(def,consumer,(String)rawCall(entry,"getName"));
                for (Object item : (Collection<?>) raw) if (!classChange.matchesReference(item,alias)) value(item, seen);
            } else if (registeredName != null && objectReference(raw)) {
                repairs.property(bean, (String)rawCall(entry,"getName"), raw);
            } else if (registeredName != null && collectionReference(raw)) {
                // A map value or list element naming the alias, as SAP Commerce populator maps do.
                repairs.collection(bean, (String)rawCall(entry,"getName"), raw);
                if (raw instanceof Map<?, ?> map) for (var item : map.entrySet()) {
                    value(item.getKey(), seen);
                    if (!objectReference(item.getValue())) value(item.getValue(), seen);
                } else for (Object item : (Collection<?>) raw) if (!objectReference(item)) value(item, seen);
            } else value(raw,seen);
        }
        Object args = rawCall(def, "getConstructorArgumentValues");
        var indexed = (Map<?,?>)rawCall(args,"getIndexedArgumentValues");
        var generic = (Collection<?>)rawCall(args,"getGenericArgumentValues");
        int count = indexed.size() + generic.size();
        for (var arg : indexed.entrySet()) {
            Object raw = rawCall(arg.getValue(),"getValue");
            if (classChange != null && classChange.matchesReference(raw,alias)) {
                classChange.checkNamedConsumer(def,registeredName,consumer);
                classChange.constructor(def,consumer,(Integer)arg.getKey(),count);
            } else if (registeredName != null && objectReference(raw)) {
                repairs.recreate(bean);
            } else value(raw,seen);
        }
        for (Object holder : generic) {
            Object raw = rawCall(holder,"getValue");
            if (classChange != null && classChange.matchesReference(raw,alias)) {
                classChange.checkNamedConsumer(def,registeredName,consumer);
                classChange.constructor(def,consumer,count==1?0:-1,count);
            } else if (registeredName != null && objectReference(raw)) {
                repairs.recreate(bean);
            } else value(raw,seen);
        }
        if (classChange != null) classChange.autowiring(def,registeredName,consumer,count);
        Object overrides = rawCall(def, "getMethodOverrides");
        for (Object override : (Set<?>)rawCall(overrides, "getOverrides")) {
            if (is(override, SUPPORT + "LookupOverride")) referenced(rawCall(override, "getBeanName"));
            else if (is(override, SUPPORT + "ReplaceOverride")) referenced(rawCall(override, "getMethodReplacerBeanName"));
            else throw new IllegalStateException("unknown method override on " + bean);
        }
        if (Integer.valueOf(1).equals(rawCall(def, "getResolvedAutowireMode"))) {
            Class<?> type;
            if (registeredName != null) {
                Method getType = Reflect.findMethod(factory.getClass(), "getType", String.class, boolean.class);
                require(getType != null, "bean type inspection unavailable");
                type = (Class<?>)getType.invoke(factory, registeredName, false);
                require(type != null, "by-name property type unavailable for " + bean);
            } else if (rawCall(def, "getFactoryMethodName") != null) {
                throw new IllegalStateException("nested by-name factory product type unavailable for " + bean);
            } else if (Boolean.TRUE.equals(rawCall(def, "hasBeanClass"))) type = (Class<?>)rawCall(def, "getBeanClass");
            else type = Class.forName((String)rawCall(def, "getBeanClassName"), false,
                    (ClassLoader)rawCall(factory, "getBeanClassLoader"));
            for (var property : Introspector.getBeanInfo(type).getPropertyDescriptors())
                if (property.getWriteMethod() != null) referenced(property.getName());
        }
        if (classChange != null) return;
        // Spring keeps the resolved factory method on the merged definition only; a property edit
        // of this save does not change it, so the merged one answers even in a raw-definition scan.
        Object resolved = rawDefinitions && registeredName != null ? rawCall(factory, "getMergedBeanDefinition", registeredName) : def;
        if (Reflect.findMethod(resolved.getClass(), "getResolvedFactoryMethod") != null) {
            Method method = (Method)rawCall(resolved, "getResolvedFactoryMethod");
            if (method != null) executable(method, true);
            else if (registeredName != null && rawCall(def, "getFactoryMethodName") != null
                    && Boolean.TRUE.equals(rawCall(factory, "containsSingleton", registeredName)))
                throw new IllegalStateException("factory method metadata unavailable for " + bean);
        }
    }

    private boolean objectReference(Object raw) throws Exception {
        return repairs != null && raw != null && is(raw, "org.springframework.beans.factory.config.RuntimeBeanReference")
                && alias.equals(rawCall(raw, "getBeanName")) && !Boolean.TRUE.equals(rawCall(raw, "isToParent"));
    }

    /** A Spring-managed map, list or set with a direct reference to the alias among its top-level values. */
    private boolean collectionReference(Object raw) throws Exception {
        if (repairs == null || raw == null) return false;
        if (is(raw, SUPPORT + "ManagedMap")) {
            for (Object value : ((Map<?, ?>) raw).values()) if (objectReference(value)) return true;
        } else if (is(raw, SUPPORT + "ManagedList") || is(raw, SUPPORT + "ManagedSet")) {
            for (Object value : (Collection<?>) raw) if (objectReference(value)) return true;
        }
        return false;
    }

    private void value(Object v, Set<Object> seen) throws Exception {
        if (v == null || !seen.add(v)) return;
        String config = "org.springframework.beans.factory.config.";
        if (v instanceof String s) expression(s);
        else if (repairs != null && is(v, config + "RuntimeBeanNameReference")) return;
        else if (is(v, config + "RuntimeBeanReference") || is(v, config + "RuntimeBeanNameReference")) {
            if (classChange != null) classChange.referenceType(v,bean);
            Object name = rawCall(v, "getBeanName");
            if (name instanceof String s) {
                expression(s);
                String resolved = (String)rawCall(factory, "resolveEmbeddedValue", s);
                require(resolved != null, "unresolved reference on " + bean);
                expression(resolved);
                referenced(resolved.startsWith("&") ? resolved.substring(1) : resolved);
            }
        } else if (is(v, config + "TypedStringValue")) value(rawCall(v, "getValue"), seen);
        else if (is(v, config + "BeanDefinitionHolder")) value(rawCall(v, "getBeanDefinition"), seen);
        else if (is(v, config + "BeanDefinition")) definition(v, seen, null);
        else if (v instanceof Map<?, ?> map) {
            for (var entry : map.entrySet()) { value(entry.getKey(), seen); value(entry.getValue(), seen); }
        } else if (v instanceof Iterable<?> items) {
            for (Object item : items) value(item, seen);
        } else if (v instanceof Object[] items) {
            for (Object item : items) value(item, seen);
        }
    }

    private boolean is(Object object, String name) throws ClassNotFoundException {
        return Class.forName(name, false, loader).isInstance(object);
    }

    private void referenced(Object name) {
        require(!alias.equals(name), "name referenced by bean " + bean);
    }

    private void expression(String text) throws Exception {
        if (classChange != null && !text.contains(alias)) return;
        if (!text.contains("#{") || !visible && !text.contains(alias) || !checkedExpressions.add(text)) return;
        try {
            if (parser == null) {
                Class<?> context = Class.forName("org.springframework.expression.ParserContext", false, loader);
                template = context.getField("TEMPLATE_EXPRESSION").get(null);
                parser = Class.forName("org.springframework.expression.spel.standard.SpelExpressionParser", true, loader)
                        .getConstructor().newInstance();
                parseTemplate = parser.getClass().getMethod("parseExpression", String.class, context);
            }
            inspectPart(parseTemplate.invoke(parser, text, template));
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("unreadable bean expression on " + bean, failure);
        }
    }

    private void inspectPart(Object part) throws Exception {
        switch (part.getClass().getName()) {
            case "org.springframework.expression.common.CompositeStringExpression" -> {
                for (Object segment : (Object[]) rawCall(part, "getExpressions")) inspectPart(segment);
            }
            case "org.springframework.expression.common.LiteralExpression" -> { }
            case "org.springframework.expression.spel.standard.SpelExpression" -> inspectNode(rawCall(part, "getAST"), true);
            default -> throw new IllegalStateException("unknown bean expression on " + bean);
        }
    }

    private void inspectNode(Object node, boolean atRoot) throws Exception {
        String kind = node.getClass().getSimpleName();
        int count = (int) rawCall(node, "getChildCount");
        if (kind.equals("CompoundExpression") && count == 4 && integrationProperty(node)) {
            referenced("integrationGlobalProperties");
            referenced("beanFactory");
            return;
        }
        boolean sensitive = switch (kind) {
            case "BeanReference" -> {
                Object name = Reflect.readField(node, "beanName");
                yield count != 0 || !(name instanceof String literal)
                        || alias.equals(literal) || ("&" + alias).equals(literal) || contextName(literal);
            }
            case "PropertyOrFieldReference" -> {
                String name = (String) rawCall(node, "getName");
                yield contextName(name) || atRoot && alias.equals(name);
            }
            case "VariableReference" -> {
                Object name = Reflect.readField(node, "name");
                yield !(name instanceof String variable) || contextName(variable)
                        || variable.equals("root") || atRoot && variable.equals("this");
            }
            case "MethodReference" -> LOOKUPS.contains(rawCall(node, "getName"));
            case "Indexer" -> atRoot;
            default -> false;
        };
        require(!sensitive, "bean expression on " + bean + " (" + kind + ")");
        for (int i = 0; i < count; i++) {
            Object child = node.getClass().getMethod("getChild", int.class).invoke(node, i);
            // Sections following the head use its target. Method arguments are separate expressions.
            boolean childRoot = kind.equals("CompoundExpression") ? atRoot && i == 0 : true;
            inspectNode(child, childRoot);
        }
    }

    private boolean integrationProperty(Object chain) throws Exception {
        Method child = chain.getClass().getMethod("getChild", int.class);
        Object type = child.invoke(chain, 0);
        if (!type.getClass().getSimpleName().equals("TypeReference")
                || !INTEGRATION_CONTEXT.equals(rawCall(type, "toStringAST"))) return false;
        Object factoryLookup = child.invoke(chain, 1);
        Object properties = child.invoke(chain, 2);
        Object read = child.invoke(chain, 3);
        if (!factoryLookup.getClass().getSimpleName().equals("MethodReference")
                || !"getIntegrationProperties(beanFactory)".equals(rawCall(factoryLookup, "toStringAST"))
                || !properties.getClass().getSimpleName().equals("MethodReference")
                || !"toProperties()".equals(rawCall(properties, "toStringAST"))
                || !read.getClass().getSimpleName().equals("MethodReference")
                || !"getProperty".equals(rawCall(read, "getName")) || (int) rawCall(read, "getChildCount") != 1) return false;
        Object key = read.getClass().getMethod("getChild", int.class).invoke(read, 0);
        return key.getClass().getSimpleName().equals("StringLiteral");
    }

    private static boolean contextName(String name) {
        return name.equals("beanFactory") || name.equals("applicationContext") || name.equals("__beanFactory");
    }

    private void inspect(Class<?> type) throws Exception {
        if (type == null || !inspected.add(type)) return;
        if (type.getClassLoader() == null) return;
        if (declarations == null) {
            inspectDeclarations(type);
        } else {
            List<InjectionCheck> cached = declarations.get(type);
            if (cached == null) {
                recording = new ArrayList<>();
                try {
                    inspectDeclarations(type);
                    // Publish only the complete ordered checks of a successful first visit.
                    declarations.put(type, List.copyOf(recording));
                } finally {
                    recording = null;
                }
            } else {
                for (InjectionCheck check : cached) check.apply(this);
            }
        }
        inspect(type.getSuperclass());
        for (Class<?> face : type.getInterfaces()) inspect(face);
    }

    private void inspectDeclarations(Class<?> type) throws Exception {
        for (Field f : type.getDeclaredFields()) {
            if (annotations(f, f.getName())) declaredName(f, f.getName(), false);
        }
        for (Method m : type.getDeclaredMethods()) {
            String implicit = m.getName().startsWith("set") && m.getName().length() > 3
                    ? Introspector.decapitalize(m.getName().substring(3)) : m.getName();
            boolean injected = annotations(m, implicit);
            executable(m, injected || merged(m, "org.springframework.context.annotation.Bean") != null);
        }
        Constructor<?>[] constructors = type.getDeclaredConstructors();
        for (var ctor : constructors) executable(ctor, annotations(ctor, "") || constructors.length == 1);
    }

    private void executable(Executable method, boolean nameSensitive) throws Exception {
        for (Parameter p : method.getParameters()) {
            annotations(p, p.getName());
            if (nameSensitive && p.isNamePresent()) declaredName(p, p.getName(), false);
        }
        if (!nameSensitive || method.getParameterCount() == 0) return;
        if (recording != null) recording.add(scan -> scan.discoveredParameterNames(method));
        discoveredParameterNames(method);
    }

    private void discoveredParameterNames(Executable method) throws Exception {
        Object discoverer = call(factory, "getParameterNameDiscoverer");
        if (discoverer == null) return; // This factory cannot use discovered parameter names either.
        Class<?> kind = method instanceof Constructor ? Constructor.class : Method.class;
        Method discover = Reflect.findMethod(discoverer.getClass(), "getParameterNames", kind);
        require(discover != null, "parameter name discovery unavailable");
        String[] names = (String[])discover.invoke(discoverer, method);
        if (names != null) for (int i = 0; i < names.length; i++) injectionName(method.getParameters()[i], names[i], false);
    }

    /** A reference from an injection point of a class (an annotated field, setter or constructor). */
    static final class InjectedBy extends IllegalStateException {
        final Class<?> declaring;
        InjectedBy(String reason, Class<?> declaring) { super(reason); this.declaring = declaring; }
    }

    private static Class<?> declaring(AnnotatedElement site) {
        if (site instanceof Member member) return member.getDeclaringClass();
        if (site instanceof Parameter parameter) return parameter.getDeclaringExecutable().getDeclaringClass();
        return null;
    }

    private void declaredName(AnnotatedElement site, String name, boolean resource) throws Exception {
        if (recording != null) recording.add(scan -> scan.injectionName(site, name, resource));
        injectionName(site, name, resource);
    }

    private void injectionName(AnnotatedElement site, String name, boolean resource) throws Exception {
        if (!alias.equals(name)) return;
        if (repairs == null) throw new InjectedBy("name referenced by bean " + bean, declaring(site));
        else repairs.injection(bean, site, resource);
    }

    private boolean annotations(AnnotatedElement element, String implicit) throws Exception {
        if (element.getDeclaredAnnotations().length == 0) return false;
        boolean autowired = merged(element, ANNOTATION + "Autowired") != null;
        Annotation value = merged(element, ANNOTATION + "Value");
        if (value != null) {
            String text = attribute(value, "value");
            if (recording != null) recording.add(scan -> scan.expression(text));
            expression(text);
        }
        Annotation qualifier = merged(element, ANNOTATION + "Qualifier");
        if (qualifier != null) declaredName(element, attribute(qualifier, "value"), false);
        for (String namespace : List.of("javax", "jakarta")) {
            Annotation resource = merged(element, namespace + ".annotation.Resource");
            if (resource != null) {
                String name = attribute(resource, "name");
                declaredName(element, name.isEmpty() ? implicit : name, true);
            }
            Annotation named = merged(element, namespace + ".inject.Named");
            if (named != null) declaredName(element, attribute(named, "value"), false);
            autowired |= merged(element, namespace + ".inject.Inject") != null;
        }
        return autowired;
    }

    private Annotation merged(AnnotatedElement element, String annotation) throws Exception {
        return merged(element,annotation,loader);
    }

    static Annotation merged(AnnotatedElement element,String annotation,ClassLoader loader) throws Exception {
        Class<?> annotationType;
        try { annotationType = Class.forName(annotation, false, loader); }
        catch (ClassNotFoundException absent) { return null; }
        Class<?> utils = Class.forName("org.springframework.core.annotation.AnnotatedElementUtils", false, loader);
        return (Annotation)utils.getMethod("findMergedAnnotation", AnnotatedElement.class, Class.class)
                .invoke(null, element, annotationType);
    }

    private static String attribute(Annotation annotation, String name) throws Exception {
        return (String)annotation.annotationType().getMethod(name).invoke(annotation);
    }
}
