/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.ui.RestartLedger;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A bean added by an XML save asks for a restart only when a created singleton could have
 * received it by type: SAP Commerce projects add a new populator, service or job bean in about
 * a third of their XML commits, and most of those are wired by name only.
 */
class XmlAddedBeanConsumersTest {
    @TempDir Path tmp;
    final XmlAliasDiagnosticsTest save = new XmlAliasDiagnosticsTest();
    @BeforeEach void setup() { save.tmp = tmp; save.annotationProcessing = true; save.reset(); }
    @AfterEach void cleanup() { save.close(); }

    public interface Populator { }
    public static class PricePopulator implements Populator { }
    public static class Plain { }
    public static class NamedConsumer {
        private Populator populator;
        public void setPopulator(Populator populator) { this.populator = populator; }
    }
    public static class ListConsumer {
        @Autowired(required = false) List<Populator> populators;
    }
    public static class FieldConsumer {
        @Autowired(required = false) Plain plain;
    }
    public static class Listener implements org.springframework.context.ApplicationListener<org.springframework.context.event.ContextRefreshedEvent> {
        @Override public void onApplicationEvent(org.springframework.context.event.ContextRefreshedEvent event) { }
    }

    public interface Converting<S, T> { }
    public static class AddressConverting implements Converting<String, Integer> { }
    public static class PriceConverting implements Converting<Long, Double> { }
    public static class GenericConsumer {
        @Autowired(required = false) Converting<String, Integer> address;
        @Autowired(required = false) List<Converting<String, Integer>> addresses;
    }

    public static class ResourceConsumer {
        @javax.annotation.Resource Populator existingPopulator;
        @javax.annotation.Resource(name = "existingPopulator") Populator named;
    }

    public interface Restriction { }
    public static class CustomRestriction implements Restriction { }
    /** Collects its entries once, the way SAP Commerce's restriction and field-set registries do. */
    public static class Registry implements org.springframework.context.ApplicationContextAware {
        java.util.Map<String, Restriction> entries;
        @Override public void setApplicationContext(org.springframework.context.ApplicationContext context) {
            entries = context.getBeansOfType(Restriction.class);
        }
    }
    public static class EventMethods {
        @org.springframework.context.event.EventListener public void on(org.springframework.context.event.ContextRefreshedEvent event) { }
    }
    @SuppressWarnings("rawtypes") public static class RawConverting implements Converting { }
    public static class OptionalGeneric {
        @Autowired(required = false) Converting<String, Integer> address;
    }

    public static class Dao {
        final String typeCode; final Plain helper;
        public Dao(String typeCode, Plain helper) { this.typeCode = typeCode; this.helper = helper; }
    }
    public static class Failing {
        public Failing(String value) { throw new IllegalArgumentException("refused " + value); }
    }

    /** Collects through an inherited template method, as OCC's data mapper does. */
    public abstract static class TemplateRegistry implements org.springframework.context.ApplicationContextAware {
        org.springframework.context.ApplicationContext context;
        @Override public void setApplicationContext(org.springframework.context.ApplicationContext context) { this.context = context; init(); }
        void init() { configure(); }
        abstract void configure();
    }
    public static class InheritedRegistry extends TemplateRegistry {
        java.util.Map<String, Restriction> entries;
        @Override void configure() { entries = context.getBeansOfType(Restriction.class); }
    }
    @org.aspectj.lang.annotation.Aspect public static class AuditAspect { }
    public static class AuditAdvisor extends org.springframework.aop.support.StaticMethodMatcherPointcutAdvisor {
        @Override public boolean matches(java.lang.reflect.Method method, Class<?> type) { return false; }
    }

    static String bean(String name, Class<?> type) { return "<bean id='" + name + "' class='" + type.getName() + "'/>"; }

    boolean pending(String name) { return RestartLedger.digest().stream().anyMatch(line -> line.contains(name)); }

    public static class DiscoveryCounter {
        public static int discoveries;

