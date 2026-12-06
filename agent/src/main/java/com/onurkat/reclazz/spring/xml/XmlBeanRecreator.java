/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring.xml;

import java.io.File;
import java.lang.reflect.*;
import java.nio.file.Path;
import java.util.*;

/** Native recreation of a deliberately bounded, resource-owned XML singleton graph. */
final class XmlBeanRecreator {
    private XmlBeanRecreator() { }
    private static final Map<Object,List<RetiredHolder>> retiredHolders = new WeakHashMap<>();

    private record RetiredHolder(String name, java.lang.ref.WeakReference<Object> ref) { }

    /** Creating the new beans failed and the previous definitions and instances were restored. */
    static final class RolledBack extends IllegalStateException {
        RolledBack(String message, Throwable cause) { super(message, cause); }
    }
    record Replacement(String name, Object previous, Object candidate, XmlFactoryProduct product) {
        Replacement(String name,Object previous,Object candidate) { this(name,previous,candidate,null); }
    }
    /** A field holding a recreated bean, or (list != null) one element of a list a field holds. */
    private record Link(Object holder, Field field, Object previous, List<Object> list, int index) {
        Link(Object holder, Field field, Object previous) { this(holder, field, previous, null, -1); }
        Object current() throws IllegalAccessException { return list == null ? field.get(holder) : list.get(index); }
        void set(Object value) throws IllegalAccessException { if (list == null) field.set(holder, value); else list.set(index, value); }
    }
    /** Lists whose elements can be replaced in place, keeping size and order. */
    private static final Set<String> REPLACEABLE_LISTS = Set.of("java.util.ArrayList", "java.util.LinkedList",
            "java.util.Vector", "java.util.concurrent.CopyOnWriteArrayList");

    static boolean changesClass(Object previous, Object next) {
        return previous != null && next != null && !Objects.equals(SpringReflection.getBeanClassName(previous),
                SpringReflection.getBeanClassName(next));
    }

    static boolean handles(Object old, Object next) {
        return rich(old) || rich(next);
    }
    private static boolean rich(Object bd) {
        return bd != null && (SpringReflection.hasConstructorArgs(bd)
                || nonempty(SpringReflection.getFactoryMethodName(bd))
                || nonempty(SpringReflection.getFactoryBeanName(bd))
                || nonempty(SpringReflection.getInitMethodName(bd))
                || nonempty(SpringReflection.getDestroyMethodName(bd)));
    }

    static Replacement prepare(Object factory, Object parsedFactory, String name, Object old, Object next, Path path) throws Exception {
        require(old != null, "new constructor/factory/lifecycle definitions require restart");
        require(owns(old,path) && owns(next,path), "definition is not owned by this exact XML resource");
        require(Arrays.equals(sorted((String[])call(factory,"getAliases",String.class,name)),
                sorted((String[])call(parsedFactory,"getAliases",String.class,name))), "alias changes require restart");
        Object candidate=call(next,"cloneBeanDefinition");
        // Spring's definition clone shares raw TypedStringValue payloads. Detach
        // them before the visitor mutates placeholders for a particular context.
        detachValues(candidate);
        call(candidate,"setBeanClassName",String.class,SpringReflection.getBeanClassName(candidate));
        resolvePlaceholders(factory,candidate);
        if(XmlSafetyClassifier.propertyOverrides(factory)) carryPostProcessed(old,candidate);
        require(Objects.equals(call(old,"getParentName"),call(candidate,"getParentName")), "parent= changed");
        require(!changesClass(old,candidate) || (SpringReflection.getBeanClassName(old)!=null && SpringReflection.getBeanClassName(candidate)!=null),
                "class attribute moved between the bean and its parent");
        require(Objects.equals(call(old,"isAbstract"),call(candidate,"isAbstract")), "abstract changed");
        // A bean that extends another with parent= is created from both: what it gets, and what it
        // is checked against, is the merged definition. The bean's own definition is registered.
        Object mergedOld=merged(factory,name,old), mergedCandidate=merged(factory,name,candidate);
        shape(mergedOld); shape(mergedCandidate);
        boolean changedClass = changesClass(mergedOld,mergedCandidate);
        if (changedClass) {
            require(!rich(mergedOld) && !rich(mergedCandidate), "class attribute changed; custom construction or lifecycle");
            require(values(mergedOld).equals(values(mergedCandidate)), "class attribute changed; simultaneous property edits");
        }
        require(Objects.equals(SpringReflection.getFactoryBeanName(mergedOld),SpringReflection.getFactoryBeanName(mergedCandidate)), "factory-bean changed");
        require(normalized(old,old).equals(normalized(candidate,old)), "metadata outside constructor/property/factory-method/init/destroy changed");
        require(normalized(mergedOld,mergedOld).equals(normalized(mergedCandidate,mergedOld)), "metadata outside constructor/property/factory-method/init/destroy changed");
        Class<?> previousType=productType(factory,mergedOld), nextType=productType(factory,mergedCandidate);
        require(changedClass || previousType==nextType, "factory product type changed");
        if (changedClass) safeType(nextType,false);
        safeType(previousType,false);
        Object instance=SpringReflection.getExistingSingleton(factory,name);
        require(instance==null || instance.getClass()==previousType, "proxy or replaced singleton instance");
        // The bean's own definition still changes when only its merged one does not (a property it
        // removed now comes from its parent with the same value): a later edit of the parent must
        // see that it no longer sets it.
        if (!changedClass && values(mergedOld).equals(values(mergedCandidate)) && values(old).equals(values(candidate))) return null;
        require((Boolean)call(factory,"isAllowBeanDefinitionOverriding"), "bean definition overriding is disabled");
        return new Replacement(name,old,candidate);
    }

