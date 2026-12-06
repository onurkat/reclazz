/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.util.Reflect;
import java.beans.PropertyDescriptor;
import java.lang.reflect.*;
import java.util.*;
import static com.onurkat.reclazz.spring.xml.XmlAliasPublication.call;
import static com.onurkat.reclazz.spring.xml.XmlAliasPublication.require;

/** Preflight named XML injections before a replacement can change an owning factory. */
final class XmlClassConsumers {
    private final Object factory;
    private final Class<?> oldType, nextType;
    private final boolean local;
    private final Set<String> names;
    private final Set<Class<?>> checkedFields = new HashSet<>();

    private XmlClassConsumers(Object factory,Class<?> oldType,Class<?> nextType,boolean local,Set<String> names) {
        this.factory=factory; this.oldType=oldType; this.nextType=nextType; this.local=local; this.names=names;
    }

    static void preflight(List<SpringXmlReloader.OwnerChange> changes,List<Object> owners,List<Object> contexts) {
        Set<String> roots = new LinkedHashSet<>();
        for (var change:changes) for (var edit:change.diff.recreated)
            if (edit.product() == null && XmlBeanRecreator.changesClass(edit.previous(),edit.candidate())) roots.add(edit.name());
        for (String name:roots) {
            try {
                require(changes.size()==owners.size(),"some owning contexts are unavailable");
                for (var change:changes) {
                    change.activate();
                    var edit=change.diff.recreated.stream().filter(r->r.name().equals(name) && r.product() == null).findFirst()
                            .orElseThrow(()->new IllegalStateException("class swap not admitted in every owner"));
                    Object owner=change.factory;
                    ClassLoader loader=(ClassLoader)call(owner,"getBeanClassLoader");
                    Class<?> old=Class.forName(SpringReflection.getBeanClassName(edit.previous()),false,loader);
                    Class<?> next=Class.forName(SpringReflection.getBeanClassName(edit.candidate()),false,loader);
                    Set<String> names=new LinkedHashSet<>(List.of(name));
                    names.addAll(Arrays.asList((String[])call(owner,"getAliases",name)));
                    var originals=XmlBeanRecreator.checkClassHolders(owner,name,next);
                    for (Object related:XmlAliasPublication.hierarchy(owner,contexts)) {
                        // A parent cannot see a child definition. A child can inherit the parent's binding.
                        if (related!=owner && !canSeeOwner(related,owner)) continue;
                        // Child-context holders are updated by the recreation, whose preflight checks
                        // their field types against the new class; their definitions are checked below.
                        Set<String> visibleNames=new LinkedHashSet<>(names);
                        if(related!=owner) {
                            for(String bound:names) visibleNames.addAll(Arrays.asList((String[])call(related,"getAliases",bound)));
                        }
                        var probe=new XmlClassConsumers(related,old,next,related==owner,visibleNames);
                        for (String bound:visibleNames) XmlAliasReferences.checkClass(related,bound,probe);
                    }
                }
            } catch (Exception | LinkageError refused) {
                for(var change:changes) {
                    change.diff.recreated.removeIf(r->r.name().equals(name));
                    change.diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(name,
                            "class attribute changed; "+com.onurkat.reclazz.ui.Failures.describe(refused)));
                }
            }
        }
    }

    private static boolean canSeeOwner(Object factory,Object owner) throws Exception {
        Set<Object> seen=Collections.newSetFromMap(new IdentityHashMap<>());
        while (factory!=null && seen.add(factory)) {
            if(factory==owner)return true;
            factory=call(factory,"getParentBeanFactory");
            if(factory!=null && Reflect.findMethod(factory.getClass(),"getBeanFactory")!=null)factory=call(factory,"getBeanFactory");
        }
        return false;
    }

    boolean matchesReference(Object raw,String name) throws Exception {
        if(raw==null || !raw.getClass().getName().equals("org.springframework.beans.factory.config.RuntimeBeanReference")) return false;
        return name.equals(call(raw,"getBeanName")) && Boolean.FALSE.equals(call(raw,"isToParent"));
    }

    /** A ManagedList with an element naming the changed bean. */
    boolean listElementReference(Object raw,String name) throws Exception {
        if(raw==null || !raw.getClass().getName().equals("org.springframework.beans.factory.support.ManagedList")) return false;
        for(Object item:(Collection<?>)raw) if(matchesReference(item,name)) return true;
        return false;
    }

    void listSetter(Object def,String bean,String property) throws Exception {
        Class<?> owner=consumer(def,bean);
        Class<?> utils=Class.forName("org.springframework.beans.BeanUtils",false,factory.getClass().getClassLoader());
        var descriptor=(PropertyDescriptor)utils.getMethod("getPropertyDescriptor",Class.class,String.class).invoke(null,owner,property);
        Method method=descriptor==null?null:descriptor.getWriteMethod();
        require(method!=null && method.getParameterCount()==1 && List.class.isAssignableFrom(method.getParameterTypes()[0]),
                "unknown list setter "+bean+"."+property);
        Type parameter=method.getGenericParameterTypes()[0];
        Class<?> element=Object.class;
        if(parameter instanceof ParameterizedType type && type.getActualTypeArguments().length==1) {
            Type argument=type.getActualTypeArguments()[0];
            element=bound(argument);
        }
        require(element!=null && element.isAssignableFrom(nextType),"incompatible list element "+bean+"."+property);
    }

    /** The class a list element must be, through wildcards and type variables; null when unknown. */
    private static Class<?> bound(Type type) {
        if(type instanceof Class<?> c) return c;
        if(type instanceof ParameterizedType p && p.getRawType() instanceof Class<?> c) return c;
        if(type instanceof WildcardType w) return w.getLowerBounds().length>0 ? null : bound(w.getUpperBounds()[0]);
        if(type instanceof TypeVariable<?> v) return bound(v.getBounds()[0]);
        return null;
    }

    void checkNamedConsumer(Object def,String registeredName,String enclosing) throws Exception {
        Object method=call(def,"getFactoryMethodName");
        require(method==null,"factory method "+method+" consumes the changed bean on "+enclosing);
        require(registeredName!=null,"nested consumer on "+enclosing);
    }

    private Class<?> consumer(Object def,String bean) throws Exception {
        // A named consumer of a child context is checked with that context's own loader; the
        // recreation updates it. A nested consumer (an inner bean) is not reached by it.
        require(bean!=null,"nested consumer " + bean);
        require(call(def,"getFactoryMethodName")==null && call(def,"getFactoryBeanName")==null,
                "factory-created consumer "+bean);
        String name=SpringReflection.getBeanClassName(def);
        require(name!=null,"consumer type unavailable: "+bean);
        return Class.forName(name,false,(ClassLoader)call(factory,"getBeanClassLoader"));
    }

    void setter(Object def,String bean,String property) throws Exception {
        Class<?> owner=consumer(def,bean);
        Class<?> utils=Class.forName("org.springframework.beans.BeanUtils",false,factory.getClass().getClassLoader());
        var descriptor=(PropertyDescriptor)utils.getMethod("getPropertyDescriptor",Class.class,String.class).invoke(null,owner,property);
        Method method=descriptor==null?null:descriptor.getWriteMethod();
        require(method!=null && method.getParameterCount()==1 && method.getGenericParameterTypes()[0] instanceof Class<?> expected && expected.isAssignableFrom(nextType),
                "incompatible or unknown setter "+bean+"."+property);
    }

    void constructor(Object def,String bean,int index,int count) throws Exception {
        Class<?> owner=consumer(def,bean);
        var options=Arrays.stream(owner.getDeclaredConstructors()).filter(c->c.getParameterCount()==count).toList();
        require(options.size()==1 && index>=0 && index<count && !options.get(0).isVarArgs()
                        && options.get(0).getGenericParameterTypes()[index] instanceof Class<?> expected && expected.isAssignableFrom(nextType),
                "incompatible or unresolved constructor on "+bean);
    }

    void autowiring(Object def,String registeredName,String bean,int arguments) throws Exception {
        if(Boolean.TRUE.equals(call(def,"isAbstract"))) return;
        String name=SpringReflection.getBeanClassName(def);
        ClassLoader loader=(ClassLoader)call(factory,"getBeanClassLoader");
        String factoryMethod=(String)call(def,"getFactoryMethodName");
        Class<?> type;
        if(factoryMethod!=null) {
            Method accessor=Reflect.findMethod(def.getClass(),"getResolvedFactoryMethod");
            Method resolved=accessor==null ? null : (Method)accessor.invoke(def);
            if (resolved!=null) {
                if(resolved.getParameterCount()>arguments) parameters(resolved,bean);
                type=resolved.getReturnType();
            } else {
                String factoryBean=(String)call(def,"getFactoryBeanName");
                Class<?> maker=factoryBean!=null ? publishedType(factoryBean)
                        : name==null ? null : Class.forName(name,false,loader);
                if(maker!=null) {
                    for(Class<?> c=maker;c!=null;c=c.getSuperclass()) {
                        for(Method option:c.getDeclaredMethods()) {
                            if(option.getName().equals(factoryMethod) && option.getParameterCount()>arguments)
                                parameters(option,bean);
                        }
                    }
                }
                type=registeredName==null ? null : publishedType(registeredName);
            }
        } else {
            type=name==null ? null : Class.forName(name,false,loader);
        }
        if(type==null || type.getClassLoader()==null) return;
        int mode=(int)call(def,"getResolvedAutowireMode");
        for(var ctor:type.getDeclaredConstructors()) {
            if (factoryMethod==null && arguments==0 && (mode==3 || injected(ctor,"") || (type.getDeclaredConstructors().length==1 && ctor.getParameterCount()>0)))
                parameters(ctor,bean);
        }
        if(mode==2) for(var method:type.getMethods())
            if(method.getName().startsWith("set") && method.getParameterCount()==1) parameters(method,bean);
        for(Class<?> c=type;c!=null && c.getClassLoader()!=null && checkedFields.add(c);c=c.getSuperclass()){
            for(Field field:c.getDeclaredFields()) if(injected(field,field.getName())) possible(field.getGenericType(),bean);
            for(Method m:c.getDeclaredMethods()) if(injected(m,m.getName().startsWith("set") ? java.beans.Introspector.decapitalize(m.getName().substring(3)) : m.getName())) parameters(m,bean);
        }
    }

    private Class<?> publishedType(String bean) throws Exception {
        Method lookup=Reflect.findMethod(factory.getClass(),"getType",String.class,boolean.class);
        return lookup==null ? null : (Class<?>)lookup.invoke(factory,bean,false);
    }

    private boolean injected(AnnotatedElement element,String defaultName) throws Exception {
        if(element.getDeclaredAnnotations().length==0)return false;
        ClassLoader loader=factory.getClass().getClassLoader();
        for(String namespace:List.of("javax","jakarta")) {
            var resource=XmlAliasReferences.merged(element,namespace+".annotation.Resource",loader);
            if(resource!=null) {
                String explicit=(String)resource.annotationType().getMethod("name").invoke(resource);
                String selected=explicit.isEmpty() ? defaultName : explicit;
                if(explicit.contains("${")) {
                    selected=(String)call(factory,"resolveEmbeddedValue",explicit);
                    if(selected==null || selected.contains("${")) return true;
                }
                if(!explicit.isEmpty() || Boolean.TRUE.equals(call(factory,"containsBean",selected))) {
                    // Injected by name: a restart injects the new class there, which the field or
                    // setter parameter must accept, as Spring's injection would require.
                    if(names.contains(selected)) {
                        Class<?> target=element instanceof Field field ? field.getType()
                                : element instanceof Method method && method.getParameterCount()==1 ? method.getParameterTypes()[0] : null;
                        require(target!=null && target.isAssignableFrom(nextType),"named resource injection of an incompatible type on "+element);
                    }
                    return false;
                }
                return true;
            }
        }
        for(String annotation:List.of("org.springframework.beans.factory.annotation.Autowired",
                "javax.inject.Inject","jakarta.inject.Inject")) {
            if (XmlAliasReferences.merged(element,annotation,loader)!=null) return true;
        }
        return false;
    }

    void referenceType(Object raw,String bean) throws Exception {
        if(raw==null || !raw.getClass().getName().equals("org.springframework.beans.factory.config.RuntimeBeanReference")) return;
        Method method=Reflect.findMethod(raw.getClass(),"getBeanType");
        if(method!=null && method.invoke(raw) instanceof Class<?> type) possible(type,bean);
    }

    private void parameters(Executable member,String bean) {
        for(Type argument:member.getGenericParameterTypes())possible(argument,bean);
    }
    private void possible(Type dependency,String bean) {
        require(!couldSupply(dependency,oldType) && !couldSupply(dependency,nextType),
                "by-type injection on "+bean+" ("+dependency.getTypeName()+")");
    }

    private static boolean couldSupply(Type dependency,Class<?> implementation) {
        if(dependency instanceof Class<?> raw) {
            return raw.isAssignableFrom(implementation)
                    || raw.isArray() && couldSupply(raw.getComponentType(),implementation);
        }
        if(dependency instanceof ParameterizedType p && p.getRawType() instanceof Class<?> raw) {
            if(raw.isAssignableFrom(implementation)) return true;
            Type[] args=p.getActualTypeArguments();
            if(raw==Map.class && args.length==2 && args[0]==String.class) return couldSupply(args[1],implementation);
            if(args.length!=1) return false;
            if(Set.of(List.class,Set.class,Collection.class,Optional.class).contains(raw)
                    || Set.of("org.springframework.beans.factory.ObjectFactory","org.springframework.beans.factory.ObjectProvider",
                              "javax.inject.Provider","jakarta.inject.Provider").contains(raw.getName())) {
                return couldSupply(args[0],implementation);
            }
            return false;
        }
        if(dependency instanceof GenericArrayType a) return couldSupply(a.getGenericComponentType(),implementation);
        if(dependency instanceof WildcardType w) return Arrays.stream(w.getUpperBounds()).allMatch(t->couldSupply(t,implementation));
        if(dependency instanceof TypeVariable<?> t) return Arrays.stream(t.getBounds()).allMatch(b->couldSupply(b,implementation));
        return true;
    }
}
