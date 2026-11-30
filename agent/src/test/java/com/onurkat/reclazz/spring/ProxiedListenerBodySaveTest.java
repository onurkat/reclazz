/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.platform.PlatformContext;
import com.onurkat.reclazz.transform.KeepBaseline;
import com.onurkat.reclazz.ui.RestartLedger;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.adapter.MessagingMessageListenerAdapter;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.listener.adapter.RecordMessagingMessageListenerAdapter;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A listener bean that is also {@code @Transactional} is a CGLIB proxy, and the
 * listener containers receive through that proxy. A save that changes only the
 * listener's body is already live once the class is redefined, so the framework
 * step must keep the bean and its consumers, with no restart note, and let the
 * rest of the refresh run. A save that adds a listener or changes its topics
 * still needs the proxy to be rebuilt, which is not done here, and keeps the
 * named refusal.
 *
 * <p>Driven through the real orchestrator. The class is not redefined in this
 * JVM: the "edited" bytes differ from the loaded class only where the test says,
 * which is exactly what the framework step is given after a redefinition.
 */
class ProxiedListenerBodySaveTest {
    public static final List<String> CALLS = new CopyOnWriteArrayList<>();
    static final String KAFKA_TOPIC = "tx-route";
    static final String RABBIT_QUEUE = "tx-queue";

    @org.springframework.stereotype.Component
    public static class KafkaTxOwner {
        @KafkaListener(id = "tx-owner", topics = KAFKA_TOPIC, autoStartup = "false")
        @Transactional
        public void listen(String value) { CALLS.add("one"); CALLS.add(value); }
    }

    @org.springframework.stereotype.Component
    public static class RabbitTxOwner {
        @RabbitListener(id = "tx-rabbit-owner", queues = RABBIT_QUEUE, autoStartup = "false")
        @Transactional
        public void listen(String value) { CALLS.add("one"); CALLS.add(value); }
    }

    /** Begins and commits nothing; it is here so @Transactional has a manager to proxy with. */
    static class StubTransactions extends AbstractPlatformTransactionManager {
        int begun;
        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected void doBegin(Object transaction, TransactionDefinition definition) { begun++; }
        @Override protected void doCommit(DefaultTransactionStatus status) { }
        @Override protected void doRollback(DefaultTransactionStatus status) { }
    }

    @Configuration(proxyBeanMethods = false) @EnableTransactionManagement
    static class TxConfig {
        @Bean PlatformTransactionManager transactionManager() { return new StubTransactions(); }
    }