    static Replacement prepareFactory(Object factory, Object parsedFactory, String name,
                                      Object previous, Object next, Path path) throws Exception {
        require(owns(previous,path) && owns(next,path), "definition owner changed");
        require(Arrays.equals(sorted((String[])call(factory,"getAliases",String.class,name)),
                sorted((String[])call(parsedFactory,"getAliases",String.class,name))), "alias changes require restart");
        shape(previous);
        shape(next);
        require(!nonempty(SpringReflection.getFactoryMethodName(next)) && !nonempty(SpringReflection.getFactoryBeanName(next))
                && !nonempty(SpringReflection.getFactoryMethodName(previous)) && !nonempty(SpringReflection.getFactoryBeanName(previous)),
                "indirect factory construction");
        Object candidate=call(next,"cloneBeanDefinition");
        detachValues(candidate);
        call(candidate,"setBeanClassName",String.class,SpringReflection.getBeanClassName(candidate));
        resolvePlaceholders(factory,candidate);
        List<Object> oldValues=values(previous);
        List<Object> newValues=values(candidate);
        // Only properties and the implementation class belong to a FactoryBean edit.
        require(oldValues.subList(0,oldValues.size()-1).equals(newValues.subList(0,newValues.size()-1)),
                "factory construction or lifecycle recipe changed");
        Object metadata=normalized(candidate,previous);
        call(metadata,"setBeanClassName",String.class,SpringReflection.getBeanClassName(previous));
        require(normalized(previous,previous).equals(metadata), "unsupported factory metadata change");
        require((Boolean)call(factory,"isAllowBeanDefinitionOverriding"), "bean definition overriding is disabled");
        var product=XmlFactoryProduct.inspect(factory,name,previous,candidate);
        return new Replacement(name,previous,candidate,product);
    }

    static boolean owns(Object definition, Path path) throws Exception {
        Object resource=call(definition,"getResource");
        return resource!=null && ((File)call(resource,"getFile")).toPath().toRealPath().equals(path.toRealPath());
    }

    /**
     * The definition a bean is created from: its own merged over its parent chain, as Spring
     * merges it. A definition without a parent is its own merged definition.
     */
    static Object merged(Object factory,String name,Object bd) throws Exception {
        if(call(bd,"getParentName")==null) return bd;
        return mergedChain(factory,name,bd,0);
    }

    /** Merged from the raw definitions up the parent chain, as a restart merges them. */
    private static Object mergedChain(Object factory,String name,Object bd,int depth) throws Exception {
        require(depth<32, "parent chain too deep");
        ClassLoader spring=bd.getClass().getClassLoader();
        Class<?> root=Class.forName("org.springframework.beans.factory.support.RootBeanDefinition",false,spring);
        Class<?> definition=Class.forName("org.springframework.beans.factory.config.BeanDefinition",false,spring);
        Class<?> abstractDefinition=Class.forName("org.springframework.beans.factory.support.AbstractBeanDefinition",false,spring);
        require(abstractDefinition.isInstance(bd), "unexpected definition type");
        Object merged;
        String parent=(String)call(bd,"getParentName");
        if(parent==null) merged=root.getConstructor().newInstance();
        else {
            Object owner=factory;
            String parentName=(String)call(factory,"canonicalName",String.class,parent);
            if(parentName.equals(name)) owner=outerFactory(factory);
            Object parentDefinition=null;
            for(Object f=owner;f!=null && parentDefinition==null;f=outerFactory(f)) {
                parentName=(String)call(f,"canonicalName",String.class,parent);
                if(Boolean.TRUE.equals(call(f,"containsBeanDefinition",String.class,parentName))) {
                    parentDefinition=SpringReflection.getBeanDefinition(f,parentName);
                    owner=f;
                }
            }
            require(parentDefinition!=null, "parent definition '"+parent+"' not found");
            merged=root.getConstructor(root).newInstance(mergedChain(owner,parentName,parentDefinition,depth+1));
        }
        abstractDefinition.getMethod("overrideFrom",definition).invoke(merged,bd);
        if(parent!=null) call(merged,"setAbstract",boolean.class,call(bd,"isAbstract"));
        if(!nonempty((String)call(merged,"getScope"))) call(merged,"setScope",String.class,"singleton");
        return merged;
    }

    private static Object outerFactory(Object factory) {
        try {
            Object outer=call(factory,"getParentBeanFactory");
            if(outer!=null && com.onurkat.reclazz.util.Reflect.findMethod(outer.getClass(),"containsBeanDefinition",String.class)==null
                    && com.onurkat.reclazz.util.Reflect.findMethod(outer.getClass(),"getBeanFactory")!=null)
                outer=call(outer,"getBeanFactory");
            return outer;
        } catch(Exception unavailable) {
            return null;
        }
    }

    /** Marks the merged definitions of a definition's parent chain stale, so Spring merges them again. */
    private static void refreshParents(Object factory,String name,Object bd) throws Exception {
        Object current=bd; String currentName=name;
        for(int depth=0;depth<32 && current!=null;depth++) {
            String parent=(String)call(current,"getParentName");
            if(parent==null) return;
            Object owner=null; String parentName=parent;
            Object start=parent.equals(currentName) ? outerFactory(factory) : factory;
            for(Object f=start;f!=null && owner==null;f=outerFactory(f)) {
                parentName=(String)call(f,"canonicalName",String.class,parent);
                if(Boolean.TRUE.equals(call(f,"containsBeanDefinition",String.class,parentName))) owner=f;
            }
            if(owner==null) return;
            Method clear=com.onurkat.reclazz.util.Reflect.findMethod(owner.getClass(),"clearMergedBeanDefinition",String.class);
            require(clear!=null, "merged definition cache unavailable");
            clear.setAccessible(true);
            clear.invoke(owner,parentName);
            current=SpringReflection.getBeanDefinition(owner,parentName);
            currentName=parentName;
            factory=owner;
        }
    }

