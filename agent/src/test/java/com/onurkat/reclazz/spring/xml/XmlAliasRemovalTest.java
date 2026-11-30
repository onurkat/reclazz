/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.ui.RestartLedger;
import java.nio.file.Path;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Removing an alias, the way SAP Commerce projects override a platform bean: a project file
 * binds a platform name to its own bean, and removing that line gives the platform default back.
 */
class XmlAliasRemovalTest {
    @TempDir Path tmp;
    final XmlAliasDiagnosticsTest save = new XmlAliasDiagnosticsTest();
    @BeforeEach void setup() { save.tmp = tmp; save.reset(); }
    @AfterEach void cleanup() { save.close(); }

    public static class Value { }
    public static class Setter {
        private Value value;
        public Value getValue() { return value; }
        public void setValue(Value value) { this.value = value; }
    }
    static String bean(String name) { return "<bean id='" + name + "' class='" + Value.class.getName() + "'/>"; }
    static String consumer(String name, String ref) {
        return "<bean id='" + name + "' class='" + Setter.class.getName() + "'><property name='value' ref='" + ref + "'/></bean>";
    }

    @Test void removingAProjectOverrideGivesThePlatformDefaultBackLikeARestart() throws Exception {
        Path platform = save.write("platform-spring.xml", bean("defaultService") + save.alias("defaultService", "service")
                + consumer("facade", "service"));
        Path project = save.write("project-spring.xml", bean("projectService") + save.alias("projectService", "service"));
        var warm = save.context(platform, project);
        assertSame(warm.getBean("projectService"), warm.getBean("facade", Setter.class).getValue());
        Object facade = warm.getBean("facade");

        save.write("project-spring.xml", bean("projectService"));
        save.reload(project, warm);
        save.noAliasWarning();
        var cold = save.context(platform, project);
        for (var c : java.util.List.of(warm, cold)) {
            assertSame(c.getBean("defaultService"), c.getBean("service"));
            assertSame(c.getBean("defaultService"), c.getBean("facade", Setter.class).getValue());
        }
        assertSame(facade, warm.getBean("facade"), "the consumer is repaired, not replaced");
        assertTrue(RestartLedger.digest().stream().noneMatch(v -> v.contains("alias")), RestartLedger.digest().toString());
    }

