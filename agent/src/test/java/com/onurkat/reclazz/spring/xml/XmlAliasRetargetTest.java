/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.*;
import static org.junit.jupiter.api.Assertions.*;

class XmlAliasRetargetTest {
    @TempDir Path tmp;
    final XmlAliasDiagnosticsTest save = new XmlAliasDiagnosticsTest();
    @BeforeEach void setup() { save.tmp = tmp; save.annotationProcessing = true; save.reset(); }
    @AfterEach void cleanup() { save.close(); }

    public static class Value { }
    public static class Fields {
        @Autowired Value chosen;
        @Autowired @Qualifier("chosen") Value qualified;
    }
    public static class ProviderHolder {
        @Autowired @Qualifier("chosen") ObjectProvider<Value> provider;
    }
    public static class Constructor {
        final Value value;
        @Autowired public Constructor(@Qualifier("chosen") Value value) { this.value = value; }
    }
    interface Resources { Object implicit(); Object explicit(); }
    public static class Named implements Resources {
        @javax.annotation.Resource Value chosen;
        @javax.annotation.Resource(name="chosen") Value other;
        public Object implicit() { return chosen; }
        public Object explicit() { return other; }
    }
    Class<?> resources() { return Named.class; }
    static String bean(String name, Class<?> type) {
        return "<bean id='" + name + "' class='" + type.getName() + "'/>";
    }
    @ParameterizedTest @ValueSource(booleans={false, true})
    void resolutionMatchesNativeColdStart(boolean primary) throws Exception {
        String defs = bean("a", Value.class).replace("/>", primary ? " primary='true'/>" : "/>")
                + bean("b", Value.class) + bean("fields", Fields.class) + bean("ctor", Constructor.class)
                + bean("resources", resources());
        Path xml = save.write("beans.xml", defs + save.alias("a", "chosen"));
        var warm = save.context(xml);
        var fields = warm.getBean(Fields.class);
        var named = warm.getBean(Resources.class);
        save.write("beans.xml", defs + save.alias("b", "chosen"));
        save.reload(xml, warm);
        save.noAliasWarning();
        var cold = save.context(xml);
        for (var c : java.util.List.of(warm, cold)) {
            var f = c.getBean(Fields.class);
            var r = c.getBean(Resources.class);
            assertSame(c.getBean(primary ? "a" : "b"), f.chosen);
            assertSame(c.getBean("b"), f.qualified);
            assertSame(c.getBean("b"), c.getBean(Constructor.class).value);
            assertSame(c.getBean("b"), r.implicit());
            assertSame(c.getBean("b"), r.explicit());
        }
        assertSame(named, warm.getBean(Resources.class));
        assertSame(fields, warm.getBean(Fields.class));

    }
    @ParameterizedTest @ValueSource(booleans={false, true})
    void qualifiedProviderMatchesFreshResolutionOrHoldsBeforePublication(boolean primary) throws Exception {
        String defs=bean("a",Value.class).replace("/>",primary?" primary='true'/>":"/>")
                +bean("b",Value.class)+bean("holder",ProviderHolder.class)+bean("fields",Fields.class);
        Path xml=save.write("provider.xml",defs+save.alias("a","chosen"));
        var warm=save.context(xml);
        ObjectProvider<Value> retained=warm.getBean(ProviderHolder.class).provider;
        Value old=retained.getObject();
        assertSame(warm.getBean("a"),old);
        var fields=warm.getBean(Fields.class);
        save.write("provider.xml",defs+save.alias("b","chosen"));
        save.reload(xml,warm);
        var cold=save.context(xml);
        assertSame(cold.getBean("b"),cold.getBean(ProviderHolder.class).provider.getObject());
        if (org.springframework.core.SpringVersion.getVersion().startsWith("7.")) {
            assertTrue(save.events.stream().anyMatch(e->e.contains("ObjectProvider retains its previous target")),save.events.toString());
            assertSame(old,warm.getBean("chosen"));
            assertSame(old,fields.qualified);
            assertSame(old,retained.getObject());
        } else {
            save.noAliasWarning();
            assertSame(warm.getBean("b"),warm.getBean("chosen"));
            assertSame(warm.getBean("b"),fields.qualified);
            assertSame(warm.getBean("b"),retained.getObject());
        }
        assertSame(retained,warm.getBean(ProviderHolder.class).provider);
        assertSame(old,warm.getBean("a"));
    }

