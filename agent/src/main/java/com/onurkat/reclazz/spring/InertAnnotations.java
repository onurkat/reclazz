/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import org.objectweb.asm.Type;
import java.util.*;

/**
 * Annotations that take no part in Spring's advice for an added operation
 * method: web mapping and stereotypes, OpenAPI documentation, startup
 * conditions, and application markers built only from those. Anything else
 * from Spring or Jakarta (transactions, caching, retry, validation, ...) is not
 * inert, so an added method carrying it keeps its named refusal.
 */
final class InertAnnotations {
    private static final List<String> INERT = List.of(
            "Lorg/springframework/web/bind/annotation/", "Lorg/springframework/stereotype/",
            "Lorg/springframework/context/annotation/Conditional;",
            "Lorg/springframework/boot/autoconfigure/condition/",
            "Lorg/springframework/core/annotation/AliasFor;",
            "Lio/swagger/annotations/", "Lio/swagger/v3/oas/annotations/",
            "Ljava/lang/annotation/", "Ljava/lang/Deprecated;", "Lkotlin/Metadata;");
    private static final List<String> FRAMEWORK = List.of("Lorg/springframework/", "Ljakarta/", "Ljavax/", "Ljava/", "Lkotlin/");
    private final ClassLoader loader;
    private final Map<String, Boolean> known = new HashMap<>();

    InertAnnotations(ClassLoader loader) { this.loader = loader; }

    boolean inert(String descriptor) {
        Boolean cached = known.get(descriptor);
        if (cached != null) return cached;
        boolean result = inert(descriptor, new HashSet<>());
        known.put(descriptor, result);
        return result;
    }

    private boolean inert(String descriptor, Set<String> path) {
        for (String prefix : INERT) if (descriptor.startsWith(prefix)) return true;
        for (String prefix : FRAMEWORK) if (descriptor.startsWith(prefix)) return false;
        if (path.size() >= 32 || !path.add(descriptor)) return path.contains(descriptor);
        try {
            Class<?> type = Class.forName(Type.getType(descriptor).getClassName(), false, loader);
            if (!type.isAnnotation()) return false;
            for (var meta : type.getDeclaredAnnotations())
                if (!inert(Type.getDescriptor(meta.annotationType()), path)) return false;
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unreadable) {
            return false;
        }
    }
}