    private static void shape(Object bd) throws Exception { shape(null,bd); }

    /**
     * A parent that is an abstract template setting only the class (SAP Commerce's
     * abstractPopulatingConverter) adds nothing the child's own definition does not show.
     */
    private static void shape(Object factory,Object bd) throws Exception {
        require(!(Boolean)call(bd,"isAbstract") && (Boolean)call(bd,"isSingleton"), "only concrete singleton definitions are supported");
        Object parent=call(bd,"getParentName");
        require(parent==null || (factory!=null && classOnlyTemplate(factory,(String)parent)), "parent definitions require restart");
        require((Integer)call(bd,"getRole")==0 && !(Boolean)call(bd,"isSynthetic"), "infrastructure definition");
        require((Integer)call(bd,"getAutowireMode")==0 && call(bd,"getDependsOn")==null, "autowire/depends-on metadata requires restart");
        require(call(bd,"getInstanceSupplier")==null && (Boolean)call(call(bd,"getMethodOverrides"),"isEmpty"), "custom construction or method overrides");
    }

    private static boolean classOnlyTemplate(Object factory,String parent) throws Exception {
        Object template=call(factory,"getMergedBeanDefinition",String.class,parent);
        return (Boolean)call(template,"isAbstract") && (Boolean)call(call(template,"getPropertyValues"),"isEmpty")
                && !SpringReflection.hasConstructorArgs(template) && !nonempty(SpringReflection.getInitMethodName(template))
                && !nonempty(SpringReflection.getDestroyMethodName(template)) && !nonempty(SpringReflection.getFactoryBeanName(template))
                && !nonempty(SpringReflection.getFactoryMethodName(template)) && call(template,"getDependsOn")==null
                && (Integer)call(template,"getAutowireMode")==0 && !(Boolean)call(template,"isLazyInit");
    }

    // Spring may replace a bean class name with its resolved Class at startup.
    private static Object normalized(Object bd,Object reference) throws Exception {
        Object copy=call(bd,"cloneBeanDefinition");
        call(copy,"setBeanClassName",String.class,SpringReflection.getBeanClassName(reference));
        for(String property:List.of("FactoryMethodName","InitMethodName","DestroyMethodName"))
            call(copy,"set"+property,String.class,call(reference,"get"+property));
        setSpring(copy,"setConstructorArgumentValues","org.springframework.beans.factory.config.ConstructorArgumentValues",call(reference,"getConstructorArgumentValues"));
        setSpring(copy,"setPropertyValues","org.springframework.beans.MutablePropertyValues",call(reference,"getPropertyValues"));
        return copy;
    }

    private static List<Object> values(Object bd) throws Exception {
        List<Object> out=new ArrayList<>();
        out.add(call(bd,"getFactoryMethodName")); out.add(call(bd,"getInitMethodName")); out.add(call(bd,"getDestroyMethodName"));
        Object arguments=call(bd,"getConstructorArgumentValues");
        Map<?,?> indexed=(Map<?,?>)call(arguments,"getIndexedArgumentValues");
        Map<Object,Object> canonical=new LinkedHashMap<>();
        for(var entry:indexed.entrySet()) canonical.put(entry.getKey(),argument(entry.getValue()));
        out.add(canonical);
        List<Object> generic=new ArrayList<>();
        for(Object value:(List<?>)call(arguments,"getGenericArgumentValues")) generic.add(argument(value));
        out.add(generic);
        Map<String,Object> properties=new LinkedHashMap<>();
        for(Object pv:SpringReflection.getPropertyValueArray(call(bd,"getPropertyValues")))
            properties.put((String)call(pv,"getName"),Arrays.asList(raw(call(pv,"getValue")),call(pv,"isOptional")));
        out.add(properties); return out;
    }
    /**
     * A property a post-processor set on the definition at startup (a plain String value, as
     * PropertyOverrideConfigurer leaves it; XML never does) is set again on the new definition,
     * as a restart would set it again over the XML.
     */
    private static void carryPostProcessed(Object old,Object candidate) throws Exception {
        Object target=call(candidate,"getPropertyValues");
        for(Object pv:SpringReflection.getPropertyValueArray(call(old,"getPropertyValues")))
            if(SpringReflection.getPropertyValue(pv) instanceof String)
                call(target,"addPropertyValue",pv.getClass(),pv.getClass().getConstructor(pv.getClass()).newInstance(pv));
    }