        @net.bytebuddy.asm.Advice.OnMethodEnter(inline = false)
        public static void count(@net.bytebuddy.asm.Advice.Argument(0) Class<?> type,
                                 @net.bytebuddy.asm.Advice.Argument(1) String name) {
            if (type == org.springframework.beans.factory.support.DefaultListableBeanFactory.class
                    && name.equals("getSingletonNames")
                    && XmlBeanRemovalTest.AccessorCounter.onStack(XmlAddedBeanConsumers.class, "receiver"))
                discoveries++;
        }
    }

    @Test void additionsShareMethodDiscoveryAcrossOwnersUntilTheNextSave() throws Exception {
        String base = bean("original", Plain.class);
        Path xml = save.write("shared.xml", base);
        var first = save.context(xml);
        var second = save.context(xml);
        var instrumentation = net.bytebuddy.agent.ByteBuddyAgent.install();
        var strategy = net.bytebuddy.agent.builder.AgentBuilder.RedefinitionStrategy.RETRANSFORMATION;
        var counter = new net.bytebuddy.agent.builder.AgentBuilder.Default()
                .disableClassFormatChanges().with(strategy)
                .type(net.bytebuddy.matcher.ElementMatchers.is(XmlAliasPublication.class))
                .transform((builder, type, loader, module, domain) -> builder.visit(
                        net.bytebuddy.asm.Advice.to(DiscoveryCounter.class).on(net.bytebuddy.matcher.ElementMatchers.named("resolve"))))
                .installOn(instrumentation);
        try {
            DiscoveryCounter.discoveries = 0;
            for (int round = 1; round <= 2; round++) {
                String a = "first" + round, b = "second" + round;
                base += bean(a, Plain.class) + bean(b, Plain.class);
                save.write("shared.xml", base);
                save.reload(xml, first);
                for (var owner : List.of(first, second)) {
                    assertTrue(owner.getBeanFactory().containsSingleton(a), save.events.toString());
                    assertTrue(owner.getBeanFactory().containsSingleton(b), save.events.toString());
                }
                assertEquals(round, DiscoveryCounter.discoveries, "one discovery per save across both owners");
            }
        } finally {
            assertTrue(counter.reset(instrumentation, strategy));
        }
    }

    @Test void laterAdditionSeesAConsumerCreatedEarlierInTheSameSave() throws Exception {
        String base = bean("original", Plain.class);
        Path xml = save.write("live-consumers.xml", base);
        var owner = save.context(xml);
        save.write("live-consumers.xml", base + bean("newConsumer", ListConsumer.class)
                + bean("newPopulator", PricePopulator.class));
        save.reload(xml, owner);
        assertTrue(owner.getBeanFactory().containsSingleton("newConsumer"), save.events.toString());
        assertTrue(owner.getBeanFactory().containsSingleton("newPopulator"), save.events.toString());
        assertTrue(save.events.stream().anyMatch(e -> e.contains("'newConsumer' injects populators by type")), save.events.toString());
        assertTrue(pending("newPopulator"));
    }

    @Test void aBeanWiredOnlyByNameNeedsNoRestart() throws Exception {
        Path xml = save.write("project-spring.xml", "<bean id='consumer' class='" + NamedConsumer.class.getName() + "'/>");
        var warm = save.context(xml);
        save.write("project-spring.xml", "<bean id='consumer' class='" + NamedConsumer.class.getName() + "'/>"
                + bean("customPricePopulator", PricePopulator.class));
        save.reload(xml, warm);
        assertTrue(warm.containsBean("customPricePopulator"));
        assertFalse(pending("customPricePopulator"), RestartLedger.digest() + " " + save.events);
    }

