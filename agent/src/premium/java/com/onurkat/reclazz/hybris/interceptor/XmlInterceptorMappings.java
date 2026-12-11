/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.hybris.interceptor;

import com.onurkat.reclazz.platform.XmlBeanLifecycle;
import com.onurkat.reclazz.ui.Failures;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/** Native mapping identity reconciliation for XML additions, setters and recreation. */
public final class XmlInterceptorMappings implements XmlBeanLifecycle {
    private static final String MAPPING = "de.hybris.platform.servicelayer.interceptor.impl.InterceptorMapping";
    private static final String REGISTRY = "de.hybris.platform.servicelayer.interceptor.impl.DefaultInterceptorRegistry";

    @FunctionalInterface
    public interface OwnerScope {
        Object execute(Object owner, java.util.concurrent.Callable<Object> work) throws Exception;
    }

    private final OwnerScope scope;
    // Spring or a ModelService can replace its registry while other callers still have the old one.
    private record LiveRegistration(WeakReference<Object> owner, WeakReference<Object> mapping, WeakReference<Object> registry) { }
    private final List<LiveRegistration> liveRegistrations = new java.util.ArrayList<>();

    private synchronized List<Object> registryOwners(Object owner, Object mapping) throws Exception {
        List<Object> result = new java.util.ArrayList<>(InterceptorRegistries.resolve(owner));
        liveRegistrations.removeIf(entry -> entry.owner.get() == null || entry.mapping.get() == null || entry.registry.get() == null);
        for (LiveRegistration entry : liveRegistrations) {
            Object registry = entry.registry.get();
            if (registry != null && entry.owner.get() == owner && entry.mapping.get() == mapping
                    && result.stream().noneMatch(current -> current == registry)) result.add(registry);
        }
        return result;
    }

    private synchronized void remember(Object owner, Object mapping, Object registry) {
        if (liveRegistrations.stream().noneMatch(entry -> entry.owner.get() == owner
                && entry.mapping.get() == mapping && entry.registry.get() == registry))
            liveRegistrations.add(new LiveRegistration(new WeakReference<>(owner), new WeakReference<>(mapping), new WeakReference<>(registry)));
    }

    public XmlInterceptorMappings() { this((owner, work) -> work.call()); }
    public XmlInterceptorMappings(OwnerScope scope) { this.scope = scope; }

    public static boolean isMapping(Object value) {
        for (Class<?> type = value == null ? null : value.getClass(); type != null; type = type.getSuperclass())
            if (type.getName().equals(MAPPING)) return true;
        return false;
    }

    @Override public Pending before(Object context, String name, Object previous) {
        if (previous != null && !isMapping(previous)) return NONE.before(context, name, previous);
        // Additions need no pre-state. Enter the owner tenant only if the created bean is a mapping.
        Pending prepared = null;
        if (previous != null) {
            try {
                prepared = (Pending) scope.execute(context, () -> capture(context, name, previous));
            } catch (Exception | LinkageError failure) {
                report(name, failure);
                return NONE.before(context, name, previous);
            }
        }
        Pending prior = prepared;
        return new Pending() {
            private Pending operation;
            private boolean completed;
            @Override public synchronized void complete(Object current, boolean applied) {
                if (completed || (prior == null && !isMapping(current))) return;
                completed = true;
                try {
                    scope.execute(context, () -> {
                        operation = prior != null ? prior : capture(context, name, null);
                        operation.complete(current, applied);
                        return null;
                    });
                } catch (Exception | LinkageError failure) { report(name, failure); }
            }
            @Override public boolean refreshed(Object receiver) {
                return operation != null && operation.refreshed(receiver);
            }
        };
    }

