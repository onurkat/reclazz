/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;
import java.lang.annotation.*;
import static org.junit.jupiter.api.Assertions.*;

class InertAnnotationsTest {
    // Application marker shaped like a startup-condition component marker.
    @Retention(RetentionPolicy.RUNTIME) @Target(ElementType.TYPE)
    @org.springframework.context.annotation.Conditional(Never.class) @interface CoreComponent { }
    static class Never implements org.springframework.context.annotation.Condition {
        public boolean matches(org.springframework.context.annotation.ConditionContext c, org.springframework.core.type.AnnotatedTypeMetadata m) { return false; }
    }
    @Retention(RetentionPolicy.RUNTIME) @interface CacheHint { String value() default ""; }
    @Retention(RetentionPolicy.RUNTIME) @org.springframework.transaction.annotation.Transactional @interface TxMarker { }
    @Retention(RetentionPolicy.RUNTIME) @CoreComponent @interface Nested { }

    private static boolean inert(Class<?> type) {
        return new InertAnnotations(InertAnnotationsTest.class.getClassLoader()).inert(Type.getDescriptor(type));
    }
    @Test void webMappingStereotypesConditionsAndPlainMarkersCarryNoAdvice() {
        assertTrue(inert(org.springframework.web.bind.annotation.GetMapping.class));
        assertTrue(inert(org.springframework.web.bind.annotation.RestController.class));
        assertTrue(inert(org.springframework.web.bind.annotation.ResponseStatus.class));
        assertTrue(inert(org.springframework.stereotype.Controller.class));
        assertTrue(inert(CoreComponent.class));
        assertTrue(inert(Nested.class));
        assertTrue(inert(CacheHint.class));
        assertTrue(inert(Deprecated.class));
    }
    @Test void adviceValidationAndUnknownFrameworkAnnotationsAreNotInert() {
        assertFalse(inert(org.springframework.transaction.annotation.Transactional.class));
        assertFalse(inert(org.springframework.cache.annotation.Cacheable.class));
        assertFalse(inert(org.springframework.validation.annotation.Validated.class));
        assertFalse(inert(org.springframework.scheduling.annotation.Async.class));
        assertFalse(inert(org.springframework.security.access.prepost.PreFilter.class));
        assertFalse(inert(TxMarker.class));
        assertFalse(new InertAnnotations(getClass().getClassLoader()).inert("Lcom/example/Missing;"));
    }
}
