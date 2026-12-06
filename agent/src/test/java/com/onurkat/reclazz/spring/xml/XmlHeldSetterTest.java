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

    public static class Injected {
        @javax.annotation.Resource(name = "counter") Object counter;
    }

    public static class Holder {
        final Service service;
        public Holder(Service service) { this.service = service; }
    }

    public static class Built {
        final String name;
        public Built(String name) { this.name = name; }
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
    /**
     * A constructor argument added in XML before the Java change that adds that constructor is
     * compiled: the recreation waits for the class instead of asking for a restart.
     */
    @Test void aConstructorArgumentForAConstructorNotCompiledYetWaitsForTheClass() throws Exception {
        String one = "<bean id='built' class='" + Built.class.getName() + "'><constructor-arg value='a'/></bean>";
        Path xml = save.write("built-spring.xml", one);
        var context = save.context(xml);
        context.getBean("built");
        var reloader = new SpringXmlReloader(platform(context));
        List<String> events = new ArrayList<>();
        StatusReporter.StatusListener listener = (level, message) -> events.add(level + ":" + message);
        StatusReporter.addListener(listener);
        try {
            RestartLedger.clear();
            com.onurkat.reclazz.util.RecentJavaSaves.record(source(Built.class));
            save.write("built-spring.xml", one.replace("</bean>", "<constructor-arg value='b'/></bean>"));
            reloader.reloadLoaded(xml);
            assertEquals(0, RestartLedger.size(), "a constructor on its way is not a restart: " + RestartLedger.digest());
            assertTrue(events.stream().anyMatch(e -> e.contains("built waits for Built")), events.toString());
            assertEquals("a", context.getBean("built", Built.class).name, "the old definition stays while it waits");

            // The class is reloaded without that constructor: now it is reported.
            events.clear();
            com.onurkat.reclazz.util.RecentJavaSaves.reloaded(Built.class.getName());
            reloader.classReady(Built.class.getName());
            assertTrue(RestartLedger.digest().stream().anyMatch(line -> line.contains("bean built: bean recreation failed")),
                    RestartLedger.digest().toString());
        } finally {
            StatusReporter.removeListener(listener);
        }
    }

    /**
     * A bean removed in XML while the Java change that drops its injection is not compiled yet:
     * the removal waits for that class instead of asking for a restart.
     */
    @Test void aRemovalStillInjectedIntoAClassNotCompiledYetWaitsForTheClass() throws Exception {
        save.annotationProcessing = true;
        String holder = "<bean id='injected' class='" + Injected.class.getName() + "'/>";
        String counter = "<bean id='counter' class='java.lang.StringBuilder'/>";
        Path xml = save.write("injected-spring.xml", holder + counter);
        var context = save.context(xml);
        context.getBean("injected");
        var reloader = new SpringXmlReloader(platform(context));
        List<String> events = new ArrayList<>();
        StatusReporter.StatusListener listener = (level, message) -> events.add(level + ":" + message);
        StatusReporter.addListener(listener);
        try {
            RestartLedger.clear();
            com.onurkat.reclazz.util.RecentJavaSaves.record(source(Injected.class));
            save.write("injected-spring.xml", holder);
            reloader.reloadLoaded(xml);
            assertEquals(0, RestartLedger.size(), "a removal waiting for its Java change is not a restart: " + RestartLedger.digest());
            assertTrue(events.stream().anyMatch(e -> e.contains("removing 'counter' waits for Injected")), events.toString());
            assertTrue(context.containsBeanDefinition("counter"), "kept while it waits");

            // The class is reloaded still injecting it: now it is reported.
            com.onurkat.reclazz.util.RecentJavaSaves.reloaded(Injected.class.getName());
            reloader.classReady(Injected.class.getName());
            assertTrue(RestartLedger.digest().stream().anyMatch(line -> line.contains("bean counter: bean removed from XML")),
                    RestartLedger.digest().toString());
        } finally {
            StatusReporter.removeListener(listener);
        }
    }

    /** A recreation refused before anything was created is reported, even with a Java save of the class on its way. */
    @Test void aRefusedRecreationIsReportedEvenWhileItsClassIsCompiling() throws Exception {
        String child = "<bean id='child' class='" + Holder.class.getName() + "'><constructor-arg ref='service'/></bean>";
        Path xml = save.write("refused-spring.xml", bean("<property name='name' value='a'/>") + child);
        var context = save.context(xml);
        context.getBean("service"); context.getBean("child");
        var reloader = new SpringXmlReloader(platform(context));
        RestartLedger.clear();
        com.onurkat.reclazz.util.RecentJavaSaves.record(source(Service.class));
        save.write("refused-spring.xml", bean("") + child);
        reloader.reloadLoaded(xml);
        assertTrue(RestartLedger.size() > 0, "a refusal is not a wait for a class");
    }

    /**
     * The XML saved before the Java change is saved at all: the restart is reported, and the file
     * is tried again when the class is reloaded later.
     */
    @Test void aConstructorArgumentSavedBeforeItsJavaIsTriedAgainWhenTheClassIsReloaded() throws Exception {
        String one = "<bean id='built' class='" + Built.class.getName() + "'><constructor-arg value='a'/></bean>";
        Path xml = save.write("later-spring.xml", one);
        var context = save.context(xml);
        context.getBean("built");
        var reloader = new SpringXmlReloader(platform(context));
        List<String> events = new ArrayList<>();
        StatusReporter.StatusListener listener = (level, message) -> events.add(level + ":" + message);
        StatusReporter.addListener(listener);
        try {
            RestartLedger.clear();
            save.write("later-spring.xml", one.replace("</bean>", "<constructor-arg value='b'/></bean>"));
            reloader.reloadLoaded(xml);
            assertTrue(RestartLedger.digest().stream().anyMatch(line -> line.contains("bean built: bean recreation failed")),
                    RestartLedger.digest().toString());
            events.clear();
            reloader.classReady(Built.class.getName());
            assertTrue(events.stream().anyMatch(e -> e.contains("later-spring.xml")), "tried again: " + events);
            events.clear();
            reloader.classReady(Built.class.getName());
            assertFalse(events.stream().anyMatch(e -> e.contains("later-spring.xml")), "only once per failure: " + events);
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
