/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import static com.onurkat.reclazz.spring.xml.XmlAliasPublication.call;
import static com.onurkat.reclazz.spring.xml.XmlAliasPublication.require;
import com.onurkat.reclazz.platform.XmlBeanLifecycle;
import com.onurkat.reclazz.ui.StatusReporter;
import com.onurkat.reclazz.util.Reflect;
import java.lang.reflect.Method;
import java.util.*;

/** Removes only unused, file-owned singleton definitions across the observed owner set. */
final class XmlBeanRemoval {
    private XmlBeanRemoval() { }
    private record Entry(SpringXmlReloader.OwnerChange owner, Object definition, Object instance, XmlBeanLifecycle.Removal registration) { }

    static void apply(List<SpringXmlReloader.OwnerChange> owners, int captured, List<Object> contexts, XmlBeanLifecycle lifecycle) {
        var sorted = new TreeSet<String>();
        owners.forEach(owner -> sorted.addAll(owner.diff.removals.keySet()));
        // Aliases this save stops declaring: removed after the beans, so they do not hold a bean
        // deleted with them (the SAP Commerce alias and default bean pair of one service).
        Set<String> released = new HashSet<>();
        for (var owner : owners)
            owner.diff.aliases.forEach((alias, change) -> { if (change.removed() && change.target() == null) released.add(alias); });
        RELEASED.set(released);
        try { removeAll(owners, captured, contexts, sorted, lifecycle); }
        finally { RELEASED.remove(); }
    }

    /** Aliases of the bean other than the ones this save stops declaring. */
    private static int keptAliases(Object factory, String name) throws Exception {
        int kept = 0;
        for (String alias : (String[]) call(factory, "getAliases", name)) if (!RELEASED.get().contains(alias)) kept++;
        return kept;
    }
    private static final ThreadLocal<Set<String>> RELEASED = ThreadLocal.withInitial(Set::of);

    /** The methods are stable for each concrete class. Their return values must be read again for each removal. */
    private static final class ParentAccess {
        private final Map<Class<?>, Optional<Method>> definitions = new IdentityHashMap<>();
        private final Map<Class<?>, Optional<Method>> parents = new IdentityHashMap<>();

        Object definition(Object factory, String name) throws ReflectiveOperationException {
            Method getter = definitions.computeIfAbsent(factory.getClass(), type ->
                    Optional.ofNullable(Reflect.findMethod(type, "getBeanDefinition", String.class)))
                    .orElseThrow(() -> new NoSuchMethodException("getBeanDefinition"));
            return getter.invoke(factory, name);
        }

        Object parent(Object definition) throws ReflectiveOperationException {
            Method getter = parents.computeIfAbsent(definition.getClass(), type ->
                    Optional.ofNullable(Reflect.findMethod(type, "getParentName")))
                    .orElseThrow(() -> new NoSuchMethodException("getParentName"));
            return getter.invoke(definition);
        }
    }

    private static void removeAll(List<SpringXmlReloader.OwnerChange> owners, int captured, List<Object> contexts, Set<String> sorted, XmlBeanLifecycle lifecycle) {
        var metadata = sorted.size() > 1 ? new XmlAliasReferences.RemovalMetadata() : null;
        try {
            removeNames(owners, captured, contexts, sorted, metadata, lifecycle);
        } finally {
            if (metadata != null) metadata.methods.clear();
        }
    }

