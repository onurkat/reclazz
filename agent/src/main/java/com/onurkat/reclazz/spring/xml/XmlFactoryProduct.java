/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Set;
import static com.onurkat.reclazz.spring.xml.XmlAliasPublication.call;
import static com.onurkat.reclazz.spring.xml.XmlAliasPublication.require;

/** Identity of an already published local product. Spring owns its cache and all destruction. */
record XmlFactoryProduct(Object factory,Object previous,Class<?> nextType) {
    private static final String FACTORY="org.springframework.beans.factory.FactoryBean";
    private static final String SMART="org.springframework.beans.factory.SmartFactoryBean";
    private static final Set<String> CONTEXT_PROCESSORS=Set.of(
            "org.springframework.context.support.ApplicationContextAwareProcessor",
            "org.springframework.context.support.ApplicationListenerDetector",
            "org.springframework.context.support.PostProcessorRegistrationDelegate$BeanPostProcessorChecker");

    static XmlFactoryProduct inspect(Object registry,String name,Object old,Object candidate) throws Exception {
        ClassLoader loader=(ClassLoader)call(registry,"getBeanClassLoader");
        Class<?> contract=Class.forName(FACTORY,false,loader);
        Class<?> smart=Class.forName(SMART,false,loader);
        Object raw=call(registry,"getSingleton",name);
        require(raw!=null && raw.getClass().getName().equals(SpringReflection.getBeanClassName(old)),
                "factory is cold or wrapped");
        Object cached=call(registry,"getCachedObjectForFactoryBean",name);
        require(cached!=null && !isProxy(cached.getClass()),"singleton product is cold, absent or wrapped");
        Class<?> next=Class.forName(SpringReflection.getBeanClassName(candidate),false,loader);
        require(contract.isAssignableFrom(next) && !smart.isInstance(raw) && !smart.isAssignableFrom(next)
                && !isProxy(next), "smart or indirect factory");
        for (Class<?> type : List.of(raw.getClass(), next)) {
            // A property change can flip an application-defined singleton policy.
            // The native default always returns true without running application code.
            require(type.getMethod("isSingleton").getDeclaringClass()==contract, "custom singleton policy");
            for(String marker:List.of("org.springframework.beans.factory.config.BeanPostProcessor",
                    "org.springframework.beans.factory.config.BeanFactoryPostProcessor",
                    "org.springframework.context.ApplicationListener", "org.springframework.context.Lifecycle",
                    "org.springframework.beans.factory.InitializingBean", "javax.sql.DataSource",
                    "java.util.concurrent.Executor", "java.lang.Thread")) {
                require(!Class.forName(marker,false,loader).isAssignableFrom(type),"infrastructure factory");
            }
        }
        require(raw!=cached,"factory returns itself");
        for(Object processor:(List<?>)call(registry,"getBeanPostProcessors")) {
            Class<?> owner=processor.getClass().getMethod("postProcessAfterInitialization",Object.class,String.class).getDeclaringClass();
            require(owner.getName().equals("org.springframework.beans.factory.config.BeanPostProcessor")
                    || CONTEXT_PROCESSORS.contains(processor.getClass().getName()),"unknown product post-processor");
        }
        Class<?> oldType=declaredProduct(loader,raw.getClass(),contract);
        Class<?> nextType=declaredProduct(loader,next,contract);
        require(oldType==cached.getClass() && nextType!=null && !nextType.isInterface()
                && nextType!=Object.class && !isProxy(nextType),"unknown or wrapped product type");
        require(oldType.isAssignableFrom(nextType) || nextType.isAssignableFrom(oldType), "incompatible declared product");
        var product=new XmlFactoryProduct(raw,cached,nextType);
        product.verifyOwnership(registry,name);
        return product;
    }
    private static boolean isProxy(Class<?> type) {
        return Proxy.isProxyClass(type) || type.getName().contains("$$");
    }
    private static Class<?> declaredProduct(ClassLoader loader,Class<?> impl,Class<?> contract) throws Exception {
        Class<?> type=Class.forName("org.springframework.core.ResolvableType",false,loader);
        Object resolved=type.getMethod("forClass",Class.class).invoke(null,impl);
        Object factoryType=type.getMethod("as",Class.class).invoke(resolved,contract);
        return (Class<?>)type.getMethod("resolveGeneric",int[].class).invoke(factoryType,(Object)new int[]{0});
    }
    void verifyOwnership(Object registry,String name) throws Exception {
        require(call(registry,"getSingleton",name)==factory && call(registry,"getCachedObjectForFactoryBean",name)==previous,
                "factory or product changed during reload");
        for(String other:(String[])call(registry,"getSingletonNames")) {
            if(other.equals(name)) continue;
            Object raw=call(registry,"getSingleton",other);
            Object cached=call(registry,"getCachedObjectForFactoryBean",other);
            require(raw!=factory && raw!=previous && cached!=factory && cached!=previous,
                    "factory or product has another singleton owner");
        }
    }
    static void requireProductReference(Object registry,String holder,Field field,String name) throws Exception {
        Object bd=SpringReflection.getBeanDefinition(registry,holder);
        require(bd!=null,"holder has no local definition");
        for(Object property:SpringReflection.getPropertyValueArray(call(bd,"getPropertyValues"))) {
            if(!field.getName().equals(call(property,"getName"))) continue;
            Object value=call(property,"getValue");
            if(value!=null && value.getClass().getName().equals("org.springframework.beans.factory.config.RuntimeBeanReference")
                    && !(boolean)call(value,"isToParent") && name.equals(call(registry,"canonicalName",(String)call(value,"getBeanName")))) return;
        }
        throw new IllegalArgumentException("cannot attribute holder "+holder+"."+field.getName()+" to product ref="+name);
    }
    Object lookup(Object context,Object registry,String name,boolean candidate) throws Exception {
        Object raw=SpringReflection.getBean(context,"&"+name);
        require((boolean)call(raw,"isSingleton"),"replacement factory does not provide a singleton");
        Object value=SpringReflection.getBean(context,name);
        Class<?> expected=candidate?nextType:previous.getClass();
        require(value!=null && value.getClass()==expected && call(registry,"getCachedObjectForFactoryBean",name)==value,
                "replacement product type or cache changed");
        return value;
    }
}
