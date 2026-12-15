/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.platform.PlatformContext;
import com.onurkat.reclazz.ui.StatusReporter;

import java.lang.reflect.Method;
import java.util.List;
import com.onurkat.reclazz.util.Reflect;

/**
 * Turns a brand-new component class into a live Spring bean.
 *
 * <p>Component scanning runs once, at startup. A class created after that
 * loads perfectly well from the classpath, but no scan ever sees it, so the
 * bean it declares simply never exists and the developer restarts for the one
 * thing a fresh class file should never need. And a fresh class is the one
 * place the stock-JDK wall does not stand: nothing about it lives in a
 * companion, reflection sees all of it, so the whole Spring lifecycle,
 * autowired constructors and post-processors included, just works once
 * somebody registers the definition. That is all this does.
 *
 * <p>A controller in a captured plain XML component-scan uses that scan's
 * actual owning contexts. Other components use their defining loader's
 * context. A name collision is left alone: redefining an existing bean is a
 * different operation with a different blast radius and its own reloader.
 * Failures remove only definitions introduced by this operation; owned MVC
 * registrations are rolled back when scan-owner mapping registration fails.
 *
 * <p>Scope: concrete components with singleton or prototype scope and no scoped proxy,
 * resolved once the class is loaded through the context's Spring. A direct
 * stereotype, a custom meta-annotated stereotype, and an {@code @AliasFor} bean
 * name are all read the way scanning reads them at startup. Generic type
 * resolution, inherited callbacks and non-component adapters stay with their
 * own reloaders.
 */
public final class SpringNewBeanRegistrar {

    /** What was done with the new class. */
    public enum Outcome {
        REGISTERED("registered as a new bean", true),
        FILTERED("component conditions did not match", true),
        CONDITION_FAILED("component condition evaluation failed", false),
        OWNER_FAILED("scan-owner controller registration failed", false),
        CONFIGURATION_REFUSED("new configuration requires restart", false),
        NOT_A_COMPONENT(null, false), DECLINED(null, false);

        private final String description;
        private final boolean success;

        Outcome(String description, boolean success) {
            this.description = description;
            this.success = success;
        }

        /** A terminal result must not fall through to a reload that initializes the class. */
        public boolean isHandled() { return description != null; }
        public boolean isSuccess() { return success; }
        public String description() { return description; }
    }

    private final PlatformContext platformContext;
    private final SpringMvcReloader mvcReloader;

    public SpringNewBeanRegistrar(PlatformContext platformContext, SpringMvcReloader mvcReloader) {
        this.platformContext = platformContext;
        this.mvcReloader = mvcReloader;
    }

    /**
     * Register the class as a bean if its bytecode carries a stereotype.
     *
     * @param className binary name of the never-loaded class
     * @param bytecode  the compiled class, where the stereotype is read from
     */
    public Outcome registerIfComponent(String className, byte[] bytecode) {
        if (className == null || bytecode == null || className.contains("$")) {
            return Outcome.NOT_A_COMPONENT;
        }
        // Cheap gate: only a class carrying at least one class annotation can be
        // a component. The stereotype itself is resolved through Spring below,
        // once a context that can load the class is known, so a custom
        // meta-annotated stereotype is recognised too.
        if (!hasClassAnnotation(bytecode)) return Outcome.NOT_A_COMPONENT;

        List<Object> contexts = platformContext.getAllApplicationContexts();
        if (contexts.isEmpty()) return Outcome.DECLINED;

        try {
            // Resolve once through any context that can see it; the class's
            // own defining loader then picks the most specific context.
            Class<?> clazz = null;
            for (Object context : contexts) {
                try {
                    ClassLoader loader = contextClassLoader(context);
                    if (loader == null) continue;
                    clazz = Class.forName(className, false, loader);
                    break;
                } catch (Throwable notHere) {
                    // the next context may see it
                }
            }
            if (clazz == null) {
                StatusReporter.warn("New component " + className + " is not visible to any "
                        + "application context's classloader; it stays unregistered.");
                return Outcome.DECLINED;
            }

            // Merged stereotype resolution does not need a factory or initialize the class.
            // Annotated DTOs must leave quietly even when a captured context is not usable.
            if (!hasStereotype(clazz, clazz.getClassLoader())) return Outcome.NOT_A_COMPONENT;

            Object home = null;
            // Preserve defining-loader precedence, then consider other contexts seeing this exact Class.
            for (boolean definingLoader : new boolean[]{true, false}) {
                for (Object context : contexts) {
                    try {
                        ClassLoader loader = contextClassLoader(context);
                        if (loader == null || (definingLoader && loader != clazz.getClassLoader())) continue;
                        if (Class.forName(className, false, loader) != clazz) continue;
                        if (SpringBeans.getBeanFactory(context) == null) continue;
                        home = context;
                        break;
                    } catch (Throwable notHere) {
                        // Another context may have a usable factory for the same class.
                    }
                }
                if (home != null) break;
            }
            if (home == null) {
                StatusReporter.warn("New component " + className
                        + " has no available bean factory in a visible application context; it stays unregistered. "
                        + "Wait for the context to refresh and save the class again.");
                return Outcome.DECLINED;
            }

            Object factory=SpringBeans.getBeanFactory(home);
            NewConfigurationFactories configuration = NewConfigurationFactories.forType(clazz, factory.getClass().getClassLoader());
            if (configuration != null) return configuration.apply(clazz, bytecode, home, factory);
            Stereotype candidate=resolveStereotype(clazz,factory,factory.getClass().getClassLoader());
            if(candidate!=null&&candidate.controller) {
                var owners=SpringComponentScanOwners.find(className,contexts);
                if(!owners.isEmpty())return registerScannedController(clazz,bytecode,owners);
            }
            return registerInContext(clazz,bytecode,home,false,new java.util.ArrayList<>());

        } catch (Throwable t) {
            StatusReporter.warn("New component " + className + " could not be registered: "
                    + rootCause(t));
            return Outcome.DECLINED;
        }
    }