    private static Object argument(Object holder) throws Exception {
        return Arrays.asList(call(holder,"getName"),call(holder,"getType"),raw(call(holder,"getValue")));
    }
    private static Object raw(Object value) throws Exception {
        if(value==null || value instanceof String || value instanceof Number || value instanceof Boolean) return value;
        if(value.getClass().getName().equals("org.springframework.beans.factory.config.TypedStringValue"))
            return Arrays.asList("typed",call(value,"getValue"),call(value,"getTargetTypeName"));
        if(value.getClass().getName().equals("org.springframework.beans.factory.config.RuntimeBeanReference"))
            return Arrays.asList("ref",call(value,"getBeanName"),call(value,"isToParent"));
        // Spring's managed collections of the above, as XML <list>, <set> and <map> declare them.
        String type=value.getClass().getName();
        if(type.equals("org.springframework.beans.factory.support.ManagedList")||type.equals("org.springframework.beans.factory.support.ManagedSet")) {
            List<Object> items=new ArrayList<>();
            for(Object item:(Collection<?>)value) items.add(raw(item));
            return Arrays.asList(type,call(value,"isMergeEnabled"),call(value,"getElementTypeName"),items);
        }
        if(type.equals("org.springframework.beans.factory.support.ManagedMap")) {
            List<Object> entries=new ArrayList<>();
            for(var entry:((Map<?,?>)value).entrySet()) entries.add(Arrays.asList(raw(entry.getKey()),raw(entry.getValue())));
            return Arrays.asList(type,call(value,"isMergeEnabled"),call(value,"getKeyTypeName"),call(value,"getValueTypeName"),entries);
        }
        throw new IllegalArgumentException("only scalar values, bean references and collections of them are supported in recreated XML definitions");
    }

    private static void detachValues(Object bd) throws Exception {
        Object arguments=call(bd,"getConstructorArgumentValues");
        List<Object> holders=new ArrayList<>(((Map<?,?>)call(arguments,"getIndexedArgumentValues")).values());
        holders.addAll((List<?>)call(arguments,"getGenericArgumentValues"));
        for(Object holder:holders) call(holder,"setValue",Object.class,detached(call(holder,"getValue")));
        Object properties=call(bd,"getPropertyValues");
        for(Object pv:SpringReflection.getPropertyValueArray(properties)) {
            Object copy=pv.getClass().getConstructor(pv.getClass(),Object.class).newInstance(pv,detached(call(pv,"getValue")));
            call(properties,"addPropertyValue",pv.getClass(),copy);
        }
    }
    private static Object detached(Object value) throws Exception {
        raw(value); // refuse unsupported nested/managed values before mutating anything
        if(value!=null && value.getClass().getName().equals("org.springframework.beans.factory.config.TypedStringValue")) {
            String type=(String)call(value,"getTargetTypeName");
            return type==null ? value.getClass().getConstructor(String.class).newInstance(call(value,"getValue"))
                    : value.getClass().getConstructor(String.class,String.class).newInstance(call(value,"getValue"),type);
        }
        // A fresh managed collection with detached elements: the candidate must not share what the
        // placeholder visitor rewrites with the parsed definition.
        String type=value==null ? "" : value.getClass().getName();
        if(type.equals("org.springframework.beans.factory.support.ManagedList")||type.equals("org.springframework.beans.factory.support.ManagedSet")) {
            @SuppressWarnings("unchecked") Collection<Object> copy=(Collection<Object>)value.getClass().getConstructor().newInstance();
            for(Object item:(Collection<?>)value) copy.add(detached(item));
            call(copy,"setMergeEnabled",boolean.class,call(value,"isMergeEnabled"));
            call(copy,"setElementTypeName",String.class,call(value,"getElementTypeName"));
            call(copy,"setSource",Object.class,call(value,"getSource"));
            return copy;
        }
        if(type.equals("org.springframework.beans.factory.support.ManagedMap")) {
            @SuppressWarnings("unchecked") Map<Object,Object> copy=(Map<Object,Object>)value.getClass().getConstructor().newInstance();
            for(var entry:((Map<?,?>)value).entrySet()) copy.put(detached(entry.getKey()),detached(entry.getValue()));
            call(copy,"setMergeEnabled",boolean.class,call(value,"isMergeEnabled"));
            call(copy,"setKeyTypeName",String.class,call(value,"getKeyTypeName"));
            call(copy,"setValueTypeName",String.class,call(value,"getValueTypeName"));
            call(copy,"setSource",Object.class,call(value,"getSource"));
            return copy;
        }
        return value;
    }

    private static Class<?> productType(Object factory,Object bd) throws Exception {
        ClassLoader loader=(ClassLoader)call(factory,"getBeanClassLoader");
        String factoryName=SpringReflection.getFactoryBeanName(bd), method=SpringReflection.getFactoryMethodName(bd);
        Class<?> owner;
        if(nonempty(factoryName)) {
            Object producer=SpringReflection.getExistingSingleton(factory,factoryName);
            require(producer!=null, "factory-bean must already be a local singleton");
            Object producerDefinition=SpringReflection.getBeanDefinition(factory,factoryName);
            require(producerDefinition!=null, "factory-bean definition missing");
            shape(producerDefinition); owner=producer.getClass(); safeType(owner,true);
            require(owner.getName().equals(SpringReflection.getBeanClassName(producerDefinition)), "factory-bean proxy or indirect construction");
        } else owner=Class.forName(Objects.requireNonNull(SpringReflection.getBeanClassName(bd),"class missing"),false,loader);
        if(!nonempty(method)) return owner;
        safeType(owner,false);
        List<Method> methods=Arrays.stream(owner.getMethods()).filter(m->m.getName().equals(method)
                && Modifier.isStatic(m.getModifiers())==!nonempty(factoryName)).toList();
        require(methods.size()==1, "factory method must be public and unambiguous");
        Class<?> type=methods.get(0).getReturnType();
        require(type!=Object.class && !type.isInterface() && !type.isPrimitive() && !type.isArray(), "factory needs a concrete product return type");
        return type;
    }

