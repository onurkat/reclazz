/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring.xml;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.Collections;
import java.util.IdentityHashMap;

/** Replays verified eager SAP list directives; ambiguous inverse histories retain restart fallback. */
final class SapPopulatorDirectives {
    private SapPopulatorDirectives() { }

    static final String MODIFY = "de.hybris.platform.converters.impl.ModifyPopulatorList";
    private static final List<String> EDITABLE = List.of("add", "remove");

    /** An accepted edit, applied after new beans of the same save are registered. */
    record Edit(String beanName, Object next) { }

    /** Only verified edits of an exact, eager, created directive are admitted. */
    static boolean supported(Object factory, String name, Object previous, Object next) {
        try {
            if (previous == null || next == null) return false;
            String type=effectiveType(factory, previous);
            if (type == null || !type.equals(effectiveType(factory, next))
                    || !(MODIFY.equals(type)||SapListMergeDirectives.TYPE.equals(type))) return false;
            if (Boolean.TRUE.equals(call(previous, "isLazyInit")) || Boolean.TRUE.equals(call(next, "isLazyInit"))) return false;
            Object live = SpringReflection.getExistingSingleton(factory, name);
            if (live == null || !type.equals(live.getClass().getName())) return false;
            if (SapListMergeDirectives.TYPE.equals(type))return SapListMergeDirectives.supported(factory,name,previous,next,live);
            for (String property : EDITABLE) {
                Object value = rawValue(next, property);
                if (value != null && !localReference(value)) return false;
            }
            requireNoChildConverters(factory, previous);
            XmlRawValueComparator comparator = new XmlRawValueComparator(next.getClass().getClassLoader());
            return comparator.verifiedStandardDefinition(withEditable(previous, next))
                    .equals(comparator.verifiedStandardDefinition(withEditable(next,next)))
                    && SapSharedDirectives.refusal(factory,name,previous,live)==null;
        } catch (Exception | LinkageError unverifiable) {
            return false;
        }
    }

    /**
     * The directive class of a definition: its own class, or the class of the platform template
     * it names as parent ({@code parent="modifyPopulatorList"}, {@code parent="listMergeDirective"}),
     * which is how projects write directives. A template only counts when it is abstract and sets
     * nothing but the class, so the child's own definition is the whole directive. Null otherwise.
     */
    static String effectiveType(Object factory, Object raw) throws Exception {
        String own = SpringReflection.getBeanClassName(raw);
        String parent = SpringReflection.getParentName(raw);
        if (parent == null) return own;
        Object template = call(factory, "getMergedBeanDefinition", parent);
        String type = SpringReflection.getBeanClassName(template);
        if (!Boolean.TRUE.equals(call(template, "isAbstract")) || !(MODIFY.equals(type) || SapListMergeDirectives.TYPE.equals(type))
                || !Boolean.TRUE.equals(call(call(template, "getPropertyValues"), "isEmpty"))
                || !Boolean.TRUE.equals(call(call(template, "getConstructorArgumentValues"), "isEmpty"))
                || SpringReflection.getInitMethodName(template) != null || SpringReflection.getDestroyMethodName(template) != null
                || call(template, "getFactoryMethodName") != null || call(template, "getFactoryBeanName") != null
                || Boolean.TRUE.equals(call(template, "isLazyInit"))
                || (call(template, "getDependsOn") instanceof String[] depends && depends.length > 0)
                || ((Integer) call(template, "getAutowireMode")) != 0) return null;
        return own == null || own.equals(type) ? type : null;
    }

    /** Takes a removed directive's addition back out of its list; restore puts the list back. */
    record Undo(TargetSnapshot snapshot, List<Object> desired, SapDirectiveHistory.Removal capture) {
        void apply() throws Exception { snapshot.verify(); snapshot.publish(desired); }
        void restore() throws Exception { snapshot.restore(); }
        void committed() { if (capture != null) capture.committed(); }
    }

