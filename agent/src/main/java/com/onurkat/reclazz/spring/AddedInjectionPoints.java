/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.bootstrap.ReflectionBridge;
import com.onurkat.reclazz.platform.PlatformContext;
import com.onurkat.reclazz.transform.KeepBaseline;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.beans.Introspector;
import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.util.*;

import static com.onurkat.reclazz.spring.PropertyChangeCheck.call;

/** Applies new annotation injection points to an existing, definition-owned singleton. */
final class AddedInjectionPoints {
    private AddedInjectionPoints() {}
    private static final String VALUE = "org.springframework.beans.factory.annotation.Value";
    private static final String AUTOWIRED = "org.springframework.beans.factory.annotation.Autowired";
    private static final String NOTE = "added injection point requires restart: ";
    private static final String ATTRIBUTE = AddedInjectionPoints.class.getName();

    static void refresh(PlatformContext platform, Class<?> owner, KeepBaseline.Input input) {
        if (owner == null || input == null || input.old() == null || input.newRaw() == null) return;
        Set<String> old = input.old().injection();
        // Unbatched saves have already advanced this baseline. Batched saves still
        // expose the old one until the framework transaction completes.
        var current = KeepBaseline.get(owner);
        Set<String> next = (current == null || current == input.old()
                ? KeepBaseline.fingerprint(input.newRaw()) : current).injection();
        if (old.equals(next)) return;
        var added = members(next, old);
        var removed = members(old, next);
        if (added.isEmpty() && removed.isEmpty()) return;
        var code = new ClassNode();
        new ClassReader(input.newRaw()).accept(code, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        var seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Object context : platform.getAllApplicationContexts()) {
            Object factory = SpringBeans.getBeanFactory(context);
            if (factory == null || !seen.add(factory)) continue;
            try {
                ClassLoader loader = (ClassLoader) call(factory, "getBeanClassLoader");
                Class<?> advised = Class.forName("org.springframework.aop.framework.Advised", false, loader);
                for (String name : (String[]) call(factory, "getSingletonNames")) {
                    Object bean = call(factory, "getSingleton", name);
                    if (bean == null) continue;
                    if (advised.isInstance(bean)) {
                        Object targetClass = advised.getMethod("getTargetClass").invoke(bean);
                        if (!(targetClass instanceof Class<?> t) || !owner.isAssignableFrom(t)) continue;
                        bean = SpringProxyReferences.target(bean);
                        if (bean == null) {
                            hold(name, "dynamic proxy target");
                            continue;
                        }
                    }
                    if (!owner.isInstance(bean) || !Boolean.TRUE.equals(call(factory,"containsBeanDefinition",name))) continue;
                    Object definition = call(factory,"getMergedBeanDefinition",name);
                    if (!Boolean.TRUE.equals(call(definition,"isSingleton"))) continue;
                    for (String key : removed) {
                        String member = key.substring(0,key.indexOf(':'));
                        clearNotes(name+"."+member);
                        call(definition,"removeAttribute",ATTRIBUTE+"."+key);
                    }
                    inject(owner, code, bean, name, factory, definition, added, platform.getPlatformId()==PlatformContext.Platform.HYBRIS);
                }
            } catch (Exception | LinkageError failure) {
                hold(owner.getName(), "cannot inspect the owning Spring factory ("+failure.getClass().getSimpleName()+")");
            }
        }
    }

    private static Set<String> members(Set<String> from, Set<String> minus) {
        Set<String> keys = new LinkedHashSet<>();
        for (String point : new TreeSet<>(from)) {
            if (minus.contains(point)) continue;
            String key=point.substring(0, point.indexOf('='));
            if (!key.startsWith("<") && key.indexOf('@') < 0) keys.add(key);
        }
        return keys;
    }

    private static void hold(String subject,String why) {
        RestartLedger.note(subject, NOTE+why);
        StatusReporter.warn(subject+": "+NOTE+why);
    }

    static void clearNotes(String subject) {
        RestartLedger.resolveWhere(subject, reason -> reason.startsWith(NOTE)
                || reason.startsWith("@Value requires restart:") || reason.equals("@Value assignment failed; save again to retry"));
    }

    static boolean managed(Object definition, Member member) throws Exception {
        return Boolean.TRUE.equals(call(definition,"getAttribute",ATTRIBUTE+"."+key(member)));
    }

    private static String key(Member member) {
        return member.getName()+":"+(member instanceof Field f ? Type.getDescriptor(f.getType()) : Type.getMethodDescriptor((Method) member));
    }

    private record Write(Field field, Object value, Object before, Member member, String key, boolean sapValue) {}

