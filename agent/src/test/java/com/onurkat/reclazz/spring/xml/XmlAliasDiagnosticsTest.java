/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.platform.*;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.FileSystemResource;
import java.lang.reflect.Proxy;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class XmlAliasDiagnosticsTest {
    @TempDir Path tmp;
    final List<GenericApplicationContext> contexts = new ArrayList<>();
    boolean annotationProcessing;
    final List<String> events = new ArrayList<>();
    @BeforeEach void reset() { ApplicationContextHolder.clear(); RestartLedger.clear(); }
    @AfterEach void close() { contexts.forEach(GenericApplicationContext::close); ApplicationContextHolder.clear(); RestartLedger.clear(); }
    public static class Value {
        public String text;
        public void setText(String text) { this.text = text; }
        public void init() { }
    }
    static String bean(String name) { return "<bean id='" + name + "' class='" + Value.class.getName() + "'/>"; }
    static String alias(String target, String name) { return "<alias name='" + target + "' alias='" + name + "'/>"; }
    Path write(String name, String body) throws Exception {
        Path path = tmp.resolve(name); Files.createDirectories(path.getParent());
        Files.writeString(path, "<beans xmlns='http://www.springframework.org/schema/beans'>" + body + "</beans>");
        return path;
    }
    GenericApplicationContext context(Path... paths) throws Exception {
        return contextWithProfiles(new String[0], paths);
    }
    GenericApplicationContext contextWithProfiles(String[] profiles, Path... paths) throws Exception {
        var context = new GenericApplicationContext(); contexts.add(context);
        context.getEnvironment().setActiveProfiles(profiles);
        if (annotationProcessing) org.springframework.context.annotation.AnnotationConfigUtils.registerAnnotationConfigProcessors(context);
        var reader = new ObservedReader(context); reader.setValidating(false);
        // Unit seam for the same native registration events captured by the agent hooks.
        SpringXmlAliases.observeReader(reader, getClass().getClassLoader());
        for (Path path : paths) {
            var resource = new FileSystemResource(path);
            SpringXmlAliases.begin(reader, resource);
            reader.loadBeanDefinitions(resource);
            SpringXmlResources.record(reader, resource);
        }
        context.refresh(); ApplicationContextHolder.register(context); return context;
    }
    public static class ObservedReader extends XmlBeanDefinitionReader {
        ObservedReader(GenericApplicationContext context) { super(context); }
        @Override protected int doLoadBeanDefinitions(org.xml.sax.InputSource source,
                                                       org.springframework.core.io.Resource resource) {
            SpringXmlAliases.begin(this, resource);
            int count = super.doLoadBeanDefinitions(source, resource);
            SpringXmlResources.record(this, resource);
            return count;
        }
    }
    void reload(Path path, GenericApplicationContext primary) { RestartLedger.clear(); reloadKeepingLedger(path, primary); }

    /** A save in a session that already has restart notes from earlier saves. */
    void reloadKeepingLedger(Path path, GenericApplicationContext primary) {
        PlatformContext platform = (PlatformContext) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{PlatformContext.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getApplicationContext" -> primary;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        events.clear();
        StatusReporter.StatusListener listener = (level, message) -> events.add(level + ":" + message);
        StatusReporter.addListener(listener);
        try { new SpringXmlReloader(platform).reloadLoaded(path); }
        finally { StatusReporter.removeListener(listener); }
    }
    void warned(String name) {
        assertTrue(events.stream().anyMatch(v -> v.contains("alias") && v.contains(name) && v.contains("restart")), events.toString());
        assertTrue(RestartLedger.digest().stream().anyMatch(v -> v.contains("alias") && v.contains(name)), RestartLedger.digest().toString());
    }
    void noAliasWarning() { assertFalse(events.stream().anyMatch(v -> v.contains("alias") && v.contains("restart")), events.toString()); }

    public static class Setter {
        private Value value;
        public Value getValue() { return value; }
        public void setValue(Value value) { this.value = value; }
    }
    public static class Constructed {
        final Value value;
        public Constructed(Value value) { this.value = value; }
    }
    @Test void retargetRepairsNameBasedConsumersAndKeepsDirectReferences() throws Exception {
        String beans = bean("a") + bean("b")
                + "<bean id='setter' class='" + Setter.class.getName() + "'><property name='value' ref='chosen'/></bean>"
                + "<bean id='direct' class='" + Setter.class.getName() + "'><property name='value' ref='a'/></bean>"
                + "<bean id='ctor' class='" + Constructed.class.getName() + "'><constructor-arg ref='chosen'/></bean>";
        Path file = write("settings.xml", beans + alias("a", "chosen"));
        var c = context(file);
        var setter = c.getBean("setter", Setter.class);
        var direct = c.getBean("direct", Setter.class);
        Object a = c.getBean("chosen");
        Object b = c.getBean("b");
        assertSame(a, setter.getValue());
        assertSame(a, c.getBean("ctor", Constructed.class).value);
        write("settings.xml", beans + alias("b", "chosen"));
        reload(file, c);
        assertSame(b, c.getBean("chosen"), events.toString());
        assertSame(a, c.getBean("a"));
        assertSame(a, direct.getValue());
        assertSame(b, setter.getValue());
        assertSame(b, c.getBean("ctor", Constructed.class).value);
        noAliasWarning();
    }
    /**
     * A removal refused while another file still referred to the bean is taken back once a later
     * save of the file removes it: the Java or XML change that dropped the reference was part of
     * the same save and was applied after this file.
     */
    @Test void aRefusedRemovalIsNoLongerReportedOnceALaterSaveRemovesTheBean() throws Exception {
        Path defs = write("defs.xml", bean("kept") + bean("gone"));
        Path users = write("users.xml", "<bean id='user' class='" + Setter.class.getName() + "'><property name='value' ref='gone'/></bean>");
        var c = context(defs, users);
        c.getBean("user");
        write("defs.xml", bean("kept"));
        reload(defs, c);
        assertTrue(c.containsBeanDefinition("gone"), events.toString());
        assertTrue(RestartLedger.digest().stream().anyMatch(v -> v.contains("bean gone: bean removed from XML")), RestartLedger.digest().toString());
        write("users.xml", "<bean id='user' class='" + Setter.class.getName() + "'><property name='value' ref='kept'/></bean>");
        reloadKeepingLedger(users, c);
        reloadKeepingLedger(defs, c);
        assertFalse(c.containsBeanDefinition("gone"), events.toString());
        assertEquals(0, RestartLedger.size(), RestartLedger.digest().toString());
    }

    @Test void renamingAnUnusedAliasMatchesARestart() throws Exception {
        Path defs = write("defs.xml", bean("a")); Path file = write("aliases.xml", alias("a", "oldName"));
        var c = context(defs, file); Object held = c.getBean("oldName");
        write("aliases.xml", alias("a", "newName")); reload(file, c);
        assertSame(held, c.getBean("newName"));
        assertFalse(c.containsBean("oldName"), "a restart no longer knows the old name");
        assertFalse(context(defs, file).containsBean("oldName"));
        noAliasWarning(); assertTrue(RestartLedger.digest().stream().noneMatch(v -> v.contains("Name")), RestartLedger.digest().toString());
    }
    @Test void removalAloneWithNoDefinitionsInFileMatchesARestart() throws Exception {
        Path defs = write("defs.xml", bean("a")); Path file = write("aliases.xml", alias("a", "chosen"));
        var c = context(defs, file); write("aliases.xml", ""); reload(file, c);
        assertFalse(c.containsBean("chosen"), events.toString()); noAliasWarning();
    }
    @Test void unchangedExternalAliasDoesNotBelongToBeanResource() throws Exception {
        Path defs = write("defs.xml", bean("a")); Path file = write("aliases.xml", alias("a", "chosen"));
        var c = context(defs, file); reload(defs, c); noAliasWarning(); reload(file, c); noAliasWarning();
    }
    @Test void removedInlineAliasMatchesARestart() throws Exception {
        Path file = write("settings.xml", bean("a").replace("id='a'", "id='a' name='chosen'"));
        var c = context(file); write("settings.xml", bean("a")); reload(file, c);
        assertFalse(c.containsBean("chosen"), events.toString()); noAliasWarning();
    }
    @Test void newAliasResolvesTheBeanAddedByTheSameSave() throws Exception {
        Path file = write("settings.xml", bean("a")); var c = context(file);
        write("settings.xml", bean("a") + bean("b") + alias("b", "chosen")); reload(file, c);
        assertTrue(c.containsBean("b")); assertSame(c.getBean("b"), c.getBean("chosen")); noAliasWarning();
    }
    @Test void publishedAliasMatchesColdLookupAndSubsequentRemovalOrRetargetKeepsTheHeldBean() throws Exception {
        Path file = write("defs.xml", bean("a") + bean("b")); var warm = context(file);
        write("defs.xml", bean("a") + bean("b") + alias("a", "chosen")); reload(file, warm);
        Object held = warm.getBean("chosen"); assertSame(warm.getBean("a"), held); noAliasWarning();
        var cold = context(file); assertSame(cold.getBean("a"), cold.getBean("chosen"));
        cold.close();
        reload(file, warm); noAliasWarning();
        write("defs.xml", bean("a") + bean("b") + alias("b", "chosen")); reload(file, warm);
        assertSame(warm.getBean("b"), warm.getBean("chosen"), events.toString());
        assertSame(held, warm.getBean("a")); noAliasWarning();
        write("defs.xml", bean("a") + bean("b")); reload(file, warm);
        assertFalse(warm.containsBean("chosen"), events.toString()); noAliasWarning();
        assertFalse(context(file).containsBean("chosen"), "as after a restart");
    }

    @Test void collisionInSecondOwnerLeavesFirstUnboundAndCanBeRetried() throws Exception {
        Path file = write("defs.xml", bean("a")); var first = context(file); var second = context(file);
        second.getBeanFactory().registerSingleton("taken", new Object());
        write("defs.xml", bean("a") + alias("a", "free") + alias("a", "taken")); reload(file, first);
        assertFalse(first.containsBean("taken")); assertNotSame(second.getBean("a"), second.getBean("taken"));
        assertSame(first.getBean("a"), first.getBean("free")); assertSame(second.getBean("a"), second.getBean("free"));
        warned("taken"); assertEquals(Map.of("free", "a"), SpringXmlAliases.snapshot(first, file));
        second.getDefaultListableBeanFactory().destroySingleton("taken"); reload(file, first);
        assertSame(first.getBean("a"), first.getBean("taken")); assertSame(second.getBean("a"), second.getBean("taken"));
        noAliasWarning();
    }

    public static class Writer extends org.springframework.beans.factory.support.DefaultListableBeanFactory {
        @Override public void registerAlias(String target, String alias) {
            super.registerAlias(target, alias);
            if (alias.equals("raced")) registerBeanDefinition(alias,
                    new org.springframework.beans.factory.support.RootBeanDefinition(StringBuilder.class));
        }
    }

    @Test void completedCompetingRegistrationRollsBackOurBindingInEveryOwner() throws Exception {
        Path file = write("defs.xml", bean("a")); var first = context(file);
        var second = new GenericApplicationContext(new Writer()); contexts.add(second);
        var reader = new ObservedReader(second); reader.setValidating(false);
        SpringXmlAliases.observeReader(reader, getClass().getClassLoader());
        reader.loadBeanDefinitions(new FileSystemResource(file)); second.refresh(); ApplicationContextHolder.register(second);
        write("defs.xml", bean("a") + alias("a", "raced")); reload(file, first);
        assertFalse(first.containsBean("raced")); assertFalse(second.isAlias("raced"));
        assertTrue(second.containsBeanDefinition("raced")); assertInstanceOf(StringBuilder.class, second.getBean("raced"));
        warned("raced"); assertTrue(SpringXmlAliases.snapshot(first, file).isEmpty());
    }

    public static class Choice {
        @org.springframework.beans.factory.annotation.Value("#{beanFactory.containsBean(T(java.lang.Character).toString(120)) ? @x : @a}")
        Object value;
    }

    private GenericApplicationContext expressionContext(Path file) {
        var c = new GenericApplicationContext(); contexts.add(c);
        org.springframework.context.annotation.AnnotationConfigUtils.registerAnnotationConfigProcessors(c);
        c.registerBean("consumer", Choice.class);
        var reader = new ObservedReader(c); reader.setValidating(false);
        try { SpringXmlAliases.observeReader(reader, getClass().getClassLoader()); }
        catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
        reader.loadBeanDefinitions(new FileSystemResource(file)); c.refresh();
        ApplicationContextHolder.register(c); return c;
    }

    @Test void unrelatedStockExpressionsAllowPublishingATenantAlias() throws Exception {
        String[] expressions = {"#{T(de.hybris.platform.util.MediaUtil).getLocalStorageDataDir()}",
                "#{new java.io.File(systemProperties['java.io.tmpdir'])}",
                "#{'taskQueueSizeChart_'.concat(tenantService.currentTenantId)}",
                "https://localhost:#{@configurationService.configuration.getInt('port')}"};
        StringBuilder definitions = new StringBuilder(bean("target"));
        for (int i = 0; i < expressions.length; i++) {
            definitions.append("<bean id='stock").append(i).append("' lazy-init='true' class='")
                    .append(Value.class.getName()).append("'><property name='text'><value>")
                    .append(expressions[i]).append("</value></property></bean>");
        }
        Path file = write("defs.xml", definitions.toString());
        var warm = context(file);
        write("defs.xml", definitions + alias("target", "freshAlias"));
        reload(file, warm);
        assertTrue(warm.containsBean("freshAlias"), events.toString());
        assertSame(warm.getBean("target"), warm.getBean("freshAlias"));
        assertFalse(warm.getBeanFactory().containsSingleton("stock0"));
        noAliasWarning();
    }

    @Test void computedExpressionRetainsItsWarmChoiceAndReportsTheAliasWhileColdChoosesTheTarget() throws Exception {
        Path file = write("defs.xml", bean("a") + bean("b")); var warm = expressionContext(file);
        Choice consumer = warm.getBean(Choice.class); assertSame(warm.getBean("a"), consumer.value);
        write("defs.xml", bean("a") + bean("b") + alias("b", "x")); reload(file, warm);
        assertFalse(warm.containsBean("x")); warned("x");
        assertTrue(events.stream().anyMatch(e -> e.contains("expression on consumer")), events.toString());
        assertSame(warm.getBean("a"), consumer.value);
        var cold = expressionContext(file); assertSame(cold.getBean("b"), cold.getBean(Choice.class).value);
    }

    @Test void aliasInChildIsInvisibleToAnAncestorWithAComputedLookup() throws Exception {
        Path parentXml = write("parent.xml", bean("a") + bean("b"));
        var parent = expressionContext(parentXml);
        Path childXml = write("child.xml", bean("local"));
        var child = new GenericApplicationContext(parent); contexts.add(child);
        var reader = new ObservedReader(child); reader.setValidating(false);
        SpringXmlAliases.observeReader(reader, getClass().getClassLoader());
        reader.loadBeanDefinitions(new FileSystemResource(childXml)); child.refresh(); ApplicationContextHolder.register(child);
        write("child.xml", bean("local") + alias("local", "onlyInChild")); reload(childXml, child);
        assertSame(child.getBean("local"), child.getBean("onlyInChild")); noAliasWarning();
        assertFalse(parent.containsBean("onlyInChild")); assertSame(parent.getBean("a"), parent.getBean(Choice.class).value);
    }

    @Test void ordinaryPropertyStillAppliesAlongsideAliasWarning() throws Exception {
        Path file = write("settings.xml", bean("a") + alias("a", "chosen")); var c = context(file);
        Value held = c.getBean("a", Value.class);
        write("settings.xml", bean("a").replace("/>", "><property name='text' value='after'/></bean>")); reload(file, c);
        assertEquals("after", held.text); assertFalse(c.containsBean("chosen"), events.toString()); noAliasWarning();
    }
    @Test void sameBasenameAndSharedResourceKeepContextsIsolated() throws Exception {
        Path file = write("one/settings.xml", bean("a") + alias("a", "chosen"));
        Path other = write("two/settings.xml", bean("a") + alias("a", "chosen"));
        var first = context(file); var second = context(file); var third = context(other);
        Object unrelated = third.getBean("chosen");
        write("one/settings.xml", bean("a") + alias("a", "next")); reload(file, first);
        assertFalse(first.containsBean("chosen"), events.toString());
        assertFalse(second.containsBean("chosen"), "every owner of the shared file");
        assertSame(unrelated, third.getBean("chosen")); assertFalse(third.containsBean("next")); noAliasWarning();
        assertSame(first.getBean("a"), first.getBean("next")); assertSame(second.getBean("a"), second.getBean("next"));
        reload(other, third); noAliasWarning();
    }
    @Test void invalidCycleNeverChangesLiveAliasesOrBeans() throws Exception {
        Path file = write("settings.xml", bean("a") + alias("a", "chosen")); var c = context(file);
        Object held = c.getBean("a");
        write("settings.xml", bean("a") + alias("b", "chosen") + alias("chosen", "b")); reload(file, c);
        assertSame(held, c.getBean("chosen")); assertFalse(c.containsBean("b"));
        assertTrue(events.stream().anyMatch(v -> v.contains("Failed to parse")), events.toString());
    }
    @Test void richBeanAliasGuardStillRefusesRecreation() throws Exception {
        String definition = bean("a").replace("/>", " init-method='init'/>");
        Path file = write("settings.xml", definition + alias("a", "chosen")); var c = context(file); Object held = c.getBean("a");
        write("settings.xml", definition); reload(file, c);
        assertSame(held, c.getBean("a")); assertSame(held, c.getBean("chosen")); warned("chosen");
        assertTrue(events.stream().anyMatch(v -> v.contains("alias changes require restart")), events.toString());
    }
    @Test void activeProfilesDoNotProduceFalseRemovalWarnings() throws Exception {
        Path file = write("settings.xml", bean("a")
                + "<beans profile='selected'>" + alias("a", "chosen") + "</beans>"
                + "<beans profile='unused'>" + alias("a", "inactive") + "</beans>");
        var c = contextWithProfiles(new String[]{"selected"}, file);
        assertTrue(c.containsBean("chosen")); assertFalse(c.containsBean("inactive"));
        reload(file, c); noAliasWarning();
    }
    @Test void missingBaselineIsReportedAsUnverified() throws Exception {
        Path file = write("settings.xml", bean("a") + alias("a", "chosen"));
        var c = new GenericApplicationContext(); contexts.add(c);
        var reader = new XmlBeanDefinitionReader(c); reader.setValidating(false);
        reader.loadBeanDefinitions(new FileSystemResource(file));
        // Simulates resource observation without the earlier alias-event baseline.
        SpringXmlResources.record(reader, new FileSystemResource(file));
        c.refresh(); ApplicationContextHolder.register(c); reload(file, c);
        assertTrue(events.stream().anyMatch(v -> v.contains("alias ownership baseline unavailable")), events.toString());
        assertFalse(events.stream().anyMatch(v -> v.contains("alias declaration removed")), events.toString());
        assertSame(c.getBean("a"), c.getBean("chosen"));
    }
    @Test void importedAliasOwnershipIsSeparateFromImportingDocument() throws Exception {
        Path imported = write("nested/aliases.xml", alias("a", "chosen"));
        Path root = write("root.xml", bean("a") + "<import resource='nested/aliases.xml'/>");
        var c = context(root); reload(root, c); noAliasWarning();
        write("nested/aliases.xml", ""); reload(imported, c); noAliasWarning();
        assertFalse(c.containsBean("chosen"), events.toString());
        reload(root, c); noAliasWarning(); // The importer's own declaration set did not change.
    }
    @Test void unsuccessfulNativeParseDoesNotPublishPartialAliasBaseline() throws Exception {
        Path file = write("settings.xml", bean("a") + alias("a", "chosen")); var c = context(file);
        var reader = new ObservedReader(c); reader.setValidating(false);
        SpringXmlAliases.observeReader(reader, getClass().getClassLoader());
        write("settings.xml", alias("a", "partial") + alias("bad", "loop") + alias("loop", "bad"));
        assertThrows(org.springframework.beans.factory.BeanDefinitionStoreException.class,
                () -> reader.loadBeanDefinitions(new FileSystemResource(file)));
        assertEquals(Map.of("chosen", "a"), SpringXmlAliases.snapshot(c, file));
    }
}
