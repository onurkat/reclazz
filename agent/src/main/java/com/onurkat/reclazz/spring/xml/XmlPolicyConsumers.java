/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import static com.onurkat.reclazz.spring.xml.SpringIntegrationEndpoints.call;
import static com.onurkat.reclazz.spring.xml.XmlAliasPublication.require;
import com.onurkat.reclazz.platform.XmlBeanLifecycle;
import java.lang.reflect.*;
import java.util.*;

final class XmlPolicyConsumers {
    private record Targets(String before, String after) { }
    final Map<Targets,XmlAliasRepairs> repairs = new LinkedHashMap<>();
    private final Object context, factory;
    private final Map<String,XmlSelectionPolicy.Flags> policies;
    private final List<Class<?>> types;
    private final XmlBeanLifecycle lifecycle;

    XmlPolicyConsumers(Object context, Object factory, Map<String,XmlSelectionPolicy.Flags> policies,
                       List<Class<?>> types, XmlBeanLifecycle lifecycle) {
        this.context=context;
        this.factory=factory;
        this.policies=policies;
        this.types=types;
        this.lifecycle=lifecycle;
    }

    void inspect(Object related) throws Exception {
        for (String name : (String[])call(related,"getSingletonNames")) {
            Object instance=call(related,"getSingleton",name);
            if (instance == null) continue;
            Class<?> holder=instance.getClass();
            try {
                Class<?> aop=Class.forName("org.springframework.aop.support.AopUtils",false,related.getClass().getClassLoader());
                holder=(Class<?>)aop.getMethod("getTargetClass",Object.class).invoke(null,instance);
            } catch (ClassNotFoundException standalone) { /* A BeanFactory can run without Spring AOP. */ }
            int mode = 0;
            Object properties = null;
            if ((boolean)call(related,"containsBeanDefinition",name)) {
                Object def=call(related,"getMergedBeanDefinition",name);
                mode=(int)call(def,"getResolvedAutowireMode");
                properties=call(def,"getPropertyValues");
            }
            for (Class<?> type=holder; type!=null && type.getClassLoader()!=null; type=type.getSuperclass()) {
                for (Field field:type.getDeclaredFields()) {
                    if (!Modifier.isStatic(field.getModifiers()) && relevant(field.getGenericType()) && annotated(field))
                        inspectSite(related,name,holder,field,field,field.getGenericType());
                }
                for (Method method:type.getDeclaredMethods()) {
                    if (Modifier.isStatic(method.getModifiers()) || method.isBridge() || method.isSynthetic()) continue;
                    // Spring skips an autowired setter when XML supplies that property explicitly.
                    if (properties!=null && method.getName().startsWith("set") && method.getName().length()>3
                            && method.getParameterCount()==1 && call(properties,"getPropertyValue",
                            java.beans.Introspector.decapitalize(method.getName().substring(3)))!=null) continue;
                    for (Parameter param:method.getParameters()) {
                        if (!relevant(param.getParameterizedType())) continue;
                        if (annotated(method)) inspectSite(related,name,holder,param,method,param.getParameterizedType());
                        else if ((mode==2 && method.getName().startsWith("set")) || annotation(method,"org.springframework.context.annotation.Bean"))
                            throw new IllegalStateException("unverified type-based factory or property injection on "+name);
                    }
                }
                Constructor<?>[] constructors=type.getDeclaredConstructors();
                for (var constructor:constructors) for (var param:constructor.getParameters()) {
                    if (relevant(param.getParameterizedType()) && (annotated(constructor) || mode==3 || constructors.length==1))
                        inspectSite(related,name,holder,param,constructor,param.getParameterizedType());
                }
            }
        }
    }

