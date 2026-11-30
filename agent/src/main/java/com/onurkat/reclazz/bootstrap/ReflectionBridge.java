/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.bootstrap;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Metadata registry that merges original + structurally-added Method/Field objects.
 * Frameworks like Spring MVC call Class.getDeclaredMethods() internally, without
 * this bridge they would never see methods added via structural reload.
 *
 * ReflectionInterceptTransformer rewrites call sites so that
 * Class.getDeclaredMethods() → ReflectionBridge.getDeclaredMethods(), etc.
 *
 * BOOTSTRAP CLASS: Must have ZERO dependencies outside java.* packages.
 */
public final class ReflectionBridge {

    private static final ThreadLocal<Boolean> physicalScan = ThreadLocal.withInitial(() -> false);

    /** Original JVM schema for reload diffing, without virtual reflection roots. */
    public static Method[] physicalDeclaredMethods(Class<?> owner) {
        boolean previous=physicalScan.get();
        physicalScan.set(true);
        try { return owner.getDeclaredMethods(); }
        finally { physicalScan.set(previous); }
    }

    public static java.lang.reflect.RecordComponent[] physicalRecordComponents(Class<?> owner) {
        boolean previous=physicalScan.get();physicalScan.set(true);
        try{return owner.getRecordComponents();}finally{physicalScan.set(previous);}
    }
    /** Class.getRecordComponents already performed the JDK's access and record-kind checks. */
    public static java.lang.reflect.RecordComponent[] mergeRecordComponents(java.lang.reflect.RecordComponent[] original,Class<?> owner) {
        if(physicalScan.get()||original==null)return original;
        var logical=RecordSchema.reflectionComponents(owner);return logical==null?original:logical;
    }
    public static Field[] physicalDeclaredFields(Class<?> owner) {
        boolean previous=physicalScan.get();physicalScan.set(true);
        try{return owner.getDeclaredFields();}finally{physicalScan.set(previous);}
    }
    public static java.lang.reflect.Constructor<?>[] physicalDeclaredConstructors(Class<?> owner) {
        boolean previous=physicalScan.get();physicalScan.set(true);
        try{return owner.getDeclaredConstructors();}finally{physicalScan.set(previous);}
    }
    public static Field[] mergeFieldRoots(Field[] original,Class<?> owner,boolean publicOnly) {
        if(physicalScan.get())return original;
        var caller=RecordCaller.current(owner);
        if(caller!=null)return caller.fields.stream().filter(m->!isInternal(m.getName())&&(!publicOnly||java.lang.reflect.Modifier.isPublic(m.getModifiers()))).toArray(Field[]::new);
        var record=RecordSchema.virtualMembers(owner);
        if(record!=null)return record.fields().stream().filter(f->!isInternal(f.getName())
                &&(!publicOnly||java.lang.reflect.Modifier.isPublic(f.getModifiers()))).toArray(Field[]::new);
        var added=stateFor(owner).addedFields;if(added.isEmpty())return original;
        var result=new ArrayList<Field>(java.util.Arrays.asList(original));
        for(Field field:added)if(!hiddenField(field) && (!publicOnly || java.lang.reflect.Modifier.isPublic(field.getModifiers())) && !result.contains(field))result.add(field);
        return result.toArray(Field[]::new);
    }
    public static java.lang.reflect.Constructor<?>[] mergeConstructorRoots(java.lang.reflect.Constructor<?>[] original,Class<?> owner,boolean publicOnly) {
        if(physicalScan.get())return original;
        var caller=RecordCaller.current(owner);
        if(caller!=null)return caller.constructors.stream().filter(m->!isInternal(m.getName())&&(!publicOnly||java.lang.reflect.Modifier.isPublic(m.getModifiers()))).toArray(java.lang.reflect.Constructor[]::new);
        var record=RecordSchema.virtualMembers(owner);
        if(record!=null)return record.constructors().stream().filter(c->!publicOnly
                ||java.lang.reflect.Modifier.isPublic(c.getModifiers())).toArray(java.lang.reflect.Constructor<?>[]::new);
        var added=stateFor(owner).addedConstructors;
        // A constructor the save removed stays on the loaded class (the JVM
        // will not delete it), and a framework that kept seeing it next to its
        // replacement acted on both: Jackson refused a DTO whose @JsonCreator
        // constructor gained a parameter as having two property-based
        // creators, so every request answered 415 until a restart.
        var removed=REMOVED_OVERLOADS.get(owner);
        if(added.isEmpty()&&removed.isEmpty())return original;
        var result=new ArrayList<java.lang.reflect.Constructor<?>>(original.length+added.size());
        for(var ctor:original)if(removed.isEmpty()||!removed.contains("<init>"+descriptor(ctor.getParameterTypes(),void.class)))result.add(ctor);
        if(added.isEmpty()&&result.size()==original.length)return original;
        for(var ctor:added)if((!publicOnly || java.lang.reflect.Modifier.isPublic(ctor.getModifiers())) && !result.contains(ctor))result.add(ctor);
        return result.toArray(java.lang.reflect.Constructor<?>[]::new);
    }
    public static Field[] publicFieldCache(Field[] cached,Class<?> owner) {
        return RecordSchema.virtualMembers(owner)!=null||states.get(owner).dynamicPublicMethods?null:cached;
    }

