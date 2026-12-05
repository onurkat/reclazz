/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Adding the line SAP Commerce projects use to replace a platform bean: the platform binds a
 * name to its default, and the project file, read later, binds the same name to its own bean.
 * After the save the running context must look like a restart would.
 */
class XmlAliasOverrideTest {
    @TempDir Path tmp;
    final XmlAliasDiagnosticsTest save = new XmlAliasDiagnosticsTest();
    @BeforeEach void setup() { save.tmp = tmp; save.reset(); }
    @AfterEach void cleanup() { save.close(); }

    public static class Value { }
    public static class Service {
        private Value value;
        public Value getValue() { return value; }
        public void setValue(Value value) { this.value = value; }
    }
    public static class ProjectService extends Service { }
    public static class Setter {
        private Service service;
        public Service getService() { return service; }
        public void setService(Service service) { this.service = service; }
    }
    public static class MapConsumer {
        private Map<String, Service> services = Map.of();
        public Map<String, Service> getServices() { return services; }
        public void setServices(Map<String, Service> services) { this.services = services; }
    }
    public static class ListConsumer {
        private List<Service> services = List.of();
        public List<Service> getServices() { return services; }
        public void setServices(List<Service> services) { this.services = services; }
    }

    /** Adds its own entry after injection, so its map no longer matches the definition. */
    public static class GrowingMapConsumer extends MapConsumer implements org.springframework.beans.factory.InitializingBean {
        @Override public void afterPropertiesSet() {
            var grown = new java.util.LinkedHashMap<>(getServices());
            grown.put("extra", new Service());
            setServices(grown);
        }
    }

    static String bean(String name, Class<?> type) { return "<bean id='" + name + "' class='" + type.getName() + "'/>"; }

    final String platformDefault = "<bean id='value' class='" + Value.class.getName() + "'/>"
            + "<bean id='defaultService' class='" + Service.class.getName() + "'><property name='value' ref='value'/></bean>"
            + "<alias name='defaultService' alias='service'/>";
    final String setterConsumer = "<bean id='facade' class='" + Setter.class.getName() + "'><property name='service' ref='service'/></bean>";
    final String mapConsumer = "<bean id='byKey' class='" + MapConsumer.class.getName() + "'><property name='services'><map>"
            + "<entry key='main' value-ref='service'/><entry key='other' value-ref='defaultService'/></map></property></bean>";
    final String listConsumer = "<bean id='inOrder' class='" + ListConsumer.class.getName() + "'><property name='services'><list>"
            + "<ref bean='defaultService'/><ref bean='service'/></list></property></bean>";
    final String projectBean = "<bean id='projectService' class='" + ProjectService.class.getName() + "' parent='defaultService'/>";
    final String override = "<alias name='projectService' alias='service'/>";

    void noRestart() {
        assertTrue(save.events.stream().noneMatch(e -> e.contains("Restart required") || e.contains("require restart")), save.events.toString());
    }

    @Test void aLaterFileOverridingThePlatformAliasRetargetsItAndItsConsumersLikeARestart() throws Exception {
        Path platform = save.write("platform-spring.xml", platformDefault + setterConsumer);
        Path project = save.write("project-spring.xml", projectBean);
        var warm = save.context(platform, project);
        Object facade = warm.getBean("facade");
        assertSame(warm.getBean("defaultService"), warm.getBean("facade", Setter.class).getService());

        save.write("project-spring.xml", projectBean + override);
        save.reload(project, warm);

        noRestart();
        var cold = save.context(platform, project);
        for (var c : List.of(warm, cold)) {
            assertSame(c.getBean("projectService"), c.getBean("service"));
            assertSame(c.getBean("projectService"), c.getBean("facade", Setter.class).getService());
        }
        assertSame(facade, warm.getBean("facade"), "the consumer is repaired, not replaced");
    }

    @Test void theWholeProjectPatternInOneSaveANewBeanExtendingThePlatformOneAndTheAlias() throws Exception {
        Path platform = save.write("platform-spring.xml", platformDefault + setterConsumer);
        Path project = save.write("project-spring.xml", bean("unrelated", Value.class));
        var warm = save.context(platform, project);

        save.write("project-spring.xml", bean("unrelated", Value.class) + projectBean + override);
        save.reload(project, warm);

        noRestart();
        var cold = save.context(platform, project);
        for (var c : List.of(warm, cold)) {
            assertSame(c.getBean("projectService"), c.getBean("facade", Setter.class).getService());
            assertSame(c.getBean("value"), c.getBean("projectService", Service.class).getValue(), "inherits the platform property");
        }
    }

