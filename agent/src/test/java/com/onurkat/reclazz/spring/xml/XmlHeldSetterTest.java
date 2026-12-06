/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.platform.PlatformContext;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A save that adds a setter in Java and its value in XML: the XML is usually handled before the
 * class is compiled. It waits for that class instead of asking for a restart, and is applied
 * again when the class is reloaded. A setter that still does not exist then is reported.
 */
class XmlHeldSetterTest {
    @TempDir Path tmp;
    final XmlAliasDiagnosticsTest save = new XmlAliasDiagnosticsTest();
    @BeforeEach void setup() { save.tmp = tmp; save.reset(); com.onurkat.reclazz.util.RecentJavaSaves.clear(); }
    @AfterEach void forgetSaves() { com.onurkat.reclazz.util.RecentJavaSaves.clear(); }
    @AfterEach void cleanup() { save.close(); }

    public static class Other {
        private String name;
        public void setName(String name) { this.name = name; }
    }
    public static class Service {
        private String name;
        public void setName(String name) { this.name = name; }
    }

    static String bean(String properties) {
        return "<bean id='service' class='" + Service.class.getName() + "'>" + properties + "</bean>";
    }

    @Test void aValueForAnUnknownSetterWithoutAJavaSaveIsReportedAtOnce() throws Exception {
        Path xml = save.write("service-spring.xml", bean("<property name='name' value='a'/>"));
        var context = save.context(xml);
        save.write("service-spring.xml", bean("<property name='name' value='a'/><property name='misspelt' value='x'/>"));
        save.reload(xml, context);
        assertTrue(RestartLedger.digest().stream().anyMatch(line -> line.contains("misspelt")), RestartLedger.digest().toString());
    }

    @Test void aValueForASetterNotCompiledYetWaitsForTheClass() throws Exception {
        Path xml = save.write("service-spring.xml", bean("<property name='name' value='a'/>"));
        var context = save.context(xml);
        var platform = (PlatformContext) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{PlatformContext.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getApplicationContext" -> context;
                    case "getPlatformId" -> PlatformContext.Platform.GENERIC;
                    default -> null;
                });
        var reloader = new SpringXmlReloader(platform);
        List<String> events = new ArrayList<>();
        StatusReporter.StatusListener listener = (level, message) -> events.add(level + ":" + message);
        StatusReporter.addListener(listener);
        try {
            RestartLedger.clear();
            // The Java save the watcher saw with this one.
            com.onurkat.reclazz.util.RecentJavaSaves.record(tmp.resolve("src/" + Service.class.getName().split("\\$")[0].replace('.', '/') + ".java"));
            save.write("service-spring.xml", bean("<property name='name' value='a'/><property name='greeting' value='hello'/>"));
            reloader.reloadLoaded(xml);
            assertEquals(0, RestartLedger.size(), "a setter on its way is not a restart: " + RestartLedger.digest());
            assertTrue(events.stream().anyMatch(e -> e.contains("service.greeting waits for Service")), events.toString());

            // The class is reloaded without that setter (a typo in the XML): now it is reported.
            events.clear();
            reloader.classReady(Service.class.getName());
            assertTrue(events.stream().anyMatch(e -> e.contains("service.greeting") && e.contains("no setter for property 'greeting'")),
                    events.toString());
        } finally {
            StatusReporter.removeListener(listener);
        }
    }
    static Path source(Class<?> type) {
        return Path.of("/p/src/" + type.getName().split("\\$")[0].replace('.', '/') + ".java");
    }

    PlatformContext platform(Object context) {
        return (PlatformContext) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{PlatformContext.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getApplicationContext" -> context;
                    case "getPlatformId" -> PlatformContext.Platform.GENERIC;
                    default -> null;
                });
    }

    @Test void aMisspeltPropertyAfterTheClassWasReloadedIsReportedAtOnce() throws Exception {
        Path xml = save.write("service-spring.xml", bean("<property name='name' value='a'/>"));
        var context = save.context(xml);
        com.onurkat.reclazz.util.RecentJavaSaves.record(source(Service.class));
        com.onurkat.reclazz.util.RecentJavaSaves.reloaded(Service.class.getName());
        save.write("service-spring.xml", bean("<property name='name' value='a'/><property name='greting' value='x'/>"));
        save.reload(xml, context);
        assertTrue(RestartLedger.digest().stream().anyMatch(line -> line.contains("greting")), RestartLedger.digest().toString());
    }

    @Test void oneArrivalRetriesTheFileWhileAnotherSetterStillWaits() throws Exception {
        String other = "<bean id='other' class='" + Other.class.getName() + "'><property name='name' value='o'/>%s</bean>";
        Path xml = save.write("service-spring.xml", bean("<property name='name' value='a'/>") + other.formatted(""));
        var context = save.context(xml);
        var reloader = new SpringXmlReloader(platform(context));
        List<String> events = new ArrayList<>();
        StatusReporter.StatusListener listener = (level, message) -> events.add(level + ":" + message);
        StatusReporter.addListener(listener);
        try {
            RestartLedger.clear();
            com.onurkat.reclazz.util.RecentJavaSaves.record(source(Service.class));
            save.write("service-spring.xml", bean("<property name='name' value='a'/><property name='greeting' value='g'/>")
                    + other.formatted("<property name='extra' value='e'/>"));
            reloader.reloadLoaded(xml);
            assertTrue(events.stream().anyMatch(e -> e.contains("service.greeting waits for")), events.toString());
            assertTrue(events.stream().anyMatch(e -> e.contains("other.extra waits for")), events.toString());
            events.clear();
            // Service arrives (without the setter): the file is retried at once, Other still waits.
            reloader.classReady(Service.class.getName());
            assertTrue(events.stream().anyMatch(e -> e.contains("service.greeting") && e.contains("no setter")), events.toString());
            assertTrue(events.stream().anyMatch(e -> e.contains("other.extra waits for")), events.toString());
        } finally {
            StatusReporter.removeListener(listener);
        }
    }
    @Test void aFileSavedBeforeItsJavaIsTriedAgainWhenTheClassIsReloadedLater() throws Exception {
        Path xml = save.write("service-spring.xml", bean("<property name='name' value='a'/>"));
        var context = save.context(xml);
        var reloader = new SpringXmlReloader(platform(context));
        List<String> events = new ArrayList<>();
        StatusReporter.StatusListener listener = (level, message) -> events.add(level + ":" + message);
        StatusReporter.addListener(listener);
        try {
            RestartLedger.clear();
            save.write("service-spring.xml", bean("<property name='name' value='a'/><property name='greeting' value='g'/>"));
            reloader.reloadLoaded(xml);
            assertTrue(RestartLedger.digest().stream().anyMatch(line -> line.contains("greeting")), "no Java save yet: reported now");
            events.clear();
            reloader.classReady(Service.class.getName());
            assertTrue(events.stream().anyMatch(e -> e.contains("service-spring.xml")), "the class arriving later retries the file: " + events);
            events.clear();
            reloader.classReady(Service.class.getName());
            assertTrue(events.isEmpty(), "only once per failure: " + events);
        } finally {
            StatusReporter.removeListener(listener);
        }
    }
}