    /** Class.privateGetDeclaredMethods returns roots; the JDK copies them for its public API. */
    public static Method[] mergeDeclaredRoots(Method[] original,Class<?> owner,boolean publicOnly) {
        if(physicalScan.get())return original;
        var caller=RecordCaller.current(owner);
        if(caller!=null)return caller.methods.stream().filter(m->!isInternal(m.getName())&&(!publicOnly||java.lang.reflect.Modifier.isPublic(m.getModifiers()))).toArray(Method[]::new);
        var record=RecordSchema.virtualMembers(owner);
        if(record!=null)return record.methods().stream().filter(m->!isInternal(m.getName())
                &&(!publicOnly||java.lang.reflect.Modifier.isPublic(m.getModifiers()))).toArray(Method[]::new);
        Members state=stateFor(owner);
        if(state.addedMethods.isEmpty())return original;
        var result=new ArrayList<Method>(java.util.Arrays.asList(original));
        for(Method added:state.addedMethods) {
            if(hiddenMethod(added) || publicOnly && !java.lang.reflect.Modifier.isPublic(added.getModifiers()))continue;
            if(result.stream().noneMatch(m -> m.equals(added)))result.add(added);
        }
        return result.toArray(Method[]::new);
    }

    /** Native Spring scanners keep their physical view; dedicated adapters own added callbacks. */
    public static Method[] getDeclaredMethodsForFramework(Class<?> owner) {
        return hideInternal(physicalDeclaredMethods(owner));
    }

    public static Method[] getMethodsForFramework(Class<?> owner) {
        boolean previous=physicalScan.get();
        physicalScan.set(true);
        try { return hideInternal(owner.getMethods()); }
        finally { physicalScan.set(previous); }
    }

    public static Method getDeclaredMethodForFramework(Class<?> owner,String name,Class<?>... parameters)
            throws NoSuchMethodException {
        if(hiddenName(owner,name,false))throw new NoSuchMethodException(name);
        boolean previous=physicalScan.get();
        physicalScan.set(true);
        try {return visible(owner.getDeclaredMethod(name,parameters));}
        finally {physicalScan.set(previous);}
    }

    public static Method getMethodForFramework(Class<?> owner,String name,Class<?>... parameters)
            throws NoSuchMethodException {
        if(hiddenName(owner,name,false))throw new NoSuchMethodException(name);
        boolean previous=physicalScan.get();
        physicalScan.set(true);
        try {return visible(owner.getMethod(name,parameters));}
        finally {physicalScan.set(previous);}
    }