    static boolean eagerInjection(Object factory,String bean,String target,Object candidate) throws Exception {
        Object selected=call(factory,"getSingleton",target), holder=call(factory,"getSingleton",bean);
        if (holder==null || selected==null || !holder.getClass().getName().equals(call(candidate,"getBeanClassName"))
                || !XmlAliasReferences.standardResolver(factory)) return false;
        boolean processor=((List<?>)call(factory,"getBeanPostProcessors")).stream().anyMatch(p -> p.getClass().getName()
                .equals("org.springframework.beans.factory.annotation.AutowiredAnnotationBeanPostProcessor"));
        if (!processor) return false;
        Object properties=call(candidate,"getPropertyValues");
        Object args=call(candidate,"getConstructorArgumentValues");
        for (Class<?> type=holder.getClass(); type!=null && type.getClassLoader()!=null; type=type.getSuperclass()) {
            for (Field field:type.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) && eagerSite(factory,bean,holder,selected,field,field,
                        field.getType(),field.getGenericType())) return true;
            }
            for (Method method:type.getDeclaredMethods()) {
                if (Modifier.isStatic(method.getModifiers()) || method.isBridge() || method.getParameterCount()!=1
                        || !method.getName().startsWith("set") || method.getName().length()<=3) continue;
                String property=java.beans.Introspector.decapitalize(method.getName().substring(3));
                if (call(properties,"getPropertyValue",property)!=null) continue;
                var parameter=method.getParameters()[0];
                if (eagerSite(factory,bean,holder,selected,method,parameter,parameter.getType(),parameter.getParameterizedType())) return true;
            }
            if (type!=holder.getClass() || !(boolean)call(args,"isEmpty")) continue;
            for (var constructor:type.getDeclaredConstructors()) for (var parameter:constructor.getParameters()) {
                if (eagerSite(factory,bean,holder,selected,constructor,parameter,parameter.getType(),parameter.getParameterizedType())) return true;
            }
        }
        return false;
    }

    private static boolean eagerSite(Object factory,String bean,Object holder,Object selected,AnnotatedElement member,
                                     AnnotatedElement site,Class<?> raw,Type generic) throws Exception {
        if (raw!=generic || !raw.isInstance(selected)) return false;
        ClassLoader loader=factory.getClass().getClassLoader();
        var autowired=XmlAliasReferences.merged(member,"org.springframework.beans.factory.annotation.Autowired",loader);
        if (autowired==null || !(boolean)autowired.annotationType().getMethod("required").invoke(autowired)
                || XmlAliasReferences.merged(member,"org.springframework.context.annotation.Lazy",loader)!=null
                || XmlAliasReferences.merged(site,"org.springframework.context.annotation.Lazy",loader)!=null) return false;
        return new XmlAliasResolution(factory,raw,Map.of()).resolve(site,bean,holder.getClass(),false)==selected;
    }

    private boolean relevant(Type target) {
        if (target instanceof Class<?> raw) {
            if (raw.isArray()) return relevant(raw.getComponentType());
            if (Collection.class.isAssignableFrom(raw) || Map.class.isAssignableFrom(raw) || provider(raw)) return true;
            return types.stream().anyMatch(raw::isAssignableFrom);
        }
        if (target instanceof ParameterizedType p && p.getRawType() instanceof Class<?> raw) {
            if (raw==Optional.class || Collection.class.isAssignableFrom(raw) || Map.class.isAssignableFrom(raw) || provider(raw)) {
                var args=p.getActualTypeArguments();
                return relevant(args[args.length-1]);
            }
            return relevant(raw);
        }
        return true; // Native generic resolution is needed; an unresolved live consumer must hold.
    }

    private static boolean provider(Class<?> type) {
        return Set.of("org.springframework.beans.factory.ObjectProvider","org.springframework.beans.factory.ObjectFactory",
                "jakarta.inject.Provider","javax.inject.Provider").contains(type.getName());
    }

    private boolean annotation(AnnotatedElement site,String type) throws Exception {
        return XmlAliasReferences.merged(site,type,factory.getClass().getClassLoader())!=null;
    }

    private boolean annotated(AnnotatedElement site) throws Exception {
        return annotation(site,"org.springframework.beans.factory.annotation.Autowired")
                || annotation(site,"jakarta.inject.Inject") || annotation(site,"javax.inject.Inject")
                || resource(site);
    }

    private boolean resource(AnnotatedElement site) throws Exception {
        return annotation(site,"jakarta.annotation.Resource") || annotation(site,"javax.annotation.Resource");
    }

    private void inspectSite(Object related,String bean,Class<?> holder,AnnotatedElement site,Member member,Type target) throws Exception {
        require(related==factory,"inherited selection on consumer "+bean);
        require(target instanceof Class<?>,"generic/provider injection on "+bean);
        Class<?> raw=(Class<?>)target;
        require(!raw.isArray() && !Collection.class.isAssignableFrom(raw) && !Map.class.isAssignableFrom(raw) && !provider(raw),
                "container/provider injection on "+bean);
        AnnotatedElement declaration = (AnnotatedElement)member;
        require(!resource(declaration),"name-based resource injection on "+bean);
        require(!annotation(declaration,"org.springframework.context.annotation.Lazy")
                && !annotation(site,"org.springframework.context.annotation.Lazy"),"lazy injection on "+bean);
        Object old=new XmlAliasResolution(factory,raw,Map.of()).resolve(site,bean,holder,false);
        Object next=new XmlAliasResolution(factory,raw,policies).resolve(site,bean,holder,false);
        if (old==next) return;
        require(!(member instanceof Constructor<?>),"constructor injection on "+bean);
        var pair=new Targets(singletonName(old),singletonName(next));
        require(Arrays.asList((String[])call(factory,"getDependenciesForBean",bean)).contains(pair.before),
                "unverified existing dependency on "+bean);
        XmlAliasRepairs repair=repairs.get(pair);
        if (repair==null) {
            repair=new XmlAliasRepairs(context,factory,null,pair.before,pair.after,lifecycle);
            repairs.put(pair,repair);
        }
        repair.selection(bean,member);
    }

    private String singletonName(Object value) throws Exception {
        String result=null;
        for(String name:(String[])call(factory,"getSingletonNames")) {
            if(call(factory,"getSingleton",name)!=value) continue;
            require(result==null,"candidate has multiple singleton owners");
            result=name;
        }
        require(result!=null,"candidate has no established owner");
        return result;
    }
}
