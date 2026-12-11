/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e;

import com.onurkat.reclazz.e2e.harness.WatchedApp;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.apache.activemq.broker.BrokerService;
import org.apache.activemq.ActiveMQConnectionFactory;
import org.springframework.jms.core.JmsTemplate;
import java.io.File;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class ModernJmsListenerReloadTest {
    @TempDir Path tmp;
    @BeforeEach void nativeControlBeforeWatcher(TestInfo test) throws Exception {
        if (!test.getTestMethod().orElseThrow().getName().startsWith("nativeAgentless")) nativeAgentlessPublicRoutingAndPrivateControls();
    }

    static BrokerService broker;
    static String brokerUrl;
    @BeforeAll static void startBroker() throws Exception {
        broker = new BrokerService(); broker.setBrokerName("reclazz-jms-" + UUID.randomUUID());
        broker.setPersistent(false); broker.setUseJmx(false); broker.setUseShutdownHook(false);
        var connector = broker.addConnector("tcp://127.0.0.1:0"); broker.start(); broker.waitUntilStarted();
        brokerUrl = connector.getPublishableConnectString();
    }
    @AfterAll static void stopBroker() throws Exception { if (broker != null) { broker.stop(); broker.waitUntilStopped(); } }
    @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void firstListenerOnAnAlreadyUsedBeanFollowsEditsDestinationsRemovalAndRestore(boolean child) throws Exception { exercise(false, child); }
    @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void addingBesideAnExistingListenerKeepsOneConsumerAndLeavesOtherBeanAlone(boolean child) throws Exception { exercise(true, child); }


    private void exercise(boolean existing, boolean child) throws Exception {
        String stereotype = "Component";
        String root = "reclazz-" + UUID.randomUUID();
        String first = root + "-first", second = root + "-second", base = root + "-base", other = root + "-other";
        var producer = new JmsTemplate(new ActiveMQConnectionFactory(brokerUrl));
        var builder = WatchedApp.in(tmp).classpath(jmsClasspath())
                .jvmArgs("-Dtest.brokers=" + brokerUrl)
                .agentArgs("startupDelaySec=1,debounceMs=100,verbose=true")
                .with("Listener", listener(existing, 0, first, base, stereotype)).with("Other", other(other)).with("App", APP);
        if (child) builder.childClassLoader();
        try (var app = builder.start()) {
            if (child) app.awaitOrFail("APP_IN_CHILD_MODULE=true", "child loader missing");
            app.awaitOrFail("PORT=", "JMS app did not start");
            app.awaitOrFail("Last-known-good bytecode cache:", "watcher did not finish initialization");
            int port = Integer.parseInt(app.latest("PORT=").substring(5));
            assertEquals("used", http(port, "/use"));
            waitState(port, "other:assigned", app);
            if (existing) waitState(port, "existing:assigned", app);
            deliver(producer, app, other, "OTHER:initial", "initial");
            if (existing) deliver(producer, app, base, "BASE:initial", "initial");
            for (int stage = 1; stage <= 6; stage++) {
                http(port, "/snapshot");
                String topic = stage >= 3 ? second : first;
                long before = reloads(app);
                app.rewrite("Listener", listener(existing, stage, topic, base, stereotype));
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (reloads(app) == before && System.nanoTime() < until) Thread.sleep(25);
                assertEquals(before + 1, reloads(app), app.tail());
                boolean active = stage != 4 && stage != 6;
                if (active) {
                    waitState(port, "added:assigned", app);
                    String msg = "save" + stage;
                    deliver(producer, app, topic, "ADDED:" + stage + ":owner:" + topic + ":" + msg, msg);
                    if (stage == 1) {
                        deliver(producer, app, topic, "ADDED:1:owner:" + topic + ":retry", "retry");
                        assertEquals(1, app.output().stream().filter("ROLLBACK:retry"::equals).count(), app.tail());
                    }
                } else assertFalse(http(port, "/state").contains("added:"), app.tail());
                if (existing) {
                    waitState(port, "existing:assigned", app);
                    deliver(producer, app, base, "BASE:save" + stage, "save" + stage);
                }
                deliver(producer, app, other, "OTHER:save" + stage, "save" + stage);
                assertTrue(http(port, "/state").contains("retiredRunning=0"), "old containers must stop: " + app.tail());
                assertTrue(http(port, "/state").contains("otherSame=true"), "unrelated container must retain identity");
                if (stage >= 3) {
                    producer.convertAndSend(first, "old-topic-" + stage);
                    var retiredQueue = broker.getDestination(new org.apache.activemq.command.ActiveMQQueue(first));
                    assertTrue(retiredQueue.getConsumers().isEmpty(), first);
                    producer.setReceiveTimeout(3000);
                    assertEquals("old-topic-" + stage, producer.receiveAndConvert(first));
                    assertFalse(app.output().stream().anyMatch(s -> s.startsWith("ADDED:") && s.contains("old-topic-")), app.tail());
                }
            }
            assertEquals("allStopped=true", http(port, "/close"));
            assertFalse(app.output().stream().anyMatch(s -> s.contains("@JmsListener is found by scanning")), app.tail());
            System.out.println("[added-jms] existing=" + existing + " add/edit/topic/remove/private-restore/unannotate passed; single delivery, retired consumers, unrelated identity, context close verified");
        }
    }

    @Test void nativeAgentlessPublicRoutingAndPrivateControls() throws Exception {
        for (int stage : new int[]{1,3,5}) {
            String root = "native-" + UUID.randomUUID();
            String topic = root + "-topic", base = root + "-base", other = root + "-other";
            var producer = new JmsTemplate(new ActiveMQConnectionFactory(brokerUrl));
            try (var app = WatchedApp.in(tmp.resolve("native-" + stage)).classpath(jmsClasspath()).withoutAgent()
                    .jvmArgs("-Dtest.brokers=" + brokerUrl).with("Listener", listener(true, stage, topic, base, "Component")).with("Other", other(other)).with("App", APP).start()) {
                app.awaitOrFail("PORT=", "Native control failed to start");
                int port = Integer.parseInt(app.latest("PORT=").substring(5));
                waitState(port, "added:assigned", app); waitState(port, "existing:assigned", app); waitState(port, "other:assigned", app);
                deliver(producer, app, topic, "ADDED:"+stage+":owner:"+topic+":native", "native");
                deliver(producer, app, base, "BASE:native", "native"); deliver(producer, app, other, "OTHER:native", "native");
                assertEquals("allStopped=true", http(port, "/close"));
                assertFalse(app.output().stream().anyMatch(line -> line.contains("[Reclazz]")), "native control must be agentless");
            } 
        }
    }

    @Test void nativeCustomAdapterReceivesTheMessageAfterAdditionAndRetiresOnRemoval() throws Exception {
        String appSource = com.onurkat.reclazz.e2e.harness.CustomJmsAdapterFixture.application(APP, "jakarta.jms");
        var producer = new JmsTemplate(new ActiveMQConnectionFactory(brokerUrl));
        for (boolean nativeStart : new boolean[]{true, false}) {
            String topic = "custom-" + UUID.randomUUID();
            String original = topic + "-base";
            String unrelated = topic + "-other";
            var builder = WatchedApp.in(tmp.resolve(topic)).classpath(jmsClasspath())
                    .jvmArgs("-Dtest.brokers=" + brokerUrl)
                    .with("Listener", listener(true, nativeStart ? 1 : 0, topic, original, "Component"))
                    .with("Other", other(unrelated)).with("App", appSource);
            if (nativeStart) builder.withoutAgent();
            else builder.agentArgs("startupDelaySec=1,debounceMs=100,verbose=true");
            try (var app = builder.start()) {
                app.awaitOrFail("PORT=", "custom JMS app did not start");
                int port = Integer.parseInt(app.latest("PORT=").substring(5));
                if (!nativeStart) {
                    app.awaitOrFail("Last-known-good bytecode cache:", "watcher initialization");
                    app.rewrite("Listener", listener(true, 1, topic, original, "Component"));
                }
                waitState(port, "added:assigned", app);
                deliver(producer, app, topic, "ADDED:1:owner:" + topic + ":one", "one");
                assertEquals(1, app.output().stream().filter("CUSTOM:one"::equals).count(), app.tail());
                if (!nativeStart) {
                    http(port, "/snapshot");
                    long before = reloads(app);
                    app.rewrite("Listener", listener(true, 4, topic, original, "Component"));
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                    while (reloads(app) == before && System.nanoTime() < deadline) Thread.sleep(25);
                    assertEquals(before + 1, reloads(app), app.tail());
                    String state = http(port, "/state");
                    assertFalse(state.contains("added:"), state);
                    assertTrue(state.contains("retiredRunning=0"), state);
                    assertTrue(state.contains("otherSame=true"), state);
                    deliver(producer, app, unrelated, "OTHER:two", "two");
                    assertEquals(1, app.output().stream().filter("CUSTOM:two"::equals).count(), app.tail());
                }
                assertEquals("allStopped=true", http(port, "/close"));
            }
        }
    }

    private static long reloads(WatchedApp app) {
        return app.output().stream().filter(s -> s.contains("Reloaded app.Listener ") || s.contains("Structural reload: app.Listener ")).count();
    }
    private static void deliver(JmsTemplate producer, WatchedApp app, String topic, String line, String msg) throws Exception {
        producer.convertAndSend(topic, msg, m -> { m.setStringProperty("label", topic); return m; });
        assertTrue(app.awaits(line, 20), app.tail());
        Thread.sleep(200);
        assertEquals(1, app.output().stream().filter(line::equals).count(), app.tail());
    }
    private static void waitState(int port, String text, WatchedApp app) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        String state;
        do { state = http(port, "/state"); if (state.contains(text)) return; Thread.sleep(50); } while (System.nanoTime() < until);
        fail("Missing " + text + " in " + state + "\n" + app.tail());
    }
    private static String http(int port, String path) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
    }
    private static String jmsClasspath() {
        return String.join(File.pathSeparator, Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(s -> {
                    String n = Path.of(s).getFileName().toString();
                    return n.endsWith(".jar") && (n.startsWith("spring-") && !n.startsWith("spring-kafka")
                            || n.startsWith("activemq-client-") || n.startsWith("slf4j-api-") || n.startsWith("micrometer-")
                            || n.startsWith("jakarta.jms-api-") || n.startsWith("hawtbuf-"));
                }).toList());
    }
    private static String listener(boolean existing, int stage, String topic, String base, String stereotype) {
        String added = stage == 0 || stage == 4 ? "" : """
                %s
                %s void added(@org.springframework.messaging.handler.annotation.Payload String value,
                        @org.springframework.messaging.handler.annotation.Header("label") String topic, jakarta.jms.Message message) throws jakarta.jms.JMSException {
                    if (value.equals("retry") && !message.getJMSRedelivered()) {
                        System.out.println("ROLLBACK:retry"); throw new IllegalStateException("first attempt rolls back");
                    }
                    System.out.println("ADDED:%d:" + prefix + ":" + topic + ":" + value);
                }
                """.formatted(stage == 6 ? "" : "@org.springframework.jms.annotation.JmsListener(id=\"added\", destination=\"" + topic + "\")",
                        stage == 5 ? "private" : "public", stage);
        return """
                package app;
                @org.springframework.stereotype.%s public class Listener {
                    private final String prefix = new String("owner");
                    public String use() { return "used"; }
                    %s
                    %s
                }
                """.formatted(stereotype, existing ? """
                    @org.springframework.jms.annotation.JmsListener(id="existing", destination="%s")
                    public void original(String value) { System.out.println("BASE:" + value); }
                    """.formatted(base) : "", added);
    }
    private static String other(String topic) {
        return """
                package app;
                @org.springframework.stereotype.Component public class Other {
                    @org.springframework.jms.annotation.JmsListener(id="other", destination="%s")
                    public void original(String value) { System.out.println("OTHER:" + value); }
                }
                """.formatted(topic);
    }
    private static final String APP = """
            package app;
            import org.springframework.jms.listener.DefaultMessageListenerContainer;
            import org.springframework.jms.listener.MessageListenerContainer;
            @org.springframework.context.annotation.Configuration(proxyBeanMethods=false)
            @org.springframework.context.annotation.ComponentScan("app")
            @org.springframework.jms.annotation.EnableJms
            public class App {
                @org.springframework.context.annotation.Bean
                public org.springframework.jms.config.DefaultJmsListenerContainerFactory jmsListenerContainerFactory() {
                    var factory = new org.springframework.jms.config.DefaultJmsListenerContainerFactory();
                    factory.setConnectionFactory(new org.apache.activemq.ActiveMQConnectionFactory(System.getProperty("test.brokers")));
                    factory.setReceiveTimeout(100L); factory.setSessionTransacted(true);
                    return factory;
                }
                public static void main(String[] args) throws Exception {
                    var ctx = new org.springframework.context.annotation.AnnotationConfigApplicationContext(App.class);
                    var registry = ctx.getBean(org.springframework.jms.config.JmsListenerEndpointRegistry.class);
                    var other = registry.getListenerContainer("other");
                    var previous = new java.util.ArrayList<MessageListenerContainer>();
                    var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<MessageListenerContainer,Boolean>());
                    var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
                    server.createContext("/", exchange -> {
                        String path = exchange.getRequestURI().getPath(); String text;
                        if (path.equals("/use")) text = ctx.getBean(Listener.class).use();
                        else if (path.equals("/snapshot")) {
                            previous.clear(); previous.addAll(registry.getListenerContainers()); seen.addAll(previous); text = "saved";
                        } else if (path.equals("/close")) {
                            seen.addAll(registry.getListenerContainers()); ctx.close();
                            text = "allStopped=" + seen.stream().noneMatch(c -> ((DefaultMessageListenerContainer)c).isActive() || c.isRunning());
                        } else {
                            var current = registry.getListenerContainers(); var b = new StringBuilder();
                            for (String id : registry.getListenerContainerIds()) {
                                var c = (DefaultMessageListenerContainer) registry.getListenerContainer(id);
                                b.append(id).append(c.isRegisteredWithDestination() ? ":assigned;" : ":waiting;");
                            }
                            b.append("retiredRunning=").append(previous.stream().filter(c -> !current.contains(c) && (((DefaultMessageListenerContainer)c).isActive() || c.isRunning())).count());
                            b.append(";otherSame=").append(other == registry.getListenerContainer("other")); text = b.toString();
                        }
                        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
                    });
                    server.start(); System.out.println("PORT=" + server.getAddress().getPort());
                }
            }
            """;
}