    private record Created(Object context,Object factory,String name,Object definition) { }

    private Outcome registerInContext(Class<?> clazz,byte[] bytecode,Object home,boolean deferMappings,java.util.List<Created> created) throws Exception {
        String className=clazz.getName();
            Object beanFactory = SpringBeans.getBeanFactory(home);
            if (beanFactory == null) {
                StatusReporter.warn("New component " + className
                        + " has no available bean factory; its context may have closed. It stays unregistered.");
                return Outcome.DECLINED;
            }
            ClassLoader springLoader = beanFactory.getClass().getClassLoader();
            // Resolve the stereotype and bean name through Spring's own merged
            // annotations, so a custom stereotype and an @AliasFor name are read
            // exactly as component scanning would at startup.
            Stereotype stereotype = resolveStereotype(clazz, beanFactory, springLoader);
            if (stereotype == null) return Outcome.NOT_A_COMPONENT;
            if (java.lang.reflect.Modifier.isAbstract(clazz.getModifiers())) {
                StatusReporter.warn("New component " + className + " is abstract; no definition registered.");
                return Outcome.DECLINED;
            }
            String beanName = stereotype.beanName;

            Method containsBeanDefinition = Reflect.findMethod(
                    beanFactory.getClass(), "containsBeanDefinition", String.class);
            if (containsBeanDefinition != null
                    && Boolean.TRUE.equals(containsBeanDefinition.invoke(beanFactory, beanName))) {
                StatusReporter.info("New class " + className + " matches existing bean '"
                        + beanName + "'; nothing registered, the existing bean's own "
                        + "reloader owns it.");
                return Outcome.DECLINED;
            }

            // The annotated definition Spring's own scanner would register,
            // carrying the class's merged metadata.
            Object definition = stereotype.definition;
            try {
                if (SpringComponentConditions.shouldSkip(definition, home, beanFactory,
                        contextClassLoader(home), springLoader)) {
                    StatusReporter.info("New component " + className
                            + " conditions did not match; no definition registered.");
                    return Outcome.FILTERED;
                }
            } catch (Throwable evaluation) {
                StatusReporter.warn("New component " + className + " conditions could not be evaluated: "
                        + rootCause(evaluation) + "; no definition registered.");
                return Outcome.CONDITION_FAILED;
            }

            Method register = Reflect.findMethod(beanFactory.getClass(),
                    "registerBeanDefinition", String.class,
                    Class.forName("org.springframework.beans.factory.config.BeanDefinition",
                            true, springLoader));
            if (register == null) {
                StatusReporter.warn("New component " + className + " found, but this "
                        + "context's bean factory does not take definitions at runtime.");
                return Outcome.DECLINED;
            }
            register.invoke(beanFactory, beanName, definition);
            created.add(new Created(home,beanFactory,beanName,definition));

            try {
                boolean eager = Boolean.TRUE.equals(definition.getClass().getMethod("isSingleton").invoke(definition))
                        && !Boolean.TRUE.equals(definition.getClass().getMethod("isLazyInit").invoke(definition));
                if (eager) home.getClass().getMethod("getBean", String.class).invoke(home, beanName);
                StatusReporter.success("New bean registered: '" + beanName + "' ("
                        + clazz.getName() + "), " + (eager ? "dependencies injected, ready to serve."
                        : "created on demand."));

                if (stereotype.controller && !deferMappings) {
                    boolean mapped = mvcReloader.reloadMappings(clazz);
                    if (mapped) {
                        StatusReporter.success("Spring MVC mappings registered for the new "
                                + "controller " + clazz.getSimpleName() + ".");
                    }
                }
                return Outcome.REGISTERED;
            } catch (Throwable creation) {
                // The context goes back to exactly what it was.
                Method remove = Reflect.findMethod(beanFactory.getClass(),
                        "removeBeanDefinition", String.class);
                if (remove != null) {
                    try {
                        remove.invoke(beanFactory, beanName);
                    } catch (Throwable ignored) {
                    }
                }
                StatusReporter.warn("New bean '" + beanName + "' could not be created ("
                        + rootCause(creation) + "); the definition was removed again and "
                        + "the context is unchanged.");
                return Outcome.DECLINED;
            }
    }

