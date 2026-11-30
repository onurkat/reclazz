/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.ui.RestartLedger;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Boot 3 and Boot 4 bind a class with a single parameterized constructor
 * through that constructor, with no annotation at all. Such a bean has nothing
 * to write a new value into, so a save that claims to have rebound it while it
 * keeps the old value is the bug this guards.
 */
public class ImmutablePropertiesRebindTest {

    @ConfigurationProperties("app")
    public static class AppProps {
        private final String url;
        public AppProps(String url) { this.url = url; }
        public String getUrl() { return url; }
    }

    /** Built from the properties once; keeps what it read. */
    public static class Client {
        static final java.util.concurrent.atomic.AtomicInteger closed = new java.util.concurrent.atomic.AtomicInteger();
        final String baseUrl;
        Client(String baseUrl) { this.baseUrl = baseUrl; }
        public void close() { closed.incrementAndGet(); }
    }

    /** Keeps the properties bean and reads it on every call. */
    public static class Reader {
        @org.springframework.beans.factory.annotation.Autowired AppProps props;
        String url() { return props.getUrl(); }
    }

    /** Constructor injection that keeps the reference: re-pointed to the new instance, not named. */
    public static class HoldingService {
        private final AppProps props;
        public HoldingService(AppProps props) { this.props = props; }
        String url() { return props.getUrl(); }
    }

    /** Reads the properties inside its @Bean method: the product is named, the class is not. */
    @Configuration(proxyBeanMethods = false)
    static class FieldConfig {
        @org.springframework.beans.factory.annotation.Autowired AppProps props;
        @Bean Client configClient() { return new Client(props.getUrl()); }
        /** Made by the same class, but never reads the properties: not named. */
        @Bean StringBuilder configUnrelated() { return new StringBuilder("constant"); }
    }

    /** Has nothing to do with the properties bean. */
    public static class Unrelated { }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(AppProps.class)
    static class Config {
        @Bean(destroyMethod = "close") Client client(AppProps props) { return new Client(props.getUrl()); }
        @Bean Reader reader() { return new Reader(); }
        @Bean Unrelated unrelated() { return new Unrelated(); }
    }

    static AnnotationConfigApplicationContext context() {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("original", Map.of("app.url", "http://old")));
        context.register(Config.class, HoldingService.class, FieldConfig.class);
        context.refresh();
        return context;
    }

    @Test void aSingleConstructorClassTakesTheNewValue() {
        try (var context = context()) {
            var outcome = new SpringPropertyRebinder(List.of(context)).apply(Map.of("app.url", "http://new"));
            assertEquals(PropertyChangeOutcome.State.APPLIED, outcome.state(), outcome.findings().toString());
            assertEquals("http://new", context.getBean(AppProps.class).getUrl());
        }
    }

    @Test void aBeanBuiltFromThePropertiesIsNamedAsKeepingTheOldValues() {
        RestartLedger.clear();
        Client.closed.set(0);
        try (var context = context()) {
            Object client = context.getBean("client");
            var outcome = new SpringPropertyRebinder(List.of(context)).apply(Map.of("app.url", "http://new"));
            assertEquals(PropertyChangeOutcome.State.APPLIED, outcome.state(), outcome.findings().toString());
            // Only the properties bean is replaced: the client keeps running with what it read.
            assertSame(client, context.getBean("client"));
            assertEquals(0, Client.closed.get(), "the save destroyed a bean built from the properties");
            assertEquals("http://new", context.getBean(Reader.class).url());
            String notices = String.join("\n", outcome.notices());
            assertTrue(outcome.notices().stream().anyMatch(n -> n.startsWith("client ")), notices);
            assertFalse(notices.contains("unrelated"), notices);
            assertFalse(notices.contains("reader"), notices);
            assertEquals("http://new", context.getBean(HoldingService.class).url());
            List<String> named = outcome.notices().stream().map(n -> n.substring(0, n.indexOf(' '))).sorted().toList();
            assertEquals(List.of("client", "configClient"), named, notices);
            String pending = String.join("\n", RestartLedger.digest());
            assertTrue(pending.contains("client"), pending);
            assertFalse(pending.contains("unrelated"), pending);
        } finally {
            RestartLedger.clear();
        }
    }
}
