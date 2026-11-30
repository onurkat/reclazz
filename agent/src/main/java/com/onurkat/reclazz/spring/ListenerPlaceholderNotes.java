/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;
import com.onurkat.reclazz.util.Reflect;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Says which running message consumers a property save does not reach.
 *
 * <p>A {@code @KafkaListener(topics = "${app.topic}")} resolves its placeholder
 * once, when the container is built. The property path puts the new value in
 * the Environment, and the consumer keeps reading the old topic with nothing to
 * say so. Rerouting it would mean stopping and rebuilding a live consumer from a
 * properties save, so this only names it: one restart note per listener whose
 * annotation reads a changed key, with what it still consumes.
 *
 * <p>Read-only and cheap: the registries' own containers and the annotations on
 * the methods they call, no broker calls. The containers are read before the
 * save is applied and the notes are written after it, for the containers that
 * are still the same instances; a listener the save rebuilt (a changed
 * {@code @Value} on its constructor, for one) was registered again against the
 * new value and is not named. Anything that cannot be read is skipped.
 */
final class ListenerPlaceholderNotes {

    private record Broker(String label, String annotation, String registry, String noun) { }

    private static final List<Broker> BROKERS = List.of(
            new Broker("Kafka", "org.springframework.kafka.annotation.KafkaListener",
                    "org.springframework.kafka.config.KafkaListenerEndpointRegistry", "topic"),
            new Broker("Rabbit", "org.springframework.amqp.rabbit.annotation.RabbitListener",
                    "org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry", "queue"),
            new Broker("JMS", "org.springframework.jms.annotation.JmsListener",
                    "org.springframework.jms.config.JmsListenerEndpointRegistry", "destination"));

    /** The attributes that name what a listener consumes, per broker. */
    private static final Set<String> DESTINATIONS = Set.of(
            "topics", "topicPattern", "topicPartitions", "queues", "queuesToDeclare", "bindings", "destination");

    private static final String STILL_CONSUMES = "still consumes ";

    /**
     * One listener's note, decided after the save. {@code raw} is the destination
     * attribute text and {@code live} what the container consumes; when both are
     * known and the new Environment resolves the one to the other (the value was
     * changed back, for one), the listener is already right and no note is written.
     */
    private record Note(Object context, Object registry, Object container, String subject, String reason,
                        Set<String> keys, List<String> raw, List<String> live) { }

    /** What a container consumes: the words for the note and the names to compare. */
    private record Live(String text, List<String> names) { }

    private final List<Note> notes;

    private ListenerPlaceholderNotes(List<Note> notes) {
        this.notes = notes;
    }

