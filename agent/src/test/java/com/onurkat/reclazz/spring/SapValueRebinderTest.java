/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.ui.RestartLedger;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.PropertyPlaceholderConfigurer;
import org.springframework.beans.factory.config.RuntimeBeanReference;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import static org.junit.jupiter.api.Assertions.*;

class SapValueRebinderTest {
    private final Path file=Path.of("local.properties");
    private final SapValueRebinder rebinder=new SapValueRebinder();

    public static class Sample {
        @Value("${sample}") int number;
        @Value("${other}") int untouched;
        int calls;
        int assigned;
        @Value("${sample}") public void setNumberFromConfig(int next) {
            if (next<0) throw new IllegalArgumentException("negative");
            calls++;
            assigned=next;
        }
    }

    private AnnotationConfigApplicationContext context(String configurerName) {
        return context(configurerName, false);
    }

    private AnnotationConfigApplicationContext context(String configurerName, boolean expressions) {
        return context(configurerName, expressions, false);
    }

    private AnnotationConfigApplicationContext context(String configurerName, boolean expressions, boolean defaults) {
        return context(configurerName, expressions, defaults, false);
    }

    private AnnotationConfigApplicationContext context(String configurerName, boolean expressions, boolean defaults,
                                                       boolean colons) {
        var owner=new AnnotationConfigApplicationContext();
        var properties=new Properties();
        properties.setProperty("sample","1");
        properties.setProperty("other","7");
        owner.getBeanFactory().registerSingleton("hybrisProperties",properties);
        var configurer=new RootBeanDefinition(PropertyPlaceholderConfigurer.class);
        configurer.getPropertyValues().add("properties",new RuntimeBeanReference("hybrisProperties"));
        owner.registerBeanDefinition(configurerName,configurer);
        owner.registerBean("sampleBean",Sample.class);
        if (expressions) owner.registerBean("expressionBean", Expressions.class);
        if (defaults) owner.registerBean("defaultsBean", Defaults.class);
        if (colons) owner.registerBean("colonBean", Colons.class);
        owner.refresh();
        return owner;
    }

    public static class Late {
        @Value("${sample}") int number;
    }

