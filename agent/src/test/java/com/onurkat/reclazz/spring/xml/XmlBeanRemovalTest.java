/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.platform.ApplicationContextHolder;
import com.onurkat.reclazz.platform.SpringXmlAliases;
import com.onurkat.reclazz.ui.RestartLedger;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.*;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.FileSystemResource;
import static org.junit.jupiter.api.Assertions.*;

public class XmlBeanRemovalTest {
    @TempDir Path tmp;
    final XmlAliasDiagnosticsTest save = new XmlAliasDiagnosticsTest();
    @BeforeEach void setup() { save.tmp=tmp; save.reset(); }
    @AfterEach void close() { save.close(); }
    public static class Unused { }
    public static class Consumer { public void setValue(Object value) { } }
    public static class Processor implements BeanPostProcessor { }
    public static class Factory implements FactoryBean<Object> {
        public Object getObject() { return new Object(); }
        public Class<?> getObjectType() { return Object.class; }
    }
    static String bean(Class<?> type, String flags) {
        return "<bean id='unused' class='" + type.getName() + "' " + flags + "/>";
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void unusedSingletonDisappearsLikeAColdStart(boolean lazy) throws Exception {
        Path xml=save.write("beans.xml", bean(Unused.class, "lazy-init='" + lazy + "'"));
        var c=new GenericApplicationContext(); save.contexts.add(c);
        c.refresh(); // A definition loaded after refresh can be eager yet never requested.
        load(c, xml);
        assertFalse(c.getBeanFactory().containsSingleton("unused"));
        save.write("beans.xml",""); save.reload(xml,c);
        assertFalse(c.containsBeanDefinition("unused"), save.events.toString());
        assertThrows(NoSuchBeanDefinitionException.class, () -> c.getBean("unused"));
        var cold=save.context(xml);
        assertThrows(NoSuchBeanDefinitionException.class, () -> cold.getBean("unused"));
    }

    private void load(GenericApplicationContext c, Path xml) throws Exception {
        var reader=new XmlAliasDiagnosticsTest.ObservedReader(c); reader.setValidating(false);
        SpringXmlAliases.observeReader(reader,getClass().getClassLoader());
        reader.loadBeanDefinitions(new FileSystemResource(xml));
        ApplicationContextHolder.register(c);
    }

    @ParameterizedTest @ValueSource(strings={"heldByReference","prototype","alias","ref","parent","postprocessor","factory","init"})
    void refusedRemovalKeepsOriginalDefinitionAndSingleton(String kind) throws Exception {
        String flags=kind.equals("prototype") ? "scope='prototype'" : "lazy-init='true'";
        if (kind.equals("init")) flags+=" init-method='toString'";
        String target=bean(switch(kind) { case "postprocessor" -> Processor.class; case "factory" -> Factory.class; default -> Unused.class; }, flags);
        String extra=switch(kind) {
            case "alias" -> "<alias name='unused' alias='alternate'/>";
            case "ref" -> "<bean id='holder' lazy-init='true' class='"+Consumer.class.getName()+"'><property name='value' ref='unused'/></bean>";
            case "heldByReference" -> "<bean id='keeper' lazy-init='true' class='"+Consumer.class.getName()+"'><property name='value' ref='other'/></bean>"
                    + "<bean id='other' class='"+Unused.class.getName()+"'/>";
            case "parent" -> "<bean id='child' parent='unused' lazy-init='true'/>";
            default -> "";
        };
        Path xml=save.write("beans.xml",target+extra);
        var c=save.context(xml); var factory=c.getDefaultListableBeanFactory();
        if (kind.equals("heldByReference")) {
            // Created and injected: Spring records the consumer as a dependent.
            c.getBean("unused"); factory.registerDependentBean("unused", "keeper");
        }
        Object raw=factory.getBeanDefinition("unused"), singleton=factory.getSingleton("unused");
        save.write("beans.xml",extra); save.reload(xml,c);
        assertSame(raw,factory.getBeanDefinition("unused")); assertSame(singleton,factory.getSingleton("unused"));
        assertTrue(RestartLedger.digest().stream().anyMatch(v -> v.contains("unused")),save.events.toString());
    }

    public static class PlainListener implements org.springframework.context.ApplicationListener<org.springframework.context.ApplicationEvent> {
        @Override public void onApplicationEvent(org.springframework.context.ApplicationEvent event) { }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void plainSpringListenerRemovalRetainsDefinitionAndInstance(boolean lazy) throws Exception {
        Path xml = save.write("beans.xml", bean(PlainListener.class, "lazy-init='" + lazy + "'"));
        var context = save.context(xml);
        var factory = context.getDefaultListableBeanFactory();
        Object definition = factory.getBeanDefinition("unused");
        Object instance = factory.getSingleton("unused");
        save.write("beans.xml", "");
        save.reload(xml, context);
        assertSame(definition, factory.getBeanDefinition("unused"));
        assertSame(instance, factory.getSingleton("unused"));
        assertTrue(RestartLedger.digest().stream().anyMatch(message -> message.contains("unused")));
    }

    public static class AnnotatedKeeper {
        @org.springframework.beans.factory.annotation.Qualifier("keep") Object dependency;
    }

    public static class LookupCounter {
        public static final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

        @net.bytebuddy.asm.Advice.OnMethodEnter
        public static void count(@net.bytebuddy.asm.Advice.Argument(0) java.lang.reflect.AnnotatedElement element,
                                 @net.bytebuddy.asm.Advice.Argument(1) Class<?> annotation) {
            if (element instanceof java.lang.reflect.Field field && field.getDeclaringClass() == AnnotatedKeeper.class
                    && annotation == org.springframework.beans.factory.annotation.Qualifier.class) {
                calls.incrementAndGet();
            }
        }
    }

    @Test void bulkRemovalLooksUpTheSameDeclaredQualifierOncePerSave() throws Exception {
        String kept = "<bean id='keeper' class='" + AnnotatedKeeper.class.getName() + "'/>";
        String target = bean(Unused.class, "lazy-init='true'");
        var all = new StringBuilder(kept);
        for (int i = 0; i < 300; i++) all.append(target.replace("id='unused'", "id='target" + i + "'"));
        Path xml = save.write("bulk.xml", all.toString());
        var owner = save.context(xml);
        var spring = org.springframework.core.annotation.AnnotatedElementUtils.class;
        var instrumentation = net.bytebuddy.agent.ByteBuddyAgent.install();
        var matcher = net.bytebuddy.matcher.ElementMatchers.named("findMergedAnnotation")
                .and(net.bytebuddy.matcher.ElementMatchers.takesArguments(java.lang.reflect.AnnotatedElement.class, Class.class));
        var strategy = net.bytebuddy.agent.builder.AgentBuilder.RedefinitionStrategy.RETRANSFORMATION;
        var counter = new net.bytebuddy.agent.builder.AgentBuilder.Default()
                .disableClassFormatChanges().with(strategy).type(net.bytebuddy.matcher.ElementMatchers.is(spring))
                .transform((builder, type, loader, module, domain) ->
                        builder.visit(net.bytebuddy.asm.Advice.to(LookupCounter.class).on(matcher)))
                .installOn(instrumentation);
        try {
            LookupCounter.calls.set(0);
            save.write("bulk.xml", kept);
            save.reload(xml, owner);
            for (int i = 0; i < 300; i++) assertFalse(owner.containsBeanDefinition("target" + i));
            assertEquals(1, LookupCounter.calls.get(), "same field and resolving loader in a single save");
        } finally {
            assertTrue(counter.reset(instrumentation, strategy));
        }
    }

    public static class FirstDefinition extends org.springframework.beans.factory.support.GenericBeanDefinition { }
    public static class SecondDefinition extends org.springframework.beans.factory.support.GenericBeanDefinition { }

    public static class ParentResolutionCounter {
        public static final java.util.Map<Class<?>, Integer> calls = new ConcurrentHashMap<>();

        @net.bytebuddy.asm.Advice.OnMethodEnter
        public static void count(@net.bytebuddy.asm.Advice.Argument(0) Class<?> receiver,
                                 @net.bytebuddy.asm.Advice.Argument(1) String method) {
            if (method.equals("getParentName") && (receiver == FirstDefinition.class || receiver == SecondDefinition.class))
                calls.merge(receiver, 1, Integer::sum);
        }
    }

    @Test void bulkRemovalResolvesParentGetterOncePerConcreteClassAndSave() throws Exception {
        String target = bean(Unused.class, "lazy-init='true'");
        String remaining = target.replace("id='unused'", "id='third'") + target;
        String initial = target.replace("id='unused'", "id='first'") + target.replace("id='unused'", "id='second'") + remaining;
        Path xml = save.write("parents.xml", initial);
        var owner = save.context(xml);
        var factory = owner.getDefaultListableBeanFactory();
        for (int i = 0; i < 8; i++) {
            var raw = i % 2 == 0 ? new FirstDefinition() : new SecondDefinition();
            raw.setBeanClass(Unused.class);
            raw.setLazyInit(true);
            factory.registerBeanDefinition("outside" + i, raw);
        }
        var instrumentation = net.bytebuddy.agent.ByteBuddyAgent.install();
        var strategy = net.bytebuddy.agent.builder.AgentBuilder.RedefinitionStrategy.RETRANSFORMATION;
        var counter = new net.bytebuddy.agent.builder.AgentBuilder.Default()
                .disableClassFormatChanges().with(strategy)
                .type(net.bytebuddy.matcher.ElementMatchers.is(com.onurkat.reclazz.util.Reflect.class))
                .transform((builder, type, loader, module, domain) -> builder.visit(
                        net.bytebuddy.asm.Advice.to(ParentResolutionCounter.class).on(net.bytebuddy.matcher.ElementMatchers.named("findMethod"))))
                .installOn(instrumentation);
        try {
            ParentResolutionCounter.calls.clear();
            for (String body : java.util.List.of(remaining, "")) {
                save.write("parents.xml", body);
                save.reload(xml, owner);
                int saves = body.isEmpty() ? 2 : 1;
                assertEquals(saves, ParentResolutionCounter.calls.get(FirstDefinition.class));
                assertEquals(saves, ParentResolutionCounter.calls.get(SecondDefinition.class));
                assertFalse(factory.containsBeanDefinition("first"));
                assertEquals(!body.isEmpty(), factory.containsBeanDefinition("third"));
            }
        } finally {
            assertTrue(counter.reset(instrumentation, strategy));
        }
    }

    public static class NestedRemovalFactory extends DefaultListableBeanFactory {
        Runnable onFirst;
        @Override public void removeBeanDefinition(String name) {
            super.removeBeanDefinition(name);
            if ("outer1".equals(name) && onFirst != null) {
                Runnable action = onFirst;
                onFirst = null;
                action.run();
            }
        }
    }

    public static class AccessorCounter {
        public static int raw, receiver;
        @net.bytebuddy.asm.Advice.OnMethodEnter(inline = false)
        public static void count(@net.bytebuddy.asm.Advice.Argument(0) Class<?> type,
                                 @net.bytebuddy.asm.Advice.Argument(1) String name) {
            if (type == FirstDefinition.class && name.equals("getDependsOn")
                    && onStack(XmlAliasReferences.class, "definition")) raw++;
            if (type == NestedRemovalFactory.class && name.equals("getSingleton")
                    && onStack(XmlAddedBeanConsumers.class, "receiver")) receiver++;
        }

        public static boolean onStack(Class<?> type, String method) {
            return StackWalker.getInstance().walk(frames -> frames.anyMatch(frame ->
                    frame.getClassName().equals(type.getName()) && frame.getMethodName().equals(method)));
        }
    }

    private String targets(String prefix) {
        var xml = new StringBuilder();
        for (int i = 0; i < 4; i++)
            xml.append(bean(Unused.class, "").replace("id='unused'", "id='" + prefix + i + "'"));
        return xml.toString();
    }

    @Test void bulkRemovalDiscoversRawAndReceiverMethodsOnceInEachNestedAndFreshSave() throws Exception {
        var factory = new NestedRemovalFactory();
        var owner = new GenericApplicationContext(factory);
        save.contexts.add(owner);
        Path outer = save.write("outer.xml", targets("outer"));
        Path nested = save.write("nested.xml", targets("nested"));
        Path fresh = save.write("fresh.xml", targets("fresh"));
        for (Path file : java.util.List.of(outer, nested, fresh)) load(owner, file);
        for (int i = 0; i < 3; i++) {
            var keeper = new FirstDefinition();
            keeper.setBeanClass(Consumer.class);
            factory.registerBeanDefinition("keeper" + i, keeper);
        }
        owner.refresh();
        for (String name : java.util.List.of("outer.xml", "nested.xml", "fresh.xml")) save.write(name, "");
        var instrumentation = net.bytebuddy.agent.ByteBuddyAgent.install();
        var strategy = net.bytebuddy.agent.builder.AgentBuilder.RedefinitionStrategy.RETRANSFORMATION;
        var counter = new net.bytebuddy.agent.builder.AgentBuilder.Default()
                .disableClassFormatChanges().with(strategy)
                .type(net.bytebuddy.matcher.ElementMatchers.is(com.onurkat.reclazz.util.Reflect.class))
                .transform((builder, type, loader, module, domain) -> builder.visit(
                        net.bytebuddy.asm.Advice.to(AccessorCounter.class).on(net.bytebuddy.matcher.ElementMatchers.named("findMethod"))))
                .installOn(instrumentation);
        try {
            AccessorCounter.raw = AccessorCounter.receiver = 0;
            factory.onFirst = () -> save.reload(nested, owner);
            save.reload(outer, owner);
            assertNull(factory.onFirst, "first removal must have called the nested save");
            assertAll(() -> assertEquals(2, AccessorCounter.raw, "outer and nested raw scans"),
                      () -> assertEquals(2, AccessorCounter.receiver, "outer and nested receiver scans"));
            save.reload(fresh, owner);
            assertAll(() -> assertEquals(3, AccessorCounter.raw, "fresh raw scan"),
                      () -> assertEquals(3, AccessorCounter.receiver, "fresh receiver scan"));
            for (String prefix : java.util.List.of("outer", "nested", "fresh"))
                for (int i = 0; i < 4; i++) assertFalse(factory.containsBeanDefinition(prefix + i), prefix + i);
        } finally {
            assertTrue(counter.reset(instrumentation, strategy));
        }
    }

    public interface DefaultAccessor {
        default String label(String value) { return value; }
    }
    public static class PrivateAccessor {
        private int reads;
        private int label() { return ++reads; }
    }
    public static class BothAccessors extends PrivateAccessor implements DefaultAccessor { }
    public static class LoaderAccessor {
        public Object owner() { return this; }
    }
    private static Object isolatedAccessor() throws Exception {
        String name = LoaderAccessor.class.getName();
        try (var stream = LoaderAccessor.class.getResourceAsStream("/" + name.replace('.', '/') + ".class")) {
            byte[] bytes = java.util.Objects.requireNonNull(stream).readAllBytes();
            return new ClassLoader(LoaderAccessor.class.getClassLoader()) {
                Class<?> copy() { return defineClass(name, bytes, 0, bytes.length); }
            }.copy().getConstructor().newInstance();
        }
    }

    @Test void removalAccessorInvokesCurrentObjectsAndSeparatesSignaturesAndLoaders() throws Exception {
        var methods = new XmlAliasPublication.RemovalMethods();
        var first = new BothAccessors();
        var second = new BothAccessors();
        assertEquals(1, XmlAliasPublication.invoke(methods, first, "label"));
        assertEquals(2, XmlAliasPublication.invoke(methods, first, "label"));
        assertEquals(1, XmlAliasPublication.invoke(methods, second, "label"));
        assertEquals("today", XmlAliasPublication.invoke(methods, first, "label", "today"));
        for (int i = 0; i < 2; i++)
            assertEquals("label", assertThrows(NoSuchMethodException.class,
                    () -> XmlAliasPublication.invoke(methods, first, "label", "x", "y")).getMessage());
        Object left = isolatedAccessor(), right = isolatedAccessor();
        assertEquals(left.getClass().getName(), right.getClass().getName());
        assertNotSame(left.getClass(), right.getClass());
        assertSame(left, XmlAliasPublication.invoke(methods, left, "owner"));
        assertSame(right, XmlAliasPublication.invoke(methods, right, "owner"));
    }

    @Test void bulkRemovalReadsChangedParentAfterEarlierRemovalCallback() throws Exception {
        String kept = "<bean id='keeper' lazy-init='true' class='" + Consumer.class.getName() + "'/>";
        String target = bean(Unused.class, "lazy-init='true'");
        Path xml = save.write("new-parent.xml", kept + target.replace("id='unused'", "id='first'") + target);
        var owner = save.context(xml);
        var factory = owner.getDefaultListableBeanFactory();
        factory.addBeanPostProcessor(new org.springframework.beans.factory.support.MergedBeanDefinitionPostProcessor() {
            @Override public void postProcessMergedBeanDefinition(org.springframework.beans.factory.support.RootBeanDefinition def,
                                                                  Class<?> type, String name) { }
            @Override public void resetBeanDefinition(String name) {
                if ("first".equals(name)) factory.getBeanDefinition("keeper").setParentName("unused");
            }
        });
        save.write("new-parent.xml", kept);
        save.reload(xml, owner);
        assertFalse(owner.containsBeanDefinition("first"), save.events.toString());
        assertTrue(owner.containsBeanDefinition("unused"));
        assertTrue(RestartLedger.digest().stream().anyMatch(line -> line.contains("bean unused:")
                && line.contains("IllegalStateException: parent of keeper")), RestartLedger.digest().toString());
    }

    public static class ParameterKeeper {
        @org.springframework.beans.factory.annotation.Autowired(required = false)
        public void setDependency(Object dependency) { }
    }

    @Test void bulkRemovalReplaysQualifierAndReadsCurrentParameterNames() throws Exception {
        String kept = "<bean id='qualified' class='" + AnnotatedKeeper.class.getName() + "'/>"
                + "<bean id='discovered' lazy-init='true' class='" + ParameterKeeper.class.getName() + "'/>";
        String target = bean(Unused.class, "lazy-init='true'");
        Path xml = save.write("names.xml", kept + target.replace("id='unused'", "id='first'")
                + target.replace("id='unused'", "id='keep'") + target);
        var owner = save.context(xml);
        var factory = owner.getDefaultListableBeanFactory();
        // This factory starts returning a target name only after the first removal.
        factory.setParameterNameDiscoverer(new org.springframework.core.ParameterNameDiscoverer() {
            @Override public String[] getParameterNames(java.lang.reflect.Constructor<?> constructor) { return null; }
            @Override public String[] getParameterNames(java.lang.reflect.Method method) {
                if (method.getDeclaringClass() != ParameterKeeper.class || !method.getName().equals("setDependency")) return null;
                return new String[]{factory.containsBeanDefinition("first") ? "initialName" : "unused"};
            }
        });
        save.write("names.xml", kept);
        save.reload(xml, owner);
        assertFalse(owner.containsBeanDefinition("first"), save.events.toString());
        assertTrue(owner.containsBeanDefinition("keep"), save.events.toString());
        assertTrue(owner.containsBeanDefinition("unused"), save.events.toString());
        var ledger = RestartLedger.digest();
        assertTrue(ledger.stream().anyMatch(line -> line.contains("bean keep:") && line.contains("name referenced by bean qualified")), ledger.toString());
        assertTrue(ledger.stream().anyMatch(line -> line.contains("bean unused:") && line.contains("name referenced by bean discovered")), ledger.toString());
    }

    @Test void bulkStudySelfReferenceKeepsTheDefinition() throws Exception {
        String self = "<bean id='self' lazy-init='true' class='" + Consumer.class.getName()
                + "'><property name='value' ref='self'/></bean>";
        Path xml = save.write("self.xml", self);
        var owner = save.context(xml);
        save.write("self.xml", "");
        save.reload(xml, owner);
        assertTrue(owner.containsBeanDefinition("self"));
        assertRefusedBy("self", "self");
    }

    @Test void bulkStudyNestedReferenceInAKeptDefinitionIsVisible() throws Exception {
        String kept = "<bean id='keeper' lazy-init='true' class='" + Consumer.class.getName()
                + "'><property name='value'><bean class='" + Consumer.class.getName()
                + "'><property name='value' ref='unused'/></bean></property></bean>";
        Path xml = save.write("nested.xml", kept + bean(Unused.class, "lazy-init='true'"));
        var owner = save.context(xml);
        save.write("nested.xml", kept);
        save.reload(xml, owner);
        assertTrue(owner.containsBeanDefinition("unused"));
        assertRefusedBy("unused", "keeper");
    }

    @Test void bulkStudyRechecksReferencesAfterAnEarlierRemovalCallback() throws Exception {
        String kept = "<bean id='keeper' lazy-init='true' class='" + Consumer.class.getName() + "'/>";
        String target = bean(Unused.class, "lazy-init='true'");
        Path xml = save.write("callback.xml", kept + target.replace("id='unused'", "id='first'") + target);
        var owner = save.context(xml);
        var factory = owner.getDefaultListableBeanFactory();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        factory.addBeanPostProcessor(new org.springframework.beans.factory.support.MergedBeanDefinitionPostProcessor() {
            @Override public void postProcessMergedBeanDefinition(org.springframework.beans.factory.support.RootBeanDefinition def,
                                                                  Class<?> type, String name) {}
            @Override public void resetBeanDefinition(String name) {
                if ("first".equals(name)) {
                    factory.getBeanDefinition("keeper").getPropertyValues().add("value",
                            new org.springframework.beans.factory.config.RuntimeBeanReference("unused"));
                    calls.incrementAndGet();
                }
            }
        });
        save.write("callback.xml", kept);
        save.reload(xml, owner);
        assertFalse(owner.containsBeanDefinition("first"), save.events.toString());
        assertEquals(1, calls.get());
        assertTrue(owner.containsBeanDefinition("unused"));
        assertRefusedBy("unused", "keeper");
    }

    @Test void bulkStudyReferenceInOnlyTheChildFactoryKeepsParentDefinition() throws Exception {
        Path xml = save.write("parent.xml", bean(Unused.class, "lazy-init='true'"));
        var parent = save.context(xml);
        var child = new GenericApplicationContext(parent);
        save.contexts.add(child);
        var definition = new org.springframework.beans.factory.support.RootBeanDefinition(Consumer.class);
        definition.setLazyInit(true);
        definition.getPropertyValues().add("value", new org.springframework.beans.factory.config.RuntimeBeanReference("unused"));
        child.registerBeanDefinition("childKeeper", definition);
        child.refresh();
        ApplicationContextHolder.register(child);
        save.write("parent.xml", "");
        save.reload(xml, parent);
        assertTrue(parent.containsBeanDefinition("unused"));
        assertRefusedBy("unused", "childKeeper");
    }

    private void assertRefusedBy(String name, String referringBean) {
        String reason = "bean " + name + ": bean removed from XML; IllegalStateException: name referenced by bean " + referringBean + ", restart required";
        assertTrue(RestartLedger.digest().stream().anyMatch(line -> line.contains(reason)),
                () -> RestartLedger.digest() + " " + save.events);
    }

    @Test void aCreatedBeanNothingHoldsIsRemovedInEveryOwner() throws Exception {
        Path xml=save.write("beans.xml",bean(Unused.class,"lazy-init='true'"));
        var first=save.context(xml);var second=save.context(xml);
        second.getBean("unused");
        save.write("beans.xml","");save.reload(xml,first);
        for (var c : java.util.List.of(first, second)) {
            assertFalse(c.containsBeanDefinition("unused"), save.events.toString());
            assertFalse(c.getBeanFactory().containsSingleton("unused"));
        }
        assertTrue(RestartLedger.digest().stream().noneMatch(v -> v.contains("unused")), RestartLedger.digest().toString());
    }

    /**
     * A converter and the populator only it used, deleted in one save, as when an added converter
     * is reverted. The converter's initialization is a check, so nothing is left to undo, and the
     * populator is checked after the converter that refers to it is gone, whichever name sorts first.
     */
    @ParameterizedTest @ValueSource(strings={"aPopulator:zConverter","zPopulator:aConverter"})
    void aCreatedConverterAndThePopulatorOnlyItUsedAreRemovedTogether(String names) throws Exception {
        String populator=names.split(":")[0], converter=names.split(":")[1];
        // SAP Commerce's directive processor is registered in every converter's context.
        Path xml=save.write("beans.xml","<bean class='"+de.hybris.platform.converters.impl.ModifyPopulatorListBeanPostProcessor.class.getName()+"'/>"
                +"<bean id='"+populator+"' class='"+Unused.class.getName()+"'/>"
                +"<bean id='"+converter+"' class='"+de.hybris.platform.converters.impl.AbstractPopulatingConverter.class.getName()+"'>"
                +"<property name='targetClass' value='"+Unused.class.getName()+"'/>"
                +"<property name='populators'><list><ref bean='"+populator+"'/></list></property></bean>");
        var c=save.context(xml); var factory=c.getDefaultListableBeanFactory();
        assertNotNull(factory.getSingleton(converter)); assertNotNull(factory.getSingleton(populator));
        save.write("beans.xml",""); save.reload(xml,c);
        for (String name : java.util.List.of(converter, populator)) {
            assertFalse(c.containsBeanDefinition(name), save.events.toString());
            assertFalse(factory.containsSingleton(name), save.events.toString());
        }
        assertTrue(RestartLedger.digest().stream().noneMatch(v -> v.contains(converter) || v.contains(populator)), RestartLedger.digest().toString());
    }

    /** A processor of the project's own that names the converter contract may hold converters. */
    public static class ConverterRegistry implements BeanPostProcessor {
        final java.util.List<Object> seen = new java.util.ArrayList<>();
        @Override public Object postProcessAfterInitialization(Object bean, String name) {
            if (bean instanceof de.hybris.platform.converters.PopulatorList<?, ?>) seen.add(bean);
            return bean;
        }
    }
    @Test void aConverterThatAProjectProcessorMayHoldKeepsTheRestart() throws Exception {
        Path xml=save.write("beans.xml","<bean class='"+ConverterRegistry.class.getName()+"'/>"
                +"<bean id='converter' class='"+de.hybris.platform.converters.impl.AbstractPopulatingConverter.class.getName()+"'>"
                +"<property name='targetClass' value='"+Unused.class.getName()+"'/></bean>");
        var c=save.context(xml); var factory=c.getDefaultListableBeanFactory();
        Object singleton=factory.getSingleton("converter");
        save.write("beans.xml","<bean class='"+ConverterRegistry.class.getName()+"'/>"); save.reload(xml,c);
        assertSame(singleton,factory.getSingleton("converter"), save.events.toString());
        assertTrue(RestartLedger.digest().stream().anyMatch(v -> v.contains("converter") && v.contains("ConverterRegistry")), RestartLedger.digest().toString());
    }

    /** The SAP Commerce pair of one service, an alias and the default bean it names, deleted in one save. */
    @Test void aCreatedBeanAndTheAliasThatNamesItAreRemovedTogether() throws Exception {
        Path xml=save.write("beans.xml","<bean id='defaultUnused' class='"+Unused.class.getName()+"'/><alias name='defaultUnused' alias='unused'/>");
        var c=save.context(xml); var factory=c.getDefaultListableBeanFactory();
        assertSame(factory.getSingleton("defaultUnused"), c.getBean("unused"));
        save.write("beans.xml",""); save.reload(xml,c);
        assertFalse(c.containsBeanDefinition("defaultUnused"), save.events.toString());
        assertFalse(factory.containsSingleton("defaultUnused"));
        assertFalse(factory.isAlias("unused"), save.events.toString());
        assertThrows(NoSuchBeanDefinitionException.class, () -> c.getBean("unused"));
        assertEquals(java.util.List.of("Nothing from this session needs a restart."), RestartLedger.digest(), save.events.toString());
    }

    public static class OwnInitialization implements InitializingBean {
        @Override public void afterPropertiesSet() { }
    }
    /** An initialization Reclazz does not know may have registered something; its removal keeps the restart. */
    @Test void aCreatedBeanWithItsOwnInitializationKeepsTheRestart() throws Exception {
        Path xml=save.write("beans.xml",bean(OwnInitialization.class,""));
        var c=save.context(xml); var factory=c.getDefaultListableBeanFactory();
        Object singleton=factory.getSingleton("unused");
        save.write("beans.xml",""); save.reload(xml,c);
        assertSame(singleton,factory.getSingleton("unused"), save.events.toString());
        assertTrue(RestartLedger.digest().stream().anyMatch(v -> v.contains("unused") && v.contains("lifecycle role")), RestartLedger.digest().toString());
    }

    public static class Registry implements org.springframework.context.ApplicationContextAware {
        java.util.Map<String, Unused> entries;
        @Override public void setApplicationContext(org.springframework.context.ApplicationContext context) { entries = context.getBeansOfType(Unused.class); }
    }
    public static class Injected {
        @org.springframework.beans.factory.annotation.Autowired(required=false) java.util.List<Unused> all;
    }

    public static class Messaging {
        @org.springframework.context.event.EventListener public void on(org.springframework.context.event.ContextClosedEvent event) { }
    }
    public static class Aware implements org.springframework.context.ApplicationContextAware {
        @Override public void setApplicationContext(org.springframework.context.ApplicationContext context) { }
    }

    @ParameterizedTest @ValueSource(strings={"annotated","aware"})
    void aCreatedBeanThatMayHaveRegisteredItselfKeepsTheRestart(String kind) throws Exception {
        Path xml=save.write("beans.xml",bean(kind.equals("annotated") ? Messaging.class : Aware.class,""));
        var c=save.context(xml); var factory=c.getDefaultListableBeanFactory();
        Object singleton=factory.getSingleton("unused");
        assertNotNull(singleton);
        save.write("beans.xml",""); save.reload(xml,c);
        assertSame(singleton,factory.getSingleton("unused"), save.events.toString());
        assertTrue(RestartLedger.digest().stream().anyMatch(v -> v.contains("unused")),save.events.toString());
    }

    @ParameterizedTest @ValueSource(strings={"registry","byType"})
    void aCreatedBeanSomethingMayStillHoldKeepsTheRestart(String kind) throws Exception {
        save.annotationProcessing = true;
        String holder = "<bean id='holder' class='" + (kind.equals("registry") ? Registry.class : Injected.class).getName() + "'/>";
        Path xml=save.write("beans.xml",bean(Unused.class,"")+holder);
        var c=save.context(xml); var factory=c.getDefaultListableBeanFactory();
        Object singleton=factory.getSingleton("unused");
        assertNotNull(singleton);
        save.write("beans.xml",holder); save.reload(xml,c);
        assertSame(singleton,factory.getSingleton("unused"), save.events.toString());
        assertTrue(RestartLedger.digest().stream().anyMatch(v -> v.contains("unused")),save.events.toString());
    }

    static class PausingFactory extends DefaultListableBeanFactory {
        Runnable atRemoval;
        @Override public void removeBeanDefinition(String name) {
            if (atRemoval!=null && name.equals("unused")) atRemoval.run();
            super.removeBeanDefinition(name);
        }
    }
    @Test void racingLookupCannotPublishSingletonAfterRemoval() throws Exception {
        Path xml=save.write("beans.xml",bean(Unused.class,"lazy-init='true'"));
        var f=new PausingFactory();var c=new GenericApplicationContext(f);save.contexts.add(c);
        load(c,xml);c.refresh();
        var read=new FutureTask<>(() -> c.getBean("unused"));var reader=new Thread(read);
        f.atRemoval=() -> {
            reader.start();
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
            while(System.nanoTime()<until) {
                if(reader.getState()==Thread.State.BLOCKED &&
                        Arrays.stream(reader.getStackTrace()).anyMatch(v->v.getMethodName().equals("markBeanAsCreated"))) return;
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
            throw new AssertionError("lookup did not block at creation admission");
        };
        save.write("beans.xml","");save.reload(xml,c);
        assertFalse(f.containsBeanDefinition("unused"),save.events.toString());
        assertInstanceOf(NoSuchBeanDefinitionException.class,assertThrows(ExecutionException.class,()->read.get(5,TimeUnit.SECONDS)).getCause());
        assertFalse(f.containsSingleton("unused"));
    }
}