    /** What a reload added to this class itself, without the hidden names. Empty for an untouched class. */
    public static List<Method> addedMethods(Class<?> owner) {
        List<Method> added = stateFor(owner).addedMethods;
        if (added.isEmpty()) return added;
        List<Method> visible = new ArrayList<>(added.size());
        for (Method m : added) if (!hiddenMethod(m)) visible.add(m);
        return visible;
    }

    /** A cached public array must not cross the application/physical reflection views. */
    public static Method[] publicMethodCache(Method[] cached,Class<?> owner) {
        return RecordSchema.virtualMembers(owner)!=null || states.get(owner).dynamicPublicMethods ? null : cached;
    }

    /** Existing subtypes are marked on publication; future subtypes inherit this mode. */
    public static void inheritPublicCacheMode(Class<?> owner,Class<?> subtype) {
        if(states.get(owner).dynamicPublicMethods)states.get(subtype).dynamicPublicMethods=true;
    }

    /**
     * Added members, held on the class they belong to.
     *
     * This was a map keyed by class name, and it was never pruned. The values
     * are Method and Field objects, each holding its declaring class, which
     * holds the classloader that defined it, so every class that ever had a
     * member added stayed loaded for the life of the JVM together with
     * everything its loader had defined. A weak reference alongside the members
     * would have changed nothing, because the members themselves are what pins
     * the class.
     *
     * A ClassValue is stored on the class, so it cannot outlive it, and the
     * lookup is the same one the callers already do: every entry point here
     * receives the Class.
     */
    private static final ClassValue<ClassReflectionState> states = new ClassValue<>() {
        @Override
        protected ClassReflectionState computeValue(Class<?> type) {
            var state=new ClassReflectionState();
            Class<?> parent=type.getSuperclass();
            if(parent!=null && states.get(parent).dynamicPublicMethods)state.dynamicPublicMethods=true;
            for(Class<?> face:type.getInterfaces())
                if(states.get(face).dynamicPublicMethods)state.dynamicPublicMethods=true;
            return state;
        }
    };

    /**
     * The prefix on everything Reclazz writes into a user's class: the
     * {@code __reclazz$ext} instance array, the {@code __reclazz$lookup}
     * static handle, and the {@code __reclazz$v0$...} copies of renamed
     * original methods.
     *
     * None of it is the user's code and none of it may be visible to
     * reflection. A framework that walks members does not know to skip it,
     * and it does not have to: SAP Commerce's OCC layer collects every
     * declared field of every DTO with no filter on synthetic or static,
     * then feeds each field's type to JAXB. That dragged
     * {@code MethodHandles$Lookup} into the mapping set, JAXB followed it
     * into JDK internals, and building the context failed. Every OCC
     * response became an empty 400 for as long as the agent was attached.
     */
    private static final String INTERNAL_PREFIX = InjectedNames.PREFIX;

    static boolean isInternal(String memberName) {
        return memberName.startsWith(INTERNAL_PREFIX);
    }

    /**
     * Names a reload REMOVED from a class, hidden the same way the injected
     * members are. The loaded class keeps the member (a stock JDK will not
     * take it out), but the source no longer has it, and a scan that still
     * sees it acts on it: a removed getter kept being serialised. Held per
     * class in a {@link ClassValue} so the record dies with the class.
     * Index 0 is field names, 1 is method names.
     */
    private static final ClassValue<java.util.Set<String>[]> REMOVED_NAMES =
            new ClassValue<>() {
                @Override
                @SuppressWarnings("unchecked")
                protected java.util.Set<String>[] computeValue(Class<?> type) {
                    return new java.util.Set[] {
                            java.util.concurrent.ConcurrentHashMap.newKeySet(),
                            java.util.concurrent.ConcurrentHashMap.newKeySet(),
                    };
                }
            };

    /** Record removed names so the bridge stops showing them. */
    public static void hideRemovedMembers(Class<?> clazz,
                                          java.util.Set<String> fieldNames,
                                          java.util.Set<String> methodNames) {
        if (clazz == null) return;
        java.util.Set<String>[] removed = REMOVED_NAMES.get(clazz);
        if (fieldNames != null) removed[0].addAll(fieldNames);
        if (methodNames != null) removed[1].addAll(methodNames);
    }

