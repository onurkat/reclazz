/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.util;

import org.apache.catalina.loader.ParallelWebappClassLoader;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RetiredLoadersTest {

    @Test
    void onlyAStoppedWebApplicationLoaderIsRetired() throws Exception {
        ParallelWebappClassLoader loader = new ParallelWebappClassLoader(getClass().getClassLoader());
        assertFalse(RetiredLoaders.isRetired(loader), "a loader that has not started yet is not retired");
        loader.stop();
        assertTrue(RetiredLoaders.isRetired(loader));
        assertFalse(RetiredLoaders.isRetired(getClass().getClassLoader()));
        assertFalse(RetiredLoaders.isRetired(null));
    }

    @Test
    void theOldDefinitionOfAReloadedApplicationDoesNotMakeANameAmbiguous() throws Exception {
        byte[] bytes;
        try (var in = getClass().getResourceAsStream("RetiredLoadersTest$Sample.class")) { bytes = in.readAllBytes(); }
        String name = Sample.class.getName();
        WebappLoader old = new WebappLoader();
        Class<?> stale = old.define(name, bytes);
        old.stop();
        Class<?> live = new PlainLoader().define(name, bytes);
        assertNotSame(stale, live);
        assertEquals(List.of(live), ClassLookup.running(List.of(stale, live)));
        assertEquals(List.of(), ClassLookup.running(List.of(stale)), "alone, a retired definition is not a target");
        assertSame(live, ClassLookup.loadedClasses(new Class<?>[]{stale, live}).reloadTarget(name));
    }

    public static final class Sample { }

    static final class WebappLoader extends ParallelWebappClassLoader {
        WebappLoader() { super(RetiredLoadersTest.class.getClassLoader()); }
        Class<?> define(String name, byte[] b) { return defineClass(name, b, 0, b.length); }
        /** Not started, so it cannot load on its own: resolve everything else through the test's loader. */
        @Override public Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            return RetiredLoadersTest.class.getClassLoader().loadClass(name);
        }
    }

    static final class PlainLoader extends ClassLoader {
        PlainLoader() { super(RetiredLoadersTest.class.getClassLoader()); }
        Class<?> define(String name, byte[] b) { return defineClass(name, b, 0, b.length); }
    }
}
