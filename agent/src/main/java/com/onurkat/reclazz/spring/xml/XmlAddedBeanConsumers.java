/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import java.lang.reflect.*;
import java.util.*;

/**
 * Whether a bean added by an XML save leaves the running context different from a restart.
 * A restart would hand the new bean to every created singleton that takes its type by
 * injection (a single dependency, a collection, a map, a provider), to XML by-type, by-name
 * and constructor autowiring, and to the listeners and post-processors Spring collects once
 * at startup. When no created singleton has such a site, nothing was injected before the bean
 * existed, and the save is already what a restart gives. Unreadable metadata counts as a site.
 */
final class XmlAddedBeanConsumers {
    private XmlAddedBeanConsumers() { }

    private static final List<String> COLLECTED_AT_STARTUP = List.of(
            "org.springframework.context.ApplicationListener",
            "org.springframework.beans.factory.config.BeanPostProcessor",
            "org.springframework.beans.factory.config.BeanFactoryPostProcessor",
            "org.springframework.context.Lifecycle",
            // Auto-proxying looks advisors up once and proxies beans as they are created.
            "org.springframework.aop.Advisor",
            "org.springframework.beans.factory.SmartInitializingSingleton");
    private static final List<String> INJECTION = List.of(
            "org.springframework.beans.factory.annotation.Autowired",
            "javax.inject.Inject", "jakarta.inject.Inject",
            "javax.annotation.Resource", "jakarta.annotation.Resource");

    /** The factory and added bean name the generic fallback asks about, during one {@link #receiver} call. */
    private static final class Scope {
        final Object factory;
        final String beanName;
        final XmlAliasPublication.RemovalMethods methods;
        String holder;

        Scope(Object factory, String beanName, XmlAliasPublication.RemovalMethods methods) {
            this.factory = factory;
            this.beanName = beanName;
            this.methods = methods;
        }
    }

    private static final ThreadLocal<Scope> SCOPE = new ThreadLocal<>();

    private static Object call(Object object, String name, String... arguments) throws ReflectiveOperationException {
        return XmlAliasPublication.invoke(SCOPE.get().methods, object, name, arguments);
    }

    /** A short description of what could have received the bean, or null when nothing could. */
    static String receiver(Object factory, String beanName, Object created) {
        return receiver(factory, beanName, created, holder -> false);
    }

    /** As {@link #receiver(Object, String, Object)}, skipping created holders the caller already refreshed. */
    static String receiver(Object factory, String beanName, Object created, java.util.function.Predicate<Object> refreshed) {
        return receiver(factory, beanName, created, refreshed, null, false);
    }