    private static void inject(Class<?> owner, ClassNode code, Object bean, String name, Object factory, Object definition,
                               Set<String> added, boolean sap) {
        if (added.isEmpty()) return;
        Map<String,Member> members=new HashMap<>();
        for (Field f: ReflectionBridge.getDeclaredFields(owner)) members.put(key(f),f);
        for (Method m: ReflectionBridge.getDeclaredMethods(owner)) members.put(key(m),m);
        List<Write> writes=new ArrayList<>();
        Set<String> dependencies=new LinkedHashSet<>();
        String subject=name;
        int committed=0;
        try {
            for (String key:added) {
                subject=name+"."+key.substring(0,key.indexOf(':'));
                Member member=members.get(key);
                if (member==null) throw new IllegalStateException("member metadata unavailable");
                String property=member instanceof Field ? member.getName() : setterProperty((Method)member);
                if (property!=null && call(call(definition,"getPropertyValues"),"getPropertyValue",property)!=null) continue;
                Field field = member instanceof Field f ? f : backingField(owner,code,(Method)member);
                if (Modifier.isFinal(field.getModifiers()) || Modifier.isStatic(member.getModifiers()) ||
                        Modifier.isStatic(field.getModifiers()) || !field.trySetAccessible())
                    throw new IllegalStateException("member is not writable");
                Annotation annotation = injectionAnnotation((AnnotatedElement)member);
                if (annotation==null) throw new IllegalStateException("injection annotation metadata unavailable");
                boolean resource=annotation.annotationType().getName().endsWith(".Resource");
                Object processor=processor(factory,annotation,resource);
                if (processor==null) continue;
                boolean isValue=annotation.annotationType().getName().equals(VALUE);
                Object value;
                try {
                    value=resolve(factory,name,bean,member,annotation,processor,sap,dependencies);
                } catch (Exception e) {
                    if (isValue && sap && added.size()==1)
                        call(definition,"setAttribute",ATTRIBUTE+"."+key,Boolean.TRUE);
                    String detail=isValue ? "cannot resolve or convert "+valueLabel(annotation)
                                         : "cannot resolve "+annotation.annotationType().getSimpleName();
                    throw new IllegalStateException(detail,e);
                }
                if (value==null && annotation.annotationType().getName().equals(AUTOWIRED)
                        && Boolean.FALSE.equals(annotation.annotationType().getMethod("required").invoke(annotation))) continue;
                writes.add(new Write(field,value,field.get(bean),member,key,sap && isValue));
            }
            for (Write w:writes) {
                subject=name+"."+w.member().getName();
                w.field().set(bean,w.value());
                committed++;
            }
            for (String dependency:dependencies) {
                if (Boolean.TRUE.equals(call(factory,"containsBean",dependency)))
                    call(factory,"registerDependentBean",dependency,name);
            }
            for (Write w:writes) {
                if (w.sapValue()) call(definition,"setAttribute",ATTRIBUTE+"."+w.key(),Boolean.TRUE);
                clearNotes(name+"."+w.member().getName());
            }
        } catch (Exception | LinkageError failure) {
            for (int i=committed-1;i>=0;i--) {
                try {writes.get(i).field().set(bean,writes.get(i).before());}
                catch (IllegalAccessException | RuntimeException rollback) {hold(subject,"could not restore original field");}
            }
            String reason=failure instanceof IllegalStateException ? failure.getMessage() : failure.getClass().getSimpleName();
            hold(subject,reason);
        }
    }

    private static Annotation injectionAnnotation(AnnotatedElement member) {
        for (Annotation a:member.getDeclaredAnnotations())
            if (KeepBaseline.injection(Type.getDescriptor(a.annotationType()))) return a;
        return null;
    }

    private static String setterProperty(Method method) {
        String name=method.getName();
        return name.startsWith("set") && name.length()>3 && method.getParameterCount()==1
                ? Introspector.decapitalize(name.substring(3)) : null;
    }

    private static Field backingField(Class<?> owner,ClassNode code,Method method) throws Exception {
        if (setterProperty(method)==null || method.getReturnType()!=void.class || Modifier.isSynchronized(method.getModifiers()))
            throw new IllegalStateException("setter is not a plain field assignment");
        for (var node:code.methods) {
            if (!key(method).equals(node.name+":"+node.desc)) continue;
            var ops=Arrays.stream(node.instructions.toArray()).filter(n->n.getOpcode()>=0).toList();
            if (node.tryCatchBlocks.isEmpty() && ops.size()==4 && ops.get(0) instanceof VarInsnNode self && self.getOpcode()==Opcodes.ALOAD && self.var==0
                    && ops.get(1) instanceof VarInsnNode arg && arg.var==1 && arg.getOpcode()==Type.getArgumentTypes(node.desc)[0].getOpcode(Opcodes.ILOAD)
                    && ops.get(2) instanceof FieldInsnNode field && field.getOpcode()==Opcodes.PUTFIELD && field.owner.equals(code.name)
                    && ops.get(3).getOpcode()==Opcodes.RETURN) {
                Field f=ReflectionBridge.getDeclaredField(owner,field.name);
                if (Type.getDescriptor(f.getType()).equals(field.desc)) return f;
            }
        }
        throw new IllegalStateException("setter is not a plain field assignment");
    }