    @Test void anAutowiredCollectionOfItsTypeKeepsTheRestartNote() throws Exception {
        Path xml = save.write("project-spring.xml", bean("consumer", ListConsumer.class));
        var warm = save.context(xml);
        save.write("project-spring.xml", bean("consumer", ListConsumer.class) + bean("customPricePopulator", PricePopulator.class));
        save.reload(xml, warm);
        assertTrue(pending("customPricePopulator"), save.events.toString());
        assertTrue(save.events.stream().anyMatch(e -> e.contains("'consumer' injects populators by type")), save.events.toString());
    }

    @Test void anAutowiredFieldOfAnotherTypeDoesNot() throws Exception {
        Path xml = save.write("project-spring.xml", bean("consumer", FieldConsumer.class) + bean("plain", Plain.class));
        var warm = save.context(xml);
        save.write("project-spring.xml", bean("consumer", FieldConsumer.class) + bean("plain", Plain.class)
                + bean("customPricePopulator", PricePopulator.class));
        save.reload(xml, warm);
        assertFalse(pending("customPricePopulator"), RestartLedger.digest() + " " + save.events);
    }

    @Test void xmlAutowiringByTypeKeepsTheRestartNote() throws Exception {
        String consumer = "<bean id='consumer' class='" + NamedConsumer.class.getName() + "' autowire='byType'/>";
        Path xml = save.write("project-spring.xml", consumer);
        var warm = save.context(xml);
        save.write("project-spring.xml", consumer + bean("customPricePopulator", PricePopulator.class));
        save.reload(xml, warm);
        assertTrue(pending("customPricePopulator"), save.events.toString());
    }

    @Test void aListenerSpringCollectsAtStartupKeepsTheRestartNote() throws Exception {
        Path xml = save.write("project-spring.xml", bean("plain", Plain.class));
        var warm = save.context(xml);
        save.write("project-spring.xml", bean("plain", Plain.class) + bean("customListener", Listener.class));
        save.reload(xml, warm);
        assertTrue(pending("customListener"), save.events.toString());
    }

    @Test void siteTypesIncludeContainersAndIgnoreUnrelatedTypes() throws Exception {
        assertTrue(XmlAddedBeanConsumers.accepts(ListConsumer.class.getDeclaredField("populators").getGenericType(), PricePopulator.class));
        assertFalse(XmlAddedBeanConsumers.accepts(FieldConsumer.class.getDeclaredField("plain").getGenericType(), PricePopulator.class));
        assertTrue(XmlAddedBeanConsumers.accepts(Object.class, PricePopulator.class));
    }

    @Test void aSiteForOtherGenericArgumentsDoesNotTakeIt() throws Exception {
        Path xml = save.write("project-spring.xml", bean("consumer", GenericConsumer.class) + bean("address", AddressConverting.class));
        var warm = save.context(xml);
        save.write("project-spring.xml", bean("consumer", GenericConsumer.class) + bean("address", AddressConverting.class)
                + bean("customPrice", PriceConverting.class));
        save.reload(xml, warm);
        assertFalse(pending("customPrice"), RestartLedger.digest() + " " + save.events);

        save.write("project-spring.xml", bean("consumer", GenericConsumer.class) + bean("address", AddressConverting.class)
                + bean("customPrice", PriceConverting.class) + bean("otherAddress", AddressConverting.class));
        save.reload(xml, warm);
        assertTrue(pending("otherAddress"), "the same generic arguments still match: " + save.events);
    }

    @Test void aResourceSiteResolvedByNameDoesNotTakeIt() throws Exception {
        String base = bean("consumer", ResourceConsumer.class) + bean("existingPopulator", PricePopulator.class);
        Path xml = save.write("project-spring.xml", base);
        var warm = save.context(xml);
        save.write("project-spring.xml", base + bean("customPricePopulator", PricePopulator.class));
        save.reload(xml, warm);
        assertFalse(pending("customPricePopulator"), RestartLedger.digest() + " " + save.events);
    }

