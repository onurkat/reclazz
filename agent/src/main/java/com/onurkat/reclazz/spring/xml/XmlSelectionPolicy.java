/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import static com.onurkat.reclazz.spring.xml.SpringIntegrationEndpoints.call;
import static com.onurkat.reclazz.spring.xml.XmlAliasPublication.require;
import com.onurkat.reclazz.platform.XmlBeanLifecycle;
import java.nio.file.Path;
import java.util.*;

/** Publish the whole group of candidate flags only after every owner's native resolution succeeds. */
final class XmlSelectionPolicy {
    record Flags(boolean primary, boolean candidate) {
        static Flags read(Object definition) throws Exception {
            return new Flags((boolean)call(definition,"isPrimary"), (boolean)call(definition,"isAutowireCandidate"));
        }
        void write(Object definition) throws Exception {
            call(definition,"setPrimary",primary);
            call(definition,"setAutowireCandidate",candidate);
        }
    }
    record Edit(Object raw, Flags before, Flags after) { }
    private record Definition(String name, Edit edit, Object merged, Class<?> type) { }

    static boolean classify(String name, Object raw, Object parsed, Path path, BeanDefinitionDiff diff) {
        if (raw == null) return false;
        try {
            Flags before = Flags.read(raw), after = Flags.read(parsed);
            if (before.equals(after)) return false;
            Object normalized = call(parsed,"cloneBeanDefinition");
            before.write(normalized);
            if (!SpringIntegrationEndpoints.same(raw,normalized)) return false;
            require(XmlBeanRecreator.owns(raw,path) && XmlBeanRecreator.owns(parsed,path), "unverified source");
            require((boolean)call(raw,"isSingleton") && !(boolean)call(raw,"isAbstract")
                    && call(raw,"getParentName")==null, "requires a direct singleton definition");
            diff.selections.put(name,new Edit(raw,before,after));
        } catch (Exception | LinkageError invalid) {
            diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(name,"selection policy requires restart: "+SpringReflection.rootCause(invalid)));
        }
        return true;
    }

    private static final class Owner {
        final SpringXmlReloader.OwnerChange change;
        final List<Definition> definitions = new ArrayList<>();
        final List<XmlAliasRepairs> attempted = new ArrayList<>();
        final XmlPolicyConsumers consumers;
        final Map<String,Class<?>> primaryIndex;
        final Map<String,Class<?>> originalIndex = new HashMap<>();
        final Set<String> touched = new LinkedHashSet<>();

        @SuppressWarnings("unchecked")
        Owner(SpringXmlReloader.OwnerChange change, Set<String> names, List<Object> contexts, XmlBeanLifecycle lifecycle) throws Exception {
            this.change = change;
            change.activate();
            Object factory = change.factory;
            require(change.observed && (boolean)call(change.context,"isActive") && change.diff.selections.keySet().equals(names),
                    "selection edit differs across XML owners");
            require(factory.getClass().getName().equals("org.springframework.beans.factory.support.DefaultListableBeanFactory")
                    && XmlAliasReferences.standardResolver(factory), "custom dependency resolver or bean factory");
            // Every changed candidate must be visible to the same native preview. A mixed
            // edit rejected by another classifier must not disappear from that preview.
            for (String name : (String[])call(change.temporary,"getBeanDefinitionNames")) {
                if (names.contains(name) || !(boolean)call(factory,"containsBeanDefinition",name)) continue;
                Object current=call(factory,"getBeanDefinition",name);
                Object parsed=call(change.temporary,"getBeanDefinition",name);
                require(Flags.read(current).equals(Flags.read(parsed)), "mixed selection and other metadata on "+name);
            }
            Map<String,Class<?>> index = null;
            try {
                var field = factory.getClass().getDeclaredField("primaryBeanNamesWithType");
                require(field.trySetAccessible(), "primary index unavailable");
                index = (Map<String,Class<?>>)field.get(factory);
            } catch (NoSuchFieldException olderSpring) { /* Older factories consult the merged definition directly. */ }
            primaryIndex = index;
            var candidates = new LinkedHashMap<String,Flags>();
            for (var name : names) {
                Edit edit = change.diff.selections.get(name);
                Object merged = call(factory,"getMergedBeanDefinition",name);
                require(call(factory,"getBeanDefinition",name)==edit.raw && Flags.read(merged).equals(edit.before),
                        "raw/merged candidate mismatch for "+name);
                require(!(boolean)call(factory,"isFactoryBean",name), "FactoryBean selection on "+name);
                Class<?> type = (Class<?>)call(factory,"getType",name,false);
                require(type!=null,"candidate type unavailable for "+name);
                definitions.add(new Definition(name,edit,merged,type));
                candidates.put(name,edit.after);
                if (primaryIndex!=null && primaryIndex.containsKey(name)) originalIndex.put(name,primaryIndex.get(name));
            }
            consumers = new XmlPolicyConsumers(change.context,factory,candidates,definitions.stream().map(Definition::type).toList(),lifecycle);
            for (Object related : XmlAliasPublication.hierarchy(factory,contexts)) {
                for (String bean : (String[])call(related,"getBeanDefinitionNames")) {
                    Object definition=call(related,"getBeanDefinition",bean);
                    String parent=(String)call(definition,"getParentName");
                    require(parent==null || !names.contains(call(related,"canonicalName",parent)), "inherited candidate metadata on "+bean);
                }
                if (related == factory || XmlAliasPublication.ancestors(related).contains(factory)) consumers.inspect(related);
            }
        }

        void write(boolean forward) throws Exception {
            change.activate();
            for (var d : definitions) {
                if (!forward && !touched.contains(d.name)) continue;
                if (forward) {
                    require(call(change.factory,"getBeanDefinition",d.name)==d.edit.raw
                            && call(change.factory,"getMergedBeanDefinition",d.name)==d.merged
                            && Flags.read(d.merged).equals(d.edit.before),"definition changed during publication: "+d.name);
                    touched.add(d.name);
                }
                Flags flags = forward ? d.edit.after : d.edit.before;
                flags.write(d.edit.raw);
                flags.write(d.merged);
                if (primaryIndex!=null) {
                    Class<?> value = forward ? (flags.primary ? d.type : null) : originalIndex.get(d.name);
                    if (value == null) primaryIndex.remove(d.name);
                    else primaryIndex.put(d.name,value);
                }
            }
            XmlAliasPublication.clearCaches(change.factory);
        }
    }

    static void apply(List<SpringXmlReloader.OwnerChange> changes,int count,List<Object> contexts,XmlBeanLifecycle lifecycle) {
        var names = new LinkedHashSet<String>();
        for (var change : changes) names.addAll(change.diff.selections.keySet());
        if (names.isEmpty()) return;
        var owners = new ArrayList<Owner>();
        try {
            require(changes.size()==count,"incomplete XML owner set");
            for (var change : changes) owners.add(new Owner(change,names,contexts,lifecycle));
            for (var owner : owners) owner.write(true);
            for (var owner : owners) {
                owner.change.activate();
                for (var repair : owner.consumers.repairs.values()) {
                    owner.attempted.add(repair);
                    repair.apply();
                }
            }
            for (var owner : owners) owner.change.applied += names.size();
        } catch (Exception | LinkageError failure) {
            String restoration = "";
            Collections.reverse(owners);
            for (var owner : owners) {
                try {
                    if (!owner.touched.isEmpty()) owner.write(false);
                } catch (Exception | LinkageError ex) { restoration += "; metadata restore failed: "+SpringReflection.rootCause(ex); }
            }
            for (var owner : owners) {
                owner.change.activate();
                Collections.reverse(owner.attempted);
                for (var repair : owner.attempted) try { repair.restore(); }
                catch (Exception | LinkageError ex) { restoration += "; consumer restore failed: "+SpringReflection.rootCause(ex); }
            }
            for (var change : changes) for (String name : change.diff.selections.keySet()) {
                change.diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(name,
                        "primary/autowire-candidate change requires restart: "+SpringReflection.rootCause(failure)+restoration));
            }
        }
    }
}