    private static void removeNames(List<SpringXmlReloader.OwnerChange> owners, int captured, List<Object> contexts,
                                    Set<String> sorted, XmlAliasReferences.RemovalMetadata metadata, XmlBeanLifecycle lifecycle) {
        var parentAccess = new ParentAccess();
        for (String name : childrenFirst(owners, sorted)) {
            var entries = new ArrayList<Entry>();
            var removed = new ArrayList<Entry>();
            var unregistered = new ArrayList<Entry>();
            var replacements = new IdentityHashMap<Entry,Object>();
            boolean swapping = owners.stream().anyMatch(owner -> owner.listeners.containsKey(name));
            var undos = new IdentityHashMap<Entry, SapPopulatorDirectives.Undo>();
            var undone = new ArrayList<SapPopulatorDirectives.Undo>();
            try {
                require(captured == owners.size(), "one or more owners could not parse this save");
                Set<Object> inspected = Collections.newSetFromMap(new IdentityHashMap<>());
                for (var owner : owners) {
                    owner.activate();
                    Object definition = owner.diff.removals.get(name);
                    require(owner.observed && definition != null, "removal ownership differs across contexts");
                    Object instance = SpringReflection.getExistingSingleton(owner.factory, name);
                    XmlBeanLifecycle.Removal registration = SapXmlEventListeners.prepareRemoval(owner.context,
                            owner.factory, name, definition, instance, owner.sapListenerXml);
                    if (registration instanceof SapXmlEventListeners.ListenerRemoval listener)
                        listener.requireSingleContext(contexts);
                    if (swapping) require(registration instanceof SapXmlEventListeners.ListenerRemoval
                            && owner.listeners.containsKey(name), "listener replacement not supported in every owner");
                    if (registration == null) registration = lifecycle.prepareRemoval(owner.context, instance);
                    Entry entry = new Entry(owner, definition, instance, registration);
                    eligibleShape(entry, name);
                    for (Object related : XmlAliasPublication.hierarchy(owner.factory, contexts)) {
                        if (!inspected.add(related)) continue;
                        boolean visible = XmlAliasPublication.ancestors(related).contains(owner.factory);
                        if (!visible) {
                            require(!Boolean.TRUE.equals(call(related, "containsLocalBean", name)), "parent name would become visible");
                            continue;
                        }
                        references(related, name, metadata, parentAccess);
                    }
                    references(owner.temporary, name, metadata, parentAccess);
                    UNDO.remove();
                    requireUnused(entry, name, true, metadata);
                    if (UNDO.get() != null) undos.put(entry, UNDO.get());
                    UNDO.remove();
                    entries.add(entry);
                }
                for (Entry entry : entries) {
                    entry.owner.activate();
                    fenced(entry.owner.factory, () -> {
                        require(SpringReflection.getExistingSingleton(entry.owner.factory, name) == entry.instance,
                                "singleton changed during removal");
                        requireUnused(entry, name, false, null);
                        var undo = undos.get(entry);
                        if (undo != null) { undo.apply(); undone.add(undo); }
                        if (entry.registration != null) {
                            unregistered.add(entry);
                            entry.registration.apply();
                        }
                        removed.add(entry);
                        call(entry.owner.factory, "removeBeanDefinition", name);
                        require(!Boolean.TRUE.equals(call(entry.owner.factory, "containsBeanDefinition", name)),
                                "definition remained registered");
                        if (swapping) {
                            SapXmlEventListeners.create(name, entry.owner.listeners.get(name), lifecycle);
                            replacements.put(entry, SpringReflection.getExistingSingleton(entry.owner.factory, name));
                        }
                    });
                }
                undone.forEach(SapPopulatorDirectives.Undo::committed);
                owners.forEach(o -> o.applied++);
                if (swapping) StatusReporter.info("Spring XML replaced listener '" + name + "'");
                else StatusReporter.info(undos.isEmpty() ? "Spring XML removed unused singleton '" + name + "'"
                        : "Spring XML removed list directive '" + name + "' and took its addition out of the list");
            } catch (Exception | LinkageError failure) {
                String reason = SpringReflection.rootCause(failure);
                UNDO.remove();
                for (int i = undone.size() - 1; i >= 0; i--) {
                    try { undone.get(i).restore(); }
                    catch (Exception | LinkageError rollback) { reason += "; list restoration failed: " + SpringReflection.rootCause(rollback); }
                }
                for (int i = removed.size()-1; i >= 0; i--) {
                    Entry entry = removed.get(i);
                    try {
                        entry.owner.activate();
                        fenced(entry.owner.factory, () -> {
                            if (replacements.containsKey(entry)) {
                                var admission = entry.owner.listeners.get(name);
                                require(SpringReflection.getExistingSingleton(entry.owner.factory, name) == replacements.get(entry)
                                        && SpringReflection.getBeanDefinition(entry.owner.factory, name) == admission.definition(),
                                        "replacement changed before rollback");
                                var removal = SapXmlEventListeners.prepareRemoval(entry.owner.context, entry.owner.factory,
                                        name, admission.definition(), replacements.get(entry), entry.owner.sapListenerXml);
                                require(removal != null, "replacement registration changed before rollback");
                                removal.apply();
                                call(entry.owner.factory, "removeBeanDefinition", name);
                            }
                            Object current = SpringReflection.getBeanDefinition(entry.owner.factory, name);
                            if (current != entry.definition) {
                                require(current == null, "another definition now owns the name");
                                SpringReflection.registerBeanDefinition(entry.owner.factory, name, entry.definition);
                            }
                            if (entry.registration != null) {
                                Object existing = SpringReflection.getExistingSingleton(entry.owner.factory, name);
                                require(existing == null || existing == entry.instance, "another singleton now owns the name");
                                if (existing == null) entry.owner.factory.getClass().getMethod("registerSingleton", String.class, Object.class)
                                        .invoke(entry.owner.factory, name, entry.instance);
                            }
                        });
                    } catch (Exception | LinkageError rollback) {
                        reason += "; restoration failed: " + SpringReflection.rootCause(rollback);
                    }
                }
                for (int i = unregistered.size() - 1; i >= 0; i--) {
                    try { unregistered.get(i).registration.restore(); }
                    catch (Exception | LinkageError rollback) {
                        reason += "; registration restoration failed: " + SpringReflection.rootCause(rollback);
                    }
                }
                // The holder's Java change of the same save drops that injection once it is compiled.
                Class<?> pending = pendingInjection(failure);
                for (var owner : owners) {
                    if (pending != null) owner.diff.heldRemovals.put(name, pending);
                    else owner.diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(name, (swapping ? "listener replacement refused; " : "bean removed from XML; ") + reason + ", restart required"));
                }
            }
        }
    }

    /**
     * Removed beans that extend another removed bean with parent=, or refer to one (a converter and
     * the populator deleted with it), come before it: the bean that uses it is gone by the time
     * the one it used is checked for references.
     */
    static List<String> childrenFirst(List<SpringXmlReloader.OwnerChange> owners, Set<String> names) {
        Map<String, Set<String>> children = new HashMap<>();
        for (var owner : owners)
            for (var entry : owner.diff.removals.entrySet()) {
                String parent = SpringReflection.getParentName(entry.getValue());
                if (parent != null && names.contains(parent) && !parent.equals(entry.getKey()))
                    children.computeIfAbsent(parent, unused -> new TreeSet<>()).add(entry.getKey());
                for (String used : names) {
                    if (used.equals(entry.getKey())) continue;
                    boolean refers;
                    try { refers = names(owner.factory, entry.getValue(), used); }
                    catch (Exception | LinkageError unreadable) { refers = false; }
                    if (refers) children.computeIfAbsent(used, unused -> new TreeSet<>()).add(entry.getKey());
                }
            }
        List<String> out = new ArrayList<>();
        Set<String> placed = new HashSet<>();
        for (String name : names) place(name, children, placed, out, 0);
        return out;
    }

    private static void place(String name, Map<String, Set<String>> children, Set<String> placed, List<String> out, int depth) {
        if (placed.contains(name) || depth > 32) return;
        for (String child : children.getOrDefault(name, Set.of())) place(child, children, placed, out, depth + 1);
        if (placed.add(name)) out.add(name);
    }

    private static Class<?> pendingInjection(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause())
            if (t instanceof XmlAliasReferences.InjectedBy injected && injected.declaring != null)
                return com.onurkat.reclazz.util.RecentJavaSaves.pendingInChain(injected.declaring);
        return null;
    }

    private static void references(Object factory, String name, XmlAliasReferences.RemovalMetadata metadata,
                                   ParentAccess parentAccess) throws Exception {
        require(keptAliases(factory, name) == 0, "name has aliases");
        for (String other : (String[])call(factory, "getBeanDefinitionNames")) {
            Object raw = parentAccess.definition(factory, other);
            require(!name.equals(parentAccess.parent(raw)), "parent of " + other);
        }
        String inner = XmlInheritedUpdates.innerExtender(factory, name);
        require(inner == null, inner);
        XmlAliasReferences.checkRemoval(factory, name, metadata);
    }

    private static void eligibleShape(Entry entry, String name) throws Exception {
        Object factory = entry.owner.factory;
        // A template: nothing was created from it, and no definition may still extend it
        // (checked with the references); the beans extending it are removed before it.
        if (Boolean.TRUE.equals(call(entry.definition, "isAbstract"))) {
            require(Integer.valueOf(0).equals(call(entry.definition, "getRole")) && !Boolean.TRUE.equals(call(entry.definition, "isSynthetic")),
                    "framework template definition");
            return;
        }
        Object definition = call(factory, "getMergedBeanDefinition", name);
        require(Boolean.TRUE.equals(call(definition, "isSingleton")), "scope is not singleton");
        require(!Boolean.TRUE.equals(call(definition, "isAbstract")) && Integer.valueOf(0).equals(call(definition, "getRole"))
                && !Boolean.TRUE.equals(call(definition, "isSynthetic")), "framework or template definition");
        require(call(definition, "getFactoryBeanName") == null && call(definition, "getFactoryMethodName") == null
                && call(definition, "getInstanceSupplier") == null, "custom construction");
        require(SpringReflection.getInitMethodName(definition) == null && SpringReflection.getDestroyMethodName(definition) == null,
                "lifecycle method");
        ClassLoader loader = (ClassLoader)call(factory, "getBeanClassLoader");
        Class<?> type = Class.forName(Objects.requireNonNull(SpringReflection.getBeanClassName(definition)), false, loader);
        for (String role : List.of("org.springframework.beans.factory.FactoryBean", "org.springframework.beans.factory.config.BeanPostProcessor",
                "org.springframework.beans.factory.config.BeanFactoryPostProcessor", "org.springframework.context.Lifecycle",
                "org.springframework.context.ApplicationListener", "org.springframework.beans.factory.InitializingBean",
                "org.springframework.beans.factory.DisposableBean", "java.lang.AutoCloseable")) {
            if (entry.registration instanceof SapXmlEventListeners.ListenerRemoval &&
                    (role.equals("org.springframework.context.ApplicationListener") ||
                     role.equals("org.springframework.beans.factory.InitializingBean"))) continue;
            // SAP Commerce services initialize only their tenant field; removing one undoes nothing.
            if (role.equals("org.springframework.beans.factory.InitializingBean") && XmlLifecyclePropertyGuard.idempotentInitialization(type)) continue;
            require(!Class.forName(role, false, loader).isAssignableFrom(type), "infrastructure or lifecycle role");
        }
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass())
            for (var method : c.getDeclaredMethods()) {
                if (CONTAINED_INITIALIZERS.contains(c.getName() + "#" + method.getName())) continue;
                for (var annotation : method.getDeclaredAnnotations())
                    require(!Set.of("javax.annotation.PostConstruct", "javax.annotation.PreDestroy", "jakarta.annotation.PostConstruct",
                            "jakarta.annotation.PreDestroy").contains(annotation.annotationType().getName()), "lifecycle annotation");
            }
    }

    /**
     * Startup methods that only rearrange the bean's own state, so removing the bean leaves nothing
     * behind: SAP Commerce's converter drops duplicate entries from its own populators list.
     */
    private static final Set<String> CONTAINED_INITIALIZERS = Set.of(
            "de.hybris.platform.converters.impl.AbstractPopulatingConverter#removePopulatorsDuplicates");

    /** {@code full} runs the consumer scans; under the lock only what can change meanwhile is checked again. */
    private static void requireUnused(Entry entry, String name, boolean full, XmlAliasReferences.RemovalMetadata metadata) throws Exception {
        Object factory = entry.owner.factory;
        pruneStaleDependents(factory, name, SpringReflection.getExistingSingleton(factory, name));
        require(SpringReflection.getBeanDefinition(factory, name) == entry.definition, "definition changed during the save");
        require(!Boolean.TRUE.equals(call(factory, "isCurrentlyInCreation", name)), "bean is being created");
        Object instance = SpringReflection.getExistingSingleton(factory, name);
        if (instance != null) {
            if (full) requireForgotten(factory, name, instance, metadata, entry.registration);
            else require(((String[]) call(factory, "getDependentBeans", name)).length == 0, "bean gained dependents during the save");
        }
        else require(!Boolean.TRUE.equals(call(factory, "containsSingleton", name)) && !XmlDefinitionTransaction.created(factory, name),
                "bean has been created or is being created");
        require(((String[])call(factory, "getDependentBeans", name)).length == 0
                && keptAliases(factory, name) == 0, "bean has dependents or aliases");
    }

    /**
     * Spring never forgets a dependency edge. A bean whose list this same save edited to drop the
     * removed bean (a converter and the populator deleted with it) is still recorded as its
     * dependent. Such an edge is taken out when the dependent's definition no longer names the
     * bean anywhere and its object holds no reference to it; any other dependent still counts.
     */
    private static void pruneStaleDependents(Object factory, String name, Object instance) throws Exception {
        for (String dependent : (String[]) call(factory, "getDependentBeans", name)) {
            if (!Boolean.TRUE.equals(call(factory, "containsBeanDefinition", dependent))) continue;
            // Raw definitions up the parent chain: a created bean's cached merged definition still
            // shows the values it had before this save edited it.
            boolean named = false;
            Object definition = SpringReflection.getBeanDefinition(factory, dependent);
            for (int depth = 0; definition != null && depth < 32 && !named; depth++) {
                named = names(factory, definition, name);
                String parent = SpringReflection.getParentName(definition);
                definition = parent == null ? null : SpringReflection.getBeanDefinition(factory, parent);
                if (parent != null && definition == null) named = true; // a parent elsewhere: not provable here
            }
            if (named) continue;
            // Only a created dependent whose object provably holds nothing of it; an edge Spring
            // recorded for a dependent that was never created is not explained by its definition.
            Object holder = SpringReflection.getExistingSingleton(factory, dependent);
            if (holder == null || instance == null || holds(holder, instance)) continue;
            unregister(factory, name, dependent);
        }
    }

    private static boolean names(Object factory, Object definition, String name) throws Exception {
        String[] dependsOn = (String[]) call(definition, "getDependsOn");
        if (dependsOn != null) for (String d : dependsOn) if (name.equals(call(factory, "canonicalName", d))) return true;
        Object factoryBean = call(definition, "getFactoryBeanName");
        if (factoryBean instanceof String bean && name.equals(call(factory, "canonicalName", bean))) return true;
        for (Object pv : SpringReflection.getPropertyValueArray(SpringReflection.getPropertyValues(definition)))
            if (mentions(factory, SpringReflection.getPropertyValue(pv), name)) return true;
        Object arguments = call(definition, "getConstructorArgumentValues");
        for (Object holder : ((Map<?, ?>) call(arguments, "getIndexedArgumentValues")).values())
            if (mentions(factory, call(holder, "getValue"), name)) return true;
        for (Object holder : (List<?>) call(arguments, "getGenericArgumentValues"))
            if (mentions(factory, call(holder, "getValue"), name)) return true;
        return false;
    }

    /** Whether a raw definition value refers to the bean; anything unrecognised counts as a reference. */
    private static boolean mentions(Object factory, Object value, String name) throws Exception {
        if (value == null || value instanceof String || value instanceof Number || value instanceof Boolean) return false;
        String type = value.getClass().getName();
        if (type.equals("org.springframework.beans.factory.config.TypedStringValue")) return false;
        if (type.equals("org.springframework.beans.factory.config.RuntimeBeanReference")
                || type.equals("org.springframework.beans.factory.config.RuntimeBeanNameReference")) {
            String target = (String) call(value, "getBeanName");
            return name.equals(call(factory, "canonicalName", target.startsWith("&") ? target.substring(1) : target));
        }
        if (value instanceof Collection<?> items) { for (Object item : items) if (mentions(factory, item, name)) return true; return false; }
        if (value instanceof Map<?, ?> map) {
            for (var e : map.entrySet()) if (mentions(factory, e.getKey(), name) || mentions(factory, e.getValue(), name)) return true;
            return false;
        }
        return true;
    }

    private static boolean holds(Object holder, Object instance) throws IllegalAccessException {
        for (Class<?> c = holder.getClass(); c != null && c != Object.class; c = c.getSuperclass())
            for (java.lang.reflect.Field field : c.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                if (!field.trySetAccessible()) return true;
                Object value = field.get(holder);
                if (value == instance) return true;
                if (value instanceof Collection<?> items && items.stream().anyMatch(v -> v == instance)) return true;
                if (value instanceof Map<?, ?> map && (map.keySet().stream().anyMatch(v -> v == instance) || map.values().stream().anyMatch(v -> v == instance))) return true;
                if (value instanceof Object[] array && Arrays.stream(array).anyMatch(v -> v == instance)) return true;
            }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static void unregister(Object factory, String name, String dependent) throws ReflectiveOperationException {
        Map<String, Set<String>> dependents = null, dependencies = null;
        for (Class<?> c = factory.getClass(); c != null && (dependents == null || dependencies == null); c = c.getSuperclass()) {
            for (java.lang.reflect.Field field : c.getDeclaredFields()) {
                if (field.getName().equals("dependentBeanMap") && field.trySetAccessible()) dependents = (Map<String, Set<String>>) field.get(factory);
                if (field.getName().equals("dependenciesForBeanMap") && field.trySetAccessible()) dependencies = (Map<String, Set<String>>) field.get(factory);
            }
        }
        if (dependents == null || dependencies == null) return;
        synchronized (dependents) {
            Set<String> set = dependents.get(name);
            if (set != null) set.remove(dependent);
            Set<String> back = dependencies.get(dependent);
            if (back != null) back.remove(name);
        }
    }

    /**
     * A created bean can go when nothing visible kept it: after a restart it would not exist.
     * Spring records explicit injections as dependents; a by-type injection, a registry that
     * collected its type at startup, a post-processor that names its type, an annotation-driven
     * registration or an aware callback could each keep the old object, so any of them keeps the
     * restart. Code that looked the bean up by name and cached it is not detected.
     */
    private static void requireForgotten(Object factory, String name, Object instance, XmlAliasReferences.RemovalMetadata metadata,
                                         XmlBeanLifecycle.Removal registration) throws Exception {
        require(((String[]) call(factory, "getDependentBeans", name)).length == 0, "bean has dependents");
        Class<?> type = instance.getClass();
        // A list directive's only effect is on its list: take its addition back out, as a
        // restart without it would have, instead of looking for other holders.
        SapPopulatorDirectives.Undo undo = SapPopulatorDirectives.prepareUndo(factory, name, instance);
        if (undo != null) { UNDO.set(undo); return; }
        // Messaging listeners (@KafkaListener, @JmsListener, ...) and other annotation-driven
        // registrations are not undone by destroying the bean, and a context- or factory-aware
        // bean may have registered itself somewhere. Only injection annotations are known safe.
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (String aware : List.of("org.springframework.context.ApplicationContextAware", "org.springframework.beans.factory.BeanFactoryAware"))
                for (Class<?> contract : c.getInterfaces())
                    require((registration instanceof SapXmlEventListeners.ListenerRemoval
                            && c.getName().equals("de.hybris.platform.servicelayer.event.impl.AbstractEventListener")
                            && aware.equals("org.springframework.context.ApplicationContextAware")) || !contract.getName().equals(aware), "a " + contract.getSimpleName() + " bean may have registered itself");
            for (var annotation : c.getDeclaredAnnotations())
                require(!registering(annotation.annotationType()), "class annotation @" + annotation.annotationType().getSimpleName());
            for (var method : c.getDeclaredMethods())
                for (var annotation : method.getDeclaredAnnotations())
                    require(!registering(annotation.annotationType()), "method annotation @" + annotation.annotationType().getSimpleName());
        }
        String receiver = XmlAddedBeanConsumers.receiver(factory, name, instance, holder -> registration != null && registration.manages(holder),
                metadata == null ? null : metadata.methods, registration instanceof SapXmlEventListeners.ListenerRemoval);
        require(receiver == null, "created bean may still be held: " + receiver);
        for (Object processor : (List<?>) call(factory, "getBeanPostProcessors")) {
            Class<?> processorType = processor.getClass();
            if (processorType.getName().startsWith("org.springframework.") || PASS_THROUGH_PROCESSORS.contains(processorType.getName())) continue;
            for (Class<?> c = processorType; c != null && c.getClassLoader() != null; c = c.getSuperclass())
                for (String constant : StartupLookups.classConstants(c)) {
                    Class<?> named;
                    try { named = Class.forName(constant, false, c.getClassLoader()); }
                    catch (ClassNotFoundException | LinkageError unavailable) { continue; }
                    if (named != Object.class && !named.getName().startsWith("java.") && !named.isAssignableFrom(processorType)
                            && named.isAssignableFrom(type))
                        throw new IllegalStateException("post-processor " + processorType.getSimpleName() + " handles " + named.getSimpleName());
                }
        }
    }

    /**
     * Post-processors that name a bean type but keep no bean: SAP Commerce's directive processor
     * edits a converter's populators at startup and holds only the bean factory.
     */
    private static final Set<String> PASS_THROUGH_PROCESSORS = Set.of(
            "de.hybris.platform.converters.impl.ModifyPopulatorListBeanPostProcessor");

    /** The directive undo prepared by the last full check on this thread, applied under the lock. */
    private static final ThreadLocal<SapPopulatorDirectives.Undo> UNDO = new ThreadLocal<>();

    private static final Set<String> INJECTION = Set.of("org.springframework.beans.factory.annotation.Autowired",
            "org.springframework.beans.factory.annotation.Value", "org.springframework.beans.factory.annotation.Qualifier",
            "org.springframework.beans.factory.annotation.Required", "javax.annotation.Resource", "jakarta.annotation.Resource",
            "javax.inject.Inject", "jakarta.inject.Inject", "java.lang.Deprecated");

    /**
     * An annotation that may have made something register the bean: any Spring annotation other
     * than an injection one, or one named like a listener, handler, subscription or schedule in
     * another framework. Documentation and validation annotations (@Nonnull) are passive.
     */
    private static boolean registering(Class<?> annotation) {
        String name = annotation.getName(), simple = annotation.getSimpleName();
        if (INJECTION.contains(name)) return false;
        if (name.startsWith("org.springframework.")) return true;
        for (String hint : List.of("Listener", "Handler", "Subscribe", "Scheduled", "Endpoint", "Consumer", "Activator", "Mapping", "Controller"))
            if (simple.contains(hint)) return true;
        return false;
    }

    private static void fenced(Object factory, XmlDefinitionTransaction.Action operation) throws Exception {
        Object definitions = Reflect.readField(factory, "mergedBeanDefinitions");
        require(definitions instanceof Map<?, ?>, "native creation-admission monitor unavailable");
        Object lock = Reflect.readField(factory, "singletonLock");
        require(lock instanceof java.util.concurrent.locks.Lock ||
                (Reflect.findField(factory.getClass(), "singletonLock") == null &&
                 call(factory, "getSingletonMutex") == Reflect.readField(factory, "singletonObjects")),
                "unverified singleton creation lock");
        XmlDefinitionTransaction.locked(factory, () -> {
            // markBeanAsCreated admits a first lookup under this monitor before it obtains a singleton.
            synchronized (definitions) { operation.run(); }
        });
    }
}