    /** Read the listeners whose annotations read a changed key. Never throws. */
    static ListenerPlaceholderNotes find(List<Object> contexts, Map<String, String> changed) {
        List<Note> found = new ArrayList<>();
        if (contexts == null || changed == null || changed.isEmpty()) return new ListenerPlaceholderNotes(found);
        Set<Object> registries = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Object context : contexts) {
            for (Broker broker : BROKERS) {
                try {
                    find(context, broker, changed.keySet(), registries, found);
                } catch (Throwable unreadable) {
                    // Metadata this broker version does not expose is not a
                    // reason to fail or delay the save.
                }
            }
        }
        return new ListenerPlaceholderNotes(found);
    }

    /**
     * Write a note for each listener that is still the same consumer and does
     * not already consume what the new values say. Never throws.
     *
     * @return the changed keys these listeners account for, noted or already right
     */
    Set<String> report() {
        Set<String> said = new LinkedHashSet<>();
        Set<String> covered = new LinkedHashSet<>();
        for (Note note : notes) {
            try {
                if (!stillRegistered(note.registry(), note.container())) continue;
                covered.addAll(note.keys());
                if (alreadyCurrent(note)) {
                    // Changed back to what it consumes: an earlier save's
                    // "still consumes" note for this listener no longer holds.
                    for (String reason : RestartLedger.reasonsFor(note.subject()))
                        if (reason.startsWith(STILL_CONSUMES)) RestartLedger.resolve(note.subject(), reason);
                    continue;
                }
                RestartLedger.note(note.subject(), note.reason());
                if (said.add(note.subject() + " " + note.reason()))
                    StatusReporter.warn(note.subject() + " " + note.reason() + ".");
            } catch (Throwable unreadable) {
                // As above: a note that cannot be checked is left out.
            }
        }
        return covered;
    }

    private static final java.util.regex.Pattern SPEL_LITERAL =
            java.util.regex.Pattern.compile("#\\{\\s*'([^']*)'\\s*\\}");

    /** Whether the new Environment resolves the attribute to exactly what the container consumes. */
    private static boolean alreadyCurrent(Note note) {
        if (note.raw() == null || note.live() == null) return false;
        try {
            Object environment = call(note.context(), "getEnvironment");
            Method resolve = environment == null ? null
                    : Reflect.findMethod(environment.getClass(), "resolvePlaceholders", String.class);
            if (resolve == null) return false;
            Set<String> resolved = new LinkedHashSet<>();
            for (String raw : note.raw()) {
                String value = (String) resolve.invoke(environment, raw);
                if (value == null) return false;
                value = value.trim();
                // A SpEL literal around the placeholder is the only expression
                // read here; anything else would need evaluating, so it keeps the note.
                if (value.startsWith("#{")) {
                    var literal = SPEL_LITERAL.matcher(value);
                    if (!literal.matches()) return false;
                    value = literal.group(1);
                }
                if (value.contains("${") || value.contains("#{")) return false;
                resolved.add(value);
            }
            return resolved.equals(new LinkedHashSet<>(note.live()));
        } catch (Throwable unreadable) {
            return false;
        }
    }

    private static void find(Object context, Broker broker, Set<String> keys, Set<Object> registries,
                             List<Note> found) throws Exception {
        ClassLoader loader = context.getClass().getClassLoader();
        Class<? extends Annotation> annotation;
        try {
            annotation = Class.forName(broker.annotation(), false, loader).asSubclass(Annotation.class);
        } catch (ClassNotFoundException | LinkageError absent) {
            return;
        }
        for (Object registry : SpringBeans.existingSingletons(context, broker.registry())) {
            if (!registries.add(registry)) continue;
            for (Object container : containers(registry)) {
                try {
                    inspect(context, broker, annotation, keys, registry, container, found);
                } catch (Throwable oneContainer) {
                    // The others are still worth naming.
                }
            }
        }
    }

    private static void inspect(Object context, Broker broker, Class<? extends Annotation> annotation, Set<String> keys,
                                Object registry, Object container, List<Note> found) throws Exception {
        Object listener = unwrap(messageListener(container));
        Object handler = handler(listener);
        Object receiver = handler == null ? null : call(handler, "getBean");
        if (receiver == null) receiver = Reflect.readField(listener, "bean");
        if (receiver == null) return;
        Class<?> owner = ownerOf(receiver);
        Method method = method(handler);

        // The method the container calls carries the annotation; a class-level
        // listener (Kafka's @KafkaHandler, Rabbit's @RabbitHandler) carries it on the class.
        AnnotatedElement element = method;
        Annotation[] declared = method == null ? new Annotation[0] : method.getAnnotationsByType(annotation);
        if (declared.length == 0) {
            element = owner;
            declared = owner.getAnnotationsByType(annotation);
        }
        if (declared.length == 0) return;
        // Two annotations on one element are two containers; which one this is
        // cannot be told from here, so the value it consumes is left out.
        Live current = declared.length == 1 ? consumes(container) : null;
        String where = element instanceof Method m
                ? owner.getSimpleName() + "." + m.getName() : owner.getSimpleName();
        for (Annotation one : declared) {
            Set<String> destinationKeys = new LinkedHashSet<>();
            Set<String> otherKeys = new LinkedHashSet<>();
            Set<String> otherAttributes = new LinkedHashSet<>();
            // The destination text, compared after the save. Left null when it
            // is not plain strings in one attribute (nested bindings or partitions).
            List<String> raw = null;
            boolean comparable = true;
            for (Method attribute : one.annotationType().getDeclaredMethods()) {
                if (attribute.getParameterCount() != 0) continue;
                Object value = attribute.invoke(one);
                Set<String> read = new LinkedHashSet<>();
                collect(value, keys, read, 0);
                if (DESTINATIONS.contains(attribute.getName())) {
                    List<String> texts = value instanceof String text ? (text.isEmpty() ? List.of() : List.of(text))
                            : value instanceof String[] array ? List.of(array) : null;
                    if (texts == null) { if (!read.isEmpty()) comparable = false; }
                    else if (!texts.isEmpty()) { comparable &= raw == null; raw = texts; }
                }
                if (read.isEmpty()) continue;
                if (DESTINATIONS.contains(attribute.getName())) destinationKeys.addAll(read);
                else { otherKeys.addAll(read); otherAttributes.add(attribute.getName()); }
            }
            String subject = broker.label() + " listener " + where;
            if (!destinationKeys.isEmpty()) {
                found.add(new Note(context, registry, container, subject, STILL_CONSUMES
                        + (current == null ? "the " + broker.noun() + " it started with" : current.text())
                        + "; " + takesEffect(destinationKeys), Set.copyOf(destinationKeys),
                        comparable ? raw : null, current == null ? null : current.names()));
            }
            otherKeys.removeAll(destinationKeys);
            if (!otherKeys.isEmpty()) {
                found.add(new Note(context, registry, container, subject, "still uses the "
                        + String.join(", ", otherAttributes) + " it started with; " + takesEffect(otherKeys),
                        Set.copyOf(otherKeys), null, null));
            }
        }
    }

    private static String takesEffect(Set<String> keys) {
        return (keys.size() == 1 ? "the changed property " : "the changed properties ")
                + String.join(", ", keys) + (keys.size() == 1 ? " takes" : " take") + " effect after a restart";
    }

    /** Every changed key one attribute value reads, nested annotations included. */
    private static void collect(Object value, Set<String> keys, Set<String> read, int depth) throws Exception {
        if (value == null || depth > 4) return;
        if (value instanceof String text) {
            if (!text.contains("${")) return;
            for (String key : keys)
                if (text.contains("${" + key + "}") || text.contains("${" + key + ":")) read.add(key);
        } else if (value instanceof String[] texts) {
            for (String text : texts) collect(text, keys, read, depth);
        } else if (value instanceof Annotation nested) {
            for (Method attribute : nested.annotationType().getDeclaredMethods())
                if (attribute.getParameterCount() == 0) collect(attribute.invoke(nested), keys, read, depth + 1);
        } else if (value instanceof Annotation[] nested) {
            for (Annotation one : nested) collect(one, keys, read, depth);
        }
    }

    private static Collection<?> containers(Object registry) throws Exception {
        Object all = call(registry, "getListenerContainers");
        return all instanceof Collection<?> collection ? new ArrayList<>(collection) : List.of();
    }

    private static boolean stillRegistered(Object registry, Object container) throws Exception {
        for (Object live : containers(registry)) if (live == container) return true;
        return false;
    }

    /** Kafka keeps it on the container properties; Rabbit and JMS on the container. */
    private static Object messageListener(Object container) throws Exception {
        Method properties = Reflect.findMethod(container.getClass(), "getContainerProperties");
        if (properties != null) {
            Object found = properties.invoke(container);
            if (found != null) return call(found, "getMessageListener");
        }
        return call(container, "getMessageListener");
    }

    /** Through Kafka's filtering and retrying wrappers to the adapter that calls the bean. */
    private static Object unwrap(Object listener) throws Exception {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        while (listener != null && handler(listener) == null && seen.add(listener)) {
            Method delegate = Reflect.findMethod(listener.getClass(), "getDelegate");
            if (delegate == null) break;
            Object next = delegate.invoke(listener);
            if (next == null) break;
            listener = next;
        }
        return listener;
    }

    /** Kafka and JMS: handlerMethod. Rabbit: handlerAdapter. */
    private static Object handler(Object listener) {
        if (listener == null) return null;
        Object found = Reflect.readField(listener, "handlerMethod");
        return found != null ? found : Reflect.readField(listener, "handlerAdapter");
    }

    /** JMS holds the invocable method itself; Kafka and Rabbit wrap it, and a class-level listener has none. */
    private static Method method(Object handler) throws Exception {
        if (handler == null) return null;
        Method direct = Reflect.findMethod(handler.getClass(), "getMethod");
        if (direct != null && direct.getReturnType() == Method.class) return (Method) direct.invoke(handler);
        Object invoker = Reflect.readField(handler, "invokerHandlerMethod");
        return invoker == null ? null : (Method) call(invoker, "getMethod");
    }

    private static Class<?> ownerOf(Object receiver) {
        Class<?> owner = AddedKafkaListenerAdapter.ownerOf(receiver);
        if (owner == receiver.getClass()) owner = AddedRabbitListenerAdapter.ownerOf(receiver);
        if (owner == receiver.getClass()) owner = AddedJmsListenerAdapter.ownerOf(receiver);
        // A CGLIB proxy's own class carries no annotations; the class it extends does.
        return owner.getName().contains("$$") && owner.getSuperclass() != null ? owner.getSuperclass() : owner;
    }

    /** What the container consumes now, or null when it cannot be read. */
    private static Live consumes(Object container) {
        try {
            Method properties = Reflect.findMethod(container.getClass(), "getContainerProperties");
            if (properties != null) {
                Object kafka = properties.invoke(container);
                Object topics = call(kafka, "getTopics");
                if (topics instanceof String[] names && names.length > 0) return named("topic", names);
                Object pattern = call(kafka, "getTopicPattern");
                if (pattern != null) return new Live("topic pattern " + pattern, List.of(String.valueOf(pattern)));
                return null;
            }
            Method queues = Reflect.findMethod(container.getClass(), "getQueueNames");
            if (queues != null) {
                Object names = queues.invoke(container);
                return names instanceof String[] list && list.length > 0 ? named("queue", list) : null;
            }
            Method destinationName = Reflect.findMethod(container.getClass(), "getDestinationName");
            if (destinationName != null) {
                Object name = destinationName.invoke(container);
                if (name != null) return new Live("destination " + name, List.of(String.valueOf(name)));
                // A Destination object is shown but not compared with the attribute text.
                Object destination = call(container, "getDestination");
                return destination == null ? null : new Live("destination " + destination, null);
            }
        } catch (Throwable unreadable) {
            // Named without the value rather than not at all.
        }
        return null;
    }

    private static Live named(String noun, String[] names) {
        return new Live((names.length == 1 ? noun + " " : noun + "s ") + String.join(", ", names), List.of(names));
    }

    private static Object call(Object target, String name) throws Exception {
        if (target == null) return null;
        Method method = Reflect.findMethod(target.getClass(), name);
        return method == null ? null : method.invoke(target);
    }
}
