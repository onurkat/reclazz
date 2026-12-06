/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.ui.RestartLedger;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.support.GenericApplicationContext;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A property edited on a bean others extend with parent=: each child that takes the property
 * from it gets the new value, as a restart would merge it; children whose creation depends on
 * the value keep the restart.
 */
class XmlInheritedUpdatesTest {
    @TempDir Path tmp;
    final XmlAliasDiagnosticsTest save = new XmlAliasDiagnosticsTest();
    @BeforeEach void setup() { save.tmp = tmp; save.annotationProcessing = true; save.reset(); }
    @AfterEach void cleanup() { save.close(); }

    public static class Item {
        public String name = "default", label = "default";
        public List<String> tags = List.of();
        public Object extra;
        public void setExtra(Object extra) { this.extra = extra; }
        public void setName(String name) { this.name = name; }
        public void setLabel(String label) { this.label = label; }
        public void setTags(List<String> tags) { this.tags = tags; }
    }
    public static class Initialized extends Item implements InitializingBean {
        public String derived;
        public void afterPropertiesSet() { derived = name; }
    }
    public static class Annotated extends Item {
        public String derived;
        @javax.annotation.PostConstruct public void start() { derived = name; }
    }

    static String template(String name) {
        return "<bean id='template' abstract='true' class='" + Item.class.getName() + "'><property name='name' value='" + name + "'/></bean>";
    }
    static String child(String id, String body) { return "<bean id='" + id + "' parent='template'>" + body + "</bean>"; }

    @Test void aTemplateValueReachesEveryChildThatTakesIt() throws Exception {
        String children = child("taker", "") + child("owner", "<property name='name' value='own'/>")
                + "<bean id='later' parent='template' lazy-init='true'/>";
        Path xml = save.write("items.xml", template("a") + children);
        var context = save.context(xml);
        Item taker = context.getBean("taker", Item.class), owner = context.getBean("owner", Item.class);
        save.write("items.xml", template("b") + children);
        save.reload(xml, context);
        assertEquals(0, RestartLedger.size(), RestartLedger.digest().toString());
        assertSame(taker, context.getBean("taker"));
        assertEquals("b", taker.name);
        assertEquals("own", owner.name, "a child that sets it keeps its own");
        assertEquals("b", context.getBean("later", Item.class).name, "a child created later is merged over the new value");
        assertMatchesARestart(context, xml, "taker", "owner", "later");
    }

    @Test void aConcreteParentValueReachesItsChildren() throws Exception {
        String parent = "<bean id='base' class='" + Item.class.getName() + "'><property name='name' value='a'/></bean>";
        String child = "<bean id='derived' parent='base'><property name='label' value='x'/></bean>";
        Path xml = save.write("items.xml", parent + child);
        var context = save.context(xml);
        save.write("items.xml", parent.replace("value='a'", "value='b'") + child);
        save.reload(xml, context);
        assertEquals(0, RestartLedger.size(), RestartLedger.digest().toString());
        assertEquals("b", context.getBean("base", Item.class).name);
        assertEquals("b", context.getBean("derived", Item.class).name);
        assertMatchesARestart(context, xml, "base", "derived");
    }

    @Test void aChildEditedInTheSameSaveGetsBoth() throws Exception {
        String before = template("a") + child("taker", "<property name='label' value='x'/>");
        Path xml = save.write("items.xml", before);
        var context = save.context(xml);
        save.write("items.xml", template("b") + child("taker", "<property name='label' value='y'/>"));
        save.reload(xml, context);
        Item taker = context.getBean("taker", Item.class);
        assertEquals("b", taker.name);
        assertEquals("y", taker.label);
        assertMatchesARestart(context, xml, "taker");
    }

    @Test void aChildInAWebContextTakesTheCoreTemplateValue() throws Exception {
        Path core = save.write("core.xml", template("a"));
        var coreContext = save.context(core);
        Path web = save.write("web.xml", child("webTaker", ""));
        var webContext = RestartOracle.build(coreContext, List.of(web), true, true);
        save.contexts.add(webContext);
        Item taker = webContext.getBean("webTaker", Item.class);
        save.write("core.xml", template("b"));
        save.reload(core, coreContext);
        assertEquals(0, RestartLedger.size(), RestartLedger.digest().toString());
        assertSame(taker, webContext.getBean("webTaker"));
        assertEquals("b", taker.name);
    }

    @Test void aChildThatInitializesFromTheValueKeepsTheRestart() throws Exception {
        for (Class<?> type : List.of(Initialized.class, Annotated.class)) {
            save.reset();
            String children = "<bean id='init' parent='template' class='" + type.getName() + "'/>";
            Path xml = save.write("init-" + type.getSimpleName() + ".xml", template("a") + children);
            var context = save.context(xml);
            Item held = context.getBean("init", Item.class);
            save.write("init-" + type.getSimpleName() + ".xml", template("b") + children);
            save.reload(xml, context);
            assertTrue(RestartLedger.digest().stream().anyMatch(line -> line.contains("bean template:") && line.contains("'init'")),
                    type.getSimpleName() + ": " + RestartLedger.digest());
            assertEquals("a", held.name, "nothing applied while a child needs the restart");
        }
    }

    @Test void aListTheChildMergesWithItsOwnKeepsTheRestart() throws Exception {
        String tpl = "<bean id='template' abstract='true' class='" + Item.class.getName() + "'><property name='tags'><list><value>a</value></list></property></bean>";
        String merging = child("merging", "<property name='tags'><list merge='true'><value>own</value></list></property>");
        Path xml = save.write("items.xml", tpl + merging);
        var context = save.context(xml);
        save.write("items.xml", tpl.replace("<value>a</value>", "<value>b</value>") + merging);
        save.reload(xml, context);
        assertTrue(RestartLedger.digest().stream().anyMatch(line -> line.contains("merged with its own")), RestartLedger.digest().toString());
        assertEquals(List.of("a", "own"), context.getBean("merging", Item.class).tags);
    }