    @Test void aRegistryThatLooksItsTypeUpAtStartupKeepsTheRestartNote() throws Exception {
        Path xml = save.write("project-spring.xml", bean("registry", Registry.class));
        var warm = save.context(xml);
        save.write("project-spring.xml", bean("registry", Registry.class) + bean("customRestriction", CustomRestriction.class));
        save.reload(xml, warm);
        assertTrue(pending("customRestriction"), save.events.toString());
        assertTrue(save.events.stream().anyMatch(e -> e.contains("looks up Restriction beans by type")), save.events.toString());
    }

    @Test void aRegistryCollectingThroughAnInheritedTemplateMethodKeepsTheRestartNote() throws Exception {
        Path xml = save.write("project-spring.xml", bean("registry", InheritedRegistry.class));
        var warm = save.context(xml);
        save.write("project-spring.xml", bean("registry", InheritedRegistry.class) + bean("customRestriction", CustomRestriction.class));
        save.reload(xml, warm);
        assertTrue(pending("customRestriction"), save.events.toString());
    }

    @Test void advisorsAndAspectsKeepTheRestartNote() throws Exception {
        for (Class<?> type : List.of(AuditAspect.class, AuditAdvisor.class)) {
            Path xml = save.write("project-spring.xml", bean("plain", Plain.class));
            var warm = save.context(xml);
            save.write("project-spring.xml", bean("plain", Plain.class) + bean("audit", type));
            save.reload(xml, warm);
            assertTrue(pending("audit"), type + ": " + save.events);
            // Removing it again keeps the restart: proxies created since still apply its advice.
            save.write("project-spring.xml", bean("plain", Plain.class));
            save.reload(xml, warm);
            assertTrue(warm.containsBeanDefinition("audit"), type + " is not removed live: " + save.events);
        }
    }

    @Test void eventListenerMethodsKeepTheRestartNote() throws Exception {
        Path xml = save.write("project-spring.xml", bean("plain", Plain.class));
        var warm = save.context(xml);
        save.write("project-spring.xml", bean("plain", Plain.class) + bean("events", EventMethods.class));
        save.reload(xml, warm);
        assertTrue(pending("events"), save.events.toString());
    }

    @Test void aRawGenericBeanStillMatchesASiteWithoutAStrictCandidate() throws Exception {
        Path xml = save.write("project-spring.xml", bean("consumer", OptionalGeneric.class));
        var warm = save.context(xml);
        save.write("project-spring.xml", bean("consumer", OptionalGeneric.class) + bean("raw", RawConverting.class));
        save.reload(xml, warm);
        assertTrue(pending("raw"), save.events.toString());
    }

    @Test void aPrototypeCreatedAtStartupIsInspectedToo() throws Exception {
        String prototype = "<bean id='consumer' class='" + ListConsumer.class.getName() + "' scope='prototype'/>";
        Path xml = save.write("project-spring.xml", prototype);
        var warm = save.context(xml);
        save.write("project-spring.xml", prototype + bean("customPricePopulator", PricePopulator.class));
        save.reload(xml, warm);
        assertTrue(pending("customPricePopulator"), save.events.toString());
    }

    /** Looks its entries up on each call, so a bean added later is found without a restart. */
    public static class OnDemand implements org.springframework.context.ApplicationContextAware {
        org.springframework.context.ApplicationContext context;
        @Override public void setApplicationContext(org.springframework.context.ApplicationContext context) { this.context = context; }
        public int count() { return context.getBeansOfType(Restriction.class).size(); }
    }
    /** Collects in a helper its init method calls. */
    public static class IndirectRegistry {
        @Autowired org.springframework.context.ApplicationContext context;
        java.util.Map<String, Restriction> entries;
        @javax.annotation.PostConstruct public void start() { entries = collect(); }
        private java.util.Map<String, Restriction> collect() { return context.getBeansOfType(Restriction.class); }
    }