    static String receiver(Object factory, String beanName, Object created, java.util.function.Predicate<Object> refreshed,
                           XmlAliasPublication.RemovalMethods methods, boolean removingAdmittedListener) {
        Scope previous = SCOPE.get();
        var scope = new Scope(factory, beanName, methods);
        SCOPE.set(scope);
        try {
            Class<?> added = targetClass(created, factory.getClass().getClassLoader());
            for (Class<?> c = added; c != null; c = c.getSuperclass()) {
                if (c.getName().equals("de.hybris.platform.spring.config.MapMergeDirective"))
                    return "SAP Commerce applies a MapMergeDirective when its target is created at startup";
                for (var annotation : c.getDeclaredAnnotations())
                    if (annotation.annotationType().getName().equals("org.aspectj.lang.annotation.Aspect"))
                        return "it is an @Aspect, whose advice Spring applies to beans as they are created at startup";
            }
            ClassLoader spring = factory.getClass().getClassLoader();
            for (String contract : COLLECTED_AT_STARTUP) {
                if (removingAdmittedListener && contract.equals("org.springframework.context.ApplicationListener")) continue;
                Class<?> type = load(contract, spring);
                if (type != null && type.isAssignableFrom(added)) return "it is a " + type.getSimpleName() + " Spring collects at startup";
            }
            String scanned = scannedAtStartup(added, spring);
            if (scanned != null) return scanned;
            Map<String, Set<String>> lookups = new HashMap<>();
            List<Object> contexts = com.onurkat.reclazz.platform.ApplicationContextHolder.getAllContexts();
            for (Object related : XmlAliasPublication.hierarchy(factory, contexts)) {
                if (!XmlAliasPublication.ancestors(related).contains(factory)) continue; // cannot see the bean
                for (String name : (String[]) call(related, "getSingletonNames")) {
                    if (related == factory && name.equals(beanName)) continue;
                    Object instance = call(related, "getSingleton", name);
                    if (instance == null || refreshed.test(instance)) continue;
                    scope.holder = name;
                    String site = site(related, name, instance, added, beanName);
                    if (site == null && Boolean.TRUE.equals(call(related, "containsBeanDefinition", name))) {
                        String init = SpringReflection.getInitMethodName(call(related, "getMergedBeanDefinition", name));
                        site = lookup(targetClass(instance, spring), added, lookups, init);
                    }
                    if (site != null) return "'" + name + "' " + site;
                }
                // A prototype or custom-scope object created at startup and held somewhere got
                // its injected values then too.
                for (String name : (String[]) call(related, "getBeanDefinitionNames")) {
                    Object definition = call(related, "getMergedBeanDefinition", name);
                    if (Boolean.TRUE.equals(call(definition, "isSingleton")) || Boolean.TRUE.equals(call(definition, "isAbstract"))) continue;
                    // Without a resolved class (a @Bean prototype never requested) no object exists to hold anything.
                    String className = SpringReflection.getBeanClassName(definition);
                    Class<?> type = className == null ? null : load(className, (ClassLoader) call(related, "getBeanClassLoader"));
                    if (type == null) continue;
                    scope.holder = name;
                    String site = annotatedSite(related, type, added, beanName, spring);
                    if (site != null) return "'" + name + "' " + site;
                }
            }
            return null;
        } catch (Exception | LinkageError unreadable) {
            return "its consumers could not be inspected: " + SpringReflection.rootCause(unreadable);
        } finally {
            if (previous == null) SCOPE.remove();
            else SCOPE.set(previous);
        }
    }