    @Configuration(proxyBeanMethods = false) @EnableKafka
    static class KafkaConfig {
        @Bean ConcurrentKafkaListenerContainerFactory<Integer, String> kafkaListenerContainerFactory() {
            var factory = new ConcurrentKafkaListenerContainerFactory<Integer, String>();
            factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(Map.of("bootstrap.servers", "127.0.0.1:1",
                    "key.deserializer", org.apache.kafka.common.serialization.IntegerDeserializer.class,
                    "value.deserializer", org.apache.kafka.common.serialization.StringDeserializer.class)));
            factory.setAutoStartup(false);
            return factory;
        }
    }

    @Configuration(proxyBeanMethods = false) @EnableRabbit
    static class RabbitConfig {
        @Bean CachingConnectionFactory rabbitConnectionFactory() { return new CachingConnectionFactory("127.0.0.1", 1); }
        @Bean SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(CachingConnectionFactory cf) {
            var factory = new SimpleRabbitListenerContainerFactory();
            factory.setConnectionFactory(cf);
            factory.setAutoStartup(false);
            return factory;
        }
    }

    private AnnotationConfigApplicationContext context;

    @AfterEach void close() {
        if (context != null) context.close();
        RestartLedger.clear();
        CALLS.clear();
    }

    private SpringReloadOrchestrator start(Class<?> config, Class<?> owner) {
        RestartLedger.clear();
        context = new AnnotationConfigApplicationContext();
        context.register(TxConfig.class, config);
        context.registerBean("owner", owner);
        context.refresh();
        assertTrue(AopUtils.isCglibProxy(context.getBean("owner")), "fixture must make the listener owner a CGLIB proxy");
        return new SpringReloadOrchestrator(new OneContext(context));
    }

    private void save(SpringReloadOrchestrator orchestrator, Class<?> owner, byte[] edited,
                      boolean structural, boolean annotationsChanged, Set<String> added) throws Exception {
        save(orchestrator, owner, bytes(owner), edited, structural, annotationsChanged, added);
    }

    /** {@code baseline} is what the agent recorded for the class before this save. */
    private void save(SpringReloadOrchestrator orchestrator, Class<?> owner, byte[] baseline, byte[] edited,
                      boolean structural, boolean annotationsChanged, Set<String> added) throws Exception {
        var input = new KeepBaseline.Input(KeepBaseline.fingerprint(baseline), edited);
        orchestrator.onClassReloaded(owner.getName(), owner, structural, annotationsChanged,
                !added.isEmpty(), added, edited, input);
    }

    // ---- Kafka ------------------------------------------------------

    @Test void kafkaBodyOnlySaveKeepsTheProxiedOwnerAndItsConsumer() throws Exception {
        var orchestrator = start(KafkaConfig.class, KafkaTxOwner.class);
        var registry = context.getBean(KafkaListenerEndpointRegistry.class);
        MessageListenerContainer before = registry.getListenerContainer("tx-owner");
        Object bean = context.getBean("owner");
        assertNotNull(before);

        com.onurkat.reclazz.ui.ReloadEffects.begin();
        save(orchestrator, KafkaTxOwner.class, bodyEdited(KafkaTxOwner.class), false, false, Set.of());
        String effects = com.onurkat.reclazz.ui.ReloadEffects.end();

        assertEquals(0, RestartLedger.size(), RestartLedger.digest().toString());
        assertEquals("bean owner kept, state preserved", effects);
        assertSame(before, registry.getListenerContainer("tx-owner"), "the consumer must not be retired");
        assertSame(bean, context.getBean("owner"), "the proxied owner must be kept");
        kafka(before, "m1");
        assertEquals(List.of("one", "m1"), CALLS, "the container still dispatches through the proxy to the target");
        assertEquals(1, ((StubTransactions) context.getBean(PlatformTransactionManager.class)).begun,
                "the transactional advice still wraps the listener");
    }

    @Test void kafkaTopicChangeOnTheProxiedOwnerKeepsTheNamedRefusal() throws Exception {
        var orchestrator = start(KafkaConfig.class, KafkaTxOwner.class);
        var before = context.getBean(KafkaListenerEndpointRegistry.class).getListenerContainer("tx-owner");
        save(orchestrator, KafkaTxOwner.class, topicChanged(KafkaTxOwner.class, KafkaListener.class, "topics"), false, true, Set.of());
        assertRefused("proxy or subclass Kafka listener receiver");
        assertSame(before, context.getBean(KafkaListenerEndpointRegistry.class).getListenerContainer("tx-owner"));
    }

    /** Some reload paths do not report annotation changes; the bytes themselves must still refuse. */
    @Test void kafkaTopicChangeIsRefusedEvenWhenTheFlagsSayBodyOnly() throws Exception {
        var orchestrator = start(KafkaConfig.class, KafkaTxOwner.class);
        save(orchestrator, KafkaTxOwner.class, topicChanged(KafkaTxOwner.class, KafkaListener.class, "topics"), false, false, Set.of());
        assertRefused("proxy or subclass Kafka listener receiver");
    }

    @Test void kafkaAddedListenerOnTheProxiedOwnerKeepsTheNamedRefusal() throws Exception {
        var orchestrator = start(KafkaConfig.class, KafkaTxOwner.class);
        var edited = listenerAdded(KafkaTxOwner.class, KafkaListener.class, "topics");
        save(orchestrator, KafkaTxOwner.class, edited, true, false, Set.of("extra:(Ljava/lang/String;)V"));
        assertRefused("proxy or subclass Kafka listener receiver");
    }

    /**
     * Erasure hides a generic-only parameter edit (a List of OrderEvent becoming a
     * List of OrderEventV2), while the existing adapter keeps the payload type it
     * inferred from the old signature. Such a save must not be kept.
     */
    @Test void kafkaGenericOnlyParameterChangeTakesTheRefusalPath() throws Exception {
        var orchestrator = start(KafkaConfig.class, KafkaTxOwner.class);
        var node = read(KafkaTxOwner.class);
        listen(node).signature = "(Ljava/util/List<Ljava/lang/Integer;>;)V";
        byte[] generic = write(node);
        // The baseline already has a generic signature; only its type argument changes.
        node = read(KafkaTxOwner.class);
        listen(node).signature = "(Ljava/util/List<Ljava/lang/Long;>;)V";
        save(orchestrator, KafkaTxOwner.class, generic, write(node), false, false, Set.of());
        assertRefused("proxy or subclass Kafka listener receiver");
    }

    /**
     * The agent's baseline advances even when a topics change was refused. A
     * later body-only save, compared with that baseline, looks clean; it must
     * still not be kept while the topics change waits on a restart.
     */
    @Test void bodyOnlySaveAfterARefusedTopicChangeIsNotKept() throws Exception {
        var orchestrator = start(KafkaConfig.class, KafkaTxOwner.class);
        byte[] topics = topicChanged(KafkaTxOwner.class, KafkaListener.class, "topics");
        save(orchestrator, KafkaTxOwner.class, topics, false, true, Set.of());
        assertRefused("proxy or subclass Kafka listener receiver");

        com.onurkat.reclazz.ui.ReloadEffects.begin();
        save(orchestrator, KafkaTxOwner.class, topics, bodyEdited(topics), false, false, Set.of());
        String effects = com.onurkat.reclazz.ui.ReloadEffects.end();
        assertFalse(effects.contains("kept"), effects);
        assertRefused("proxy or subclass Kafka listener receiver");
    }

    /** A private added listener is not a CGLIB public method; only the member set shows it. */
    @Test void kafkaAddedPrivateListenerIsRefusedEvenWhenTheFlagsSayBodyOnly() throws Exception {
        var orchestrator = start(KafkaConfig.class, KafkaTxOwner.class);
        var edited = listenerAdded(KafkaTxOwner.class, KafkaListener.class, "topics", Opcodes.ACC_PRIVATE);
        save(orchestrator, KafkaTxOwner.class, edited, false, false, Set.of());
        assertRefused("proxy or subclass Kafka listener receiver");
    }

    // ---- Rabbit -----------------------------------------------------

    @Test void rabbitBodyOnlySaveKeepsTheProxiedOwnerAndItsConsumer() throws Exception {
        var orchestrator = start(RabbitConfig.class, RabbitTxOwner.class);
        var registry = context.getBean(RabbitListenerEndpointRegistry.class);
        var before = (SimpleMessageListenerContainer) registry.getListenerContainer("tx-rabbit-owner");
        Object bean = context.getBean("owner");
        assertNotNull(before);

        com.onurkat.reclazz.ui.ReloadEffects.begin();
        save(orchestrator, RabbitTxOwner.class, bodyEdited(RabbitTxOwner.class), false, false, Set.of());
        String effects = com.onurkat.reclazz.ui.ReloadEffects.end();

        assertEquals(0, RestartLedger.size(), RestartLedger.digest().toString());
        assertEquals("bean owner kept, state preserved", effects);
        assertSame(before, registry.getListenerContainer("tx-rabbit-owner"), "the consumer must not be retired");
        assertSame(bean, context.getBean("owner"), "the proxied owner must be kept");
        rabbit(before, "m1");
        assertEquals(List.of("one", "m1"), CALLS);
    }

    @Test void rabbitQueueChangeOnTheProxiedOwnerKeepsTheNamedRefusal() throws Exception {
        var orchestrator = start(RabbitConfig.class, RabbitTxOwner.class);
        save(orchestrator, RabbitTxOwner.class, topicChanged(RabbitTxOwner.class, RabbitListener.class, "queues"), false, true, Set.of());
        assertRefused("proxy or subclass Rabbit listener receiver");
    }

    @Test void rabbitAddedListenerOnTheProxiedOwnerKeepsTheNamedRefusal() throws Exception {
        var orchestrator = start(RabbitConfig.class, RabbitTxOwner.class);
        var edited = listenerAdded(RabbitTxOwner.class, RabbitListener.class, "queues");
        save(orchestrator, RabbitTxOwner.class, edited, true, false, Set.of("extra:(Ljava/lang/String;)V"));
        assertRefused("proxy or subclass Rabbit listener receiver");
    }

    // ---- helpers ----------------------------------------------------

    private static void assertRefused(String reason) {
        var digest = RestartLedger.digest();
        assertTrue(digest.stream().anyMatch(s -> s.contains(reason)), digest.toString());
    }

    @SuppressWarnings("unchecked")
    private static void kafka(MessageListenerContainer container, String body) {
        ((RecordMessagingMessageListenerAdapter<Integer, String>) container.getContainerProperties().getMessageListener())
                .onMessage(new ConsumerRecord<>(KAFKA_TOPIC, 0, 0, 1, body), null, null);
    }

    private static void rabbit(SimpleMessageListenerContainer container, String text) throws Exception {
        var properties = new org.springframework.amqp.core.MessageProperties();
        properties.setContentType(org.springframework.amqp.core.MessageProperties.CONTENT_TYPE_TEXT_PLAIN);
        var message = new org.springframework.amqp.core.Message(text.getBytes(StandardCharsets.UTF_8), properties);
        ((MessagingMessageListenerAdapter) container.getMessageListener()).onMessage(message, null);
    }

    static byte[] bytes(Class<?> type) throws Exception {
        try (InputStream in = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            return in.readAllBytes();
        }
    }

    private static ClassNode read(Class<?> type) throws Exception {
        var node = new ClassNode();
        new ClassReader(bytes(type)).accept(node, 0);
        return node;
    }

    private static byte[] write(ClassNode node) {
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static MethodNode listen(ClassNode node) {
        return node.methods.stream().filter(m -> m.name.equals("listen")).findFirst().orElseThrow();
    }

    /** The listener's body says "two" where it said "one"; nothing else changes. */
    private static byte[] bodyEdited(Class<?> type) throws Exception {
        return bodyEdited(bytes(type));
    }

    private static byte[] bodyEdited(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        boolean edited = false;
        for (var insn : listen(node).instructions) {
            if (insn instanceof LdcInsnNode ldc && "one".equals(ldc.cst)) { ldc.cst = "two"; edited = true; }
        }
        assertTrue(edited, "fixture body constant not found");
        return write(node);
    }

    private static byte[] topicChanged(Class<?> type, Class<?> listener, String attribute) throws Exception {
        var node = read(type);
        var annotation = listen(node).visibleAnnotations.stream()
                .filter(a -> a.desc.equals(Type.getDescriptor(listener))).findFirst().orElseThrow();
        int index = annotation.values.indexOf(attribute);
        annotation.values.set(index + 1, new ArrayList<>(List.of("tx-elsewhere")));
        return write(node);
    }

    private static byte[] listenerAdded(Class<?> type, Class<?> listener, String attribute) throws Exception {
        return listenerAdded(type, listener, attribute, Opcodes.ACC_PUBLIC);
    }

    private static byte[] listenerAdded(Class<?> type, Class<?> listener, String attribute, int access) throws Exception {
        var node = read(type);
        var extra = new MethodNode(access, "extra", "(Ljava/lang/String;)V", null, null);
        var annotation = new AnnotationNode(Type.getDescriptor(listener));
        annotation.values = new ArrayList<>(List.of("id", "tx-extra", attribute, new ArrayList<>(List.of("tx-extra")),
                "autoStartup", "false"));
        extra.visibleAnnotations = new ArrayList<>(List.of(annotation));
        extra.instructions.add(new InsnNode(Opcodes.RETURN));
        extra.maxLocals = 2;
        node.methods.add(extra);
        return write(node);
    }

    /** Hands the orchestrator exactly the one context under test. */
    private record OneContext(Object ctx) implements PlatformContext {
        @Override public Platform getPlatformId() { return Platform.GENERIC; }
        @Override public void initialize() { }
        @Override public Map<String, List<Path>> getClassOutputDirs() { return Map.of(); }
        @Override public Map<String, List<Path>> getSourceDirs() { return Map.of(); }
        @Override public Map<String, List<Path>> getResourceDirs() { return Map.of(); }
        @Override public String resolveClasspath() { return ""; }
        @Override public String resolveClassName(Path classFile) { return null; }
        @Override public Path resolveOutputDir(Path classFile) { return null; }
        @Override public Object getApplicationContext() { return ctx; }
    }
}