    private static void safeType(Class<?> type,boolean dependent) throws Exception {
        require(!Proxy.isProxyClass(type) && !type.getName().contains("$$"), "proxy type");
        require(!type.getName().startsWith("java.") && !type.getName().startsWith("org.springframework."), "non-application type");
        for(String name:List.of("java.lang.AutoCloseable","java.lang.Thread","java.util.concurrent.Executor",
                "javax.sql.DataSource","org.springframework.beans.factory.FactoryBean",
                "org.springframework.beans.factory.config.BeanPostProcessor","org.springframework.beans.factory.config.BeanFactoryPostProcessor",
                "org.springframework.context.ApplicationContext","org.springframework.context.Lifecycle",
                "org.springframework.beans.factory.InitializingBean","org.springframework.beans.factory.DisposableBean")) {
            Class<?> forbidden=Class.forName(name,false,type.getClassLoader());
            require(!forbidden.isAssignableFrom(type), "resource/infrastructure/lifecycle interface: "+name);
        }
        if(dependent) for(Class<?> c=type;c!=null && c!=Object.class;c=c.getSuperclass())
            for(Method method:c.getDeclaredMethods()) for(var annotation:method.getDeclaredAnnotations())
                require(!Set.of("javax.annotation.PostConstruct","javax.annotation.PreDestroy","jakarta.annotation.PostConstruct",
                        "jakarta.annotation.PreDestroy").contains(annotation.annotationType().getName()), "dependent has lifecycle annotations");
    }

    static Replacement forAlias(Object factory, String name) throws Exception {
        Object definition = SpringReflection.getBeanDefinition(factory, name);
        require(definition != null, "missing definition for " + name);
        shape(definition);
        safeType(productType(factory, definition), false);
        require((Boolean)call(factory, "isAllowBeanDefinitionOverriding"), "bean definition overriding is disabled");
        return new Replacement(name, definition, call(definition, "cloneBeanDefinition"));
    }

    static int apply(Object context,Object factory,List<Replacement> changes) throws Exception {
        return apply(context, factory, changes, com.onurkat.reclazz.platform.XmlBeanLifecycle.NONE);
    }

    static int apply(Object context, Object factory, List<Replacement> changes,
                     com.onurkat.reclazz.platform.XmlBeanLifecycle lifecycle) throws Exception {
        if(changes.isEmpty()) return 0;
        Graph graph = preflight(factory, changes);
        Set<String> roots = graph.roots();
        Map<String,Object> oldInstances = graph.instances();
        List<Link> links = graph.links();
        Map<String,Class<?>> changedTypes = graph.changedTypes();
        Map<String,XmlFactoryProduct> products = graph.products();
        synchronized(retiredHolders) {
            var retired=retiredHolders.computeIfAbsent(factory,key->new ArrayList<>());
            retired.removeIf(holder->holder.ref.get()==null);
            for(var entry:oldInstances.entrySet()) if(!roots.contains(entry.getKey()) && entry.getValue()!=null)
                retired.add(new RetiredHolder(entry.getKey(),new java.lang.ref.WeakReference<>(entry.getValue())));
        }
        for(var r:changes) require(SpringReflection.getBeanDefinition(factory,r.name)==r.previous, "definition ownership changed");
        Map<String, com.onurkat.reclazz.platform.XmlBeanLifecycle.Pending> pending = new LinkedHashMap<>();
        for (var entry : oldInstances.entrySet()) if (entry.getValue() != null)
            pending.put(entry.getKey(), lifecycle.before(context, entry.getKey(), entry.getValue()));
        boolean applied = false;
        Map<String,Set<String>> kept = graph.kept();
        try {
            XmlListHolders.detach(factory,kept);
        } catch(Exception failure) {
            XmlListHolders.reattach(factory,kept);
            throw failure;
        }
        try {
            for(var r:changes) SpringReflection.registerBeanDefinition(factory,r.name,r.candidate);
            // Spring merges a bean over the merged definitions its parents cached when they were
            // created, which do not show what a save since then changed on them; a restart merges
            // the current ones.
            for(var r:changes) refreshParents(factory,r.name,r.candidate);
            recreate(context,factory,oldInstances,links,changedTypes,products,true);
            applied = true;
        } catch(Exception failure) {
            try {
                for(var r:changes) SpringReflection.registerBeanDefinition(factory,r.name,r.previous);
                recreate(context,factory,oldInstances,links,Map.of(),products,false);
            } catch(Exception restoration) {
                failure.addSuppressed(restoration);
                throw new IllegalStateException("XML recreation failed and restoration failed; restart required: "
                        +SpringReflection.rootCause(failure)+"; restoration: "+SpringReflection.rootCause(restoration),failure);
            }
            throw new RolledBack("XML recreation failed; previous definitions restored and instances recreated (callback effects are not rolled back): "
                    +SpringReflection.rootCause(failure),failure);
        } finally {
            try { XmlListHolders.reattach(factory,kept); }
            catch(Exception unregistered) {
                com.onurkat.reclazz.ui.StatusReporter.warn("Spring XML: a converter's dependency on a recreated bean could not be registered again: "
                        +SpringReflection.rootCause(unregistered));
            }
            for (var entry : pending.entrySet())
                entry.getValue().complete(SpringReflection.getExistingSingleton(factory, entry.getKey()), applied);
        }
        return changes.size();
    }

