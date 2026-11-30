/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.ui.RestartLedger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.ConstructorBinding;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Boot 2.7: a class-level {@code @ConstructorBinding} binds through the
 * constructor just as a record does, and a bean built from a rebound properties
 * bean is named instead of passing silently as applied.
 */
public class ImmutablePropertiesBootTwoTest {

    @ConfigurationProperties("imm")
    @ConstructorBinding
    public static class ClassBound {
        private final String url;
        public ClassBound(String url) { this.url = url; }
        public String getUrl() { return url; }
    }

    @ConfigurationProperties("mut")
    public static class Mutable {
        private String url;
        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
    }

    public static class Client {
        final String baseUrl;
        Client(String baseUrl) { this.baseUrl = baseUrl; }
    }

    /** Takes the properties bean through its constructor and copies a value out. */
    public static class ConstructorConsumer {
        final String url;
        public ConstructorConsumer(Mutable properties) { this.url = properties.getUrl(); }
    }

    /** Keeps the properties bean and reads it on every call: sees rebound values. */
    public static class FieldReader {
        @Autowired Mutable properties;
        String url() { return properties.getUrl(); }
    }

    public static class Unrelated { }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({ClassBound.class, Mutable.class})
    static class Config {
        @Bean Client immutableClient(ClassBound properties) { return new Client(properties.getUrl()); }
        @Bean Client mutableClient(Mutable properties) { return new Client(properties.getUrl()); }
        @Bean ConstructorConsumer constructorConsumer(Mutable properties) { return new ConstructorConsumer(properties); }
        @Bean FieldReader fieldReader() { return new FieldReader(); }
        @Bean Unrelated unrelated() { return new Unrelated(); }
        /** Not a pool the pool check can switch: it keeps the URL it was given, so it is named. */
        @Bean javax.sql.DataSource plainDataSource(Mutable properties) {
            return new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:h2:mem:" + properties.getUrl());
        }
        /** A HikariCP pool is the pool check's to match and switch, not this notice's. */
        @Bean com.zaxxer.hikari.HikariDataSource hikariPool(Mutable properties) {
            var pool = new com.zaxxer.hikari.HikariDataSource();
            pool.setJdbcUrl("jdbc:h2:mem:" + properties.getUrl().replace(':', '_'));
            return pool;
        }
        /** Keeps the properties bean it was built with and reads it later: sees the rebound values. */
        @Bean Holder holder(Mutable properties) { return new Holder(properties); }
    }

    public static class Holder {
        final Mutable properties;
        Holder(Mutable properties) { this.properties = properties; }
    }

    /** Constructor injection that keeps the reference, the common service style. */
    public static class HoldingService {
        private final Mutable properties;
        public HoldingService(Mutable properties) { this.properties = properties; }
        String url() { return properties.getUrl(); }
    }

    /** Reads the properties inside its @Bean method through an injected field. */
    @Configuration(proxyBeanMethods = false)
    static class FieldConfig {
        @Autowired Mutable properties;
        @Bean Client fieldConfigClient() { return new Client(properties.getUrl()); }
        /** Made by the same class, but never reads the properties: not named. */
        @Bean Unrelated fieldConfigUnrelated() { return new Unrelated(); }
        /** Reads the properties through a helper of the same class: named. */
        @Bean Client helperClient() { return buildClient(); }
        private Client buildClient() { return new Client(properties.getUrl()); }
    }

    /** The same, with the properties injected through its constructor. */
    @Configuration(proxyBeanMethods = false)
    static class CtorConfig {
        private final Mutable properties;
        CtorConfig(Mutable properties) { this.properties = properties; }
        @Bean Client ctorConfigClient() { return new Client(properties.getUrl()); }
        @Bean StringBuilder ctorConfigUnrelated() { return new StringBuilder("constant"); }
    }

