/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.util;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Class loaders of a web application that has been stopped or reloaded.
 *
 * A reloaded Tomcat context gets a new web application class loader. The old
 * loader's classes stay loaded until they are collected, so for a while the
 * same class name has two definitions. Only the one in the running loader is
 * real: the old one serves nothing and must not make a save ambiguous.
 *
 * A retired loader never starts again (Tomcat creates a new one), so a
 * retired answer is kept; a running answer is read again every time.
 */
public final class RetiredLoaders {

    private static final String WEBAPP_LOADER = "org.apache.catalina.loader.WebappClassLoaderBase";
    /** A loader that is new or still starting is not retired; only one that is going or gone. */
    private static final java.util.Set<String> GONE =
            java.util.Set.of("STOPPING_PREP", "STOPPING", "STOPPED", "DESTROYING", "DESTROYED", "FAILED");
    private static final Map<ClassLoader, Boolean> retired = Collections.synchronizedMap(new WeakHashMap<>());

    private RetiredLoaders() {}

    /** True only for a Tomcat web application loader that was stopped or destroyed. */
    public static boolean isRetired(ClassLoader loader) {
        if (loader == null || !isWebappLoader(loader.getClass())) return false;
        if (retired.containsKey(loader)) return true;
        try {
            Method state = loader.getClass().getMethod("getStateName");
            Object value = state.invoke(loader);
            if (value == null || !GONE.contains(value.toString())) return false;
            retired.put(loader, Boolean.TRUE);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unknown) {
            return false;
        }
    }

    static boolean isWebappLoader(Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if (WEBAPP_LOADER.equals(c.getName())) return true;
        }
        return false;
    }
}
