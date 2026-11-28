/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import java.nio.file.Path;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.SmartInitializingSingleton;

import static org.junit.jupiter.api.Assertions.*;

class XmlPolicyReloadTest {
    @TempDir Path temp;
    final XmlAliasDiagnosticsTest save = new XmlAliasDiagnosticsTest();

    @BeforeEach void setUp() { save.tmp = temp; save.reset(); }
    @AfterEach void tearDown() { save.close(); }

    public static class Value {}
    public static class Holder {
        Value value;
        public void setValue(Value value) { this.value = value; }
    }
    public static class Startup implements SmartInitializingSingleton {
        int calls;
        public void afterSingletonsInstantiated() { calls++; }
    }

    public static class Injections {
        @org.springframework.beans.factory.annotation.Autowired Value field;
        Value setterValue;
        int calls;
        @org.springframework.beans.factory.annotation.Autowired
        public void setSelected(Value value) { setterValue=value; calls++; }
    }

    public static class Other {}
    public static class Independent {
        @org.springframework.beans.factory.annotation.Autowired Other value;
    }

    private Path candidates(String a, String b, String extra) throws Exception {
        return save.write("choices.xml",
                "<bean id='injectionProcessor' class='org.springframework.beans.factory.annotation.AutowiredAnnotationBeanPostProcessor'/>"
                + "<bean id='a' class='" + Value.class.getName() + "' " + a + "/>"
                + "<bean id='b' class='" + Value.class.getName() + "' " + b + "/>"
                + "<bean id='consumer' class='" + Injections.class.getName() + "'/>"
                + "<bean id='other' class='" + Other.class.getName() + "'/>"
                + "<bean id='independent' class='" + Independent.class.getName() + "'/>" + extra);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void existingFieldAndSetterFollowNativePolicySelection(boolean primary) throws Exception {
        String chosen = primary ? "primary='true'" : "autowire-candidate='true'";
        String other = primary ? "primary='false'" : "autowire-candidate='false'";
        Path file = candidates(chosen, other, "");
        var warm=save.context(file);
        var retained=warm.getBean(Injections.class);
        var independent=warm.getBean(Independent.class);
        Object unrelated=independent.value;
        assertSame(warm.getBean("a"),retained.field);
        candidates(other,chosen,"");
        save.reload(file,warm);
        var cold=save.context(file);
        assertSame(warm.getBean("b"),retained.field);
        assertSame(retained.field,retained.setterValue);
        assertSame(retained,warm.getBean(Injections.class));
        assertSame(unrelated,independent.value);
        var later = new Injections();
        warm.getAutowireCapableBeanFactory().autowireBean(later);
        assertSame(warm.getBean("b"),later.field);
        assertSame(warm.getBean("b"),later.setterValue);
        assertEquals(cold.getBeanFactory().getBeanDefinition("b").isPrimary(),
                warm.getBeanFactory().getMergedBeanDefinition("b").isPrimary());
        assertEquals(cold.getBeanFactory().getBeanDefinition("b").isAutowireCandidate(),
                warm.getBeanFactory().getMergedBeanDefinition("b").isAutowireCandidate());
        assertSame(cold.getBean("b"),cold.getBean(Injections.class).field);
        assertSame(cold.getBean("b"),cold.getBean(Injections.class).setterValue);
    }

    @Test void ambiguousCandidateLeavesDefinitionAndConsumersAtTheirOldValues() throws Exception {
        Path file=candidates("primary='true'", "", "");
        var warm=save.context(file);
        var held=warm.getBean(Injections.class);
        candidates("primary='true'", "primary='true'", "");
        save.reload(file,warm);
        var failure=assertThrows(org.springframework.beans.BeansException.class,()->save.context(file));
        assertInstanceOf(org.springframework.beans.factory.NoUniqueBeanDefinitionException.class,failure.getMostSpecificCause());
        assertFalse(warm.getBeanFactory().getBeanDefinition("b").isPrimary());
        assertSame(warm.getBean("a"),held.field);
        assertSame(held.field,held.setterValue);
        assertTrue(save.events.stream().anyMatch(e -> e.contains("restart") && (e.contains("primary") || e.contains("candidate"))));
    }

    @Test void explicitXmlSetterKeepsItsNamedReferenceAcrossASelectionChange() throws Exception {
        String explicit = "<bean id='explicit' class='" + Injections.class.getName()
                + "'><property name='selected' ref='a'/></bean>";
        Path file = candidates("primary='true'", "", explicit);
        var warm = save.context(file);
        Injections held = warm.getBean("explicit", Injections.class);
        candidates("", "primary='true'", explicit);
        save.reload(file, warm);
        var cold = save.context(file);
        for (var context : java.util.List.of(warm, cold)) {
            Injections result = context.getBean("explicit", Injections.class);
            assertSame(context.getBean("b"),result.field);
            assertSame(context.getBean("a"),result.setterValue);
        }
        assertSame(held,warm.getBean("explicit"));
    }

    @Test void noRemainingCandidatePreservesAllOwnersAndReportsNativeFailure() throws Exception {
        Path file = candidates("autowire-candidate='true'", "autowire-candidate='false'", "");
        var first = save.context(file);
        var second = save.context(file);
        candidates("autowire-candidate='false'", "autowire-candidate='false'", "");
        save.reload(file, first);
        var error = assertThrows(org.springframework.beans.BeansException.class, () -> save.context(file));
        assertInstanceOf(org.springframework.beans.factory.NoSuchBeanDefinitionException.class, error.getMostSpecificCause());
        for (var context : java.util.List.of(first, second)) {
            assertTrue(context.getBeanFactory().getBeanDefinition("a").isAutowireCandidate());
            assertSame(context.getBean("a"), context.getBean(Injections.class).field);
            assertSame(context.getBean("a"), context.getBean(Injections.class).setterValue);
        }
        assertTrue(save.events.stream().anyMatch(e -> e.contains("restart") && e.contains("NoSuchBeanDefinitionException")),
                save.events.toString());
    }

    public static class ProviderConsumer {
        @org.springframework.beans.factory.annotation.Autowired
        org.springframework.beans.factory.ObjectProvider<Value> values;
    }

    @Test void aPreviouslyUsedProviderKeepsItsResolutionOrHoldsTheWholeEdit() throws Exception {
        String provider="<bean id='provider' class='" + ProviderConsumer.class.getName() + "'/>";
        Path file=candidates("primary='true'", "", provider);
        var warm=save.context(file);
        var handle=warm.getBean(ProviderConsumer.class).values;
        var before=handle.getObject();
        assertSame(warm.getBean("a"),before);
        candidates("", "primary='true'", provider);
        save.reload(file,warm);
        var cold=save.context(file);
        assertSame(cold.getBean("b"),cold.getBean(ProviderConsumer.class).values.getObject());
        boolean held=save.events.stream().anyMatch(e -> e.contains("restart") && e.contains("provider"));
        if (held) {
            assertTrue(warm.getBeanFactory().getBeanDefinition("a").isPrimary());
            assertFalse(warm.getBeanFactory().getBeanDefinition("b").isPrimary());
            assertSame(before,handle.getObject());
            assertSame(before,warm.getBean(Injections.class).field);
        } else {
            assertFalse(warm.getBeanFactory().getBeanDefinition("a").isPrimary());
            assertTrue(warm.getBeanFactory().getBeanDefinition("b").isPrimary());
            assertSame(warm.getBean("b"),handle.getObject());
            assertSame(handle.getObject(),warm.getBean(Injections.class).field);
        }
    }

    private Path definitions(boolean lazy, String rest) throws Exception {
        return save.write("policy.xml", "<bean id='target' class='" + Value.class.getName()
                + "' lazy-init='" + lazy + "'/>" + rest);
    }

    private String holder() {
        return "<bean id='holder' class='" + Holder.class.getName()
                + "'><property name='value' ref='target'/></bean>";
    }

    @Test void eagerToLazyKeepsTheIdentityOfAnEagerXmlDependency() throws Exception {
        Path file = definitions(false, holder());
        var warm = save.context(file);
        var held = warm.getBean(Holder.class).value;
        definitions(true, holder());
        save.reload(file, warm);
        var cold = save.context(file);
        for (var ctx : java.util.List.of(warm,cold)) {
            var factory = ctx.getBeanFactory();
            assertTrue(factory.getBeanDefinition("target").isLazyInit());
            assertTrue(factory.getMergedBeanDefinition("target").isLazyInit());
            assertTrue(factory.containsSingleton("target"));
            assertSame(ctx.getBean("target"),ctx.getBean(Holder.class).value);
        }
        assertSame(held, warm.getBean("target"));
    }

    @Test void eagerToLazyKeepsAnAutowiredDependencyCreatedByAnEagerSingleton() throws Exception {
        String extra="<bean id='injectionProcessor' class='org.springframework.beans.factory.annotation.AutowiredAnnotationBeanPostProcessor'/>"
                + "<bean id='dependent' class='"+Injections.class.getName()+"'/>";
        Path file=definitions(false, extra);
        var warm=save.context(file);
        Object held=warm.getBean(Injections.class).field;
        definitions(true,extra);
        save.reload(file,warm);
        var cold=save.context(file);
        assertTrue(warm.getBeanFactory().getMergedBeanDefinition("target").isLazyInit(), save.events.toString());
        assertTrue(cold.getBeanFactory().containsSingleton("target"));
        assertSame(held,warm.getBean(Injections.class).field);
        assertSame(warm.getBean("target"),warm.getBean(Injections.class).setterValue);
    }

    @Test void eagerToLazyHoldsIfFreshStartupWouldLeaveTargetCold() throws Exception {
        Path file = definitions(false, "");
        var warm = save.context(file);
        Object old = warm.getBean("target");
        definitions(true, "");
        save.reload(file, warm);
        var cold = save.context(file);
        assertFalse(cold.getBeanFactory().containsSingleton("target"));
        assertFalse(warm.getBeanFactory().getBeanDefinition("target").isLazyInit());
        assertSame(old,warm.getBean("target"));
        assertTrue(save.events.stream().anyMatch(e -> e.contains("target") && e.contains("restart")));
    }

    @Test void eagerToLazyCannotRelyOnAHolderRemovedInTheSameSave() throws Exception {
        Path file = definitions(false, holder());
        var warm = save.context(file);
        assertTrue(warm.getBeanFactory().containsSingleton("holder"));
        definitions(true, "");
        save.reload(file, warm);
        var cold = save.context(file);
        assertFalse(cold.getBeanFactory().containsSingleton("target"));
        assertFalse(warm.getBeanFactory().getBeanDefinition("target").isLazyInit());
        assertTrue(save.events.stream().anyMatch(e -> e.contains("target") && e.contains("restart")));
    }

    @Test void lazyToEagerUpdatesTheDefinitionOfAnAlreadyCreatedPlainSingleton() throws Exception {
        Path file = definitions(true, "");
        var warm = save.context(file);
        Object held = warm.getBean("target");
        definitions(false, "");
        save.reload(file, warm);
        var cold = save.context(file);
        assertFalse(warm.getBeanFactory().getBeanDefinition("target").isLazyInit());
        assertFalse(warm.getBeanFactory().getMergedBeanDefinition("target").isLazyInit());
        assertTrue(cold.getBeanFactory().containsSingleton("target"));
        assertSame(held, warm.getBean("target"));
    }

    @Test void lazyToEagerInheritedFromTheXmlDefaultUpdatesAnAlreadyCreatedSingleton() throws Exception {
        Path file = save.write("default.xml", "<bean id='target' class='" + Value.class.getName() + "'/>");
        String initial = java.nio.file.Files.readString(file).replace("<beans ", "<beans default-lazy-init='true' ");
        java.nio.file.Files.writeString(file, initial);
        var warm = save.context(file);
        assertFalse(warm.getBeanFactory().containsSingleton("target"));
        Object held = warm.getBean("target");
        java.nio.file.Files.writeString(file, initial.replace("default-lazy-init='true'", "default-lazy-init='false'"));
        save.reload(file, warm);
        var cold = save.context(file);
        assertTrue(cold.getBeanFactory().containsSingleton("target"));
        assertFalse(warm.getBeanFactory().getMergedBeanDefinition("target").isLazyInit());
        assertSame(held, warm.getBean("target"));
    }

    public static class Observer implements SmartInitializingSingleton, org.springframework.beans.factory.BeanFactoryAware {
        private org.springframework.beans.factory.config.ConfigurableBeanFactory factory;
        boolean sawTarget;
        @Override public void setBeanFactory(org.springframework.beans.factory.BeanFactory beanFactory) {
            factory = (org.springframework.beans.factory.config.ConfigurableBeanFactory) beanFactory;
        }
        @Override public void afterSingletonsInstantiated() { sawTarget = factory.containsSingleton("target"); }
    }

    @Test void lazyToEagerHoldsIfAnUnrelatedStartupObserverWouldSeeADifferentState() throws Exception {
        String observer = "<bean id='observer' class='" + Observer.class.getName() + "'/>";
        Path file = definitions(true, observer);
        var warm = save.context(file);
        definitions(false, observer);
        save.reload(file, warm);
        var cold = save.context(file);
        assertTrue(cold.getBean(Observer.class).sawTarget);
        assertFalse(warm.getBean(Observer.class).sawTarget);
        assertFalse(warm.getBeanFactory().containsSingleton("target"));
        assertTrue(warm.getBeanFactory().getBeanDefinition("target").isLazyInit());
        assertTrue(save.events.stream().anyMatch(e -> e.contains("restart") && e.contains("target")));
    }

    @Test void startupCallbackNeedsItsOriginalPhase() throws Exception {
        String body="<bean id='startup' class='"+Startup.class.getName()+"' lazy-init='true'/>";
        Path file=save.write("phase.xml",body);
        var warm=save.context(file);
        save.write("phase.xml",body.replace("lazy-init='true'","lazy-init='false'"));
        save.reload(file,warm);
        var cold=save.context(file);
        assertFalse(warm.getBeanFactory().containsSingleton("startup"));
        assertTrue(warm.getBeanFactory().getBeanDefinition("startup").isLazyInit());
        assertEquals(1,cold.getBean(Startup.class).calls);
        assertTrue(save.events.stream().anyMatch(e -> e.contains("startup") && e.contains("restart")));
    }
}
