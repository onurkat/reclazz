/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.platform.*;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;
import de.hybris.platform.servicelayer.internal.service.AbstractService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.config.TypedStringValue;
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.FileSystemResource;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Property edits on services whose only initialization is a known idempotent SAP Commerce base class. */
class XmlKnownInitializerPropertyEditTest {
    @TempDir Path dir;
    final List<GenericApplicationContext> contexts = new ArrayList<>();
    final List<String> events = new ArrayList<>();

    public static class Tenant { }
    public static class Helper { }
    public static class CustomService extends AbstractService {
        static int constructed;
        public String greeting;
        public Helper helper;
        public CustomService() { constructed++; }
        public void setGreeting(String greeting) { this.greeting = greeting; }
        public void setHelper(Helper helper) { this.helper = helper; }
    }
    public static class OverridingService extends CustomService {
        public int calls;
        @Override public void afterPropertiesSet() throws Exception { super.afterPropertiesSet(); calls++; }
    }
    /** Not a subclass of the SAP Commerce base: its own InitializingBean contract. */
    public static class PlainInitializer implements InitializingBean {
        public String greeting; public int calls;
        public void setGreeting(String greeting) { this.greeting = greeting; }
        public void afterPropertiesSet() { calls++; }
    }

    @BeforeEach void reset() { ApplicationContextHolder.clear(); RestartLedger.clear(); CustomService.constructed = 0; }
    @AfterEach void close() { contexts.forEach(GenericApplicationContext::close); ApplicationContextHolder.clear(); RestartLedger.clear(); }

    Path xml(String service) throws Exception {
        return xml(service, "tenant");
    }
    Path xml(String service, String parentTenant) throws Exception {
        Path file = dir.resolve("custom-spring.xml");
        Files.writeString(file, "<beans xmlns='http://www.springframework.org/schema/beans'>"
                + "<bean id='tenant' class='" + Tenant.class.getName() + "'/>"
                + "<bean id='otherTenant' class='" + Tenant.class.getName() + "'/>"
                + "<bean id='helperA' class='" + Helper.class.getName() + "'/>"
                + "<bean id='helperB' class='" + Helper.class.getName() + "'/>"
                + "<bean id='abstractBusinessService' class='" + AbstractService.class.getName() + "' abstract='true'>"
                + "<property name='currentTenant' ref='" + parentTenant + "'/></bean>"
                + service + "</beans>");
        return file;
    }
    static String service(Class<?> type, String attributes, String greeting, String helper) {
        return "<bean id='customService' class='" + type.getName() + "' " + attributes + ">"
                + "<property name='greeting' value='" + greeting + "'/>"
                + (helper == null ? "" : "<property name='helper' ref='" + helper + "'/>") + "</bean>";
    }
    static final String PARENT = "parent='abstractBusinessService'";