    private static String site(Object factory, String name, Object instance, Class<?> added, String beanName) throws Exception {
        // A singleton registered as an object (an environment, a platform service) was never
        // injected by Spring, so it holds nothing it could have received.
        if (!Boolean.TRUE.equals(call(factory, "containsBeanDefinition", name))) return null;
        ClassLoader spring = factory.getClass().getClassLoader();
        Class<?> holder = targetClass(instance, spring);
        Object definition = call(factory, "getMergedBeanDefinition", name);
        int mode = (int) call(definition, "getResolvedAutowireMode");
        Object properties = call(definition, "getPropertyValues");
        boolean explicitArguments = !Boolean.TRUE.equals(call(call(definition, "getConstructorArgumentValues"), "isEmpty"));
        boolean factoryMethod = call(definition, "getFactoryMethodName") != null;
        if (factoryMethod && !explicitArguments) {
            // A @Bean method, or an XML factory method without arguments, gets its parameters by type.
            Method resolved = com.onurkat.reclazz.util.Reflect.findMethod(definition.getClass(), "getResolvedFactoryMethod") == null
                    ? null : (Method) call(definition, "getResolvedFactoryMethod");
            if (resolved == null) return "is built by a factory method that could not be inspected";
            for (Parameter parameter : resolved.getParameters())
                if (affects(parameter.getParameterizedType(), parameter.isNamePresent() ? parameter.getName() : null, parameter, added, spring))
                    return "is built by " + resolved.getName() + ", which takes it";
        }
        for (Class<?> type = holder; type != null && type != Object.class; type = type.getSuperclass()) {
            Members members = members(type);
            for (Field field : members.fields) {
                String byName = resourceName(factory, field, field.getName());
                if (byName != null ? byName.equals(beanName) : affects(field.getGenericType(), field.getName(), field, added, spring))
                    return "injects " + field.getName() + (byName != null ? " by name" : " by type");
            }
            for (Method method : members.injectedMethods) {
                boolean setter = method.getName().startsWith("set") && method.getName().length() > 3 && method.getParameterCount() == 1;
                String property = setter ? java.beans.Introspector.decapitalize(method.getName().substring(3)) : null;
                if (setter && properties != null && call(properties, "getPropertyValue", property) != null) continue;
                String byName = setter ? resourceName(factory, method, property) : null;
                if (byName != null) {
                    if (byName.equals(beanName)) return "injects through " + method.getName() + " by name";
                } else for (Parameter parameter : method.getParameters())
                    if (affects(parameter.getParameterizedType(), parameter.isNamePresent() ? parameter.getName() : null, parameter, added, spring))
                        return "injects through " + method.getName();
            }
            if (mode == 1 || mode == 2) for (Method method : members.setters) {
                String property = java.beans.Introspector.decapitalize(method.getName().substring(3));
                if (properties != null && call(properties, "getPropertyValue", property) != null) continue;
                if (mode == 2 && accepts(method.getGenericParameterTypes()[0], added, spring))
                    return "is autowired by type through " + method.getName();
                if (mode == 1 && property.equals(beanName))
                    return "is autowired by name through " + method.getName();
            }
            Constructor<?>[] constructors = factoryMethod ? new Constructor<?>[0] : members.constructors;
            for (Constructor<?> constructor : constructors) {
                boolean autowired = members.injectedConstructors.contains(constructor) || mode == 3
                        || (type == holder && constructors.length == 1 && !explicitArguments);
                if (!autowired) continue;
                for (Parameter parameter : constructor.getParameters())
                    if (affects(parameter.getParameterizedType(), parameter.isNamePresent() ? parameter.getName() : null, parameter, added, spring))
                        return "takes it in its constructor";
            }
        }
        return null;
    }

    /**
     * The name a {@code @Resource} site resolves by, or null when it resolves by type. Spring
     * uses the explicit name, or else the field or property name when a bean has that name.
     */
    private static String resourceName(Object factory, AnnotatedElement element, String implicit) throws Exception {
        for (var annotation : element.getDeclaredAnnotations()) {
            String type = annotation.annotationType().getName();
            if (!type.equals("javax.annotation.Resource") && !type.equals("jakarta.annotation.Resource")) continue;
            String name = (String) annotation.annotationType().getMethod("name").invoke(annotation);
            if (name != null && !name.isEmpty()) return name;
            return Boolean.TRUE.equals(call(factory, "containsBean", implicit)) ? implicit : null;
        }
        return null;
    }

