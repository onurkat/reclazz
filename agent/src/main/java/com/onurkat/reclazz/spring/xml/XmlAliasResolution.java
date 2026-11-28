/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import static com.onurkat.reclazz.spring.xml.XmlAliasPublication.call;
import static com.onurkat.reclazz.spring.xml.XmlAliasPublication.require;
import java.lang.reflect.*;
import java.util.*;

/** Native scalar dependency resolution over copies of the candidate definitions and existing identities. */
final class XmlAliasResolution {
    private final ClassLoader loader;
    private final Object preview;
    private final String target, alias;

    XmlAliasResolution(Object factory, Class<?> type, String previous, String target, String alias) throws Exception {
        this(factory, type, previous, target, alias, Map.of());
    }

    XmlAliasResolution(Object factory, Class<?> type, Map<String, XmlSelectionPolicy.Flags> policies) throws Exception {
        this(factory, type, null, null, null, policies);
    }

    private XmlAliasResolution(Object factory, Class<?> type, String previous, String target, String alias,
                               Map<String, XmlSelectionPolicy.Flags> policies) throws Exception {
        loader = factory.getClass().getClassLoader();
        this.target = target;
        this.alias = alias;
        Class<?> base = spring("beans.factory.support.DefaultListableBeanFactory");
        preview = base.getConstructor().newInstance();
        base.getMethod("copyConfigurationFrom", spring("beans.factory.config.ConfigurableBeanFactory")).invoke(preview, factory);
        Method candidates = spring("beans.factory.BeanFactoryUtils").getMethod("beanNamesForTypeIncludingAncestors",
                spring("beans.factory.ListableBeanFactory"), Class.class, boolean.class, boolean.class);
        var aliases = new LinkedHashMap<String,String>();
        for (String name : (String[])candidates.invoke(null, factory, type, true, false)) {
            Object value = call(factory, "getSingleton", name);
            require(value != null && !Boolean.TRUE.equals(call(factory, "isFactoryBean", name)),
                    "dependency preview requires a local established candidate: " + name);
            if (Boolean.TRUE.equals(call(factory, "containsBeanDefinition", name))) {
                Object definition = call(factory, "getMergedBeanDefinition", name);
                Object copy = call(definition, "cloneBeanDefinition");
                if (policies.containsKey(name)) policies.get(name).write(copy);
                SpringReflection.registerBeanDefinition(preview, name, copy);
            }
            base.getMethod("registerSingleton", String.class, Object.class).invoke(preview, name, value);
            for (String alternate : (String[])call(factory, "getAliases", name)) aliases.put(alternate, name);
        }
        if (alias != null) require(previous.equals(aliases.get(alias)), "dependency alias is not a local candidate");
        for (var entry : aliases.entrySet()) call(preview, "registerAlias", entry.getValue(), entry.getKey());
    }

    void checkProvider(Object factory,AnnotatedElement site,String bean,Class<?> owner) throws Exception {
        if (Boolean.TRUE.equals(call(factory,"isConfigurationFrozen"))) call(preview,"freezeConfiguration");
        Method get=spring("beans.factory.ObjectFactory").getMethod("getObject");
        Object held=resolve(site,bean,owner,false);
        get.invoke(held);
        Object fresh=resolve(site,bean,owner,true);
        require(get.invoke(held)==get.invoke(fresh),"qualified ObjectProvider retains its previous target on "+bean);
    }

    Object resolve(AnnotatedElement site, String bean, Class<?> owner, boolean retarget) throws Exception {
        if (retarget) {
            call(preview, "registerAlias", target, alias);
            XmlAliasPublication.clearCaches(preview);
        }
        Class<?> descriptorType = spring("beans.factory.config.DependencyDescriptor");
        Object descriptor;
        if (site instanceof Field field) {
            descriptor = descriptorType.getConstructor(Field.class, boolean.class).newInstance(field, true);
        } else {
            Parameter parameter = (Parameter)site;
            Executable member = parameter.getDeclaringExecutable();
            int index = Arrays.asList(member.getParameters()).indexOf(parameter);
            Class<?> parameterType = spring("core.MethodParameter");
            Object nativeParameter = parameterType.getConstructor(member instanceof Method ? Method.class : Constructor.class,
                    int.class).newInstance(member, index);
            descriptor = descriptorType.getConstructor(parameterType, boolean.class).newInstance(nativeParameter, true);
        }
        descriptorType.getMethod("setContainingClass", Class.class).invoke(descriptor, owner);
        return preview.getClass().getMethod("resolveDependency", descriptorType, String.class).invoke(preview, descriptor, bean);
    }

    private Class<?> spring(String name) throws ClassNotFoundException {
        return Class.forName("org.springframework." + name, false, loader);
    }
}