    @Test void anAddedValueRetriesOnThePropertySaveAndRemovingTheMemberClearsItsNote() throws Exception {
        var owner=new AnnotationConfigApplicationContext();
        try (owner) {
            var configurer=new RootBeanDefinition(PropertyPlaceholderConfigurer.class);
            var props=new Properties();
            props.setProperty("other","1");
            owner.getBeanFactory().registerSingleton("hybrisProperties",props);
            configurer.getPropertyValues().add("properties",new RuntimeBeanReference("hybrisProperties"));
            owner.registerBeanDefinition("corePropertyPlaceholderConfigurer",configurer);
            var bean=new Late();
            // Its creation has completed. No injection metadata for this new field was registered at startup.
            owner.registerBeanDefinition("late",new RootBeanDefinition(Late.class));
            owner.getBeanFactory().registerSingleton("late",bean);
            owner.refresh();
            var platform=(com.onurkat.reclazz.platform.PlatformContext)java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(),new Class<?>[]{com.onurkat.reclazz.platform.PlatformContext.class},
                    (p,m,a)-> switch (m.getName()) {
                        case "getPlatformId" -> com.onurkat.reclazz.platform.PlatformContext.Platform.HYBRIS;
                        case "getAllApplicationContexts" -> List.of(owner);
                        default -> throw new UnsupportedOperationException(m.getName());
                    });
            byte[] present;
            try(var in=Late.class.getResourceAsStream("SapValueRebinderTest$Late.class")) { present=in.readAllBytes(); }
            var noField=new org.objectweb.asm.tree.ClassNode();
            new org.objectweb.asm.ClassReader(present).accept(noField,0);
            noField.fields.removeIf(f->f.name.equals("number"));
            var writer=new org.objectweb.asm.ClassWriter(0);
            noField.accept(writer);
            var old=writer.toByteArray();
            AddedInjectionPoints.refresh(platform,Late.class,new com.onurkat.reclazz.transform.KeepBaseline.Input(
                    com.onurkat.reclazz.transform.KeepBaseline.fingerprint(old),present));
            assertEquals(0,bean.number);
            assertTrue(RestartLedger.reasonsFor("late.number").stream().anyMatch(s->s.contains("sample")));
            rebinder.apply(file,List.of(owner),Map.of("sample","13"),Set.of("sample"),Set.of());
            assertEquals(13,bean.number);
            assertTrue(RestartLedger.reasonsFor("late.number").isEmpty());
            rebinder.apply(file,List.of(owner),Map.of(),Set.of(),Set.of("sample"));
            assertFalse(RestartLedger.reasonsFor("late.number").isEmpty());
            AddedInjectionPoints.refresh(platform,Late.class,new com.onurkat.reclazz.transform.KeepBaseline.Input(
                    com.onurkat.reclazz.transform.KeepBaseline.fingerprint(present),old));
            assertTrue(RestartLedger.reasonsFor("late.number").isEmpty());
        } finally {
            for (String reason:RestartLedger.reasonsFor("late.number")) RestartLedger.resolve("late.number",reason);
        }
    }

    @Test void acceptedNativeValueConvertsTheFieldAndInvokesOnlyTheAffectedSetter() {
        try (var owner=context("corePropertyPlaceholderConfigurer")) {
            var bean=owner.getBean(Sample.class);
            assertEquals(1,bean.calls);
            rebinder.apply(file,List.of(owner,owner),Map.of("sample","23"),Set.of("sample"),Set.of());
            assertEquals(23,bean.number);
            assertEquals(23,bean.assigned);
            assertEquals(2,bean.calls);
            assertEquals(7,bean.untouched);
            rebinder.apply(file,List.of(owner),Map.of(),Set.of(),Set.of("sample"));
            assertEquals(23,bean.number);
            assertEquals(2,bean.calls);
        }
    }

    @Test void retriesOnlyTheSetterThatFailedAndForgetsASuccessfulRetry() {
        try (var owner=context("corePropertyPlaceholderConfigurer")) {
            var bean=owner.getBean(Sample.class);
            rebinder.apply(file,List.of(owner),Map.of("sample","-1"),Set.of("sample"),Set.of());
            assertEquals(-1,bean.number);
            assertEquals(1,bean.calls);
            assertEquals(Set.of("sample"),rebinder.pendingKeys(file));
            rebinder.apply(file,List.of(owner),Map.of("sample","2"),Set.of(),Set.of());
            assertEquals(-1,bean.number);
            assertEquals(2,bean.assigned);
            assertEquals(2,bean.calls);
            assertTrue(rebinder.pendingKeys(file).isEmpty());
        }
    }

    public static class Expressions {
        @Value("prefix-${sample}") String prefixed;
        @Value("${sample}${other}") String combined;
        @Value("#{'sample'.toUpperCase()}") String literalKey;
        String assigned;
        int calls;

        @Value("#{'${sample}'.trim()}")
        public void setTrimmed(String value) {
            assigned = value;
            calls++;
        }
    }

    @Test void compoundAnnotationsHoldTheirStartupValuesAndIdentifyEveryAffectedMember() {
        try (var owner = context("corePropertyPlaceholderConfigurer", true)) {
            var bean = owner.getBean(Expressions.class);
            var subjects = List.of("prefixed", "combined", "literalKey", "setTrimmed");
            String reason = "@Value requires restart: expression requires startup placeholder or SpEL resolution";
            for (String member : subjects) RestartLedger.resolve("expressionBean." + member, reason);
            try {
                rebinder.apply(file, List.of(owner), Map.of("sample", "23"), Set.of("sample"), Set.of());
                assertEquals("prefix-1", bean.prefixed);
                assertEquals("17", bean.combined);
                assertEquals("SAMPLE", bean.literalKey);
                assertEquals("1", bean.assigned);
                assertEquals(1, bean.calls);
                for (String member : subjects) {
                    assertTrue(RestartLedger.reasonsFor("expressionBean." + member).contains(reason), member);
                }
            } finally {
                for (String member : subjects) RestartLedger.resolve("expressionBean." + member, reason);
            }
        }
    }

    @Test void nativeValueRequiringExpressionEvaluationLeavesBothConsumersUntouched() {
        try (var owner=context("corePropertyPlaceholderConfigurer")) {
            var bean=owner.getBean(Sample.class);
            rebinder.apply(file,List.of(owner),Map.of("sample","#{1 + 2}"),Set.of("sample"),Set.of());
            assertEquals(1,bean.number);
            assertEquals(1,bean.assigned);
            assertEquals(1,bean.calls);
        }
    }

    @Test void unknownConfigurerRetainsItsOwnValues() {
        try (var owner=context("customConfigurer")) {
            var bean=owner.getBean(Sample.class);
            rebinder.apply(file,List.of(owner),Map.of("sample","23"),Set.of("sample"),Set.of());
            assertEquals(1,bean.number);
            assertEquals(1,bean.assigned);
            assertEquals(1,bean.calls);
        }
    }

    public static class Defaults {
        @Value("${sample:fallback}") String defaulted;
        @Value("${sample:${other}}") String nested;
        @Value("${sample:#{'x'.trim()}}") String computed;
        @Value("${sample:a}b}") String trailing;
        String assigned;
        int calls;

        @Value("${sample:fallback}")
        public void setFromConfig(String value) {
            assigned = value;
            calls++;
        }
    }

    private static final String DEFAULTED = "defaultsBean.defaulted";
    private static final String SETTER = "defaultsBean.setFromConfig";
    private static final List<String> DEFAULT_SUBJECTS = List.of(DEFAULTED, SETTER,
            "defaultsBean.nested", "defaultsBean.computed", "defaultsBean.trailing");
    private static final String EXPRESSION = "@Value requires restart: expression requires startup placeholder or SpEL resolution";
    private static final String REMOVED = "@Value requires restart: removed key; lower configuration layers are unknown";
    private static final String MISSING = "@Value requires restart: native Config value missing or requires expression evaluation";

    private static void forgetDefaults() {
        for (String subject : DEFAULT_SUBJECTS) {
            for (String reason : List.of(EXPRESSION, REMOVED, MISSING)) RestartLedger.resolve(subject, reason);
        }
    }

    @Test void literalDefaultOnAChangedKeyTakesTheNewNativeValueOnFieldAndSetter() {
        forgetDefaults();
        try (var owner = context("corePropertyPlaceholderConfigurer", false, true)) {
            var bean = owner.getBean(Defaults.class);
            assertEquals("1", bean.defaulted);
            assertEquals(1, bean.calls);
            rebinder.apply(file, List.of(owner), Map.of("sample", "23"), Set.of("sample"), Set.of());
            assertEquals("23", bean.defaulted);
            assertEquals("23", bean.assigned);
            assertEquals(2, bean.calls);
            assertTrue(RestartLedger.reasonsFor(DEFAULTED).isEmpty(), DEFAULTED);
            assertTrue(RestartLedger.reasonsFor(SETTER).isEmpty(), SETTER);
            // A default holding another placeholder, SpEL or a closing brace keeps its startup value.
            assertEquals("1", bean.nested);
            assertEquals("1", bean.computed);
            assertEquals("1b}", bean.trailing);
            for (String member : List.of("nested", "computed", "trailing")) {
                assertTrue(RestartLedger.reasonsFor("defaultsBean." + member).contains(EXPRESSION), member);
            }
        } finally {
            forgetDefaults();
        }
    }

    @Test void removedKeyWithALiteralDefaultStillNamesTheRestart() {
        forgetDefaults();
        try (var owner = context("corePropertyPlaceholderConfigurer", false, true)) {
            var bean = owner.getBean(Defaults.class);
            rebinder.apply(file, List.of(owner), Map.of(), Set.of(), Set.of("sample"));
            assertEquals("1", bean.defaulted);
            assertEquals("1", bean.assigned);
            assertEquals(1, bean.calls);
            assertTrue(RestartLedger.reasonsFor(DEFAULTED).contains(REMOVED), DEFAULTED);
            assertTrue(RestartLedger.reasonsFor(SETTER).contains(REMOVED), SETTER);
        } finally {
            forgetDefaults();
        }
    }

    @Test void changedKeyWithoutANativeValueKeepsTheDefaultedStartupValue() {
        forgetDefaults();
        try (var owner = context("corePropertyPlaceholderConfigurer", false, true)) {
            var bean = owner.getBean(Defaults.class);
            rebinder.apply(file, List.of(owner), Map.of(), Set.of("sample"), Set.of());
            assertEquals("1", bean.defaulted);
            assertEquals(1, bean.calls);
            assertTrue(RestartLedger.reasonsFor(DEFAULTED).contains(MISSING), DEFAULTED);
            assertTrue(RestartLedger.reasonsFor(SETTER).contains(MISSING), SETTER);
        } finally {
            forgetDefaults();
        }
    }

    public static class Colons {
        // Spring splits at the first ':', so both read key "a" with defaults "b:def" and "b".
        @Value("${a:b:def}") String defaulted;
        @Value("${a:b}") String exact;
    }

    @Test void changedKeyContainingTheSeparatorIsHeldBecauseSpringReadsAnotherKey() {
        String reason = "@Value requires restart: key contains the ':' placeholder separator";
        var subjects = List.of("colonBean.defaulted", "colonBean.exact");
        for (String subject : subjects) RestartLedger.resolve(subject, reason);
        try (var owner = context("corePropertyPlaceholderConfigurer", false, false, true)) {
            var bean = owner.getBean(Colons.class);
            assertEquals("b:def", bean.defaulted);
            assertEquals("b", bean.exact);
            rebinder.apply(file, List.of(owner), Map.of("a:b", "new"), Set.of("a:b"), Set.of());
            assertEquals("b:def", bean.defaulted);
            assertEquals("b", bean.exact);
            for (String subject : subjects) assertTrue(RestartLedger.reasonsFor(subject).contains(reason), subject);
        } finally {
            for (String subject : subjects) RestartLedger.resolve(subject, reason);
        }
    }
}