    @Test void aFileReadBeforeThePlatformChangesNothingJustAsARestartWould() throws Exception {
        Path project = save.write("project-spring.xml", projectBean);
        Path platform = save.write("platform-spring.xml", platformDefault + setterConsumer);
        // Read order: project first, so the platform's later alias line keeps the name.
        var warm = save.context(project, platform);
        save.write("project-spring.xml", projectBean + override);
        save.reload(project, warm);

        noRestart();
        var cold = save.context(project, platform);
        for (var c : List.of(warm, cold)) {
            assertSame(c.getBean("defaultService"), c.getBean("service"));
            assertSame(c.getBean("defaultService"), c.getBean("facade", Setter.class).getService());
        }
    }

    @Test void aMapEntryNamingTheAliasFollowsTheOverride() throws Exception {
        Path platform = save.write("platform-spring.xml", platformDefault + mapConsumer);
        Path project = save.write("project-spring.xml", projectBean);
        var warm = save.context(platform, project);
        Object byKey = warm.getBean("byKey");

        save.write("project-spring.xml", projectBean + override);
        save.reload(project, warm);

        noRestart();
        var cold = save.context(platform, project);
        for (var c : List.of(warm, cold)) {
            var services = c.getBean("byKey", MapConsumer.class).getServices();
            assertEquals(List.of("main", "other"), List.copyOf(services.keySet()));
            assertSame(c.getBean("projectService"), services.get("main"));
            assertSame(c.getBean("defaultService"), services.get("other"), "an entry naming the bean itself keeps it");
        }
        assertSame(byKey, warm.getBean("byKey"), "the consumer is repaired, not replaced");
    }

    @Test void aListElementNamingTheAliasFollowsTheOverride() throws Exception {
        Path platform = save.write("platform-spring.xml", platformDefault + listConsumer);
        Path project = save.write("project-spring.xml", projectBean);
        var warm = save.context(platform, project);

        save.write("project-spring.xml", projectBean + override);
        save.reload(project, warm);

        noRestart();
        var cold = save.context(platform, project);
        for (var c : List.of(warm, cold)) {
            var services = c.getBean("inOrder", ListConsumer.class).getServices();
            assertEquals(2, services.size());
            assertSame(c.getBean("defaultService"), services.get(0));
            assertSame(c.getBean("projectService"), services.get(1));
        }
    }

    @Test void aMapTheConsumerChangedAfterInjectionKeepsTheRestart() throws Exception {
        Path platform = save.write("platform-spring.xml", platformDefault + mapConsumer.replace(MapConsumer.class.getName(),
                GrowingMapConsumer.class.getName()));
        Path project = save.write("project-spring.xml", projectBean);
        var warm = save.context(platform, project);

        save.write("project-spring.xml", projectBean + override);
        save.reload(project, warm);

        save.warned("service");
        assertSame(warm.getBean("defaultService"), warm.getBean("service"), "nothing changed");
        assertSame(warm.getBean("defaultService"), warm.getBean("byKey", MapConsumer.class).getServices().get("main"));
    }

    @Test void aFileReadTwiceHasNoKnownOrderAndKeepsTheRestart() throws Exception {
        Path project = save.write("project-spring.xml", projectBean);
        Path platform = save.write("platform-spring.xml", platformDefault + setterConsumer);
        var warm = save.context(project, platform, project);

        save.write("project-spring.xml", projectBean + override);
        save.reload(project, warm);

        save.warned("service");
        assertSame(warm.getBean("defaultService"), warm.getBean("service"), "nothing changed");
    }

    @Test void declaringTheSameTargetAgainOnlyRecordsIt() throws Exception {
        Path platform = save.write("platform-spring.xml", platformDefault + setterConsumer);
        Path project = save.write("project-spring.xml", bean("unrelated", Value.class));
        var warm = save.context(platform, project);
        Object facade = warm.getBean("facade");

        save.write("project-spring.xml", bean("unrelated", Value.class) + "<alias name='defaultService' alias='service'/>");
        save.reload(project, warm);

        noRestart();
        assertTrue(save.events.stream().anyMatch(e -> e.contains("already binds it the same way")), save.events.toString());
        assertSame(facade, warm.getBean("facade"));
        assertSame(warm.getBean("defaultService"), warm.getBean("service"));
    }
}
