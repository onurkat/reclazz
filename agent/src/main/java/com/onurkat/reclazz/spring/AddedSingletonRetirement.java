/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.util.Reflect;
import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.function.Supplier;
import static com.onurkat.reclazz.spring.PropertyChangeCheck.call;

/** Prevents an in-flight lookup from publishing a product after its definition has been removed. */
final class AddedSingletonRetirement implements Supplier<Object> {
    private static final String ATTRIBUTE = AddedSingletonRetirement.class.getName();
    private final String name;
    private volatile WeakReference<Map<?,?>> retiredCache;

    private AddedSingletonRetirement(String name) { this.name = name; }

    static void mark(Object definition, String name) throws Exception {
        call(definition, "setAttribute", ATTRIBUTE, new AddedSingletonRetirement(name));
    }

    @Override public Object get() {
        // A reader that had only the raw definition can populate the cache after removal.
        Map<?,?> cache = retiredCache.get();
        if (cache != null) {
            synchronized (cache) {
                try {
                    Object merged = matching(cache.get(name));
                    if (merged != null && call(merged, "getInstanceSupplier") == this) cache.remove(name);
                } catch (Exception failure) {
                    throw new IllegalStateException("Cannot discard retired singleton metadata: " + name, failure);
                }
            }
        }
        throw new IllegalStateException("Added singleton factory was removed: " + name);
    }

    static Snapshot retire(Object factory, String name, Object raw) throws Exception {
        if (!(call(raw, "getAttribute", ATTRIBUTE) instanceof AddedSingletonRetirement marker)) return null;
        if (!(Reflect.readField(factory, "mergedBeanDefinitions") instanceof Map<?,?> cache))
            throw new IllegalStateException("Cannot inspect merged singleton definition: " + name);
        // Spring copies raw metadata under this monitor. A pending reader can hold either form.
        synchronized (cache) {
            if (call(factory, "getBeanDefinition", name) != raw)
                throw new IllegalStateException("Added singleton registration was replaced: " + name);
            Object merged = marker.matching(cache.get(name));
            Object rawSupplier = call(raw, "getInstanceSupplier");
            Object mergedSupplier = merged == null ? null : call(merged, "getInstanceSupplier");
            Snapshot snapshot = new Snapshot(marker, cache, raw, rawSupplier, merged, mergedSupplier);
            marker.retiredCache = new WeakReference<>(cache);
            call(raw, "setInstanceSupplier", marker);
            if (merged != null) {
                try {
                    call(merged, "setInstanceSupplier", marker);
                } catch (Exception failure) {
                    call(raw, "setInstanceSupplier", rawSupplier);
                    throw failure;
                }
            }
            return snapshot;
        }
    }

    private Object matching(Object definition) throws Exception {
        return definition != null && call(definition, "getAttribute", ATTRIBUTE) == this ? definition : null;
    }

    record Snapshot(AddedSingletonRetirement marker, Map<?,?> cache, Object raw, Object rawSupplier,
                    Object merged, Object mergedSupplier) {
        void restore(Object factory) throws Exception {
            synchronized (cache) {
                if (!Boolean.TRUE.equals(call(factory, "containsBeanDefinition", marker.name))
                        || call(factory, "getBeanDefinition", marker.name) != raw) return;
                restoreSupplier(raw, rawSupplier);
                restoreSupplier(merged, mergedSupplier);
                Object latest = marker.matching(cache.get(marker.name));
                if (latest != merged) restoreSupplier(latest, rawSupplier);
            }
        }

        private void restoreSupplier(Object definition, Object previous) throws Exception {
            if (definition != null && call(definition, "getInstanceSupplier") == marker)
                call(definition, "setInstanceSupplier", previous);
        }
    }
}
