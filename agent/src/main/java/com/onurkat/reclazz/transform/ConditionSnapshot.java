/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.transform;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.*;

/** Immutable, loader-free condition values indexed by the original declaration. */
public final class ConditionSnapshot {
    private static final String PREFIX = "Lorg/springframework/context/annotation/";
    private static final String CONDITIONAL = PREFIX + "Conditional;";
    private static final String CONFIGURATION = PREFIX + "Configuration;";
    private static final String BEAN = PREFIX + "Bean;";
    private static final String REPEATABLE = "Ljava/lang/annotation/Repeatable;";
    private static final int METADATA = ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES;

    private final Map<String, Map<String, List<Object>>> declarations;
    private ConditionSnapshot(Map<String, Map<String, List<Object>>> declarations) {
        this.declarations = Map.copyOf(declarations);
    }

    static ConditionSnapshot from(ClassLoader loader, ClassNode owner) {
        try {
            return collect(loader, owner);
        } catch (RuntimeException | LinkageError unavailable) {
            // An application loader may deny metadata access. Leave other reload evidence intact.
            return null;
        }
    }

    private static ConditionSnapshot collect(ClassLoader loader, ClassNode owner) {
        var metadata = new Metadata(loader);
        Map<String, Map<String, List<Object>>> targets = new HashMap<>();
        for (MethodNode method : owner.methods) {
            if (metadata.marked(method.visibleAnnotations, BEAN)) {
                targets.put(method.name + method.desc, metadata.conditions(method.visibleAnnotations));
            }
        }
        if (targets.isEmpty() && !metadata.marked(owner.visibleAnnotations, CONFIGURATION)) return null;
        targets.put("", metadata.conditions(owner.visibleAnnotations));
        return new ConditionSnapshot(targets);
    }

    /** Compare only declarations that existed on both sides of the successful save. */
    public List<String> changes(String className, ConditionSnapshot next) {
        if (next == null || declarations.equals(next.declarations)) return List.of();
        List<String> notes = new ArrayList<>();
        for (var target : declarations.entrySet()) {
            String key = target.getKey();
            var before = target.getValue();
            var after = next.declarations.get(key);
            if (after == null || before.equals(after)) continue;
            Set<String> types = new TreeSet<>(before.keySet());
            types.addAll(after.keySet());
            for (String descriptor : types) {
                if (Objects.equals(before.get(descriptor), after.get(descriptor))) continue;
                String type = Type.getType(descriptor).getClassName();
                String simple = type.substring(Math.max(type.lastIndexOf('.'), type.lastIndexOf('$')) + 1);
                String subject = className;
                if (!key.isEmpty()) {
                    String name = key.substring(0, key.indexOf('('));
                    String prefix = name + "(";
                    boolean overloaded = declarations.keySet().stream().filter(k -> k.startsWith(prefix)).limit(2).count() > 1
                            || next.declarations.keySet().stream().filter(k -> k.startsWith(prefix)).limit(2).count() > 1;
                    subject += "#" + (overloaded ? key : name);
                }
                notes.add("@" + simple + " changed on " + subject + ": restart to apply");
            }
        }
        Collections.sort(notes);
        return notes;
    }

    private record Value(String type, Map<String, Object> attributes) {}
    private record EnumValue(String type, String name) {}

    /** Per-read cache. Read class resources without defining or initializing annotation classes. */
    private static final class Metadata {
        private final ClassLoader loader;
        private final Map<String, ClassNode> definitions = new HashMap<>();
        Metadata(ClassLoader loader) { this.loader = loader; }

        ClassNode definition(String descriptor) {
            if (definitions.containsKey(descriptor)) return definitions.get(descriptor);
            String path = Type.getType(descriptor).getInternalName() + ".class";
            ClassNode node = null;
            try (InputStream stream = loader.getResourceAsStream(path)) {
                if (stream != null) {
                    node = new ClassNode();
                    new ClassReader(stream).accept(node, METADATA);
                }
            } catch (IOException unreadable) {
                node = null;
            }
            definitions.put(descriptor, node);
            return node;
        }