    static Map<String,Object> checkClassHolders(Object factory,String root,Class<?> nextType) throws Exception {
        Map<String,Object> instances=new LinkedHashMap<>();
        collect(factory,root,Set.of(root),instances,new LinkedHashMap<>(),new HashSet<>(),true,Map.of(),new LinkedHashMap<>());
        Object previous=instances.get(root);
        for(Link link:links(factory,instances,Set.of(root),Map.of())) {
            if(link.previous!=previous) continue;
            if(link.list==null) require(link.field.getType().isAssignableFrom(nextType),
                    "incompatible live holder "+link.field.getDeclaringClass().getName()+"."+link.field.getName());
            else require(elementType(link.field).isAssignableFrom(nextType),
                    "incompatible list element in "+link.field.getDeclaringClass().getName()+"."+link.field.getName());
        }
        return instances;
    }

    /** The declared element class of a List field, Object when it cannot be read. */
    private static Class<?> elementType(Field field) {
        if(field.getGenericType() instanceof java.lang.reflect.ParameterizedType type && type.getActualTypeArguments().length==1) {
            java.lang.reflect.Type argument=type.getActualTypeArguments()[0];
            if(argument instanceof Class<?> c) return c;
            if(argument instanceof java.lang.reflect.ParameterizedType p && p.getRawType() instanceof Class<?> c) return c;
        }
        return Object.class;
    }

    /** Whether {@code child}'s parent chain reaches {@code ancestor}. */
    private static boolean seesThrough(Object child,Object ancestor) {
        Set<Object> seen=Collections.newSetFromMap(new IdentityHashMap<>());
        Object current=child;
        while(current!=null && seen.add(current)) {
            if(current==ancestor) return true;
            try {
                Object parent=current.getClass().getMethod("getParentBeanFactory").invoke(current);
                if(parent!=null && com.onurkat.reclazz.util.Reflect.findMethod(parent.getClass(),"getSingletonNames")==null
                        && com.onurkat.reclazz.util.Reflect.findMethod(parent.getClass(),"getBeanFactory")!=null)
                    parent=parent.getClass().getMethod("getBeanFactory").invoke(parent);
                current=parent;
            } catch(ReflectiveOperationException|RuntimeException unreadable) { return false; }
        }
        return false;
    }

    static void checkExternalHolders(Object factory,Map<String,Object> originals) throws Exception {
        require(links(factory,originals,Set.of(),Map.of()).isEmpty(),"live holder in a child context");
    }

    /** {@code kept}: holders that keep their instance, each with the recreated beans its lists hold. */
    private record Graph(Set<String> roots, Map<String,Object> instances, List<Link> links, Map<String,Class<?>> changedTypes,
                         Map<String,XmlFactoryProduct> products, Map<String,Set<String>> kept) { }

    static Graph preflight(Object factory, List<Replacement> changes) throws Exception {
        Map<String,Object> oldInstances=new LinkedHashMap<>();
        Map<String,Object> oldDefinitions=new LinkedHashMap<>();
        Set<String> roots=new LinkedHashSet<>(); for(var r:changes) roots.add(r.name);
        Map<String,Set<String>> kept=new LinkedHashMap<>();
        Map<String, XmlFactoryProduct> products=new LinkedHashMap<>();
        for(var r:changes) {
            if(r.product()!=null) {
                r.product().verifyOwnership(factory,r.name);
                products.put(r.name,r.product());
            }
        }
        for (var r : changes) {
            require(SpringReflection.getBeanDefinition(factory,r.name)==r.previous, "definition changed during reload");
            collect(factory,r.name,roots,oldInstances,oldDefinitions,new HashSet<>(),r.product()==null && changesClass(r.previous,r.candidate),products,kept);
        }
        for(String name:SpringReflection.getBeanDefinitionNames(factory)) {
            String parent=SpringReflection.getParentName(SpringReflection.getBeanDefinition(factory,name));
            require(parent==null || !oldDefinitions.containsKey(parent), "derived bean definitions require restart");
        }
        List<Link> links=links(factory,oldInstances,roots,products);
        // Beans of a child context (a web controller holding a core facade) get the new object the
        // same way. Spring records that dependency in the child factory; every created dependent
        // recorded there must be one of the holders updated, or the save keeps the restart.
        for(Object context:com.onurkat.reclazz.platform.ApplicationContextHolder.getAllContexts()) {
            Object other=SpringReflection.getBeanFactory(context);
            if(other==null || other==factory || !seesThrough(other,factory)) continue;
            List<Link> childLinks=links(other,oldInstances,roots,products);
            // Every replaced bean, by its name and its aliases: the child records a dependency
            // under the name it resolved, which can be a core alias.
            Set<String> names=new LinkedHashSet<>();
            for(String name:oldInstances.keySet()) {
                names.add(name);
                names.addAll(Arrays.asList((String[])call(factory,"getAliases",String.class,name)));
            }
            for(String name:names) {
                for(String dependent:(String[])call(other,"getDependentBeans",String.class,name)) {
                    Object holder=SpringReflection.getExistingSingleton(other,dependent);
                    if(holder==null) {
                        // Only a singleton not created yet resolves the new bean by itself later; an
                        // inner bean or a scoped object holds what it got.
                        boolean uncreatedSingleton=Boolean.TRUE.equals(call(other,"containsBeanDefinition",String.class,dependent))
                                && Boolean.TRUE.equals(call(call(other,"getMergedBeanDefinition",String.class,dependent),"isSingleton"));
                        require(uncreatedSingleton,"'"+dependent+"' in a child context holds it and cannot be updated");
                        continue;
                    }
                    require(!Proxy.isProxyClass(holder.getClass()) && !holder.getClass().getName().contains("$$"),
                            "proxied holder '"+dependent+"' in a child context cannot be updated");
                    require(childLinks.stream().anyMatch(link->link.holder==holder),
                            "holder '"+dependent+"' in a child context could not be updated");
                }
            }
            links.addAll(childLinks);
        }
        Map<String,Class<?>> changedTypes=new LinkedHashMap<>();
        for (Replacement change:changes) {
            if (change.product()!=null || !changesClass(change.previous,change.candidate)) continue;
            Class<?> nextType=productType(factory,change.candidate);
            changedTypes.put(change.name,nextType);
            Object old=oldInstances.get(change.name);
            for (Link link:links) {
                if (link.previous==old) require((link.list==null ? link.field.getType() : elementType(link.field)).isAssignableFrom(nextType),
                        "class attribute changed; incompatible live holder " + link.field.getName());
            }
        }
        // A kept holder that is also recreated through another dependency is recreated as before.
        kept.keySet().removeIf(oldInstances::containsKey);
        if(!kept.isEmpty()) XmlListHolders.requireRegistry(factory);
        // Each kept holder must get its element replaced, or it would keep the old bean.
        for(var entry:kept.entrySet()) {
            Object holder=SpringReflection.getExistingSingleton(factory,entry.getKey());
            for(String root:entry.getValue()) {
                Object old=oldInstances.get(root);
                require(links.stream().anyMatch(link->link.holder==holder && link.list!=null && link.previous==old),
                        "list holder "+entry.getKey()+" would keep the previous "+root);
            }
        }
        return new Graph(roots, oldInstances, links, changedTypes, products, kept);
    }