    public static class Failing {
        Value value;
        static Value reject;
        public Value getValue() { return value; }
        public void setValue(Value value) {
            this.value = value;
            if (value == reject) throw new IllegalArgumentException("injected setter failure");
        }
    }
    @Test void failedSetterRestoresEveryOwnerAndAllowsRetry() throws Exception {
        String defs = bean("a", Value.class) + bean("b", Value.class)
                + bean("consumer", Failing.class).replace("/>", "><property name='value' ref='chosen'/></bean>");
        Path xml = save.write("beans.xml", defs + save.alias("a", "chosen"));
        var one = save.context(xml); var two = save.context(xml);
        save.write("beans.xml", defs + save.alias("b", "chosen"));
        Failing.reject = two.getBean("b", Value.class);
        try { save.reload(xml, one); } finally { Failing.reject = null; }
        save.warned("chosen");
        for (var c : java.util.List.of(one, two)) {
            assertSame(c.getBean("a"), c.getBean("chosen"));
            assertSame(c.getBean("a"), c.getBean(Failing.class).value);
        }
        save.reload(xml, one); save.noAliasWarning();
        for (var c : java.util.List.of(one, two)) assertSame(c.getBean("b"), c.getBean(Failing.class).value);
    }
    public static class ListHolder {
        java.util.List<Value> values;
        public void setValues(java.util.List<Value> values) { this.values = values; }
    }
    public static class Literal {
        String name;
        public void setName(String name) { this.name = name; }
    }
    public static class Immutable {
        @Autowired @Qualifier("chosen") final Value value = null;
    }
    @Test void anImmutableConsumerKeepsBothLookupAndExistingInjection() throws Exception {
        String defs = bean("a", Value.class) + bean("b", Value.class) + bean("consumer", Immutable.class);
        Path xml = save.write("field.xml", defs + save.alias("a", "chosen"));
        var c = save.context(xml);
        save.write("field.xml", defs + save.alias("b", "chosen")); save.reload(xml, c); save.warned("chosen");
        assertSame(c.getBean("a"), c.getBean("chosen"));
        assertSame(c.getBean("a"), c.getBean(Immutable.class).value);
    }
    @Test void aListElementNamingTheAliasFollowsItLikeARestart() throws Exception {
        String defs = bean("a", Value.class) + bean("b", Value.class)
                + bean("consumer", ListHolder.class).replace("/>", "><property name='values'><list><ref bean='chosen'/></list></property></bean>");
        Path xml = save.write("list.xml", defs + save.alias("a", "chosen"));
        var c = save.context(xml); var consumer = c.getBean(ListHolder.class);
        save.write("list.xml", defs + save.alias("b", "chosen")); save.reload(xml, c); save.noAliasWarning();
        assertSame(c.getBean("b"), c.getBean("chosen"));
        assertSame(consumer, c.getBean(ListHolder.class));
        assertEquals(List.of(c.getBean("b")), consumer.values);
    }
    @Test void beanNameReferenceKeepsLiteralName() throws Exception {
        String defs = bean("a", Value.class) + bean("b", Value.class) + bean("consumer", Literal.class)
                .replace("/>", "><property name='name'><idref bean='chosen'/></property></bean>");
        Path xml = save.write("literal.xml", defs + save.alias("a", "chosen"));
        var c = save.context(xml); var literal = c.getBean(Literal.class);
        save.write("literal.xml", defs + save.alias("b", "chosen")); save.reload(xml, c);
        save.noAliasWarning(); assertSame(c.getBean("b"), c.getBean("chosen")); assertEquals("chosen", literal.name);
    }
    @Test void constructorParameterNameUsesNativeSelection() throws Exception {
        var source = tmp.resolve("NamedArgument.java");
        java.nio.file.Files.writeString(source, "public class NamedArgument { public final CharSequence value; public NamedArgument(CharSequence chosen){value=chosen;} }");
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-parameters", "-d", tmp.toString(), source.toString()));
        var thread = Thread.currentThread();
        ClassLoader original = thread.getContextClassLoader();
        try (var loader = new java.net.URLClassLoader(new java.net.URL[]{tmp.toUri().toURL()}, original)) {
            thread.setContextClassLoader(loader);
            Class<?> type = loader.loadClass("NamedArgument");
            String defs = bean("a", StringBuilder.class) + bean("b", StringBuilder.class) + bean("consumer", type);
            Path xml = save.write("by-name.xml", defs + save.alias("a", "chosen"));
            var c = save.context(xml);
            assertSame(c.getBean("a"), type.getField("value").get(c.getBean("consumer")));
            save.write("by-name.xml", defs + save.alias("b", "chosen")); save.reload(xml, c);
            save.noAliasWarning();
            assertSame(c.getBean("b"), type.getField("value").get(c.getBean("consumer")));
        } finally { thread.setContextClassLoader(original); }
    }
    @Test void xmlSetterAndConstructorFollowAlias() throws Exception {
        save.retargetRepairsNameBasedConsumersAndKeepsDirectReferences();
    }
}