        boolean marked(List<AnnotationNode> tags, String marker) {
            if (tags == null) return false;
            for (AnnotationNode tag : tags) {
                if (tag.desc.equals(marker)) return true;
            }
            for (AnnotationNode tag : tags) {
                if (hasMarker(tag.desc, marker, new HashSet<>())) return true;
            }
            return false;
        }

        boolean hasMarker(String type, String marker, Set<String> visited) {
            if (type.equals(marker)) return true;
            if (type.startsWith("Ljava/") || !visited.add(type)) return false;
            ClassNode node = definition(type);
            if (node != null && node.visibleAnnotations != null) {
                for (AnnotationNode meta : node.visibleAnnotations) {
                    if (hasMarker(meta.desc, marker, visited)) return true;
                }
            }
            return false;
        }

        Map<String, List<Object>> conditions(List<AnnotationNode> tags) {
            if (tags == null) return Map.of();
            Map<String, List<Object>> result = new HashMap<>();
            for (AnnotationNode tag : tags) {
                if (!addRepeatedConditions(result, tag) && hasMarker(tag.desc, CONDITIONAL, new HashSet<>())) {
                    add(result, tag);
                }
            }
            result.replaceAll((k,v) -> List.copyOf(v));
            return Map.copyOf(result);
        }

        // Some Spring containers are themselves @Conditional. Compare their repeated elements
        // in the same form as a single annotation when value() is the whole container contract.
        boolean addRepeatedConditions(Map<String, List<Object>> result, AnnotationNode tag) {
            if (tag.values == null || tag.values.size() != 2 || !"value".equals(tag.values.get(0))
                    || !(tag.values.get(1) instanceof List<?> items)) return false;
            ClassNode container = definition(tag.desc);
            if (container == null || container.methods.size() != 1) return false;
            Type array = Type.getReturnType(container.methods.get(0).desc);
            if (array.getSort() != Type.ARRAY || array.getDimensions() != 1
                    || array.getElementType().getSort() != Type.OBJECT) return false;
            String element = array.getElementType().getDescriptor();
            if (!repeatedBy(element, tag.desc) || !hasMarker(element, CONDITIONAL, new HashSet<>())) return false;
            for (Object item : items) {
                if (!(item instanceof AnnotationNode nested) || !element.equals(nested.desc)) return false;
            }
            for (Object item : items) add(result, (AnnotationNode) item);
            return true;
        }

        boolean repeatedBy(String type, String container) {
            ClassNode node = definition(type);
            if (node == null || node.visibleAnnotations == null) return false;
            for (AnnotationNode tag : node.visibleAnnotations) {
                if (REPEATABLE.equals(tag.desc) && tag.values != null && tag.values.contains(Type.getType(container))) return true;
            }
            return false;
        }

        void add(Map<String, List<Object>> result, AnnotationNode tag) {
            result.computeIfAbsent(tag.desc, unused -> new ArrayList<>()).add(value(tag));
        }

        Object value(Object raw) {
            if (raw instanceof AnnotationNode tag) {
                Map<String, Object> attrs = new HashMap<>();
                ClassNode declaration = definition(tag.desc);
                if (declaration != null) {
                    for (MethodNode method : declaration.methods) {
                        if (method.annotationDefault != null) attrs.put(method.name, value(method.annotationDefault));
                    }
                }
                if (tag.values != null) {
                    for (int i = 0; i < tag.values.size(); i += 2) {
                        attrs.put((String)tag.values.get(i), value(tag.values.get(i+1)));
                    }
                }
                return new Value(tag.desc, Map.copyOf(attrs));
            }
            if (raw instanceof List<?> list) return list.stream().map(this::value).toList();
            if (raw instanceof String[] pair) return new EnumValue(pair[0], pair[1]);
            return raw;
        }
    }
}