    /**
     * A member the source REMOVED and a later save brought BACK stops being
     * hidden, or the restore would 404 its endpoint forever (measured: the
     * integration suite's own baseline restore did exactly that).
     */
    public static void unhideRestoredMembers(Class<?> clazz,
                                             java.util.Set<String> fieldNames,
                                             java.util.Set<String> methodNames) {
        if (clazz == null) return;
        java.util.Set<String>[] removed = REMOVED_NAMES.get(clazz);
        if (fieldNames != null) removed[0].removeAll(fieldNames);
        if (methodNames != null) removed[1].removeAll(methodNames);
    }

    private static boolean hiddenMethod(Method m) {
        var caller=RecordCaller.current(m.getDeclaringClass());if(caller!=null)return isInternal(m.getName())||!caller.method(m);
        if (isInternal(m.getName())
                || REMOVED_NAMES.get(m.getDeclaringClass())[1].contains(m.getName())) return true;
        java.util.Set<String> overloads = REMOVED_OVERLOADS.get(m.getDeclaringClass());
        return !overloads.isEmpty() && overloads.contains(m.getName() + descriptor(m.getParameterTypes(), m.getReturnType()));
    }

    /**
     * Removed methods whose name lives on in another overload, by name and
     * descriptor. The name sets above cannot hold them, since hiding the name
     * would take the survivor too, and so they used to stay visible: a
     * handler whose parameter list changed kept its old method in Spring's
     * re-scan, which mapped it again, and the new method was then refused as
     * an ambiguous mapping for the same path. The request kept reaching the
     * old body.
     */
    private static final ClassValue<java.util.Set<String>> REMOVED_OVERLOADS = new ClassValue<>() {
        @Override
        protected java.util.Set<String> computeValue(Class<?> type) {
            return java.util.concurrent.ConcurrentHashMap.newKeySet();
        }
    };

    /** @param methods name followed by JVM descriptor, {@code probe()Ljava/lang/String;} */
    /** Whether a reload removed this constructor from the source; the loaded class still has it. */
    public static boolean removedConstructor(Class<?> owner, Class<?>[] parameters) {
        if (owner == null) return false;
        var removed = REMOVED_OVERLOADS.get(owner);
        return !removed.isEmpty() && removed.contains("<init>" + descriptor(parameters, void.class));
    }

    public static void hideRemovedOverloads(Class<?> clazz, java.util.Set<String> methods) {
        if (clazz != null && methods != null) REMOVED_OVERLOADS.get(clazz).addAll(methods);
    }

    /** The same signatures, brought back by a later save. */
    public static void unhideRestoredOverloads(Class<?> clazz, java.util.Set<String> methods) {
        if (clazz != null && methods != null) REMOVED_OVERLOADS.get(clazz).removeAll(methods);
    }

    /** A by-name lookup that found a removed overload found nothing. */
    private static Method visible(Method found) throws NoSuchMethodException {
        if (hiddenMethod(found)) throw new NoSuchMethodException(found.getName());
        return found;
    }

    static String descriptor(Class<?>[] parameters, Class<?> result) {
        StringBuilder d = new StringBuilder(descriptorParameters(parameters));
        appendType(d, result);
        return d.toString();
    }

    private static String descriptorParameters(Class<?>[] parameters) {
        StringBuilder d = new StringBuilder("(");
        for (Class<?> p : parameters) appendType(d, p);
        return d.append(')').toString();
    }

    private static void appendType(StringBuilder d, Class<?> type) {
        while (type.isArray()) { d.append('['); type = type.getComponentType(); }
        if (type.isPrimitive()) {
            d.append(type == void.class ? 'V' : type == boolean.class ? 'Z' : type == byte.class ? 'B'
                    : type == char.class ? 'C' : type == short.class ? 'S' : type == int.class ? 'I'
                    : type == long.class ? 'J' : type == float.class ? 'F' : 'D');
        } else {
            d.append('L').append(type.getName().replace('.', '/')).append(';');
        }
    }