    private Outcome registerScannedController(Class<?> clazz,byte[] bytes,List<Object> owners) {
        var created=new java.util.ArrayList<Created>();
        var attempted=new java.util.ArrayList<Object>();
        try {
            // Preflight every owner/collision before mutating the first context.
            for(Object owner:owners) {
                if(Class.forName(clazz.getName(),false,contextClassLoader(owner))!=clazz)throw new IllegalStateException("Scan-owner class identity differs");
                Object factory=SpringBeans.getBeanFactory(owner);
                Stereotype stereotype=resolveStereotype(clazz,factory,factory.getClass().getClassLoader());
                if(stereotype==null||!stereotype.controller)throw new IllegalStateException("Scan-owner controller metadata unavailable");
                Method contains=Reflect.findMethod(factory.getClass(),"containsBeanDefinition",String.class);
                Method singleton=Reflect.findMethod(factory.getClass(),"containsSingleton",String.class);
                if(contains==null||singleton==null||Boolean.TRUE.equals(contains.invoke(factory,stereotype.beanName))||Boolean.TRUE.equals(singleton.invoke(factory,stereotype.beanName)))
                    throw new IllegalStateException("Scan-owner bean name already present");
            }
            for(Object owner:owners) {
                Outcome outcome=registerInContext(clazz,bytes,owner,true,created);
                if(outcome!=Outcome.REGISTERED&&outcome!=Outcome.FILTERED)throw new IllegalStateException("Scan-owner registration: "+outcome);
            }
            if(created.isEmpty())return Outcome.FILTERED;
            for(Created value:created) {
                attempted.add(value.context);
                if(!mvcReloader.reloadMappingsInOwner(value.context,clazz))throw new IllegalStateException("Scan-owner MVC mappings unavailable");
            }
            StatusReporter.success("Spring MVC mappings registered for the new controller "+clazz.getSimpleName()+".");
            return Outcome.REGISTERED;
        } catch(Throwable failure) {
            for(Created value:created)try {
                Method has=Reflect.findMethod(value.factory.getClass(),"containsBeanDefinition",String.class);
                Method get=Reflect.findMethod(value.factory.getClass(),"getBeanDefinition",String.class);
                if(Boolean.TRUE.equals(has.invoke(value.factory,value.name))&&get.invoke(value.factory,value.name)==value.definition)
                    Reflect.findMethod(value.factory.getClass(),"removeBeanDefinition",String.class).invoke(value.factory,value.name);
            } catch(Throwable recovery) {failure.addSuppressed(recovery);}
            for(Object owner:attempted)try {mvcReloader.rollbackNewMappings(owner,clazz);}catch(Throwable recovery) {failure.addSuppressed(recovery);}
            StatusReporter.warn("New controller "+clazz.getName()+" scan-owner registration failed: "+rootCause(failure));
            return Outcome.OWNER_FAILED;
        }
    }

    private static ClassLoader contextClassLoader(Object context) {
        try {
            // DefaultResourceLoader may consult the caller's TCCL. The watcher
            // is not the application thread; use the loader captured at refresh.
            Object factory = SpringBeans.getBeanFactory(context);
            if (factory != null) {
                Method getter = Reflect.findMethod(factory.getClass(), "getBeanClassLoader");
                if (getter != null && getter.invoke(factory) instanceof ClassLoader loader) return loader;
            }
            return (ClassLoader) context.getClass().getMethod("getClassLoader").invoke(context);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String rootCause(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null) c = c.getCause();
        String message = c.getMessage();
        return c.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    // ── stereotype detection, through Spring's merged annotations ──────────

    record Stereotype(String beanName, boolean controller, Object definition) {
    }

    /** Any class-level annotation makes the class worth resolving through Spring. */
    private static boolean hasClassAnnotation(byte[] bytecode) {
        final boolean[] found = {false};
        try {
            new org.objectweb.asm.ClassReader(bytecode).accept(
                    new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
                        @Override
                        public org.objectweb.asm.AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                            found[0] = true;
                            return null;
                        }
                    },
                    org.objectweb.asm.ClassReader.SKIP_CODE);
        } catch (Throwable unreadable) {
            return false;
        }
        return found[0];
    }