    GenericApplicationContext load(Path file) {
        var context = new GenericApplicationContext(); contexts.add(context);
        var reader = new XmlBeanDefinitionReader(context); reader.setValidating(false);
        var resource = new FileSystemResource(file); reader.loadBeanDefinitions(resource); SpringXmlResources.record(reader, resource);
        context.refresh(); ApplicationContextHolder.register(context); return context;
    }
    void reload(Path file, GenericApplicationContext context) {
        PlatformContext platform = (PlatformContext) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{PlatformContext.class}, (p, m, a) -> m.getName().equals("getApplicationContext") ? context : null);
        events.clear(); RestartLedger.clear();
        StatusReporter.StatusListener listener = (level, message) -> events.add(level + ":" + message);
        StatusReporter.addListener(listener);
        try { new SpringXmlReloader(platform).reloadLoaded(file); } finally { StatusReporter.removeListener(listener); }
    }
    String definedGreeting(GenericApplicationContext context) {
        return ((TypedStringValue) context.getBeanFactory().getBeanDefinition("customService").getPropertyValues().get("greeting")).getValue();
    }
    void assertNoRestart() {
        assertFalse(events.stream().anyMatch(v -> v.contains("Restart required")), events.toString());
        assertEquals(List.of("Nothing from this session needs a restart."), RestartLedger.digest());
    }
    void assertRefusedAsInitializer() {
        assertTrue(events.stream().anyMatch(v -> v.contains("Restart required") && v.contains("customService")
                && v.contains("implements InitializingBean")), events.toString());
    }

    @Test void valueEditOnParentDeclaredAbstractServiceChildAppliesInPlace() throws Exception {
        Path file = xml(service(CustomService.class, PARENT, "before", "helperA"));
        var context = load(file); var service = context.getBean("customService", CustomService.class);
        Object tenant = context.getBean("tenant"); assertSame(tenant, service.getTenant());
        xml(service(CustomService.class, PARENT, "after", "helperA")); reload(file, context);
        assertSame(service, context.getBean("customService"), events.toString());
        assertEquals("after", service.greeting, events.toString());
        assertSame(tenant, service.getTenant());
        assertEquals(1, CustomService.constructed);
        assertEquals("after", definedGreeting(context));
        assertNoRestart();
    }
    @Test void editsOnChildWhoseParentLivesInAnotherLoadedFileApplyInPlace() throws Exception {
        Path platform = dir.resolve("platform-spring.xml");
        Files.writeString(platform, "<beans xmlns='http://www.springframework.org/schema/beans'>"
                + "<bean id='tenant' class='" + Tenant.class.getName() + "'/>"
                + "<bean id='helperA' class='" + Helper.class.getName() + "'/>"
                + "<bean id='helperB' class='" + Helper.class.getName() + "'/>"
                + "<bean id='abstractBusinessService' class='" + AbstractService.class.getName() + "' abstract='true'>"
                + "<property name='currentTenant' ref='tenant'/></bean></beans>");
        Path file = dir.resolve("custom-spring.xml");
        java.util.function.BiFunction<String, String, String> doc = (greeting, helper) ->
                "<beans xmlns='http://www.springframework.org/schema/beans'>" + service(CustomService.class, PARENT, greeting, helper) + "</beans>";
        Files.writeString(file, doc.apply("before", "helperA"));
        var context = new GenericApplicationContext(); contexts.add(context);
        var reader = new XmlBeanDefinitionReader(context); reader.setValidating(false);
        for (Path loaded : List.of(platform, file)) {
            var resource = new FileSystemResource(loaded); reader.loadBeanDefinitions(resource); SpringXmlResources.record(reader, resource);
        }
        context.refresh(); ApplicationContextHolder.register(context);
        var service = context.getBean("customService", CustomService.class);
        Object tenant = context.getBean("tenant"); assertSame(tenant, service.getTenant());
        Files.writeString(file, doc.apply("after", "helperA")); reload(file, context);
        assertSame(service, context.getBean("customService"), events.toString());
        assertEquals("after", service.greeting, events.toString());
        assertNoRestart();
        Files.writeString(file, doc.apply("after", "helperB")); reload(file, context);
        assertSame(context.getBean("helperB"), service.helper, events.toString());
        assertSame(tenant, service.getTenant());
        assertEquals(1, CustomService.constructed);
        assertNoRestart();
    }
    @Test void valueEditOnDirectAbstractServiceSubclassAppliesInPlace() throws Exception {
        Path file = xml(service(CustomService.class, "", "before", null));
        var context = load(file); var service = context.getBean("customService", CustomService.class);
        xml(service(CustomService.class, "", "after", null)); reload(file, context);
        assertSame(service, context.getBean("customService"), events.toString());
        assertEquals("after", service.greeting, events.toString());
        assertEquals(1, CustomService.constructed);
        assertNoRestart();
    }
    @Test void refEditOnParentDeclaredAbstractServiceChildInjectsNewBean() throws Exception {
        Path file = xml(service(CustomService.class, PARENT, "same", "helperA"));
        var context = load(file); var service = context.getBean("customService", CustomService.class);
        assertSame(context.getBean("helperA"), service.helper);
        xml(service(CustomService.class, PARENT, "same", "helperB")); reload(file, context);
        assertSame(service, context.getBean("customService"), events.toString());
        assertSame(context.getBean("helperB"), service.helper, events.toString());
        assertEquals(1, CustomService.constructed);
        assertNoRestart();
    }
    @Test void overriddenAfterPropertiesSetStaysRefusedByName() throws Exception {
        Path file = xml(service(OverridingService.class, PARENT, "before", null));
        var context = load(file); var service = context.getBean("customService", OverridingService.class);
        xml(service(OverridingService.class, PARENT, "after", null)); reload(file, context);
        assertSame(service, context.getBean("customService"));
        assertEquals("before", service.greeting); assertEquals(1, service.calls);
        assertEquals("before", definedGreeting(context));
        assertRefusedAsInitializer();
    }
    @Test void unrelatedInitializingBeanStaysRefusedByName() throws Exception {
        Path file = xml(service(PlainInitializer.class, "", "before", null));
        var context = load(file); var service = context.getBean("customService", PlainInitializer.class);
        xml(service(PlainInitializer.class, "", "after", null)); reload(file, context);
        assertSame(service, context.getBean("customService"));
        assertEquals("before", service.greeting); assertEquals(1, service.calls);
        assertEquals("before", definedGreeting(context));
        assertRefusedAsInitializer();
    }
    @Test void editOnTheAbstractParentStillNeedsRestart() throws Exception {
        Path file = xml(service(CustomService.class, PARENT, "same", null));
        var context = load(file); var service = context.getBean("customService", CustomService.class);
        Object tenant = context.getBean("tenant");
        xml(service(CustomService.class, PARENT, "same", null), "otherTenant"); reload(file, context);
        assertSame(service, context.getBean("customService"));
        assertSame(tenant, service.getTenant());
        assertTrue(events.stream().anyMatch(v -> v.contains("Restart required") && v.contains("abstractBusinessService")), events.toString());
    }
}