    /**
     * Removing a created directive: after a restart its list would never have had the addition.
     * Supported when no other directive changes that list, so the list is otherwise as it started,
     * and when the directive only added (a ModifyPopulatorList's removal has no recorded position).
     */
    static Undo prepareUndo(Object factory, String name, Object directive) throws Exception {
        String kind = null;
        for (Class<?> c = directive.getClass(); c != null; c = c.getSuperclass())
            if (MODIFY.equals(c.getName()) || SapListMergeDirectives.TYPE.equals(c.getName())) kind = c.getName();
        if (kind == null) return null;
        Object definition = SpringReflection.getBeanDefinition(factory, name);
        TargetSnapshot snapshot;
        if (MODIFY.equals(kind)) {
            if (call(directive, "getRemove") != null) throw new IllegalStateException("a removed populator's original place is not recorded");
            Object owner = call(directive, "getList");
            if (owner == null) throw new IllegalStateException("directive target unavailable");
            String other = SapListMergeDirectives.directiveForList(factory, name, owner, populators(owner),
                    directive.getClass().getClassLoader(), Set.of());
            if (other != null) throw new IllegalStateException("directive '" + other + "' also changes this list");
            requireNoChildConverters(factory, definition);
            snapshot = new TargetSnapshot(() -> owner, false);
        } else {
            snapshot = SapListMergeDirectives.undoSnapshot(factory, name, definition, directive);
        }
        List<Object> desired = snapshot.copy();
        var capture = SapDirectiveHistory.removal(factory, name, definition, directive, desired);
        desired.remove(uniqueAddition(desired, call(directive, "getAdd")));
        return new Undo(snapshot, desired, capture);
    }

    /**
     * SAP Commerce applies a ModifyPopulatorList to its converter and to every converter whose
     * parent chain contains it, so changing only the target would leave those children as they
     * were. Refused while any visible definition extends the target.
     */
    static void requireNoChildConverters(Object factory, Object directiveDefinition) throws Exception {
        Object list = rawValue(directiveDefinition, "list");
        if (list == null || !localReference(list)) throw new IllegalStateException("directive target is not a plain reference");
        String target = (String) call(factory, "canonicalName", (String) call(list, "getBeanName"));
        var factories = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        factories.add(factory);
        for (Object context : com.onurkat.reclazz.platform.ApplicationContextHolder.getAllContexts()) {
            Object other = SpringReflection.getBeanFactory(context);
            if (other != null) factories.add(other);
        }
        for (Object other : factories)
            for (String name : SpringReflection.getBeanDefinitionNames(other)) {
                Object definition = SpringReflection.getBeanDefinition(other, name);
                for (int depth = 0; definition != null && depth < 32; depth++) {
                    String parent = SpringReflection.getParentName(definition);
                    if (parent == null) break;
                    if (target.equals(call(other, "canonicalName", parent)))
                        throw new IllegalStateException("converter '" + name + "' extends '" + target + "' and got the directive's change too");
                    definition = SpringReflection.getBeanDefinition(other, parent);
                }
            }
    }

    /** For a new ModifyPopulatorList whose list another directive also changes: why its place may differ. */
    static String sharedNewModify(Object factory, String name, Object created) {
        try {
            boolean modify = false;
            for (Class<?> c = created == null ? null : created.getClass(); c != null; c = c.getSuperclass()) modify |= MODIFY.equals(c.getName());
            if (!modify) return null;
            Object owner = call(created, "getList");
            if (owner == null) return null;
            String other = SapListMergeDirectives.directiveForList(factory, name, owner, populators(owner),
                    created.getClass().getClassLoader(), Set.of());
            return other == null ? null : "it was applied at the end of the list that directive '" + other
                    + "' also changes, where a restart may put it elsewhere";
        } catch (Exception | LinkageError unverifiable) {
            return "its place in the target list could not be verified";
        }
    }

