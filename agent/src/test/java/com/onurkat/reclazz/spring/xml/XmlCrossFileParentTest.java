/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import java.nio.file.Path;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * SAP Commerce project beans usually extend a platform bean declared in another file
 * ({@code parent="defaultService"}). The saved file alone cannot resolve that parent, so the
 * checks must merge it with the live definition instead of asking for a restart.
 */
class XmlCrossFileParentTest {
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
    public static class ProjectService extends Service {
        private String marker;
        public String getMarker() { return marker; }
        public void setMarker(String marker) { this.marker = marker; }
    }

    static final String PLATFORM = "<bean id='value' class='" + Value.class.getName() + "'/>"
            + "<bean id='defaultService' class='" + Service.class.getName() + "'><property name='value' ref='value'/></bean>";

    void noRestart() {
        assertTrue(save.events.stream().noneMatch(e -> e.contains("Restart required") || e.contains("require restart")), save.events.toString());
    }

    @Test void aNewBeanWhoseParentIsInAnotherFileIsAddedLive() throws Exception {
        Path platform = save.write("platform-spring.xml", PLATFORM);
        Path project = save.write("project-spring.xml", "<bean id='other' class='" + Value.class.getName() + "'/>");
        var warm = save.context(platform, project);

        save.write("project-spring.xml", "<bean id='other' class='" + Value.class.getName() + "'/>"
                + "<bean id='projectService' class='" + ProjectService.class.getName() + "' parent='defaultService'>"
                + "<property name='marker' value='v1'/></bean>");
        save.reload(project, warm);

        noRestart();
        var added = warm.getBean("projectService", ProjectService.class);
        assertSame(warm.getBean("value"), added.getValue(), "the parent's property is inherited");
        assertEquals("v1", added.getMarker());
    }

    @Test void aBeanWithAParentInAnotherFileDoesNotBlockRemovingAnUnrelatedBean() throws Exception {
        Path platform = save.write("platform-spring.xml", PLATFORM);
        String child = "<bean id='child' parent='defaultService'/>";
        Path project = save.write("project-spring.xml", child
                + "<bean id='unused' class='" + Value.class.getName() + "' lazy-init='true'/>");
        var warm = save.context(platform, project);

        save.write("project-spring.xml", child);
        save.reload(project, warm);

        noRestart();
        assertFalse(warm.containsBeanDefinition("unused"));
        assertSame(warm.getBean("value"), warm.getBean("child", Service.class).getValue());
    }
}