    /** Resolve merged component metadata without constructing a definition or touching a factory. */
    static boolean hasStereotype(Class<?> clazz, ClassLoader springLoader) {
        try {
            Class<?> merged = Class.forName("org.springframework.core.annotation.AnnotatedElementUtils", false, springLoader);
            Class<?> component = Class.forName("org.springframework.stereotype.Component", false, springLoader);
            return Boolean.TRUE.equals(merged.getMethod("hasAnnotation", java.lang.reflect.AnnotatedElement.class, Class.class)
                    .invoke(null, clazz, component));
        } catch (ReflectiveOperationException unavailable) {
            return false;
        }
    }

    /**
     * Ask the context's own Spring whether the class is a component and, if so,
     * build the annotated definition and bean name its scanner would. This
     * resolves custom meta-annotated stereotypes and {@code @AliasFor} names
     * rather than matching a fixed list of descriptors.
     */
    static Stereotype resolveStereotype(Class<?> clazz, Object beanFactory, ClassLoader springLoader) {
        try {
            Class<?> merged = Class.forName("org.springframework.core.annotation.AnnotatedElementUtils", false, springLoader);
            Method hasAnnotation = merged.getMethod("hasAnnotation", java.lang.reflect.AnnotatedElement.class, Class.class);
            Class<?> component = Class.forName("org.springframework.stereotype.Component", false, springLoader);
            if (!Boolean.TRUE.equals(hasAnnotation.invoke(null, clazz, component))) return null;
            Class<?> controllerType = Class.forName("org.springframework.stereotype.Controller", false, springLoader);
            boolean controller = Boolean.TRUE.equals(hasAnnotation.invoke(null, clazz, controllerType));

            Class<?> annotatedDefinition = Class.forName("org.springframework.beans.factory.annotation.AnnotatedGenericBeanDefinition", true, springLoader);
            Object definition = annotatedDefinition.getConstructor(Class.class).newInstance(clazz);
            // Common metadata covers @Lazy, @Primary and @DependsOn; scope is resolved separately below.
            Class<?> annotatedBeanDefinition = Class.forName("org.springframework.beans.factory.annotation.AnnotatedBeanDefinition", false, springLoader);
            Class<?> configUtils = Class.forName("org.springframework.context.annotation.AnnotationConfigUtils", true, springLoader);
            configUtils.getMethod("processCommonDefinitionAnnotations", annotatedBeanDefinition).invoke(null, definition);

            Class<?> registryType = Class.forName("org.springframework.beans.factory.support.BeanDefinitionRegistry", false, springLoader);
            Class<?> beanDefinitionType = Class.forName("org.springframework.beans.factory.config.BeanDefinition", false, springLoader);
            Object scopeResolver = Class.forName("org.springframework.context.annotation.AnnotationScopeMetadataResolver", true, springLoader)
                    .getConstructor().newInstance();
            Object scope = scopeResolver.getClass().getMethod("resolveScopeMetadata", beanDefinitionType)
                    .invoke(scopeResolver, definition);
            String scopeName = (String) scope.getClass().getMethod("getScopeName").invoke(scope);
            // An explicitly empty @Scope uses Spring's default singleton scope.
            if (scopeName.isEmpty()) scopeName = "singleton";
            String proxyMode = scope.getClass().getMethod("getScopedProxyMode").invoke(scope).toString();
            if (!java.util.Set.of("singleton", "prototype").contains(scopeName) || !proxyMode.equals("NO"))
                throw new IllegalArgumentException("new components require singleton or prototype scope without a scoped proxy");
            beanDefinitionType.getMethod("setScope", String.class).invoke(definition, scopeName);
            Object generator = Class.forName("org.springframework.context.annotation.AnnotationBeanNameGenerator", true, springLoader)
                    .getConstructor().newInstance();
            String name = (String) generator.getClass().getMethod("generateBeanName", beanDefinitionType, registryType)
                    .invoke(generator, definition, beanFactory);
            return new Stereotype(name, controller, definition);
        } catch (ReflectiveOperationException unavailable) {
            return null;
        }
    }
}