    /**
     * Whether a name asked for directly is one this class no longer has.
     *
     * <p>The array accessors have hidden removed members since the feature
     * existed; the by-name ones only ever checked for Reclazz's own injected
     * members, so a removed member stayed answerable to anybody who asked for
     * it by name. That is not an unusual way to ask: it is what a bean
     * property lookup does, what Jackson does resolving an accessor, and what
     * Spring's findMethod does. Half a member being gone is worse than either
     * whole answer, because which half a framework meets decides whether the
     * removal took, and nothing says which one it used.
     */
    static boolean hiddenName(Class<?> clazz, String name, boolean field) {
        if (isInternal(name)) return true;
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            var caller=RecordCaller.current(c);
            if(caller!=null){if(caller.name(name,field))return false;else continue;}
            if (REMOVED_NAMES.get(c)[field ? 0 : 1].contains(name)) return true;
        }
        return false;
    }

    private static boolean hiddenField(Field f) {
        var caller=RecordCaller.current(f.getDeclaringClass());if(caller!=null)return isInternal(f.getName())||!caller.field(f);
        return isInternal(f.getName())
                || REMOVED_NAMES.get(f.getDeclaringClass())[0].contains(f.getName());
    }

    /**
     * Both hide methods return the array unchanged when there is nothing to
     * strip. Reflection over members is hot enough that allocating a copy per
     * call, for the many classes Reclazz never touched, would be a poor trade.
     */
    private static Method[] hideInternal(Method[] methods) {
        int keep = 0;
        for (Method m : methods) {
            if (!hiddenMethod(m)) keep++;
        }
        if (keep == methods.length) return methods;

        Method[] visible = new Method[keep];
        int i = 0;
        for (Method m : methods) {
            if (!hiddenMethod(m)) visible[i++] = m;
        }
        return visible;
    }

    private static Field[] hideInternal(Field[] fields) {
        int keep = 0;
        for (Field f : fields) {
            if (!hiddenField(f)) keep++;
        }
        if (keep == fields.length) return fields;

        Field[] visible = new Field[keep];
        int i = 0;
        for (Field f : fields) {
            if (!hiddenField(f)) visible[i++] = f;
        }
        return visible;
    }

    /**
     * Get all declared methods for a class, merging original + added methods.
     * Called from bytecode-rewritten call sites (replaces Class.getDeclaredMethods()).
     */
    public static Method[] getDeclaredMethods(Class<?> clazz) {
        String key = clazz.getName().replace('.', '/');
        Members state = stateFor(clazz);

        Method[] original = hideInternal(clazz.getDeclaredMethods());

        if (state == null || state.addedMethods.isEmpty()) {
            return original;
        }

        // Merge: original + added
        List<Method> merged = new ArrayList<>(original.length + state.addedMethods.size());
        for (Method m : original) {
            merged.add(m);
        }
        for (Method added : state.addedMethods) if (!merged.contains(added)) merged.add(added);
        return merged.toArray(new Method[0]);
    }

    /**
     * Get all declared fields for a class, merging original + added fields.
     */
    public static Field[] getDeclaredFields(Class<?> clazz) {
        String key = clazz.getName().replace('.', '/');
        Members state = stateFor(clazz);

        Field[] original = hideInternal(clazz.getDeclaredFields());

        if (state == null || state.addedFields.isEmpty()) {
            return original;
        }

        List<Field> merged = new ArrayList<>(original.length + state.addedFields.size());
        for (Field f : original) {
            merged.add(f);
        }
        for(Field field:state.addedFields)if(!merged.contains(field))merged.add(field);
        return merged.toArray(new Field[0]);
    }

    /**
     * Get a specific declared method by name and parameter types.
     * Checks added methods first, then falls back to the original class.
     */
    public static Method getDeclaredMethod(Class<?> clazz, String name, Class<?>... parameterTypes)
            throws NoSuchMethodException {
        if (hiddenName(clazz, name, false)) throw new NoSuchMethodException(name);
        String key = clazz.getName().replace('.', '/');
        Members state = stateFor(clazz);

        // Check added methods first
        if (state != null) {
            for (Method m : state.addedMethods) {
                if (m.getName().equals(name) && paramTypesMatch(m.getParameterTypes(), parameterTypes)) {
                    return MethodForge.isAvailable() ? clazz.getDeclaredMethod(name, parameterTypes) : m;
                }
            }
        }

        // Fall back to original
        return visible(clazz.getDeclaredMethod(name, parameterTypes));
    }

    /**
     * Get a specific declared field by name.
     * Checks added fields first, then falls back to the original class.
     */
    public static Field getDeclaredField(Class<?> clazz, String name)
            throws NoSuchFieldException {
        if (hiddenName(clazz, name, true)) throw new NoSuchFieldException(name);
        String key = clazz.getName().replace('.', '/');
        Members state = stateFor(clazz);

        // Check added fields first
        if (state != null) {
            for (Field f : state.addedFields) {
                if (f.getName().equals(name)) {
                    return MethodForge.isAvailable()?clazz.getDeclaredField(name):f;
                }
            }
        }

        // Fall back to original
        return clazz.getDeclaredField(name);
    }

    /**
     * The public counterpart of {@link #getDeclaredMethods}, merging in
     * structurally-added methods.
     *
     * Frameworks reach for both forms. Spring's own reflection utilities
     * favour the declared variants, but plenty of code, including parts of
     * Spring, calls {@code getMethods()}, and until this existed those call
     * sites saw the class exactly as it was compiled.
     *
     * Only public added members are merged, because that is the contract of
     * {@code Class.getMethods()} and code that filters on modifiers
     * afterwards would otherwise see something impossible.
     */
    public static Method[] getMethods(Class<?> clazz) {
        Method[] original = hideInternal(clazz.getMethods());
        Members state = stateFor(clazz);
        if (state == null || state.addedMethods.isEmpty()) {
            return original;
        }

        List<Method> merged = new ArrayList<>(original.length + state.addedMethods.size());
        for (Method m : original) {
            merged.add(m);
        }
        for (Method m : state.addedMethods) {
            if (java.lang.reflect.Modifier.isPublic(m.getModifiers())) {
                if (!merged.contains(m)) merged.add(m);
            }
        }
        return merged.toArray(new Method[0]);
    }

    /** The public counterpart of {@link #getDeclaredFields}. */
    public static Field[] getFields(Class<?> clazz) {
        Field[] original = hideInternal(clazz.getFields());
        Members state = stateFor(clazz);
        if (state == null || state.addedFields.isEmpty()) {
            return original;
        }

        List<Field> merged = new ArrayList<>(original.length + state.addedFields.size());
        for (Field f : original) {
            merged.add(f);
        }
        for (Field f : state.addedFields) {
            if (java.lang.reflect.Modifier.isPublic(f.getModifiers())) {
                if(!merged.contains(f))merged.add(f);
            }
        }
        return merged.toArray(new Field[0]);
    }

    /**
     * The public counterpart of {@link #getDeclaredMethod}. Falls back to the
     * original class, which also walks the hierarchy, so an inherited method
     * still resolves exactly as before.
     */
    public static Method getMethod(Class<?> clazz, String name, Class<?>... parameterTypes)
            throws NoSuchMethodException {
        if (hiddenName(clazz, name, false)) throw new NoSuchMethodException(name);
        Members state = stateFor(clazz);
        if (state != null) {
            for (Method m : state.addedMethods) {
                if (java.lang.reflect.Modifier.isPublic(m.getModifiers())
                        && m.getName().equals(name)
                        && paramTypesMatch(m.getParameterTypes(), parameterTypes)) {
                    return MethodForge.isAvailable() ? clazz.getMethod(name, parameterTypes) : m;
                }
            }
        }
        return visible(clazz.getMethod(name, parameterTypes));
    }

    /** The public counterpart of {@link #getDeclaredField}. */
    public static Field getField(Class<?> clazz, String name) throws NoSuchFieldException {
        if (hiddenName(clazz, name, true)) throw new NoSuchFieldException(name);
        Members state = stateFor(clazz);
        if (state != null) {
            for (Field f : state.addedFields) {
                if (java.lang.reflect.Modifier.isPublic(f.getModifiers())
                        && f.getName().equals(name)) {
                    return MethodForge.isAvailable()?clazz.getField(name):f;
                }
            }
        }
        return clazz.getField(name);
    }

    /**
     * The state for a class, dropping it if the class it describes is gone.
     *
     * Pruning on read is enough: an entry nobody reads costs one map slot, and
     * the classloader it was holding is released the moment its last reader
     * looks.
     */
    private static Members stateFor(Class<?> clazz) {
        if(!physicalScan.get()) {
            Members record=RecordSchema.reflectionMembers(clazz);if(record!=null)return record;
            var caller=RecordCaller.current(clazz);if(caller!=null)return caller.reflection;
        }
        return states.get(clazz).members;
    }

    // Cohort and physical-only reflection have independent views; keep their lookups on the original path.
    static Object overrideLookupView(Class<?> type) {
        if (physicalScan.get() || type.isRecord()) return null;
        ClassReflectionState state = states.get(type);
        return state.recordCaller ? null : state.members;
    }

    static void armRecordCaller(Class<?> owner) {
        ClassReflectionState state = states.get(owner);
        state.recordCaller = true;
        state.dynamicPublicMethods = true;
        MethodForge.invalidateOverrideLookups(owner);
    }

    /**
     * Atomically replace all added members for a class.
     * Avoids the window where clearClass + re-add leaves an incomplete state.
     */
    public static void replaceClassState(Class<?> owner,
                                         List<Method> methods, List<Field> fields) {
        replaceClassState(owner,methods,fields,List.of());
    }
    public static void replaceClassState(Class<?> owner,List<Method> methods,List<Field> fields,List<java.lang.reflect.Constructor<?>> constructors) {
        RecordCaller.ordinaryReplacement(owner);
        ClassReflectionState state=states.get(owner);
        if(!methods.isEmpty() || !fields.isEmpty())state.dynamicPublicMethods=true;
        state.members = new Members(methods, fields,constructors);
        MethodForge.invalidateOverrideLookups(owner);
    }

    private static boolean paramTypesMatch(Class<?>[] a, Class<?>[] b) {
        if (b == null) return a.length == 0;
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) return false;
        }
        return true;
    }

    /**
     * Per-class state tracking added methods and fields.
     * Uses CopyOnWriteArrayList for thread safety, reads (getDeclaredMethods)
     * can happen concurrently with writes (registerAddedMethod/clearClass).
     */
    /**
     * The mutable holder a ClassValue needs, since a ClassValue itself cannot
     * be reassigned. One volatile field, replaced whole.
     */
    static final class ClassReflectionState {
        volatile Members members = Members.EMPTY;
        volatile boolean dynamicPublicMethods;
        volatile boolean recordCaller;
    }

    /**
     * What a reload added, as one immutable set.
     *
     * Replaced rather than edited in place: a reader that caught a clear
     * followed by a re-add would see a class with half its members, and that
     * window is what a framework scan would report as a missing method.
     */
    static final class Members {
        static final Members EMPTY = new Members(List.of(), List.of());

        final List<Method> addedMethods;
        final List<Field> addedFields;
        final List<java.lang.reflect.Constructor<?>> addedConstructors;

        Members(List<Method> methods, List<Field> fields) {
            this(methods,fields,List.of());
        }
        Members(List<Method> methods,List<Field> fields,List<java.lang.reflect.Constructor<?>> constructors) {
            this.addedConstructors=List.copyOf(constructors);
            this.addedMethods = List.copyOf(methods);
            this.addedFields = List.copyOf(fields);
        }
    }
}