    private Pending capture(Object context, String name, Object previous) {
        List<Registration> captured = new java.util.ArrayList<>();
        if (previous != null) {
            try {
                for (Registration state : registrations(context, previous))
                    if (state.count(previous) != 0) captured.add(state);
                for (Registration state : captured) state.remove(previous);
            } catch (Exception | LinkageError failure) {
                for (Registration state : captured) restore(name, state, previous);
                report(name, failure);
                return NONE.before(context, name, previous);
            }
        }
        List<Registration> old = List.copyOf(captured);
        return new Pending() {
            private List<Registration> updated = List.of();
            @Override public boolean refreshed(Object receiver) {
                return updated.stream().anyMatch(state -> state.registry == receiver);
            }
            private boolean completed;
            @Override public synchronized void complete(Object current, boolean applied) {
                if (completed) return;
                completed = true;
                if (!isMapping(current)) {
                    for (Registration state : old) restore(name, state, previous);
                    return;
                }
                List<Registration> next = new java.util.ArrayList<>();
                try {
                    next.addAll(registrations(context, current));
                    for (Registration state : next) if (state.validType) state.add(current);
                    for (Registration state : next) if (state.validType) remember(context, current, state.registry);
                    updated = List.copyOf(next);
                    if (next.stream().noneMatch(state -> state.validType)) {
                        StatusReporter.info("Spring bean " + name + ": mapping is inactive in this tenant because its type is absent.");
                    } else {
                        StatusReporter.success("Spring bean " + name + ": interceptor mapping "
                                + (previous == null ? "registered" : "re-registered"));
                    }
                } catch (Exception | LinkageError failure) {
                    report(name, failure);
                    for (Registration state : next) {
                        try { state.remove(current); }
                        catch (Exception cleanup) { report(name, cleanup); }
                    }
                    for (Registration state : old) restore(name, state, previous);
                }
            }
        };
    }

    @Override public Removal prepareRemoval(Object owner, Object mapping) throws Exception {
        if (!isMapping(mapping)) return null;
        List<Registration> registries = new java.util.ArrayList<>();
        List<Registration> registered = new java.util.ArrayList<>();
        scope.execute(owner, () -> {
            registries.addAll(registrations(owner, mapping));
            for (Registration state : registries) {
                if (state.configured(mapping)) throw new IllegalStateException("startup interceptor configuration retains this mapping");
                int count = state.count(mapping);
                if (count > 1 || (count == 1 && !state.validType))
                    throw new IllegalStateException("ambiguous native interceptor registration");
                if (count == 1) registered.add(state);
            }
            return null;
        });
        return new Removal() {
            private final List<Registration> attempted = new java.util.ArrayList<>();
            @Override public boolean manages(Object receiver) {
                return registries.stream().anyMatch(state -> state.registry == receiver);
            }
            @Override public void apply() throws Exception {
                scope.execute(owner, () -> {
                    for (Registration state : registries) {
                        if (state.configured(mapping) || state.count(mapping) != (registered.contains(state) ? 1 : 0))
                            throw new IllegalStateException("interceptor registration changed during removal");
                    }
                    for (Registration state : registered) {
                        attempted.add(state);
                        state.remove(mapping);
                    }
                    return null;
                });
            }
            @Override public void restore() throws Exception {
                scope.execute(owner, () -> {
                    for (Registration state : attempted) state.add(mapping);
                    return null;
                });
            }
        };
    }

    private static void restore(String name, Registration old, Object previous) {
        try {
            old.restoreFields(previous);
            old.add(previous);
        } catch (Exception | LinkageError failure) { report(name, failure); }
    }

    private List<Registration> registrations(Object context, Object mapping) throws Exception {
        Class<?> mappingType = mapping.getClass();
        while (!mappingType.getName().equals(MAPPING)) mappingType = mappingType.getSuperclass();
        List<Registration> result = new java.util.ArrayList<>();
        for (Object registry : registryOwners(context, mapping)) result.add(registration(registry, mapping, mappingType));
        return List.copyOf(result);
    }

