/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.hybris.codegen;

import com.onurkat.reclazz.hybris.codegen.CodegenReloader.Kind;
import com.onurkat.reclazz.platform.codegen.GeneratedBuildTransaction.Result;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.zip.ZipOutputStream;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class DtoFastBuildTest {
    @TempDir Path temp;
    private Path platform;
    private Path beans;
    private Path items;
    private final DtoFastBuild build = new DtoFastBuild();
    private int fullBuilds;
    private final Properties compiler = new Properties();
    private final Properties extensions = new Properties();

    @BeforeEach void setUpPlatform() throws Exception {
        platform = temp.toRealPath();
        for (String directory : List.of("resources", "bootstrap/bin", "bootstrap/gensrc",
                "bootstrap/modelclasses", "lib", "fixture/sources", "fixture/classes", "ext/resources")) {
            Files.createDirectories(platform.resolve(directory));
        }
        beans = Files.writeString(platform.resolve("ext/resources/demo-beans.xml"), "<beans/>");
        items = Files.writeString(platform.resolve("ext/resources/demo-items.xml"), "<items/>");
        try (var archive = new ZipOutputStream(Files.newOutputStream(platform.resolve("bootstrap/bin/models.jar")))) {
            archive.finish();
        }
        for (String key : List.of("build.debug", "build.nowarn", "build.deprecation", "build.verbose",
                "build.source", "build.target", "build.encoding", "build.parameter-metadata", "standalone.jdkmodulesexports")) {
            compiler.setProperty(key, "fixture");
        }
        compiler.setProperty("build.compiler", "modern");
        compiler.setProperty("reclazz.compiler.entries", "");
        compiler.setProperty("HYBRIS_CONFIG_DIR", platform.resolve("config").toString());
        compiler.setProperty("HYBRIS_TEMP_DIR", platform.toString());
        compiler.setProperty("bundled.tomcat.home", platform.toString());
        try (var out = Files.newOutputStream(platform.resolve("resources/advanced.properties"))) { compiler.store(out, null); }
        extensions.setProperty("demo", platform.resolve("ext").toString());
        try (var out = Files.newOutputStream(platform.resolve("fixture/extensions.properties"))) { extensions.store(out, null); }

        // Supply native target outputs; admission, baseline checks, and publication use the real implementations.
        Files.writeString(platform.resolve("setantenv.sh"), """
                ant() {
                    local work="${2%/*}"
                    case "$3" in
                        reclazz-settings) echo capture >> captures && cp resources/advanced.properties "$work/compiler.properties" ;;
                        generate) if [ -f "$work/verify-seed" ]; then cp fixture/seed-inputs.properties "$work/" || return 1; fi
                                  cp fixture/extensions.properties "$work/" && cp -R fixture/sources "$work/" ;;
                        compile-selected) cp -R fixture/classes "$work/" ;;
                        *) return 1 ;;
                    esac
                }
                """);
        Files.writeString(platform.resolve("setantenv.bat"), "@exit /b 0\r\n");
        Files.writeString(platform.resolve("ant.cmd"), """
                @echo off
                if "%3"=="reclazz-settings" echo capture>>captures
                if "%3"=="reclazz-settings" copy /y resources\\advanced.properties "%~dp2compiler.properties" >nul
                if "%3"=="generate" (
                  if exist "%~dp2verify-seed" copy /y fixture\\seed-inputs.properties "%~dp2seed-inputs.properties" >nul || exit /b 1
                  copy /y fixture\\extensions.properties "%~dp2extensions.properties" >nul || exit /b 1
                  xcopy fixture\\sources "%~dp2sources\\" /E /I /Y >nul
                )
                if "%3"=="compile-selected" xcopy fixture\\classes "%~dp2classes\\" /E /I /Y >nul
                exit /b 0
                """);
    }

    private Result save(Path file, Set<Kind> kinds) throws Exception {
        return build.build(platform, file, kinds, () -> { fullBuilds++; return true; });
    }

    private void assertNextBeansSaveIsFast() throws Exception {
        String source = "public class NewDto { public String getSample() { return \"live\"; } }";
        Path dto = Files.writeString(platform.resolve("fixture/sources/NewDto.java"), source);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-d", platform.resolve("fixture/classes").toString(), dto.toString()));
        Files.writeString(beans, "<beans><bean class=\"NewDto\"/></beans>");
        int previous = fullBuilds;
        var result = save(beans, Set.of(Kind.BEANS));
        assertNull(result.fullReason(), result.fullReason());
        assertEquals(1, result.fastClasses());
        assertEquals(previous, fullBuilds);
        assertArrayEquals(Files.readAllBytes(platform.resolve("fixture/classes/NewDto.class")),
                Files.readAllBytes(platform.resolve("bootstrap/modelclasses/NewDto.class")));
    }

    private static final String DROPPED = "private String dropped; public String getDropped(){return dropped;}"
            + "public void setDropped(String value){this.dropped=value;}";
    private static final String EXTRA = "private int extra; public int getExtra(){return extra;}"
            + "public void setExtra(int value){this.extra=value;}";

    private Result changeShape(String members) throws Exception {
        return changeShape("implements java.io.Serializable", members);
    }

    private Result changeShape(String parents, String members) throws Exception {
        Path source = Files.writeString(platform.resolve("fixture/sources/Shape.java"),
                "public class Shape " + parents + " {" + members + "}");
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-d", platform.resolve("fixture/classes").toString(), source.toString()));
        Files.writeString(beans, "<beans><!-- " + members.hashCode() + " --></beans>");
        return save(beans, Set.of(Kind.BEANS));
    }

    private void seedShape(String members) throws Exception {
        assertTrue(save(beans, Set.of(Kind.BEANS)).success());
        assertNull(changeShape(members).fullReason());
    }

    @Test void isolatedPropertyRemovalAndMixedAdditionStayFastAndCanBeRestored() throws Exception {
        seedShape(DROPPED);
        var removed = changeShape("");
        assertNull(removed.fullReason());
        assertTrue(removed.removedProperties().contains("Shape.getDropped()Ljava/lang/String;"));
        assertNull(changeShape(DROPPED).fullReason());
        var mixed = changeShape(EXTRA);
        assertNull(mixed.fullReason());
        assertTrue(mixed.removedProperties().contains("Shape.setDropped(Ljava/lang/String;)V"));
        assertTrue(mixed.removedTypes().isEmpty());
        assertEquals(1, fullBuilds);
    }

    @Test void unchangedGeneratedConsumerOfRemovedAccessorForcesNativeCompile() throws Exception {
        Files.writeString(platform.resolve("bootstrap/gensrc/Unchanged.java"), "class Unchanged { /* getDropped */ }");
        seedShape(DROPPED);
        Result result = changeShape("");
        assertEquals("unchanged generated consumer may use a removed DTO property", result.fullReason());
        assertFalse(result.removedProperties().isEmpty());
    }

    @Test void ordinarySourceConsumerOfRemovedAccessorForcesNativeCompile() throws Exception {
        Path dir = Files.createDirectories(platform.resolve("ext/src"));
        Files.writeString(dir.resolve("Other.java"), "class Other { /* getDropped */ }");
        seedShape(DROPPED);
        assertEquals("ordinary consumer may require recompilation", changeShape("").fullReason());
    }

    @Test void disappearingGeneratedSourceRequiresNativeBuildAndNamesTheType() throws Exception {
        seedShape(DROPPED);
        Files.delete(platform.resolve("fixture/sources/Shape.java"));
        Files.writeString(beans, "<beans/>");
        Result result = save(beans, Set.of(Kind.BEANS));
        assertNotNull(result.fullReason());
        assertEquals(List.of("Shape"), result.removedTypes());
        assertTrue(result.removedProperties().isEmpty());
    }

    @Test void survivingOverloadCannotBeHiddenAsAWholeProperty() throws Exception {
        String overload = "public String getDropped(int index){return null;}";
        seedShape(DROPPED + overload);
        assertEquals("existing generated declaration or constant changed", changeShape(overload).fullReason());
    }

    @Test void aPropertyRetypeUsesNativeCompilation() throws Exception {
        seedShape(DROPPED);
        assertNotNull(changeShape(DROPPED.replace("String", "Integer")).fullReason());
    }

    @Test void aChangedSurvivingConstantBlocksFastRemoval() throws Exception {
        seedShape(DROPPED + "public static final int LIMIT=1;");
        assertNotNull(changeShape("public static final int LIMIT=2;").fullReason());
    }

    @Test void aChangedSurvivingAnnotationBlocksFastRemoval() throws Exception {
        seedShape(DROPPED + "@Deprecated public int value(){return 1;}");
        assertNotNull(changeShape("public int value(){return 1;}").fullReason());
    }

    @Test void anInheritedGetterIsNotAProvenPropertyRemoval() throws Exception {
        String parents = "extends java.util.Date";
        assertTrue(save(beans, Set.of(Kind.BEANS)).success());
        assertNull(changeShape(parents, "private long time; public long getTime(){return time;}"
                + "public void setTime(long value){time=value;}").fullReason());
        assertNotNull(changeShape(parents, "").fullReason());
    }

    // The fake native generator emits the same manifest as NativeBeanStaging.
    private void snapshotNativeInputs() throws Exception {
        var snapshot = NativeBuildInputs.capture(platform, compiler, extensions).fingerprint();
        try (var out = Files.newOutputStream(platform.resolve("fixture/seed-inputs.properties"))) { snapshot.store(out, null); }
    }

    @Test void admittedItemsSeedTheNextBeansSave() throws Exception {
        assertTrue(save(beans, Set.of(Kind.BEANS)).success());
        Files.writeString(items, "<items><!-- attribute --></items>");
        var item = save(items, Set.of(Kind.ITEMS));
        assertEquals("item generation may change ordinary extension output", item.fullReason());
        assertEquals(1, Files.readAllLines(platform.resolve("captures")).size());
        snapshotNativeInputs();
        build.itemsAdmitted(platform, () -> true).get(10, java.util.concurrent.TimeUnit.SECONDS);
        assertNextBeansSaveIsFast();
        assertEquals(2, fullBuilds);
    }

    @Test void beansArrivalDuringSeedFallsBackToFullBuild() throws Exception {
        assertTrue(save(items, Set.of(Kind.ITEMS)).success());
        snapshotNativeInputs();
        var started = new java.util.concurrent.CountDownLatch(1);
        var edited = new java.util.concurrent.CountDownLatch(1);
        var seed = build.itemsAdmitted(platform, () -> {
            started.countDown();
            try { return !edited.await(5, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
        });
        try {
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(seed.isDone());
            Files.writeString(beans, "<beans><!-- early --></beans>");
        } finally { edited.countDown(); }
        seed.get(5, java.util.concurrent.TimeUnit.SECONDS);
        var next = save(beans, Set.of(Kind.BEANS));
        assertTrue(next.fullReason().contains("another edit arrived"), next.fullReason());
        assertEquals(2, fullBuilds);
        assertNextBeansSaveIsFast();
    }

    @Test void changedNativeInputDuringSeedDiscardsBaselineWithoutAWatcherEvent() throws Exception {
        assertTrue(save(items, Set.of(Kind.ITEMS)).success());
        var input = Files.writeString(platform.resolve("ext/project.properties"), "version=1");
        snapshotNativeInputs();
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        build.itemsAdmitted(platform, () -> {
            if (checks.incrementAndGet() == 2) {
                try { Files.writeString(input, "version=2"); }
                catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
            }
            return true;
        }).get(10, java.util.concurrent.TimeUnit.SECONDS);
        var next = save(beans, Set.of(Kind.BEANS));
        assertTrue(next.fullReason().contains("native inputs changed"), next.fullReason());
        assertEquals(2, fullBuilds);
    }

    @Test void mixedBuildSeedsAfterAnItemsOnlyBuild() throws Exception {
        assertTrue(save(items, Set.of(Kind.ITEMS)).success());
        assertFalse(Files.exists(platform.resolve("captures")));
        var mixed = save(items, Set.of(Kind.ITEMS, Kind.BEANS));
        assertEquals("the previous items-only build cleared the DTO baseline", mixed.fullReason());
        assertEquals(2, fullBuilds);
        assertEquals(1, Files.readAllLines(platform.resolve("captures")).size());
        assertNextBeansSaveIsFast();
    }

    /**
     * A DTO class removed from beans.xml takes the full native build, which leaves its generated
     * class in place: it is reported for a clean build and restart, not left loaded without a word.
     */
    @Test void aDtoClassTheNewGenerationNoLongerProducesIsReportedWhileItsClassStays() throws Exception {
        Path bootstrap = platform.resolve("bootstrap");
        Files.createDirectories(bootstrap.resolve("modelclasses/com/example/data"));
        Files.write(bootstrap.resolve("modelclasses/com/example/data/RemovedData.class"), new byte[]{1});
        Set<Path> before = Set.of(Path.of("com/example/data/RemovedData.java"), Path.of("com/example/data/KeptData.java"),
                Path.of("com/example/data/AlreadyCleanedData.java"));
        Set<Path> after = Set.of(Path.of("com/example/data/KeptData.java"));
        assertEquals(List.of("com.example.data.RemovedData"), DtoFastBuild.staleTypes(bootstrap, before, after));
        assertEquals(List.of(), DtoFastBuild.staleTypes(bootstrap, after, after));
    }
}