    private static Object processor(Object factory, Annotation annotation, boolean resource) throws Exception {
        String type=resource ? "org.springframework.context.annotation.CommonAnnotationBeanPostProcessor"
                             : "org.springframework.beans.factory.annotation.AutowiredAnnotationBeanPostProcessor";
        Class<?> required=Class.forName(type,false,factory.getClass().getClassLoader());
        for (Object p:(List<?>) call(factory,"getBeanPostProcessors")) {
            if (!required.isInstance(p)) continue;
            Object configured=com.onurkat.reclazz.util.Reflect.readField(p,resource ? "resourceAnnotationTypes" : "autowiredAnnotationTypes");
            if (!(configured instanceof Set<?> types)) throw new IllegalStateException("cannot verify Spring annotation processor");
            if (types.contains(annotation.annotationType())) return p;
        }
        return null;
    }

    private static String valueLabel(Annotation annotation) throws Exception {
        String expression=(String)annotation.annotationType().getMethod("value").invoke(annotation);
        try { return "key "+valueKey(expression); }
        catch (IllegalStateException unsupported) { return "unsupported value expression"; }
    }

    private static Object resolve(Object factory,String name,Object bean,Member member,Annotation annotation,Object processor,boolean sap,Set<String> dependencies) throws Exception {
        String kind=annotation.annotationType().getName();
        ClassLoader loader=(ClassLoader)call(factory,"getBeanClassLoader");
        Class<?> type;
        Object metadata;
        Class<?> descriptorType=Class.forName("org.springframework.beans.factory.config.DependencyDescriptor",false,loader);
        Object descriptor;
        boolean required=!kind.equals(AUTOWIRED) || Boolean.TRUE.equals(annotation.annotationType().getMethod("required").invoke(annotation));
        if (member instanceof Field f) {
            type=f.getType(); metadata=f;
            descriptor=descriptorType.getConstructor(Field.class,boolean.class).newInstance(f,required);
        } else {
            Method m=(Method)member;
            type=m.getParameterTypes()[0];
            Class<?> parameter=Class.forName("org.springframework.core.MethodParameter",false,loader);
            metadata=parameter.getConstructor(Method.class,int.class).newInstance(m,0);
            descriptor=descriptorType.getConstructor(parameter,boolean.class).newInstance(metadata,required);
        }
        if (kind.equals(VALUE)) {
            String expression=(String)annotation.annotationType().getMethod("value").invoke(annotation);
            String key=valueKey(expression);
            Object raw;
            if (sap) {
                if (!SapValueRebinder.standardResolvers(factory)) throw new IllegalStateException("custom placeholder resolver");
                raw=Class.forName("de.hybris.platform.util.Config",false,loader).getMethod("getParameter",String.class).invoke(null,key);
                int colon=expression.indexOf(':');
                if (raw==null && colon>=0) raw=expression.substring(colon+1,expression.length()-1);
            } else raw=call(factory,"resolveEmbeddedValue",expression);
            if (!(raw instanceof String text) || text.contains("${") || text.contains("#{"))
                throw new IllegalStateException("unresolved placeholder");
            return call(call(factory,"getTypeConverter"),"convertIfNecessary",text,type,metadata);
        }
        if (kind.endsWith(".Resource")) {
            // Use the configured processor's own lookup, including explicit-name,
            // default-name, custom resource-factory and lazy-resolution semantics.
            Class<?> common=Class.forName("org.springframework.context.annotation.CommonAnnotationBeanPostProcessor",false,loader);
            Class<?> element=Class.forName(common.getName()+"$ResourceElement",false,loader);
            var ctor=element.getDeclaredConstructor(common,Member.class,AnnotatedElement.class,java.beans.PropertyDescriptor.class);
            ctor.setAccessible(true);
            Object point=ctor.newInstance(processor,member,member,null);
            Method lookup=element.getDeclaredMethod("getResourceToInject",Object.class,String.class);
            lookup.setAccessible(true);
            return lookup.invoke(point,bean,name);
        }
        return call(factory,"resolveDependency",descriptor,name,dependencies,null);
    }

    private static String valueKey(String text) {
        if (!text.startsWith("${") || !text.endsWith("}")) throw new IllegalStateException("unsupported value expression");
        String body=text.substring(2,text.length()-1);
        int end=body.indexOf(':');
        String key=end<0 ? body : body.substring(0,end);
        if (key.isEmpty() || key.contains("{") || key.contains("}") || key.contains("\\") ||
                (end>=0 && !SapValueRebinder.literalDefault(text,key))) throw new IllegalStateException("unsupported value expression");
        return key;
    }
}
