/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e;

import com.onurkat.reclazz.e2e.harness.WatchedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A {@code @KafkaListener} bean that is also {@code @Transactional} is a CGLIB
 * proxy. Editing only the listener's body must be live on the next message,
 * through the same consumer container and the same bean, with nothing waiting
 * on a restart. Adding a listener to that class still needs the proxy rebuilt,
 * and says so by name.
 *
 * <p>No broker: the container never starts, and each probe hands a record to
 * the container's own listener adapter, which is what a consumer thread does.
 */
class ProxiedKafkaListenerBodyReloadTest {
    @TempDir Path tmp;

    @Test void bodyEditOfAProxiedKafkaListenerIsLiveWithoutARestart() throws Exception {
        try (var app = WatchedApp.in(tmp).classpath(classpath())
                .agentArgs("startupDelaySec=1,debounceMs=100").jvmArgs("-Dtest.dir=" + tmp)
                .with("App", APP).with("Listener", listener(0, false)).start()) {
            app.awaitOrFail("READY", "Spring did not start");
            app.awaitWatcherReady();
            probe(app, 0, "proxied=true container=same bean=same tx=1 last=v0:m0");

            reload(app, listener(1, false), 1);
            probe(app, 1, "proxied=true container=same bean=same tx=2 last=v1:m1");
            assertTrue(app.output().stream().noneMatch(s -> s.contains("could not apply")), app.tail());
            assertTrue(app.output().stream().noneMatch(s -> s.contains("proxy or subclass")), app.tail());

            // Adding a listener to the proxied class keeps the named refusal.
            reload(app, listener(2, true), 2);
            app.awaitOrFail("proxy or subclass Kafka listener receiver", "an added listener on a proxy must be refused by name");
            System.out.println("[proxied-kafka-body] ok");
        }
    }

    private void reload(WatchedApp app, String source, int stage) throws Exception {
        app.rewrite("Listener", source);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline && reloads(app) < stage) Thread.sleep(25);
        assertEquals(stage, reloads(app), app.tail());
    }

    private long reloads(WatchedApp app) {
        return app.output().stream().filter(s -> s.contains("Reloaded app.Listener")
                || s.contains("Structural reload: app.Listener")).count();
    }

    private void probe(WatchedApp app, int stage, String expected) throws Exception {
        Files.createFile(tmp.resolve("probe" + stage));
        app.awaitOrFail("R" + stage + "=", "probe did not run");
        String observed = app.latest("R" + stage + "=");
        System.out.println("[proxied-kafka-body] " + observed);
        assertEquals("R" + stage + "=" + expected, observed, app.tail());
    }

    private static String classpath() {
        return WatchedApp.springClasspath() + File.pathSeparator + String.join(File.pathSeparator,
                Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator)).filter(s -> {
                    String name = Path.of(s).getFileName().toString();
                    return name.endsWith(".jar") && (name.startsWith("kafka-clients-") || name.startsWith("slf4j-api-")
                            || name.startsWith("lz4-java-") || name.startsWith("snappy-java-") || name.startsWith("zstd-jni-"));
                }).toList());
    }

    private static String listener(int version, boolean added) {
        String extra = added ? """
                @org.springframework.kafka.annotation.KafkaListener(id = "tx-extra", topics = "tx-extra", autoStartup = "false")
                public void extra(String value) { last = "extra:" + value; }
                """ : "";
        return """
                package app;
                @org.springframework.stereotype.Component
                public class Listener {
                    public static volatile String last = "none";
                    @org.springframework.kafka.annotation.KafkaListener(id = "tx-owner", topics = "tx-route", autoStartup = "false")
                    @org.springframework.transaction.annotation.Transactional
                    public void listen(String value) { last = "v%d:" + value; }
                    %s
                }
                """.formatted(version, extra);
    }

    private static final String APP = """
            package app;
            import java.nio.file.*;
            import org.springframework.context.annotation.*;
            @Configuration(proxyBeanMethods = false)
            @ComponentScan("app")
            @org.springframework.kafka.annotation.EnableKafka
            @org.springframework.transaction.annotation.EnableTransactionManagement
            public class App {
                static int begun;
                @Bean
                public org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory<Integer, String> kafkaListenerContainerFactory() {
                    var props = new java.util.HashMap<String, Object>();
                    props.put("bootstrap.servers", "127.0.0.1:1");
                    props.put("key.deserializer", org.apache.kafka.common.serialization.IntegerDeserializer.class);
                    props.put("value.deserializer", org.apache.kafka.common.serialization.StringDeserializer.class);
                    var factory = new org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory<Integer, String>();
                    factory.setConsumerFactory(new org.springframework.kafka.core.DefaultKafkaConsumerFactory<>(props));
                    factory.setAutoStartup(false);
                    return factory;
                }
                @Bean
                public org.springframework.transaction.PlatformTransactionManager transactionManager() {
                    return new org.springframework.transaction.support.AbstractPlatformTransactionManager() {
                        @Override protected Object doGetTransaction() { return new Object(); }
                        @Override protected void doBegin(Object tx, org.springframework.transaction.TransactionDefinition d) { begun++; }
                        @Override protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus s) { }
                        @Override protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus s) { }
                    };
                }
                @SuppressWarnings("unchecked")
                public static void main(String[] args) throws Exception {
                    var context = new AnnotationConfigApplicationContext(App.class);
                    var registry = context.getBean(org.springframework.kafka.config.KafkaListenerEndpointRegistry.class);
                    var firstContainer = registry.getListenerContainer("tx-owner");
                    Object firstBean = context.getBean("listener");
                    Path dir = Path.of(System.getProperty("test.dir"));
                    System.out.println("READY");
                    for (int stage = 0; stage <= 1; stage++) {
                        while (!Files.exists(dir.resolve("probe" + stage))) Thread.sleep(10);
                        var container = registry.getListenerContainer("tx-owner");
                        Object bean = context.getBean("listener");
                        String text;
                        try {
                            var adapter = (org.springframework.kafka.listener.adapter.RecordMessagingMessageListenerAdapter<Integer, String>)
                                    container.getContainerProperties().getMessageListener();
                            adapter.onMessage(new org.apache.kafka.clients.consumer.ConsumerRecord<>("tx-route", 0, 0L, 1, "m" + stage), null, null);
                            text = "proxied=" + (bean.getClass() != Listener.class)
                                    + " container=" + (container == firstContainer ? "same" : "replaced")
                                    + " bean=" + (bean == firstBean ? "same" : "replaced")
                                    + " tx=" + begun + " last=" + Listener.last;
                        } catch (Throwable failure) {
                            text = "ERROR " + failure;
                        }
                        System.out.println("R" + stage + "=" + text);
                    }
                    Thread.sleep(Long.MAX_VALUE);
                }
            }
            """;
}