    static AnnotationConfigApplicationContext context() {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("original",
                Map.of("imm.url", "http://old", "mut.url", "http://old")));
        context.register(Config.class);
        context.refresh();
        return context;
    }

    @BeforeEach @AfterEach void clearLedger() { RestartLedger.clear(); }

    @Test void aClassLevelConstructorBindingTakesTheNewValue() {
        try (var context = context()) {
            var outcome = new SpringPropertyRebinder(List.of(context)).apply(Map.of("imm.url", "http://new"));
            assertEquals(PropertyChangeOutcome.State.APPLIED, outcome.state(), outcome.findings().toString());
            assertEquals("http://new", context.getBean(ClassBound.class).getUrl());
        }
    }

    @Test void beansBuiltFromAReboundPropertiesBeanAreNamed() {
        try (var context = context()) {
            var outcome = new SpringPropertyRebinder(List.of(context)).apply(Map.of("mut.url", "http://new"));
            assertEquals(PropertyChangeOutcome.State.APPLIED, outcome.state(), outcome.findings().toString());
            assertEquals("http://new", context.getBean(Mutable.class).getUrl());
            assertEquals("http://new", context.getBean(FieldReader.class).url());

            String notices = String.join("\n", outcome.notices());
            assertTrue(notices.contains("mutableClient was built from the \"mut\" properties at startup"), notices);
            assertTrue(notices.contains("constructorConsumer"), notices);
            assertFalse(notices.contains("fieldReader"), notices);
            assertFalse(notices.contains("unrelated"), notices);
            assertFalse(notices.contains("immutableClient"), notices);
            assertTrue(outcome.notices().stream().anyMatch(n -> n.startsWith("plainDataSource ")), notices);
            assertFalse(notices.contains("hikariPool"), notices);
            assertFalse(notices.contains("holder"), notices);

            String pending = String.join("\n", RestartLedger.digest());
            assertTrue(pending.contains("mutableClient"), pending);
            assertTrue(pending.contains("constructorConsumer"), pending);
            assertFalse(pending.contains("fieldReader"), pending);
            assertFalse(pending.contains("unrelated"), pending);
        }
    }

    /**
     * Who keeps the properties bean sees the rebound values and is not named;
     * a configuration class is never named itself, the beans its @Bean methods
     * built from the properties are. A starter outside Spring's own packages is
     * the application's, even in an "autoconfigure" package.
     */
    @Test void holdersAreSparedAndConfigurationProductsAreNamed() {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("original",
                Map.of("imm.url", "http://old", "mut.url", "http://old")));
        context.register(Config.class, HoldingService.class, FieldConfig.class, CtorConfig.class,
                com.onurkat.reclazz.spring.autoconfigure.StarterClientConfiguration.class);
        context.refresh();
        try (context) {
            var outcome = new SpringPropertyRebinder(List.of(context)).apply(Map.of("mut.url", "http://new"));
            assertEquals(PropertyChangeOutcome.State.APPLIED, outcome.state(), outcome.findings().toString());
            assertEquals("http://new", context.getBean(HoldingService.class).url());
            List<String> named = outcome.notices().stream().map(n -> n.substring(0, n.indexOf(' '))).sorted().toList();
            assertEquals(List.of("constructorConsumer", "ctorConfigClient", "fieldConfigClient", "helperClient",
                    "mutableClient", "plainDataSource", "starterClient"), named, outcome.notices().toString());
        }
    }

    /** A client that owns a resource: closing it while others hold it is the failure to avoid. */
    public static class ClosingClient {
        static final java.util.concurrent.atomic.AtomicInteger closed = new java.util.concurrent.atomic.AtomicInteger();
        final String baseUrl;
        ClosingClient(String baseUrl) { this.baseUrl = baseUrl; }
        public void close() { closed.incrementAndGet(); }
    }

    /** Keeps the value object and reads it on every call. */
    public static class ImmutableReader {
        @Autowired ClassBound properties;
        String url() { return properties.getUrl(); }
    }

    @Configuration(proxyBeanMethods = false)
    static class ValueObjectConsumers {
        @Bean(destroyMethod = "close") ClosingClient closingClient(ClassBound properties) {
            return new ClosingClient(properties.getUrl());
        }
        @Bean ImmutableReader immutableReader() { return new ImmutableReader(); }
        /** Keeps the value object: re-pointed to the new one, so it is current and not named. */
        @Bean ImmutableHolder immutableHolder(ClassBound properties) { return new ImmutableHolder(properties); }
    }

    public static class ImmutableHolder {
        final ClassBound properties;
        ImmutableHolder(ClassBound properties) { this.properties = properties; }
    }

    @Test void replacingAValueObjectLeavesTheBeansBuiltFromItRunning() {
        ClosingClient.closed.set(0);
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("original",
                Map.of("imm.url", "http://old", "mut.url", "http://old")));
        context.register(Config.class, ValueObjectConsumers.class);
        context.refresh();
        try (context) {
            Object client = context.getBean("immutableClient");
            Object closing = context.getBean("closingClient");
            var outcome = new SpringPropertyRebinder(List.of(context)).apply(Map.of("imm.url", "http://new"));
            assertEquals(PropertyChangeOutcome.State.APPLIED, outcome.state(), outcome.findings().toString());

            // The properties bean is new; the beans built from it are the same,
            // still running, and named for a restart.
            assertEquals("http://new", context.getBean(ClassBound.class).getUrl());
            assertEquals("http://new", context.getBean(ImmutableReader.class).url());
            assertSame(client, context.getBean("immutableClient"));
            assertSame(closing, context.getBean("closingClient"));
            assertEquals("http://old", ((ClosingClient) closing).baseUrl);
            assertEquals(0, ClosingClient.closed.get(), "a dependent was destroyed by the save");

            String notices = String.join("\n", outcome.notices());
            assertTrue(outcome.notices().stream().anyMatch(n -> n.startsWith("immutableClient ")), notices);
            assertTrue(outcome.notices().stream().anyMatch(n -> n.startsWith("closingClient ")), notices);
            assertFalse(outcome.notices().stream().anyMatch(n -> n.startsWith("immutableReader ")), notices);
            assertEquals("http://new", context.getBean(ImmutableHolder.class).properties.getUrl());
            assertFalse(outcome.notices().stream().anyMatch(n -> n.startsWith("immutableHolder ")), notices);
            assertFalse(outcome.notices().stream().anyMatch(n -> n.startsWith("mutableClient ")), notices);
            assertTrue(String.join("\n", RestartLedger.digest()).contains("closingClient"));

            // The dependency graph survives, so a second save still finds them.
            var second = new SpringPropertyRebinder(List.of(context)).apply(Map.of("imm.url", "http://newer"));
            assertEquals("http://newer", context.getBean(ClassBound.class).getUrl());
            assertTrue(second.notices().stream().anyMatch(n -> n.startsWith("closingClient ")), second.notices().toString());
            assertEquals(0, ClosingClient.closed.get());
        }
        assertEquals(1, ClosingClient.closed.get(), "closing the context still closes the client once");
    }

    /** Without Boot's own answer, a class that cannot be built empty is not trusted to the post-processor. */
    @Test void anUnknownBindMethodIsNotGuessedAsRebindable() {
        try (var context = new GenericApplicationContext()) {
            context.refresh();
            assertNull(SpringPropertyRebinder.boundThroughConstructor(context, "x", new ClassBoundWithoutMark("u")));
            assertEquals(Boolean.FALSE, SpringPropertyRebinder.boundThroughConstructor(context, "y", new Mutable()));
        }
    }

    public static class ClassBoundWithoutMark {
        final String url;
        public ClassBoundWithoutMark(String url) { this.url = url; }
    }

    /** An application bean built from Boot's own properties: still the application's to restart. */
    @Configuration(proxyBeanMethods = false)
    static class BuiltFromBootProperties {
        @Bean Client dateFormatClient(org.springframework.boot.autoconfigure.jackson.JacksonProperties jackson) {
            return new Client(jackson.getDateFormat());
        }
        @Bean Client poolClient(org.springframework.boot.autoconfigure.task.TaskExecutionProperties task) {
            return new Client(String.valueOf(task.getPool().getCoreSize()));
        }
        /** A Spring type, but the application built it: still named. */
        @Bean org.springframework.web.client.RestTemplate restTemplate(
                org.springframework.boot.autoconfigure.jackson.JacksonProperties jackson) {
            return new org.springframework.web.client.RestTemplate();
        }
    }

    /**
     * Boot's auto-configuration builds its own beans from these properties
     * (the Jackson builder customizer, the task executor builder). Those are
     * Boot's, some have their own refresh, and naming them would bury the
     * application beans the developer can act on.
     */
    @Test void beansAutoConfigurationBuiltAreNotNamed() {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("original",
                Map.of("spring.jackson.date-format", "yyyy", "spring.task.execution.pool.core-size", "2")));
        context.register(org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration.class,
                org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration.class,
                BuiltFromBootProperties.class);
        context.refresh();
        try (context) {
            var outcome = new SpringPropertyRebinder(List.of(context)).apply(Map.of(
                    "spring.jackson.date-format", "yyyy-MM", "spring.task.execution.pool.core-size", "4"));
            assertEquals(PropertyChangeOutcome.State.APPLIED, outcome.state(), outcome.findings().toString());
            assertEquals(4, context.getBean(org.springframework.boot.autoconfigure.task.TaskExecutionProperties.class)
                    .getPool().getCoreSize());
            List<String> named = outcome.notices().stream().map(n -> n.substring(0, n.indexOf(' '))).sorted().toList();
            assertEquals(List.of("dateFormatClient", "poolClient", "restTemplate"), named, outcome.notices().toString());
            String pending = String.join("\n", RestartLedger.digest());
            assertFalse(pending.contains("Customizer"), pending);
            assertFalse(pending.contains("taskExecutorBuilder"), pending);
        }
    }
}
