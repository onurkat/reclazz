/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import java.nio.file.Path;
import java.util.*;
import static com.onurkat.reclazz.spring.xml.SpringIntegrationEndpoints.call;
import static com.onurkat.reclazz.spring.xml.XmlAliasPublication.require;

/** Updates a standard singleton's lazy metadata only when startup would preserve its creation state. */
final class XmlLazyPolicy {
    record Edit(Object raw, boolean before, boolean after, Path resource) {}
    private record Owner(SpringXmlReloader.OwnerChange change, Object merged, Edit edit) {}
    private XmlLazyPolicy() {}

    static boolean classify(String name, Object raw, Object candidate, Path path, BeanDefinitionDiff diff) {
        if (raw == null) return false;
        try {
            boolean before = (boolean)call(raw, "isLazyInit");
            boolean after = (boolean)call(candidate, "isLazyInit");
            if (before == after) return false;
            Object copy = call(candidate, "cloneBeanDefinition");
            call(copy, "setLazyInit", before);
            var compare = new XmlRawValueComparator(raw.getClass().getClassLoader());
            if (!compare.verifiedStandardDefinition(raw).equals(compare.verifiedStandardDefinition(copy))) return false;
            require(XmlBeanRecreator.owns(raw,path) && XmlBeanRecreator.owns(candidate,path), "XML ownership unverified");
            require((boolean)call(raw,"isSingleton") && !(boolean)call(raw,"isAbstract"), "not a concrete singleton");
            require(call(raw,"getParentName")==null && call(raw,"getFactoryMethodName")==null, "inherited or factory definition");
            diff.lazyPolicies.put(name, new Edit(raw, before, after, path));
        } catch (Exception | LinkageError problem) {
            denied(diff,name,problem);
        }
        return true;
    }

    static void apply(List<SpringXmlReloader.OwnerChange> changes, int captured, List<Object> contexts) {
        var names = new LinkedHashSet<String>();
        for (var change : changes) names.addAll(change.diff.lazyPolicies.keySet());
        for (String name : names) {
            List<Owner> owners = new ArrayList<>();
            Map<Object, Boolean> originals = new IdentityHashMap<>();
            try {
                require(changes.size()==captured, "incomplete owner set");
                for (var change : changes) {
                    change.activate();
                    var edit=change.diff.lazyPolicies.get(name);
                    require(edit!=null && change.observed && (boolean)call(change.context,"isActive"), "unverified XML owner");
                    require(owners.isEmpty() || owners.get(0).edit.after==edit.after, "owners have different candidate flags");
                    Object factory=change.factory;
                    require(factory.getClass().getName().equals("org.springframework.beans.factory.support.DefaultListableBeanFactory"),
                            "nonstandard factory");
                    require(call(factory,"getBeanDefinition",name)==edit.raw, "definition changed during save");
                    require(!(boolean)call(factory,"isFactoryBean",name),"FactoryBean startup policy");
                    Object merged=call(factory,"getMergedBeanDefinition",name);
                    require((boolean)call(merged,"isLazyInit")==edit.before, "raw and merged policy differ");
                    for (Object related : XmlAliasPublication.hierarchy(factory,contexts)) {
                        for (String declared : (String[])call(related,"getBeanDefinitionNames")) {
                            Object parent=call(call(related,"getBeanDefinition",declared),"getParentName");
                            require(!(parent instanceof String p && name.equals(call(related,"canonicalName",p))),
                                    "inherited definition may observe a different startup policy");
                        }
                    }
                    boolean created=(boolean)call(factory,"containsSingleton",name);
                    if (edit.after && created)
                        require(hasEagerReference(change, name, edit.resource), "fresh startup would leave the target uncreated");
                    if (!edit.after && !created)
                        throw new IllegalStateException("eager creation requires the native startup callback phase");
                    owners.add(new Owner(change,merged,edit));
                }
                for (Owner owner:owners) {
                    owner.change.activate();
                    require(call(owner.change.factory,"getBeanDefinition",name)==owner.edit.raw
                            && call(owner.change.factory,"getMergedBeanDefinition",name)==owner.merged,"definition changed during preflight");
                    for (Object definition:List.of(owner.edit.raw,owner.merged)) {
                        originals.putIfAbsent(definition,owner.edit.before);
                        call(definition,"setLazyInit",owner.edit.after);
                    }
                }
                owners.forEach(owner -> owner.change.applied++);
            } catch (Exception | LinkageError failure) {
                for (var original:originals.entrySet()) {
                    try { call(original.getKey(),"setLazyInit",original.getValue()); }
                    catch (Exception restoration) { failure.addSuppressed(restoration); }
                }
                for (var change:changes) if (change.diff.lazyPolicies.containsKey(name)) denied(change.diff,name,failure);
            }
        }
    }

    private static boolean hasEagerReference(SpringXmlReloader.OwnerChange owner, String target, Path resource) throws Exception {
        Object factory = owner.factory;
        for (String holder : (String[]) call(factory, "getDependentBeans", target)) {
            if (!(boolean) call(factory, "containsBeanDefinition", holder)
                    || !(boolean) call(factory, "containsSingleton", holder)) continue;
            Object live = call(factory, "getMergedBeanDefinition", holder);
            if (!isEagerSingleton(live)) continue;

            // A removed consumer can still be present in the live dependency map during preflight.
            Object candidate = live;
            if ((boolean) call(owner.temporary, "containsBeanDefinition", holder)) {
                candidate = call(owner.temporary, "getMergedBeanDefinition", holder);
            } else if (XmlBeanRecreator.owns(call(factory, "getBeanDefinition", holder), resource)) {
                continue;
            }
            if (!isEagerSingleton(candidate)) continue;
            String[] dependencies = (String[]) call(candidate, "getDependsOn");
            if (dependencies != null && Arrays.asList(dependencies).contains(target)) return true;
            for (Object property : (Object[]) call(call(candidate, "getPropertyValues"), "getPropertyValues")) {
                Object value = call(property, "getValue");
                if (directReference(value,target)) return true;
            }
            Object arguments = call(candidate, "getConstructorArgumentValues");
            var configured = new ArrayList<Object>(((Map<?,?>)call(arguments,"getIndexedArgumentValues")).values());
            configured.addAll((Collection<?>)call(arguments,"getGenericArgumentValues"));
            for (Object argument : configured) {
                Object value = call(argument,"getValue");
                if (directReference(value,target)) return true;
            }
            if (owner.diff.selections.isEmpty() && owner.diff.aliases.isEmpty()
                    && XmlPolicyConsumers.eagerInjection(factory, holder, target, candidate)) return true;
        }
        return false;
    }

    private static boolean directReference(Object value, String target) throws Exception {
        return value != null && value.getClass().getName().equals("org.springframework.beans.factory.config.RuntimeBeanReference")
                && !(boolean)call(value,"isToParent") && target.equals(call(value,"getBeanName"));
    }

    private static boolean isEagerSingleton(Object definition) throws Exception {
        return (boolean) call(definition, "isSingleton") && !(boolean) call(definition, "isAbstract")
                && !(boolean) call(definition, "isLazyInit");
    }

    private static void denied(BeanDefinitionDiff diff,String name,Throwable cause) {
        diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(name,"definition metadata changed (lazy-init); restart required: "+SpringReflection.rootCause(cause)));
    }
}