    /** Reverses the directive's old effect and applies the new one; all or nothing. */
    static void apply(Object factory, Edit edit) throws Exception {
        Object directive = SpringReflection.getExistingSingleton(factory, edit.beanName());
        if (directive == null) throw new IllegalStateException("directive is not created");
        if (SapSharedDirectives.apply(factory, edit, directive)) return;
        if (SapListMergeDirectives.TYPE.equals(directive.getClass().getName())) {SapListMergeDirectives.apply(factory,edit,directive);return;}
        TargetSnapshot snapshot=new TargetSnapshot(()->call(directive,"getList"),false);
        Object oldAdd=call(directive,"getAdd"),oldRemove=call(directive,"getRemove");
        Object newAdd=resolve(factory,rawValue(edit.next(),"add")),newRemove=resolve(factory,rawValue(edit.next(),"remove"));
        List<Object> applied=snapshot.copy();
        if(oldAdd!=null)applied.remove(oldAdd);
        if(oldRemove!=null&&!applied.contains(oldRemove))applied.add(oldRemove);
        if(newRemove!=null)applied.remove(newRemove);
        if(newAdd!=null)applied.add(newAdd);
        var properties=new LinkedHashMap<String,Object>();properties.put("add",newAdd);properties.put("remove",newRemove);
        publish(factory,edit,directive,properties,snapshot,applied);
    }

    @FunctionalInterface interface TargetLookup { Object get() throws Exception; }

    /** Capture before any candidate bean resolution, and never erase intervening changes. */
    static final class TargetSnapshot {
        private final TargetLookup lookup;
        private final Object owner;
        private final boolean direct;
        private final List<Object> original, before;
        @SuppressWarnings("unchecked") TargetSnapshot(TargetLookup lookup,boolean direct)throws Exception {
            this.lookup=lookup;this.direct=direct;owner=lookup.get();
            original=direct?(List<Object>)owner:populators(owner);
            if(direct)requireWritable(original);
            before=new ArrayList<>(original);
        }
        List<Object> copy(){return new ArrayList<>(before);}
        void verify()throws Exception {
            if(lookup.get()!=owner||(!direct&&populators(owner)!=original)||original.size()!=before.size())changed();
            for(int i=0;i<before.size();i++)if(original.get(i)!=before.get(i))changed();
        }
        private static void changed(){throw new IllegalStateException("live directive target list changed during reload");}
        void publish(List<Object> desired)throws Exception {
            if(direct) {
                if(desired.size()!=before.size())throw new IllegalArgumentException("direct list publication requires unchanged cardinality");
                // No structural change: an existing reader never sees a cleared/empty list.
                for(int i=0;i<desired.size();i++)original.set(i,desired.get(i));
            } else set(owner,"setPopulators",new ArrayList<>(desired));
        }
        void restore()throws Exception {
            if(direct)for(int i=0;i<before.size();i++)original.set(i,before.get(i));
            else set(owner,"setPopulators",original);
        }
    }