    @Test void classFilesThatLookBeansUpAtStartupAreRead() {
        assertTrue(StartupLookups.types(Registry.class, StartupLookups.STARTUP).contains(Restriction.class.getName()));
        assertTrue(StartupLookups.types(OnDemand.class, StartupLookups.STARTUP).isEmpty(), "a lookup on each call does not count");
        assertTrue(StartupLookups.types(IndirectRegistry.class, Set.of("start")).contains(Restriction.class.getName()),
                "a helper called from the init method counts");
        assertTrue(StartupLookups.types(Plain.class, StartupLookups.STARTUP).isEmpty());
    }

    @Test void aRawGenericBeanBesideAStrictCandidateDoesNotMatter() throws Exception {
        String base = bean("consumer", OptionalGeneric.class) + bean("address", AddressConverting.class);
        Path xml = save.write("project-spring.xml", base);
        var warm = save.context(xml);
        save.write("project-spring.xml", base + bean("raw", RawConverting.class));
        save.reload(xml, warm);
        assertFalse(pending("raw"), RestartLedger.digest() + " " + save.events);
    }

    @Test void aSingleSiteAlreadyChosenByNameAmongSeveralIsUnaffected() throws Exception {
        String base = bean("consumer", FieldConsumer.class).replace("FieldConsumer", "FieldConsumer") + bean("plain", Plain.class) + bean("other", Plain.class);
        // The field is named 'plain', so Spring picked the bean of that name among two candidates.
        Path xml = save.write("project-spring.xml", base);
        var warm = save.context(xml);
        save.write("project-spring.xml", base + bean("third", Plain.class));
        save.reload(xml, warm);
        assertFalse(pending("third"), RestartLedger.digest() + " " + save.events);

        save.write("project-spring.xml", base + bean("third", Plain.class) + "<bean id='fourth' primary='true' class='" + Plain.class.getName() + "'/>");
        save.reload(xml, warm);
        assertTrue(pending("fourth"), "a primary candidate would win after a restart: " + save.events);
    }

    @Test void aSecondStrictCandidateCountsEvenAmongManyRawOnes() throws Exception {
        String base = bean("consumer", OptionalGeneric.class) + bean("address", AddressConverting.class)
                + bean("rawOne", RawConverting.class) + bean("rawTwo", RawConverting.class);
        Path xml = save.write("project-spring.xml", base);
        var warm = save.context(xml);
        save.write("project-spring.xml", base + bean("secondAddress", AddressConverting.class));
        save.reload(xml, warm);
        assertTrue(pending("secondAddress"), "a restart would find two matching candidates: " + save.events);
    }

    @Test void aNewBeanWithConstructorArgumentsIsAddedLive() throws Exception {
        Path xml = save.write("project-spring.xml", bean("plain", Plain.class));
        var warm = save.context(xml);
        save.write("project-spring.xml", bean("plain", Plain.class) + "<bean id='customDao' class='" + Dao.class.getName() + "'>"
                + "<constructor-arg value='Product'/><constructor-arg ref='plain'/></bean>");
        save.reload(xml, warm);
        assertTrue(save.events.stream().noneMatch(e -> e.contains("Restart required")), save.events.toString());
        var dao = warm.getBean("customDao", Dao.class);
        assertEquals("Product", dao.typeCode);
        assertSame(warm.getBean("plain"), dao.helper);
        assertFalse(pending("customDao"), RestartLedger.digest().toString());
    }

    @Test void aNewBeanWhoseConstructorFailsIsRolledBack() throws Exception {
        Path xml = save.write("project-spring.xml", bean("plain", Plain.class));
        var warm = save.context(xml);
        save.write("project-spring.xml", bean("plain", Plain.class) + "<bean id='broken' class='" + Failing.class.getName() + "'>"
                + "<constructor-arg value='x'/></bean>");
        save.reload(xml, warm);
        assertTrue(save.events.stream().anyMatch(e -> e.contains("broken") && e.contains("Restart required")), save.events.toString());
        assertFalse(warm.containsBeanDefinition("broken"), "a failed creation leaves no definition");
    }
}