    private static Registration registration(Object registry, Object mapping, Class<?> mappingType) throws Exception {
        Class<?> nativeType = registry.getClass();
        while (nativeType != null && !nativeType.getName().equals(REGISTRY)) nativeType = nativeType.getSuperclass();
        if (nativeType == null) throw new IllegalStateException("Unsupported interceptor registry");
        // Load the native buckets without asking for a type that can exist only in another tenant.
        Object target = mappingType.getMethod("getInterceptor").invoke(mapping);
        String typeCode = (String) mappingType.getMethod("getTypeCode").invoke(mapping);
        boolean supported = false;
        for (String kind : List.of("Validate", "Prepare", "Load", "Remove", "InitDefaults")) {
            Class<?> api = Class.forName("de.hybris.platform.servicelayer.interceptor." + kind + "Interceptor",
                    false, mappingType.getClassLoader());
            if (api.isInstance(target)) {
                supported = true;
                break;
            }
        }
        if (!supported) throw new IllegalStateException("No supported interceptor target");
        Method load = nativeType.getDeclaredMethod("assertLoaded");
        Method valid = nativeType.getDeclaredMethod("isValidTypeCode", String.class);
        Field configured = nativeType.getDeclaredField("configuredMappings");
        if (!load.trySetAccessible() || !valid.trySetAccessible() || !configured.trySetAccessible())
            throw new IllegalStateException("Native mapping configuration unavailable");
        load.invoke(registry);
        boolean validType = (Boolean) valid.invoke(registry, typeCode);
        Field buckets = nativeType.getDeclaredField("typeToInterceptorsMap");
        if (!buckets.trySetAccessible()) throw new IllegalStateException("Mapping identities unavailable");
        return new Registration(registry, mappingType, buckets, configured, validType,
                typeCode, target, (Integer) mappingType.getMethod("getOrder").invoke(mapping),
                List.copyOf((Collection<?>) mappingType.getMethod("getReplacedInterceptors").invoke(mapping)));
    }

    private record Registration(Object registry, Class<?> mappingType, Field buckets, Field configuredMappings, boolean validType,
                                String typeCode, Object target, int order, Collection<?> replaced) {
        private boolean configured(Object mapping) throws Exception {
            Collection<?> configured = (Collection<?>) configuredMappings.get(registry);
            return configured != null && configured.stream().anyMatch(entry -> entry == mapping);
        }
        private int count(Object mapping) throws Exception {
            int count = 0;
            for (Object bucket : ((Map<?, ?>) buckets.get(registry)).values()) {
                Field mappings = bucket.getClass().getDeclaredField("mappings");
                if (!mappings.trySetAccessible()) throw new IllegalStateException("Mapping identities unavailable");
                for (Object entry : (Collection<?>) mappings.get(bucket)) if (entry == mapping) count++;
            }
            return count;
        }
        private void add(Object mapping) throws Exception {
            int count = count(mapping);
            if (count == 0) registry.getClass().getMethod("registerInterceptor", mappingType).invoke(registry, mapping);
            if (count(mapping) != 1) throw new IllegalStateException("Mapping was not registered exactly once");
        }
        private void remove(Object mapping) throws Exception {
            int count = count(mapping);
            if (count > 1) throw new IllegalStateException("Duplicate mapping identity requires restart");
            if (count == 1) registry.getClass().getMethod("unregisterInterceptor", mappingType).invoke(registry, mapping);
            if (count(mapping) != 0) throw new IllegalStateException("Old mapping identity remains registered");
        }
        private void restoreFields(Object mapping) throws Exception {
            mappingType.getMethod("setTypeCode", String.class).invoke(mapping, typeCode);
            Method getter = mappingType.getMethod("getInterceptor");
            mappingType.getMethod("setInterceptor", getter.getReturnType()).invoke(mapping, target);
            mappingType.getMethod("setOrder", int.class).invoke(mapping, order);
            mappingType.getMethod("setReplacedInterceptors", Collection.class).invoke(mapping, replaced);
        }
    }

    private static void report(String name, Throwable failure) {
        String reason = "interceptor mapping registration failed; restart required: " + Failures.describe(failure);
        StatusReporter.warn("Spring bean " + name + ": " + reason);
        RestartLedger.note(name, reason);
    }
}
