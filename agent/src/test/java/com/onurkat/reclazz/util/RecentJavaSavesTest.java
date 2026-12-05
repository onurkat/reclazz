/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.util;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Where a class output's sources are, for the layouts Reclazz watches. */
class RecentJavaSavesTest {
    @Test void sourceRootsFollowTheCommonLayouts() {
        assertTrue(RecentJavaSaves.sourceRoots(Path.of("/h/bin/custom/ext/classes")).contains(Path.of("/h/bin/custom/ext/src")));
        assertTrue(RecentJavaSaves.sourceRoots(Path.of("/h/bin/custom/ext/web/webroot/WEB-INF/classes")).contains(Path.of("/h/bin/custom/ext/web/src")));
        assertTrue(RecentJavaSaves.sourceRoots(Path.of("/p/app/target/classes")).contains(Path.of("/p/app/src/main/java")));
        assertTrue(RecentJavaSaves.sourceRoots(Path.of("/p/app/build/classes/java/main")).contains(Path.of("/p/app/src/main/java")));
    }

    @Test void aSaveOfTheTopLevelSourceCoversNestedClasses() {
        RecentJavaSaves.clear();
        try {
            assertFalse(RecentJavaSaves.savedRecently(Nested.class));
            RecentJavaSaves.record(Path.of("/p/src/" + RecentJavaSavesTest.class.getName().replace('.', '/') + ".java"));
            assertTrue(RecentJavaSaves.savedRecently(Nested.class));
        } finally { RecentJavaSaves.clear(); }
    }

    static class Nested { }
}