    private static boolean startupModification(Object factory,String name) {
        try {
            Object merged=call(factory,"getMergedBeanDefinition",String.class,name);
            String className=SpringReflection.getBeanClassName(merged);
            if(className==null) return false;
            for(Class<?> c=Class.forName(className,false,(ClassLoader)call(factory,"getBeanClassLoader"));c!=null;c=c.getSuperclass()) {
                String type=c.getName();
                if(type.equals(SapPopulatorDirectives.MODIFY)||type.equals(SapListMergeDirectives.TYPE)
                        ||SapListDirectiveGuard.OTHER_DIRECTIVES.contains(type)) return true;
            }
            return false;
        } catch(Exception|LinkageError unreadable) {
            return true;
        }
    }

    private static void collect(Object factory,String name,Set<String> roots,Map<String,Object> instances,
                                Map<String,Object> definitions,Set<String> visiting,boolean classSwap,Map<String,XmlFactoryProduct> products,
                                Map<String,Set<String>> kept) throws Exception {
        require(visiting.add(name), "cyclic dependencies require restart");
        if(definitions.containsKey(name)) { visiting.remove(name); return; }
        Object bd=SpringReflection.getBeanDefinition(factory,name);
        require(bd!=null, "dependent lacks a local definition: "+name);
        // A recreated bean that extends another with parent= is checked as it is created: merged.
        if(roots.contains(name)) bd=merged(factory,name,bd);
        shape(factory,bd);
        boolean directConstructor=classSwap && SpringReflection.hasConstructorArgs(bd)
                && !nonempty(SpringReflection.getFactoryBeanName(bd)) && !nonempty(SpringReflection.getFactoryMethodName(bd))
                && !nonempty(SpringReflection.getInitMethodName(bd)) && !nonempty(SpringReflection.getDestroyMethodName(bd));
        if(!roots.contains(name)) require(!rich(bd) || directConstructor, "dependent constructor/factory/lifecycle requires restart: "+name);
        Object instance=SpringReflection.getExistingSingleton(factory,name);
        if(products.containsKey(name)) {
            instance=products.get(name).previous();
        } else if(instance!=null) {
            safeType(instance.getClass(),!roots.contains(name));
            require(instance.getClass()==productType(factory,bd), "dependent proxy: "+name);
        }
        for(String dependent:(String[])call(factory,"getDependentBeans",String.class,name)) {
            // A converter holding this populator in its list keeps its instance; only the element changes.
            if(!roots.contains(dependent) && !products.containsKey(name)
                    && XmlListHolders.keepsInPlace(factory,dependent,name,instance)) {
                kept.computeIfAbsent(dependent,unused->new LinkedHashSet<>()).add(name);
                continue;
            }
            // An SAP Commerce directive applied what it holds to another bean at startup; a new
            // directive would apply it again.
            require(!startupModification(factory,dependent), "SAP Commerce directive '"+dependent+"' holds it");
            collect(factory,dependent,roots,instances,definitions,visiting,classSwap,products,kept);
        }
        definitions.put(name,bd); instances.put(name,instance); visiting.remove(name);
    }