    @Test void aTemplatePropertyRemovedKeepsTheRestart() throws Exception {
        String children = child("taker", "");
        Path xml = save.write("items.xml", template("a") + children);
        var context = save.context(xml);
        save.write("items.xml", "<bean id='template' abstract='true' class='" + Item.class.getName() + "'/>" + children);
        save.reload(xml, context);
        assertTrue(RestartLedger.size() > 0, "removed from the template");
        assertEquals("a", context.getBean("taker", Item.class).name);
    }

    @Test void anUnusedTemplateEditIsPublishedForBeansAddedLater() throws Exception {
        Path xml = save.write("items.xml", template("a"));
        var context = save.context(xml);
        save.write("items.xml", template("b"));
        save.reload(xml, context);
        assertEquals(0, RestartLedger.size(), RestartLedger.digest().toString());
        save.write("items.xml", template("b") + child("added", ""));
        save.reload(xml, context);
        assertEquals("b", context.getBean("added", Item.class).name);
    }

    @Test void aNewTemplateAndItsFirstBeanAreAddedTogetherAndRemovedTogether() throws Exception {
        Path xml = save.write("items.xml", "<bean id='other' class='" + Item.class.getName() + "'/>");
        var context = save.context(xml);
        String added = child("first", "") + template("t1");
        save.write("items.xml", "<bean id='other' class='" + Item.class.getName() + "'/>" + added);
        save.reload(xml, context);
        assertEquals(0, RestartLedger.size(), RestartLedger.digest().toString());
        assertEquals("t1", context.getBean("first", Item.class).name);
        save.write("items.xml", "<bean id='other' class='" + Item.class.getName() + "'/>" + added.replace("t1", "t2"));
        save.reload(xml, context);
        assertEquals("t2", context.getBean("first", Item.class).name);
        save.write("items.xml", "<bean id='other' class='" + Item.class.getName() + "'/>");
        save.reload(xml, context);
        assertEquals(0, RestartLedger.size(), RestartLedger.digest().toString());
        assertFalse(context.containsBeanDefinition("first"));
        assertFalse(context.containsBeanDefinition("template"));
    }

    @Test void aTemplateListMergedOverItsOwnParentReachesTheChildMerged() throws Exception {
        String base = "<bean id='base' abstract='true' class='" + Item.class.getName() + "'><property name='tags'><list><value>a</value></list></property></bean>";
        String tpl = "<bean id='template' abstract='true' parent='base'><property name='tags'><list merge='true'><value>b</value></list></property></bean>";
        String kid = child("svc", "");
        Path xml = save.write("items.xml", base + tpl + kid);
        var context = save.context(xml);
        context.getBean("svc");
        save.write("items.xml", base + tpl.replace("<value>b</value>", "<value>b</value><value>c</value>") + kid);
        save.reload(xml, context);
        assertTrue(RestartLedger.digest().stream().anyMatch(line -> line.contains("merges with its own parent's")), RestartLedger.digest().toString());
        assertEquals(List.of("a", "b"), context.getBean("svc", Item.class).tags);
    }

    @Test void anIntermediateParentStartingToSetTheValueWinsWhateverTheFileOrder() throws Exception {
        for (boolean middleFirst : new boolean[]{true, false}) {
            save.reset();
            String top = "<bean id='template' abstract='true' class='" + Item.class.getName() + "'><property name='name' value='1'/></bean>";
            String middle = "<bean id='middle' abstract='true' parent='template'/>";
            String kid = "<bean id='kid' parent='middle'/>";
            String name = "order-" + middleFirst + ".xml";
            Path xml = save.write(name, middleFirst ? middle + top + kid : top + middle + kid);
            var context = save.context(xml);
            context.getBean("kid");
            String top2 = top.replace("value='1'", "value='2'"), middle2 = middle.replace("/>", "><property name='name' value='3'/></bean>");
            save.write(name, middleFirst ? middle2 + top2 + kid : top2 + middle2 + kid);
            save.reload(xml, context);
            assertEquals("3", context.getBean("kid", Item.class).name, "middle first: " + middleFirst + " " + RestartLedger.digest());
        }
    }

    @Test void aBeanNestedInAnotherThatExtendsTheTemplateKeepsTheRestart() throws Exception {
        String holder = "<bean id='holder' class='" + Item.class.getName() + "'><property name='extra'><list><bean parent='template'/></list></property></bean>";
        Path xml = save.write("items.xml", template("a") + holder);
        var context = save.context(xml);
        context.getBean("holder");
        save.write("items.xml", template("b") + holder);
        save.reload(xml, context);
        assertTrue(RestartLedger.digest().stream().anyMatch(line -> line.contains("nested in 'holder'")), RestartLedger.digest().toString());
        save.write("items.xml", holder);
        save.reload(xml, context);
        assertTrue(context.containsBeanDefinition("template"), "a template a nested bean extends is not removed");
    }

    /** The named beans as a context built from the saved file would create them. */
    private void assertMatchesARestart(GenericApplicationContext live, Path xml, String... names) throws Exception {
        var fresh = RestartOracle.build(null, List.of(xml), true, false);
        try {
            for (String name : names) {
                Item expected = fresh.getBean(name, Item.class), actual = live.getBean(name, Item.class);
                assertEquals(expected.name, actual.name, name + ".name");
                assertEquals(expected.label, actual.label, name + ".label");
                assertEquals(expected.tags, actual.tags, name + ".tags");
            }
        } finally { fresh.close(); }
    }
}
