/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.transform;

import com.onurkat.reclazz.bootstrap.SpringTypeNameCache;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

class SpringTypeNameCacheTransformerTest {
    private final SpringTypeNameCacheTransformer transformer = new SpringTypeNameCacheTransformer();

    private byte[] vendor() throws Exception {
        try (var in = getClass().getResourceAsStream("/" + SpringTypeNameCacheTransformer.FACTORY + ".class")) {
            assertNotNull(in);
            return in.readAllBytes();
        }
    }

    private byte[] transform(byte[] bytes) {
        return transformer.transform(getClass().getClassLoader(), SpringTypeNameCacheTransformer.FACTORY, null, null, bytes);
    }

    @Test void recognizesTheNativeClass() throws Exception {
        assertNotNull(transform(vendor()));
    }

    @ParameterizedTest @ValueSource(strings = {"lookup", "clear", "constructor"})
    void unrecognizedCodeLeavesTheWholeFactoryUntouched(String site) throws Exception {
        var type = new ClassNode();
        new ClassReader(vendor()).accept(type, 0);
        boolean changed = false;
        for (MethodNode method : type.methods) {
            if (site.equals("lookup") && method.name.equals("getBeanNamesForType") &&
                    method.desc.equals("(Ljava/lang/Class;ZZ)[Ljava/lang/String;") ||
                    site.equals("clear") && method.name.equals("clearByTypeCache")) {
                method.instructions.insert(new InsnNode(NOP));
                changed = true;
                break;
            }
            if (site.equals("constructor") && method.name.equals("<init>")) {
                for (AbstractInsnNode insn : method.instructions) {
                    if (insn instanceof FieldInsnNode field && field.getOpcode() == PUTFIELD &&
                            field.name.equals("singletonBeanNamesByType")) {
                        method.instructions.insertBefore(field, new InsnNode(NOP));
                        changed = true;
                        break;
                    }
                }
                if (changed) break;
            }
        }
        assertTrue(changed);
        var out = new ClassWriter(0);
        type.accept(out);
        assertNull(transform(out.toByteArray()));
    }

    @Test void aReplacementMapKeepsItsOwnPublicationSemantics() {
        var replacement = new java.util.concurrent.ConcurrentHashMap<Class<?>, String[]>() {
            @Override public String[] put(Class<?> type, String[] names) {
                assertFalse(Thread.holdsLock(this), "publication must not lock across a replacement map callback");
                return super.put(type, names);
            }
        };
        String[] before = {"before"}, after = {"after"};
        replacement.put(String.class, before);
        long observed = SpringTypeNameCache.generation(replacement);
        assertSame(before, SpringTypeNameCache.publish(replacement, String.class, after, observed));
        assertSame(after, replacement.get(String.class));
    }

    @Test void clearingOneFactoryCannotInvalidateAnotherFactoryOrRestoreAnOldScan() {
        var first = new SpringTypeNameCache(8);
        var other = new SpringTypeNameCache(8);
        long firstScan = SpringTypeNameCache.generation(first);
        long otherScan = SpringTypeNameCache.generation(other);
        String[] oldNames = {"inherited"}, liveNames = {"local"};
        first.clear();
        SpringTypeNameCache.publish(first, String.class, liveNames, SpringTypeNameCache.generation(first));
        SpringTypeNameCache.publish(first, String.class, oldNames, firstScan);
        SpringTypeNameCache.publish(other, String.class, oldNames, otherScan);
        assertSame(liveNames, first.get(String.class));
        assertSame(oldNames, other.get(String.class));
    }
}
