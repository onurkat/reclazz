/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;
import com.onurkat.reclazz.util.Reflect;
import java.beans.Introspector;
import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.nio.file.Path;
import java.util.*;

import static com.onurkat.reclazz.spring.PropertyChangeCheck.call;

/** Replays accepted SAP Config scalars without replacing the factory's startup resolver. */
public final class SapValueRebinder {
    private record Retry(Path file, String member, String key) {}
    private final Map<Object, Set<Retry>> retries = new WeakHashMap<>();
    private static final String CONFIGURER = "org.springframework.beans.factory.config.PropertyPlaceholderConfigurer";
    private static final String RETRY = "@Value assignment failed; save again to retry";
    private static final Set<Class<?>> SCALARS = Set.of(String.class, Boolean.class, Byte.class, Short.class,
            Integer.class, Long.class, Float.class, Double.class, Character.class);

    public synchronized Set<String> pendingKeys(Path file) {
        Set<String> keys = new LinkedHashSet<>();
        for (Set<Retry> entries : retries.values()) {
            for (Retry entry : entries) if (entry.file().equals(file)) keys.add(entry.key());
        }
        return keys;
    }

    public synchronized void apply(Path file, List<Object> contexts, Map<String,String> effective,
                                   Collection<String> changed, Set<String> removed) {
        Set<String> keys = new LinkedHashSet<>(changed);
        keys.addAll(removed);
        keys.addAll(pendingKeys(file));
        if (keys.isEmpty()) return;
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Object context : contexts) {
            Object factory = SpringBeans.getBeanFactory(context);
            if (factory == null || !seen.add(factory)) continue;
            Set<Retry> pending = retries.computeIfAbsent(factory, unused -> new LinkedHashSet<>());
            try {
                var scan = new Scan(factory, file, effective, changed, removed, keys, pending);
                for (String name : (String[])call(factory, "getBeanDefinitionNames")) {
                    if (!Boolean.TRUE.equals(call(factory,"containsSingleton",name))) continue;
                    Object bean = call(factory, "getSingleton", name);
                    if (bean == null) continue;
                    try {
                        scan.inspect(name,bean);
                    } catch (ReflectiveOperationException | LinkageError failure) {
                        hold(name,"could not inspect @Value injection metadata");
                    }
                }
            } catch (Exception | LinkageError failure) {
                hold("SAP Commerce @Value", "could not inspect the owning Spring factory");
            }
            pending.removeIf(entry -> entry.file().equals(file) && removed.contains(entry.key()));
            if (pending.isEmpty()) retries.remove(factory);
        }
    }

    private static final class Scan {
        final Object factory;
        final Path file;
        final Map<String,String> effective;
        final Collection<String> changed;
        final Set<String> removed, keys;
        final Set<Retry> pending;
        final Class<? extends Annotation> annotation;
        final Method expression;
        final boolean standard;

        Scan(Object factory, Path file, Map<String,String> effective, Collection<String> changed,
             Set<String> removed, Set<String> keys, Set<Retry> pending) throws Exception {
            this.factory=factory; this.file=file; this.effective=effective; this.changed=changed;
            this.removed=removed; this.keys=keys; this.pending=pending;
            ClassLoader loader=(ClassLoader)call(factory,"getBeanClassLoader");
            annotation=Class.forName("org.springframework.beans.factory.annotation.Value",false,loader).asSubclass(Annotation.class);
            expression=annotation.getMethod("value");
            standard=standardResolvers(factory);
        }

        void inspect(String name, Object bean) throws Exception {
            inspect(name,bean,false);
            if (!proxy(bean)) return;
            Object target=SpringProxyReferences.target(bean);
            if (target!=null && target!=bean) inspect(name,target,true);
        }

        void inspect(String name, Object bean, boolean addedOnly) throws Exception {
            Class<?> type=bean.getClass();
            Object definition=call(factory,"getMergedBeanDefinition",name);
            if (!addedOnly && call(definition,"getFactoryMethodName")!=null) {
                Object method=call(definition,"getResolvedFactoryMethod");
                if (method instanceof Method factoryMethod) parameters(name,bean,factoryMethod,"factory parameter");
            } else if (!addedOnly) {
                for (var constructor:type.getDeclaredConstructors()) parameters(name,bean,constructor,"constructor parameter");
            }
            for (Class<?> c=type; c!=null && c!=Object.class; c=c.getSuperclass()) {
                for (Field field:c.getDeclaredFields()) {
                    if (addedOnly && !AddedInjectionPoints.managed(definition,field)) continue;
                    if (!addedOnly && proxy(bean) && AddedInjectionPoints.managed(definition,field)) continue;
                    Annotation value=field.getAnnotation(annotation);
                    if (value!=null) target(name,bean,definition,field,value,null);
                }
                for (Method method:c.getDeclaredMethods()) {
                    if (method.isSynthetic() || method.isBridge()) continue;
                    if (addedOnly && !AddedInjectionPoints.managed(definition,method)) continue;
                    if (!addedOnly && proxy(bean) && AddedInjectionPoints.managed(definition,method)) continue;
                    Annotation value=method.getAnnotation(annotation);
                    if (value!=null) target(name,bean,definition,method,value,null);
                    else if (method.getParameterCount()==1 && method.getParameters()[0].isAnnotationPresent(annotation)) {
                        // A parameter annotation by itself does not make a method an injection point.
                        target(name,bean,definition,method,method.getParameters()[0].getAnnotation(annotation),"parameter-only setter metadata");
                    }
                }
            }
        }

        private boolean proxy(Object bean) {
            return Proxy.isProxyClass(bean.getClass()) || bean.getClass().getName().contains("$$");
        }

        void parameters(String name,Object bean,Executable executable,String reason) throws Exception {
            for (var parameter:executable.getParameters()) {
                Annotation value=parameter.getAnnotation(annotation);
                if (value!=null) target(name,bean,null,executable,value,reason);
            }
        }

        void target(String name,Object bean,Object definition,Member member,Annotation value,String unsupported) throws Exception {
            String text=(String)expression.invoke(value);
            String subject=name+"."+member.getName();
            for (String key:keys) {
                String exact="${"+key+"}";
                if (!text.contains(exact) && !text.contains("${"+key+":")
                        && !(text.startsWith("#{") && (text.contains("'"+key+"'") || text.contains("\""+key+"\"")))) continue;
                var retry=new Retry(file,subject,key);
                if (!removed.contains(key) && !changed.contains(key) && !pending.contains(retry)) continue;
                if (removed.contains(key)) { hold(subject,"removed key; lower configuration layers are unknown"); return; }
                // Spring splits a placeholder at its first ':', so it never reads a key containing one.
                if (key.indexOf(':')>=0) { hold(subject,"key contains the ':' placeholder separator"); return; }
                if (!exact.equals(text) && !literalDefault(text,key)) {
                    hold(subject,"expression requires startup placeholder or SpEL resolution"); return;
                }
                if (unsupported!=null) { hold(subject,unsupported+" requires startup injection"); return; }
                if (!standard) { hold(subject,"custom or unknown placeholder resolver"); return; }
                String nativeValue = effective.get(key);
                if (nativeValue == null || nativeValue.contains("${") || nativeValue.contains("#{")) {
                    hold(subject,"native Config value missing or requires expression evaluation"); return;
                }
                if (!Boolean.TRUE.equals(call(definition,"isExternallyManagedConfigMember",member)) && !AddedInjectionPoints.managed(definition,member)) {
                    hold(subject,"member was not a Spring injection point at startup"); return;
                }
                if (Proxy.isProxyClass(bean.getClass()) || bean.getClass().getName().contains("$$")) {
                    hold(subject,"proxy injection target"); return;
                }
                try {
                    String reason=assign(bean,definition,member,nativeValue);
                    if (reason!=null) {hold(subject,reason); return;}
                    pending.remove(retry);
                    RestartLedger.resolve(subject,RETRY);
                    RestartLedger.resolveWhere(subject, reasonText -> reasonText.startsWith("added injection point requires restart:"));
                    StatusReporter.success("SAP Commerce @Value updated: "+subject+" (key "+key+")");
                } catch (Exception failure) {
                    pending.add(retry);
                    RestartLedger.note(subject,RETRY);
                    StatusReporter.warn(subject+": "+RETRY);
                }
                return;
            }
        }

        String assign(Object bean,Object definition,Member member,String raw) throws Exception {
            int modifiers=member.getModifiers();
            Object converter=call(factory,"getTypeConverter");
            if (Modifier.isStatic(modifiers)) return "static injection target";
            Object properties=call(definition,"getPropertyValues");
            if (member instanceof Field field) {
                if (Modifier.isFinal(modifiers) || !scalar(field.getType())) return "non-writable or non-scalar field";
                if (call(properties,"getPropertyValue",field.getName())!=null) return "explicit bean property";
                Object converted=call(converter,"convertIfNecessary",raw,field.getType(),field);
                field.setAccessible(true);
                field.set(bean,converted);
            } else if (member instanceof Method method) {
                String n=method.getName();
                if (!Modifier.isPublic(modifiers) || !n.startsWith("set") || n.length()==3 || method.getReturnType()!=void.class
                        || method.getParameterCount()!=1 || !scalar(method.getParameterTypes()[0])) return "nonstandard setter";
                var descriptor=Arrays.stream(Introspector.getBeanInfo(bean.getClass(),Introspector.IGNORE_ALL_BEANINFO).getPropertyDescriptors())
                        .filter(p -> method.equals(p.getWriteMethod())).findFirst();
                if (descriptor.isEmpty() || call(properties,"getPropertyValue",descriptor.get().getName())!=null)
                    return "overridden or explicitly configured setter";
                ClassLoader loader=(ClassLoader)call(factory,"getBeanClassLoader");
                Object parameter=Class.forName("org.springframework.core.MethodParameter",false,loader)
                        .getConstructor(Method.class,int.class).newInstance(method,0);
                Object converted=call(converter,"convertIfNecessary",raw,method.getParameterTypes()[0],parameter);
                method.setAccessible(true);
                method.invoke(bean,converted);
            }
            return null;
        }
    }

    /**
     * True for exactly one placeholder "${key:default}" whose default is plain text. A present key never
     * reads its default, so the rebound value equals the restarted one; the native-value check below still
     * requires the key to exist. Nested placeholders, SpEL, braces and escapes in the default keep the restart.
     */
    static boolean literalDefault(String text, String key) {
        String prefix="${"+key+":";
        if (!text.startsWith(prefix) || !text.endsWith("}")) return false;
        String fallback=text.substring(prefix.length(),text.length()-1);
        return !fallback.contains("${") && !fallback.contains("#{") && fallback.indexOf('{')<0
                && fallback.indexOf('}')<0 && fallback.indexOf('\\')<0;
    }

    private static boolean scalar(Class<?> type) {return type.isPrimitive() || SCALARS.contains(type);}

    static boolean standardResolvers(Object factory) throws Exception {
        Object raw=Reflect.readField(factory,"embeddedValueResolvers");
        if (!(raw instanceof Collection<?> resolvers) || resolvers.isEmpty()) return false;
        boolean nativeSource=false;
        for (Object resolver:resolvers) {
            if (!resolver.getClass().getName().equals(CONFIGURER+"$PlaceholderResolvingStringValueResolver")) return false;
            Object owner=Reflect.readField(resolver,"this$0");
            if (owner==null || !owner.getClass().getName().equals(CONFIGURER)
                    || !"${".equals(Reflect.readField(owner,"placeholderPrefix"))
                    || !"}".equals(Reflect.readField(owner,"placeholderSuffix"))
                    || !":".equals(Reflect.readField(owner,"valueSeparator"))
                    || !Boolean.FALSE.equals(Reflect.readField(owner,"trimValues"))
                    || Reflect.readField(owner,"nullValue")!=null
                    || !Integer.valueOf(1).equals(Reflect.readField(owner,"systemPropertiesMode"))) return false;
            Object name=Reflect.readField(owner,"beanName");
            if ("lastResortPropertyPlaceholderConfigurer".equals(name) && nativeSource) continue;
            if (!"corePropertyPlaceholderConfigurer".equals(name) && !"globalPropertyPlaceholderConfigurer".equals(name)) return false;
            Object definition=call(factory,"getMergedBeanDefinition",name);
            Object value=call(call(definition,"getPropertyValues"),"getPropertyValue","properties");
            if (value==null || !"hybrisProperties".equals(call(call(value,"getValue"),"getBeanName"))) return false;
            nativeSource=true;
        }
        return nativeSource;
    }

    private static void hold(String subject,String reason) {
        String message="@Value requires restart: "+reason;
        RestartLedger.note(subject,message);
        StatusReporter.warn(subject+": "+message);
    }
}