    private static List<Link> links(Object factory,Map<String,Object> instances,Set<String> roots,Map<String,XmlFactoryProduct> products) throws Exception {
        Set<Object> previous=Collections.newSetFromMap(new IdentityHashMap<>());
        previous.addAll(instances.values()); previous.remove(null);
        products.values().forEach(p->previous.add(p.factory()));
        Set<Object> oldRoots=Collections.newSetFromMap(new IdentityHashMap<>());
        for(String root:roots) oldRoots.add(instances.get(root));
        List<Link> result=new ArrayList<>();
        Map<Object,String> holders=new IdentityHashMap<>();
        IdentityHashMap<Object,String> productNames=new IdentityHashMap<>();
        Set<Object> rawFactories=Collections.newSetFromMap(new IdentityHashMap<>());
        products.forEach((name,p)->{ productNames.put(p.previous(),name); rawFactories.add(p.factory()); });
        oldRoots.addAll(rawFactories);
        for(String name:(String[])call(factory,"getSingletonNames")) {
            Object holder=SpringReflection.getExistingSingleton(factory,name);
            if(holder!=null) holders.put(holder,name);
            if(!products.isEmpty()) {
                Object cached=XmlAliasPublication.call(factory,"getCachedObjectForFactoryBean",name);
                if(cached!=null) holders.putIfAbsent(cached,null);
            }
        }
        synchronized(retiredHolders) {
            for(var retained:retiredHolders.getOrDefault(factory,List.of())) {
                Object holder=retained.ref.get();
                if(holder!=null) holders.putIfAbsent(holder,retained.name());
            }
        }
        for(Object holder:holders.keySet()) {
            if(holder==null || oldRoots.contains(holder) || holder.getClass().getName().startsWith("org.springframework.")) continue;
            for(Class<?> c=holder.getClass();c!=null && c!=Object.class;c=c.getSuperclass()) for(Field field:c.getDeclaredFields()) {
                if(Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                if(!field.trySetAccessible()) continue;
                Object value=field.get(holder);
                require(!rawFactories.contains(value), "holder of &factory requires restart: "+field.getName());
                // A list holding a recreated bean (a converter's populators) gets the new bean at
                // the same position, as a restart would build it.
                if(value instanceof List<?> list && REPLACEABLE_LISTS.contains(list.getClass().getName())
                        && list.stream().anyMatch(previous::contains)) {
                    @SuppressWarnings("unchecked") List<Object> elements=(List<Object>)list;
                    for(int i=0;i<elements.size();i++) if(previous.contains(elements.get(i))) {
                        require(productNames.get(elements.get(i))==null, "a list holding a factory product requires restart: "+field.getName());
                        result.add(new Link(holder,field,elements.get(i),elements,i));
                    }
                    continue;
                }
                if(value instanceof Collection<?> collection)
                    require(collection.stream().noneMatch(previous::contains), "collection holder requires restart: "+field.getName());
                if(value instanceof Map<?,?> map)
                    require(map.keySet().stream().noneMatch(previous::contains) && map.values().stream().noneMatch(previous::contains),
                            "map holder requires restart: "+field.getName());
                if(value instanceof Object[] array)
                    require(Arrays.stream(array).noneMatch(previous::contains), "array holder requires restart: "+field.getName());
                if(value==null || !previous.contains(value)) continue;
                require(!Modifier.isFinal(field.getModifiers()), "final holder field requires restart: "+holder.getClass().getName()+"."+field.getName());
                String factoryName=productNames.get(value);
                if(factoryName!=null) {
                    require(holders.get(holder)!=null,"another factory product holds the edited product");
                    XmlFactoryProduct.requireProductReference(factory,holders.get(holder),field,factoryName);
                    require(field.getType().isAssignableFrom(products.get(factoryName).nextType()), "incompatible holder field "+field.getName());
                }
                result.add(new Link(holder,field,value));
            }
        }
        return result;
    }

    private static void recreate(Object context,Object factory,Map<String,Object> instances,List<Link> links,Map<String,Class<?>> changedTypes,Map<String,XmlFactoryProduct> products,boolean candidate) throws Exception {
        IdentityHashMap<Object,Object> replacements=new IdentityHashMap<>();
        for(var entry:products.entrySet()) {
            XmlFactoryProduct product=entry.getValue();
            Object current=product.lookup(context,factory,entry.getKey(),candidate);
            replacements.put(product.previous(),current);
        }
        for(var entry:instances.entrySet()) if(entry.getValue()!=null && !products.containsKey(entry.getKey())) {
            Object current=SpringReflection.getBean(context,entry.getKey());
            require(current.getClass()==changedTypes.getOrDefault(entry.getKey(),entry.getValue().getClass()), "replacement type/proxy changed: "+entry.getKey());
            replacements.put(entry.getValue(),current);
        }
        for(var link:links) if(link.current()==link.previous) link.set(replacements.get(link.previous));
    }

    static void resolvePlaceholders(Object factory,Object bd) throws Exception {
        ClassLoader loader=factory.getClass().getClassLoader();
        Class<?> resolver=Class.forName("org.springframework.util.StringValueResolver",false,loader);
        Object proxy=Proxy.newProxyInstance(loader,new Class<?>[]{resolver},(p,m,a)->{
            if(m.getName().equals("resolveStringValue")) return call(factory,"resolveEmbeddedValue",String.class,a[0]);
            if(m.getName().equals("toString")) return "Reclazz XML values";
            if(m.getName().equals("hashCode")) return System.identityHashCode(p);
            if(m.getName().equals("equals")) return p==a[0];
            throw new UnsupportedOperationException(m.getName());
        });
        Class<?> visitor=Class.forName("org.springframework.beans.factory.config.BeanDefinitionVisitor",false,loader);
        Object instance=visitor.getConstructor(resolver).newInstance(proxy);
        setSpring(instance,"visitBeanDefinition","org.springframework.beans.factory.config.BeanDefinition",bd);
    }
    private static void setSpring(Object object,String method,String type,Object value) throws Exception {
        call(object,method,Class.forName(type,false,object.getClass().getClassLoader()),value);
    }
    private static Object call(Object object,String method) throws Exception { return object.getClass().getMethod(method).invoke(object); }
    private static Object call(Object object,String method,Class<?> type,Object value) throws Exception { return object.getClass().getMethod(method,type).invoke(object,value); }
    private static boolean nonempty(String value) { return value!=null && !value.isEmpty(); }
    private static String[] sorted(String[] names) { Arrays.sort(names); return names; }
    private static void require(boolean condition,String reason) { if(!condition) throw new IllegalArgumentException(reason); }
}