    @Test void aPlatformDefaultInsideAJarIsSeenToo() throws Exception {
        Path jar = tmp.resolve("platform.jar");
        try (var out = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(jar))) {
            out.putNextEntry(new java.util.jar.JarEntry("platform-spring.xml"));
            out.write(("<beans xmlns='http://www.springframework.org/schema/beans'>" + bean("defaultService")
                    + save.alias("defaultService", "service") + "</beans>").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        var platform = new org.springframework.core.io.UrlResource("jar:" + jar.toUri() + "!/platform-spring.xml");
        Path project = save.write("project-spring.xml", bean("projectService") + save.alias("projectService", "service"));
        var warm = new org.springframework.context.support.GenericApplicationContext(); save.contexts.add(warm);
        var reader = new XmlAliasDiagnosticsTest.ObservedReader(warm); reader.setValidating(false);
        com.onurkat.reclazz.platform.SpringXmlAliases.observeReader(reader, getClass().getClassLoader());
        for (var resource : java.util.List.of(platform, new org.springframework.core.io.FileSystemResource(project))) {
            com.onurkat.reclazz.platform.SpringXmlAliases.begin(reader, resource);
            reader.loadBeanDefinitions(resource);
            com.onurkat.reclazz.platform.SpringXmlResources.record(reader, resource);
        }
        warm.refresh(); com.onurkat.reclazz.platform.ApplicationContextHolder.register(warm);
        assertSame(warm.getBean("projectService"), warm.getBean("service"));
        save.write("project-spring.xml", bean("projectService"));
        save.reload(project, warm);
        save.noAliasWarning();
        assertSame(warm.getBean("defaultService"), warm.getBean("service"), save.events.toString());
    }

    @Test void aSaveThroughASymlinkedExtensionFindsTheRecordedDeclarations() throws Exception {
        Path platform = save.write("platform-spring.xml", bean("defaultService") + save.alias("defaultService", "service"));
        Path real = save.write("real/project-spring.xml", bean("projectService") + save.alias("projectService", "service"));
        Path link = java.nio.file.Files.createSymbolicLink(tmp.resolve("custom"), real.getParent()).resolve("project-spring.xml");
        var warm = save.context(platform, real);
        save.write("real/project-spring.xml", bean("projectService"));
        save.reload(link, warm);
        save.noAliasWarning();
        assertSame(warm.getBean("defaultService"), warm.getBean("service"), save.events.toString());
    }

    @Test void aRemovedAliasThatSomethingStillNamesIsRefusedBecauseARestartWouldFail() throws Exception {
        Path beans = save.write("beans.xml", bean("a") + consumer("user", "chosen"));
        Path aliases = save.write("aliases.xml", save.alias("a", "chosen"));
        var warm = save.context(beans, aliases);
        save.write("aliases.xml", "");
        save.reload(aliases, warm);
        save.warned("chosen");
        assertSame(warm.getBean("a"), warm.getBean("chosen"), "nothing changed");
        assertThrows(Exception.class, () -> save.context(beans, aliases), "a cold start fails on the missing name");
    }

    @Test void ownersWhoseOtherFilesDifferKeepTheRestart() throws Exception {
        Path beans = save.write("beans.xml", bean("a") + bean("d"));
        Path fallback = save.write("fallback.xml", save.alias("d", "chosen"));
        Path shared = save.write("shared.xml", save.alias("a", "chosen"));
        // The owner without another declaration comes first: its plain removal must not decide for the other.
        var without = save.context(beans, shared);
        var withFallback = save.context(beans, fallback, shared);
        save.write("shared.xml", "");
        save.reload(shared, withFallback);
        save.warned("chosen");
        assertSame(withFallback.getBean("a"), withFallback.getBean("chosen"));
        assertSame(without.getBean("a"), without.getBean("chosen"), "neither owner changed");
    }

    @Test void anAliasThatResolvesThroughTheRemovedOneKeepsTheRestart() throws Exception {
        Path beans = save.write("beans.xml", bean("a") + save.alias("chosen", "other") + consumer("user", "other"));
        Path aliases = save.write("aliases.xml", save.alias("a", "chosen"));
        var warm = save.context(beans, aliases);
        save.write("aliases.xml", "");
        save.reload(aliases, warm);
        save.warned("chosen");
        assertSame(warm.getBean("a"), warm.getBean("other"));
        assertThrows(Exception.class, () -> save.context(beans, aliases), "a cold start cannot resolve 'other'");
    }

    @Test void otherFilesThatDisagreeKeepTheRestart() throws Exception {
        Path one = save.write("one.xml", bean("a") + save.alias("a", "chosen"));
        Path two = save.write("two.xml", bean("b") + save.alias("b", "chosen"));
        Path three = save.write("three.xml", bean("c") + save.alias("c", "chosen"));
        var warm = save.context(one, two, three);
        save.write("three.xml", bean("c"));
        save.reload(three, warm);
        save.warned("chosen");
        assertSame(warm.getBean("c"), warm.getBean("chosen"));
    }

    @Test void anotherFileWithTheSameTargetOnlyMovesOwnership() throws Exception {
        Path one = save.write("one.xml", bean("a") + save.alias("a", "chosen"));
        Path two = save.write("two.xml", save.alias("a", "chosen"));
        var warm = save.context(one, two);
        save.write("two.xml", "");
        save.reload(two, warm);
        save.noAliasWarning();
        assertSame(warm.getBean("a"), warm.getBean("chosen"));
        // The remaining declaration can then go too, as on a restart.
        save.write("one.xml", bean("a"));
        save.reload(one, warm);
        save.noAliasWarning();
        assertFalse(warm.containsBean("chosen"), save.events.toString());
    }
}
