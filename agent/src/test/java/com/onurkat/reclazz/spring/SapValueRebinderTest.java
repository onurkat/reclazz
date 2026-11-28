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
        owner.refresh();
        return owner;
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
        @Value("${sample:default}") String defaulted;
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
            var subjects = List.of("defaulted", "prefixed", "combined", "literalKey", "setTrimmed");
            String reason = "@Value requires restart: expression requires startup placeholder or SpEL resolution";
            for (String member : subjects) RestartLedger.resolve("expressionBean." + member, reason);
            try {
                rebinder.apply(file, List.of(owner), Map.of("sample", "23"), Set.of("sample"), Set.of());
                assertEquals("1", bean.defaulted);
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
}