    /** Injection-annotated fields, methods and constructors of a class, for objects outside the singleton registry. */
    private static String annotatedSite(Object factory, Class<?> holder, Class<?> added, String beanName, ClassLoader spring) throws Exception {
        for (Class<?> type = holder; type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || !injected(field)) continue;
                String byName = resourceName(factory, field, field.getName());
                if (byName != null ? byName.equals(beanName) : affects(field.getGenericType(), field.getName(), field, added, spring)) return "injects " + field.getName();
            }
            for (Method method : type.getDeclaredMethods())
                if (!Modifier.isStatic(method.getModifiers()) && injected(method))
                    for (Parameter parameter : method.getParameters())
                        if (affects(parameter.getParameterizedType(), parameter.isNamePresent() ? parameter.getName() : null, parameter, added, spring))
                            return "injects through " + method.getName();
            for (Constructor<?> constructor : type.getDeclaredConstructors())
                if (injected(constructor))
                    for (Parameter parameter : constructor.getParameters())
                        if (affects(parameter.getParameterizedType(), parameter.isNamePresent() ? parameter.getName() : null, parameter, added, spring))
                            return "takes it in its constructor";
        }
        return null;
    }

    private static final List<String> STARTUP_STRATEGIES = List.of(
            "org.springframework.web.servlet.HandlerMapping", "org.springframework.web.servlet.HandlerAdapter",
            "org.springframework.web.servlet.HandlerExceptionResolver", "org.springframework.web.servlet.ViewResolver",
            "org.springframework.web.servlet.LocaleResolver", "org.springframework.web.servlet.ThemeResolver",
            "org.springframework.web.multipart.MultipartResolver", "org.springframework.web.servlet.FlashMapManager",
            "org.springframework.web.servlet.RequestToViewNameTranslator", "org.springframework.web.servlet.handler.MappedInterceptor",
            "org.springframework.web.servlet.config.annotation.WebMvcConfigurer");

    /**
     * What Spring finds by scanning every bean once at startup, rather than by injection: the
     * DispatcherServlet's strategies, request-mapped controllers and {@code @EventListener} methods.
     */
    private static String scannedAtStartup(Class<?> added, ClassLoader spring) {
        for (String contract : STARTUP_STRATEGIES) {
            Class<?> type = load(contract, spring);
            if (type != null && type.isAssignableFrom(added)) return "it is a " + type.getSimpleName() + " the web application collects at startup";
        }
        try {
            Class<?> utils = Class.forName("org.springframework.core.annotation.AnnotatedElementUtils", false, spring);
            Method has = utils.getMethod("hasAnnotation", AnnotatedElement.class, Class.class);
            for (String annotation : List.of("org.springframework.stereotype.Controller", "org.springframework.web.bind.annotation.RequestMapping")) {
                Class<?> type = load(annotation, spring);
                if (type != null && (boolean) has.invoke(null, added, type)) return "it is a controller mapped at startup";
            }
            Class<?> listener = load("org.springframework.context.event.EventListener", spring);
            if (listener != null) for (Class<?> c = added; c != null && c != Object.class; c = c.getSuperclass())
                for (Method method : c.getDeclaredMethods())
                    if ((boolean) has.invoke(null, method, listener)) return "it has @EventListener methods registered at startup";
        } catch (ReflectiveOperationException | LinkageError unavailable) { /* No Spring annotations to scan for. */ }
        return null;
    }

    /**
     * A registry that looks beans up by type once, in an init method, and keeps them (SAP Commerce's
     * CMS restriction, OCC field-set and Solr type registries do). Its class calls a by-type lookup
     * and names a type the added bean has. {@code Object} is too broad to mean a registry and is
     * left to the scans above.
     */
    @SuppressWarnings("unchecked")
    private static String lookup(Class<?> holder, Class<?> added, Map<String, Set<String>> cache, String init) {
        // A @PostConstruct declared anywhere in the chain starts the bean, whichever class declares it.
        Set<String> inherited = new HashSet<>();
        for (Class<?> c = holder; c != null && c != Object.class && c.getClassLoader() != null; c = c.getSuperclass())
            inherited.addAll(members(c).postConstruct());
        for (Class<?> type = holder; type != null && type != Object.class && type.getClassLoader() != null; type = type.getSuperclass()) {
            Set<String> starts = new HashSet<>(StartupLookups.STARTUP);
            if (init != null) starts.add(init);
            starts.addAll(inherited);
            Class<?> current = type;
            Set<String> named = cache.computeIfAbsent(type.getName() + "#" + new TreeSet<>(starts), unused -> StartupLookups.types(current, starts));
            for (String name : named) {
                Class<?> looked = load(name, type.getClassLoader());
                // Its own supertypes and Spring's infrastructure types are not what a registry
                // collects; Spring's own startup scans are matched by scannedAtStartup instead.
                if (looked == null || looked == Object.class || looked.isAssignableFrom(holder)
                        || looked.getName().startsWith("org.springframework.")) continue;
                if (looked.isAnnotation() ? added.isAnnotationPresent((Class<? extends java.lang.annotation.Annotation>) looked)
                        : looked.isAssignableFrom(added))
                    return "looks up " + looked.getSimpleName() + " beans by type when it starts";
            }
        }
        return null;
    }

    /**
     * A site that would take the added bean after a restart and might take something else now.
     * A single-valued site that already had two or more candidates was resolved by its name,
     * qualifier or a primary bean; one more candidate changes that only when it is primary or
     * carries that name.
     */
    private static boolean affects(Type site, String siteName, AnnotatedElement element, Class<?> added, ClassLoader spring) {
        if (!accepts(site, added, spring)) return false;
        Scope scope = SCOPE.get();
        Class<?> raw = raw(site);
        if (scope == null || raw == null || raw.isArray() || Collection.class.isAssignableFrom(raw) || Map.class.isAssignableFrom(raw)
                || raw.getName().startsWith("java.util.Optional") || raw.getName().endsWith("Provider") || raw.getName().endsWith("ObjectFactory"))
            return true;
        try {
            String beanName = scope.beanName;
            if (beanName.equals(siteName) || beanName.equals(qualifier(element))) return true;
            Object definition = call(scope.factory, "getMergedBeanDefinition", beanName);
            if (Boolean.TRUE.equals(call(definition, "isPrimary"))) return true;
            // Spring first takes candidates whose generics match (strict); only without one does it
            // fall back to beans whose generics cannot be resolved. Count in the pool the bean joins.
            Class<?> resolvable = Class.forName("org.springframework.core.ResolvableType", false, spring);
            Object siteType = resolvable.getMethod("forType", Type.class).invoke(null, site);
            Method byType = scope.factory.getClass().getMethod("getBeanNamesForType", resolvable, boolean.class, boolean.class);
            Method byClass = scope.factory.getClass().getMethod("getBeanNamesForType", Class.class, boolean.class, boolean.class);
            int strict = 0, lenient = 0;
            // Like Spring, leave out the site's own bean and beans that are not autowire candidates.
            // A bean whose type is not known yet counts in neither pool, which errs towards a note.
            for (String name : (String[]) byType.invoke(scope.factory, siteType, true, false))
                if (candidate(scope, name) && Boolean.FALSE.equals(unresolvable(scope.factory, name, resolvable, spring))) strict++;
            // The fallback pool: beans of the raw type whose own generics cannot be resolved.
            for (String name : (String[]) byClass.invoke(scope.factory, raw, true, false))
                if (candidate(scope, name) && Boolean.TRUE.equals(unresolvable(scope.factory, name, resolvable, spring))) lenient++;
            boolean addedRaw = (boolean) resolvable.getMethod("hasUnresolvableGenerics")
                    .invoke(resolvable.getMethod("forClass", Class.class).invoke(null, added));
            if (!addedRaw) return strict < 2;
            return strict == 0 && lenient < 2;
        } catch (Exception | LinkageError unavailable) {
            return true;
        }
    }

    private static boolean candidate(Scope scope, String name) throws Exception {
        if (name.equals(scope.beanName) || name.equals(scope.holder)) return false;
        if (!Boolean.TRUE.equals(call(scope.factory, "containsBeanDefinition", name))) return true;
        return !Boolean.FALSE.equals(call(call(scope.factory, "getMergedBeanDefinition", name), "isAutowireCandidate"));
    }

    /** Whether the bean's own generics cannot be resolved; null when its type is not known without creating it. */
    private static Boolean unresolvable(Object factory, String name, Class<?> resolvable, ClassLoader spring) throws Exception {
        Object other = SpringReflection.getExistingSingleton(factory, name);
        Class<?> type = other != null ? targetClass(other, spring) : null;
        if (type == null) {
            var getType = com.onurkat.reclazz.util.Reflect.findMethod(factory.getClass(), "getType", String.class, boolean.class);
            type = getType == null ? null : (Class<?>) getType.invoke(factory, name, false);
        }
        if (type == null) return null;
        Object resolved = resolvable.getMethod("forClass", Class.class).invoke(null, type);
        return (boolean) resolvable.getMethod("hasUnresolvableGenerics").invoke(resolved);
    }

    private static String qualifier(AnnotatedElement element) throws ReflectiveOperationException {
        for (var annotation : element.getDeclaredAnnotations()) {
            String type = annotation.annotationType().getName();
            if (type.equals("org.springframework.beans.factory.annotation.Qualifier") || type.equals("javax.inject.Named")
                    || type.equals("jakarta.inject.Named"))
                return (String) annotation.annotationType().getMethod("value").invoke(annotation);
        }
        return null;
    }

    /** A class's own injection points, read once per class. */
    private record Members(List<Field> fields, List<Method> injectedMethods, List<Method> setters,
                           Constructor<?>[] constructors, Set<Constructor<?>> injectedConstructors, Set<String> postConstruct) { }
    /** Soft values: a Members holds reflective objects that reference its class, the weak key. */
    private static final Map<Class<?>, java.lang.ref.SoftReference<Members>> MEMBERS = Collections.synchronizedMap(new WeakHashMap<>());

    private static Members members(Class<?> type) {
        var cached = MEMBERS.get(type);
        Members found = cached == null ? null : cached.get();
        if (found != null) return found;
        found = readMembers(type);
        MEMBERS.put(type, new java.lang.ref.SoftReference<>(found));
        return found;
    }

    private static Members readMembers(Class<?> type) {
        return ((java.util.function.Supplier<Members>) () -> {
            List<Field> fields = new ArrayList<>();
            for (Field field : type.getDeclaredFields())
                if (!Modifier.isStatic(field.getModifiers()) && injected(field)) fields.add(field);
            List<Method> injectedMethods = new ArrayList<>(), setters = new ArrayList<>();
            Set<String> postConstruct = new HashSet<>();
            for (Method method : type.getDeclaredMethods()) {
                for (var annotation : method.getDeclaredAnnotations())
                    if (annotation.annotationType().getName().endsWith(".PostConstruct")) postConstruct.add(method.getName());
                if (Modifier.isStatic(method.getModifiers()) || method.isBridge() || method.isSynthetic()) continue;
                if (injected(method)) injectedMethods.add(method);
                if (method.getName().startsWith("set") && method.getName().length() > 3 && method.getParameterCount() == 1) setters.add(method);
            }
            Constructor<?>[] constructors = type.getDeclaredConstructors();
            Set<Constructor<?>> injectedConstructors = new HashSet<>();
            for (Constructor<?> constructor : constructors) if (injected(constructor)) injectedConstructors.add(constructor);
            return new Members(List.copyOf(fields), List.copyOf(injectedMethods), List.copyOf(setters), constructors, Set.copyOf(injectedConstructors), Set.copyOf(postConstruct));
        }).get();
    }

    private static boolean injected(AnnotatedElement element) {
        for (var annotation : element.getDeclaredAnnotations())
            if (INJECTION.contains(annotation.annotationType().getName())) return true;
        return false;
    }

    /** True when an injection site of this type would include the added bean, ignoring generics (so erring towards yes). */
    static boolean accepts(Type site, Class<?> added) {
        return accepts(site, added, null);
    }

    /**
     * With Spring's loader, a leaf type is matched the way Spring's generic-aware candidate
     * resolution does ({@code ResolvableType}), so a {@code Populator<A, B>} site does not take a
     * populator of other types. Unresolvable generics still match, erring towards yes.
     */
    static boolean accepts(Type site, Class<?> added, ClassLoader spring) {
        Class<?> raw = raw(site);
        if (raw == null) return true;
        if (raw.isArray()) return site instanceof GenericArrayType g ? accepts(g.getGenericComponentType(), added, spring)
                : accepts(raw.getComponentType(), added, spring);
        String name = raw.getName();
        boolean container = Collection.class.isAssignableFrom(raw) || name.equals("java.util.Optional")
                || name.equals("org.springframework.beans.factory.ObjectProvider")
                || name.equals("org.springframework.beans.factory.ObjectFactory")
                || name.equals("javax.inject.Provider") || name.equals("jakarta.inject.Provider");
        if (Map.class.isAssignableFrom(raw)) return argument(site, 1, added, spring);
        if (container) return argument(site, 0, added, spring) || leaf(site, raw, added, spring);
        return leaf(site, raw, added, spring);
    }

    private static boolean leaf(Type site, Class<?> raw, Class<?> added, ClassLoader spring) {
        if (!raw.isAssignableFrom(added)) return false;
        if (spring == null || !(site instanceof ParameterizedType)) return true;
        try {
            Class<?> resolvable = Class.forName("org.springframework.core.ResolvableType", false, spring);
            Object type = resolvable.getMethod("forType", Type.class).invoke(null, site);
            // With no strict match Spring falls back to beans whose generics cannot be resolved,
            // such as a raw AbstractPopulatingConverter declared in XML. A site that had a strict
            // candidate never reaches that fallback.
            Object own = resolvable.getMethod("forClass", Class.class).invoke(null, added);
            if ((boolean) resolvable.getMethod("hasUnresolvableGenerics").invoke(own)) return !strictCandidate(type, resolvable);
            return (boolean) resolvable.getMethod("isAssignableFrom", Class.class).invoke(type, added);
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            return true;
        }
    }

    private static boolean strictCandidate(Object type, Class<?> resolvable) {
        Scope scope = SCOPE.get();
        if (scope == null) return false;
        try {
            Method byType = scope.factory.getClass().getMethod("getBeanNamesForType", resolvable, boolean.class, boolean.class);
            for (String name : (String[]) byType.invoke(scope.factory, type, true, false)) {
                if (name.equals(scope.beanName)) continue;
                Object other = SpringReflection.getExistingSingleton(scope.factory, name);
                Class<?> otherClass = other == null ? null : targetClass(other, scope.factory.getClass().getClassLoader());
                if (otherClass == null) continue;
                Object otherType = resolvable.getMethod("forClass", Class.class).invoke(null, otherClass);
                if (!(boolean) resolvable.getMethod("hasUnresolvableGenerics").invoke(otherType)) return true;
            }
            return false;
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            return false;
        }
    }

    private static boolean argument(Type site, int index, Class<?> added, ClassLoader spring) {
        if (!(site instanceof ParameterizedType parameterized) || parameterized.getActualTypeArguments().length <= index) return true;
        return accepts(parameterized.getActualTypeArguments()[index], added, spring);
    }

    private static Class<?> raw(Type type) {
        if (type instanceof Class<?> c) return c;
        if (type instanceof ParameterizedType p) return raw(p.getRawType());
        if (type instanceof GenericArrayType a) {
            Class<?> component = raw(a.getGenericComponentType());
            return component == null ? null : Array.newInstance(component, 0).getClass();
        }
        if (type instanceof WildcardType w) return w.getUpperBounds().length == 1 ? raw(w.getUpperBounds()[0]) : null;
        if (type instanceof TypeVariable<?> v) return v.getBounds().length == 1 ? raw(v.getBounds()[0]) : null;
        return null;
    }

    private static Class<?> targetClass(Object instance, ClassLoader spring) {
        Class<?> type = instance.getClass();
        try {
            Class<?> aop = Class.forName("org.springframework.aop.support.AopUtils", false, spring);
            type = (Class<?>) aop.getMethod("getTargetClass", Object.class).invoke(null, instance);
        } catch (ReflectiveOperationException | LinkageError standalone) { /* A BeanFactory can run without Spring AOP. */ }
        return type;
    }

    private static Class<?> load(String name, ClassLoader loader) {
        try { return Class.forName(name, false, loader); } catch (ClassNotFoundException | LinkageError missing) { return null; }
    }
}