    /** Publish the calculated list, directive and raw metadata, restoring on setter/cache failure. */
    static void publish(Object factory,Edit edit,Object directive,Map<String,Object> properties,
                        TargetSnapshot snapshot,List<Object> desired)throws Exception {
        Object definition=SpringReflection.getBeanDefinition(factory,edit.beanName());
        Object backup=call(definition,"cloneBeanDefinition");
        var oldProperties=new LinkedHashMap<String,Object>();
        for(String property:properties.keySet())oldProperties.put(property,call(directive,"get"+capital(property)));
        // This is outside rollback: an external edit belongs to its writer, not this reload.
        snapshot.verify();
        try {
            snapshot.publish(desired);
            for(var entry:properties.entrySet())set(directive,"set"+capital(entry.getKey()),entry.getValue());
            Object values=call(definition,"getPropertyValues");
            for(String property:properties.keySet()) {
                Object value=rawValue(edit.next(),property);
                if(value==null)call(values,"removePropertyValue",property);else call(values,"add",property,value);
            }
            call(factory,"clearMetadataCache");
        } catch(Exception|Error failure) {
            try{snapshot.restore();}catch(Exception|Error rollback){failure.addSuppressed(rollback);}
            for(var entry:oldProperties.entrySet())try{set(directive,"set"+capital(entry.getKey()),entry.getValue());}catch(Exception|Error rollback){failure.addSuppressed(rollback);}
            try{call(definition,"setPropertyValues",call(backup,"getPropertyValues"));}catch(Exception|Error rollback){failure.addSuppressed(rollback);}
            throw failure;
        }
    }
    private static String capital(String name){return Character.toUpperCase(name.charAt(0))+name.substring(1);}
    @SuppressWarnings("unchecked") static List<Object> populators(Object target)throws Exception{return (List<Object>)call(target,"getPopulators");}
    static void requireWritable(List<?> list){if(list==null||list.getClass()!=ArrayList.class)throw new IllegalArgumentException("target list implementation cannot be restored exactly");}
    static int uniqueAddition(List<?> list,Object addition) {
        if(addition==null)throw new IllegalArgumentException("old addition is unavailable");
        int found=-1;
        for(int i=0;i<list.size();i++)if(Objects.equals(list.get(i),addition)) {
            if(found!=-1||list.get(i)!=addition)throw new IllegalArgumentException("old addition is ambiguous");found=i;
        }
        if(found<0)throw new IllegalArgumentException("old addition is missing");return found;
    }

    static boolean localReference(Object reference)throws Exception {
        if(reference==null||!reference.getClass().getName().equals("org.springframework.beans.factory.config.RuntimeBeanReference"))return false;
        Object name=call(reference,"getBeanName");
        return name instanceof String text&&!text.isBlank()&&!text.contains("${")&&!text.contains("#{")
                &&!Boolean.TRUE.equals(call(reference,"isToParent"))&&call(reference,"getBeanType")==null;
    }
    static Object resolve(Object factory, Object reference) throws Exception {
        if (reference == null) return null;
        return call(factory, "getBean", (String) call(reference, "getBeanName"));
    }

    static Object withEditable(Object previous, Object next) throws Exception {
        return withEditable(previous,next,EDITABLE);
    }
    static Object withEditable(Object previous,Object next,List<String> editable)throws Exception {
        Object copy = call(previous, "cloneBeanDefinition");
        Object values = call(copy, "getPropertyValues");
        // These exact SDK setters assign independent fields. Canonicalize only their order;
        // retain PropertyValue metadata/optional flags and every noneditable header/property.
        for(String property:editable)call(values,"removePropertyValue",property);
        Object nextValues=call(next,"getPropertyValues");
        for(String property:editable) {
            Object holder=call(nextValues,"getPropertyValue",property);
            if(holder!=null)call(values,"addPropertyValue",holder);
        }
        return copy;
    }

    static Object rawValue(Object definition, String property) throws Exception {
        Object holder = call(call(definition, "getPropertyValues"), "getPropertyValue", property);
        return holder == null ? null : call(holder, "getValue");
    }

    static void set(Object target, String setter, Object value) throws Exception {
        for (Method method : target.getClass().getMethods())
            if (method.getName().equals(setter) && method.getParameterCount() == 1) { method.invoke(target, value); return; }
        throw new NoSuchMethodException(setter);
    }

    static Object call(Object target, String name, Object... args) throws Exception {
        for (Method method : target.getClass().getMethods()) {
            if (!method.getName().equals(name) || method.getParameterCount() != args.length) continue;
            Class<?>[] types = method.getParameterTypes();
            boolean fits = true;
            for (int i = 0; i < args.length && fits; i++) fits = args[i] == null || types[i].isInstance(args[i]);
            if (!fits) continue;
            try {
                return method.invoke(target, args);
            } catch (java.lang.reflect.InvocationTargetException failure) {
                if (failure.getCause() instanceof Exception cause) throw cause;
                throw failure;
            }
        }
        throw new NoSuchMethodException(target.getClass().getName() + "." + name);
    }
}
