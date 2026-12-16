/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.bootstrap;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Private to one bean factory and one of its two native frozen type-name caches. */
public final class SpringTypeNameCache extends ConcurrentHashMap<Class<?>, String[]> {
    private static final long serialVersionUID = 1L;
    private volatile long generation;

    public SpringTypeNameCache(int capacity) {
        super(capacity);
    }

    public static long generation(Map<?, ?> cache) {
        return cache instanceof SpringTypeNameCache guarded ? guarded.generation : 0L;
    }

    public static Object publish(Map<Class<?>, String[]> map, Class<?> type, String[] names, long observed) {
        // A replacement map owns its own put and clear semantics.
        if (!(map instanceof SpringTypeNameCache cache)) return map.put(type, names);
        synchronized (cache) {
            return cache.generation == observed ? cache.put(type, names) : null;
        }
    }

    @Override public synchronized void clear() {
        generation++;
        super.clear();
    }
}
