/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import java.io.DataInputStream;
import java.util.*;

/**
 * The bean types a class looks up by type while it starts: in its constructors, its
 * initialization callbacks and the methods of the same class they call. A registry that
 * collects its entries there (SAP Commerce's field-set and restriction registries do) keeps
 * what it found, so a bean added later is not among them until a restart. A lookup made later,
 * on each call or in a system setup step, sees the added bean by itself and does not count.
 * Reads the class file only; nothing is loaded or run.
 */
final class StartupLookups {
    private StartupLookups() { }

    private static final Set<String> LOOKUPS = Set.of("getBeansOfType", "getBeanNamesForType", "beansOfTypeIncludingAncestors",
            "beanNamesForTypeIncludingAncestors", "getBeansWithAnnotation", "getBeanNamesForAnnotation");
    /** Methods Spring calls while it creates or starts a bean. */
    static final Set<String> STARTUP = Set.of("<init>", "afterPropertiesSet", "setApplicationContext", "setBeanFactory",
            "afterSingletonsInstantiated", "onApplicationEvent");

    private record Invocation(String owner, String name) { }
    private record MethodCode(String name, List<Invocation> calls, List<String> classLiterals) { }

    /**
     * Results per class, read from the class file on the class path (in SAP Commerce usually the
     * jar, which a hot swap leaves as it is). A class whose startup code was changed by a swap can
     * therefore be judged by either version; only class-path bytes are read, never live ones.
     */
    private static final Map<Class<?>, Map<Set<String>, Set<String>>> TYPES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Class<?>, Set<String>> CONSTANTS = Collections.synchronizedMap(new WeakHashMap<>());

    /** Class literals used by a by-type lookup reachable from the startup methods, in internal names with dots. */
    static Set<String> types(Class<?> type, Set<String> startMethods) {
        Map<Set<String>, Set<String>> byStarts = TYPES.computeIfAbsent(type, unused -> new java.util.concurrent.ConcurrentHashMap<>());
        return byStarts.computeIfAbsent(Set.copyOf(startMethods), starts -> scanTypes(type, starts));
    }

    private static Set<String> scanTypes(Class<?> type, Set<String> startMethods) {
        // The class and its superclasses: a startup callback inherited from a framework class
        // (OCC's mapper calls an inherited init(), which calls the overridden configure())
        // reaches methods anywhere in the chain. Calls on any class of the chain are followed,
        // to every declaration of that name, which covers whichever override runs.
        Set<String> self = new HashSet<>();
        Map<String, List<MethodCode>> byName = new HashMap<>();
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            if (c.getName().startsWith("java.")) break;
            self.add(c.getName().replace('.', '/'));
            for (MethodCode method : read(c)) byName.computeIfAbsent(method.name, unused -> new ArrayList<>()).add(method);
        }
        if (byName.isEmpty()) return Set.of();
        Deque<String> pending = new ArrayDeque<>();
        Set<String> reached = new HashSet<>();
        for (String start : startMethods) if (byName.containsKey(start) && reached.add(start)) pending.add(start);
        boolean looksUp = false;
        Set<String> literals = new LinkedHashSet<>();
        while (!pending.isEmpty()) {
            String current = pending.poll();
            // A lambda's body is a synthetic method named after the method that declares it.
            for (String name : byName.keySet())
                if (name.startsWith("lambda$" + current + "$") && reached.add(name)) pending.add(name);
            for (MethodCode method : byName.get(current)) {
                literals.addAll(method.classLiterals);
                for (Invocation call : method.calls) {
                    if (LOOKUPS.contains(call.name)) looksUp = true;
                    if (self.contains(call.owner) && byName.containsKey(call.name) && reached.add(call.name)) pending.add(call.name);
                }
            }
        }
        if (!looksUp) return Set.of();
        Set<String> names = new LinkedHashSet<>();
        for (String literal : literals) if (!literal.startsWith("[") && !literal.startsWith("java/")) names.add(literal.replace('/', '.'));
        return names;
    }

    /** Every class a class file names in its constant pool, with dots; empty when unreadable. */
    static Set<String> classConstants(Class<?> type) {
        return CONSTANTS.computeIfAbsent(type, StartupLookups::readClassConstants);
    }

    private static Set<String> readClassConstants(Class<?> type) {
        ClassLoader loader = type.getClassLoader();
        if (loader == null) return Set.of();
        try (var in = loader.getResourceAsStream(type.getName().replace('.', '/') + ".class")) {
            if (in == null) return Set.of();
            var data = new DataInputStream(new java.io.BufferedInputStream(in));
            if (data.readInt() != 0xCAFEBABE) return Set.of();
            data.readUnsignedShort(); data.readUnsignedShort();
            int count = data.readUnsignedShort();
            String[] utf = new String[count];
            List<Integer> classes = new ArrayList<>();
            for (int i = 1; i < count; i++) {
                int tag = data.readUnsignedByte();
                switch (tag) {
                    case 1 -> utf[i] = data.readUTF();
                    case 7 -> classes.add(data.readUnsignedShort());
                    case 8, 16, 19, 20 -> data.readUnsignedShort();
                    case 15 -> { data.readUnsignedByte(); data.readUnsignedShort(); }
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> data.readInt();
                    case 5, 6 -> { data.readLong(); i++; }
                    default -> { return Set.of(); }
                }
            }
            Set<String> names = new LinkedHashSet<>();
            for (int index : classes) {
                String name = utf[index];
                if (name != null && !name.startsWith("[")) names.add(name.replace('/', '.'));
            }
            return names;
        } catch (java.io.IOException | RuntimeException unreadable) {
            return Set.of();
        }
    }

    private static List<MethodCode> read(Class<?> type) {
        String resource = type.getName().replace('.', '/') + ".class";
        ClassLoader loader = type.getClassLoader();
        if (loader == null) return List.of();
        try (var in = loader.getResourceAsStream(resource)) {
            if (in == null) return List.of();
            var data = new DataInputStream(new java.io.BufferedInputStream(in));
            if (data.readInt() != 0xCAFEBABE) return List.of();
            data.readUnsignedShort(); data.readUnsignedShort();
            int count = data.readUnsignedShort();
            int[] tags = new int[count];
            int[] first = new int[count], second = new int[count];
            String[] utf = new String[count];
            for (int i = 1; i < count; i++) {
                int tag = data.readUnsignedByte();
                tags[i] = tag;
                switch (tag) {
                    case 1 -> utf[i] = data.readUTF();
                    case 7, 8, 16, 19, 20 -> first[i] = data.readUnsignedShort();
                    case 9, 10, 11, 12, 17, 18 -> { first[i] = data.readUnsignedShort(); second[i] = data.readUnsignedShort(); }
                    case 15 -> { data.readUnsignedByte(); data.readUnsignedShort(); }
                    case 3, 4 -> data.readInt();
                    case 5, 6 -> { data.readLong(); i++; }
                    default -> { return List.of(); }
                }
            }
            data.readUnsignedShort(); data.readUnsignedShort(); data.readUnsignedShort();
            int interfaces = data.readUnsignedShort();
            for (int i = 0; i < interfaces; i++) data.readUnsignedShort();
            int fields = data.readUnsignedShort();
            for (int i = 0; i < fields; i++) { data.readUnsignedShort(); data.readUnsignedShort(); data.readUnsignedShort(); skipAttributes(data); }
            int methodCount = data.readUnsignedShort();
            List<MethodCode> methods = new ArrayList<>();
            for (int i = 0; i < methodCount; i++) {
                data.readUnsignedShort();
                String name = utf[data.readUnsignedShort()];
                data.readUnsignedShort();
                List<Invocation> calls = new ArrayList<>();
                List<String> literals = new ArrayList<>();
                int attributes = data.readUnsignedShort();
                for (int a = 0; a < attributes; a++) {
                    String attribute = utf[data.readUnsignedShort()];
                    int length = data.readInt();
                    byte[] body = data.readNBytes(length);
                    if ("Code".equals(attribute)) scan(body, tags, first, second, utf, calls, literals);
                }
                methods.add(new MethodCode(name, calls, literals));
            }
            return methods;
        } catch (java.io.IOException | RuntimeException unreadable) {
            return List.of();
        }
    }

    private static void skipAttributes(DataInputStream data) throws java.io.IOException {
        int attributes = data.readUnsignedShort();
        for (int a = 0; a < attributes; a++) { data.readUnsignedShort(); data.skipNBytes(data.readInt()); }
    }

    /** Walks one Code attribute: invocations and the class literals loaded with ldc. */
    private static void scan(byte[] body, int[] tags, int[] first, int[] second, String[] utf,
                             List<Invocation> calls, List<String> literals) {
        int codeLength = ((body[4] & 0xFF) << 24) | ((body[5] & 0xFF) << 16) | ((body[6] & 0xFF) << 8) | (body[7] & 0xFF);
        int start = 8, end = start + codeLength;
        int pc = start;
        while (pc < end) {
            int op = body[pc] & 0xFF;
            switch (op) {
                case 0x12 -> { literal(body[pc + 1] & 0xFF, tags, first, utf, literals); pc += 2; }
                case 0x13 -> { literal(u2(body, pc + 1), tags, first, utf, literals); pc += 3; }
                case 0xB6, 0xB7, 0xB8 -> { invocation(u2(body, pc + 1), first, second, utf, calls); pc += 3; }
                case 0xB9 -> { invocation(u2(body, pc + 1), first, second, utf, calls); pc += 5; }
                case 0xBA -> pc += 5;
                case 0xAA -> {
                    int p = start + ((pc - start + 4) & ~3);
                    int low = s4(body, p + 4), high = s4(body, p + 8);
                    pc = p + 12 + 4 * (high - low + 1);
                }
                case 0xAB -> {
                    int p = start + ((pc - start + 4) & ~3);
                    pc = p + 8 + 8 * s4(body, p + 4);
                }
                case 0xC4 -> pc += (body[pc + 1] & 0xFF) == 0x84 ? 6 : 4;
                default -> pc += LENGTH[op];
            }
        }
    }

    private static void literal(int index, int[] tags, int[] first, String[] utf, List<String> literals) {
        if (tags[index] == 7) literals.add(utf[first[index]]);
    }

    private static void invocation(int index, int[] first, int[] second, String[] utf, List<Invocation> calls) {
        String owner = utf[first[first[index]]];
        String name = utf[first[second[index]]];
        calls.add(new Invocation(owner, name));
    }

    private static int u2(byte[] b, int i) { return ((b[i] & 0xFF) << 8) | (b[i + 1] & 0xFF); }
    private static int s4(byte[] b, int i) { return (b[i] << 24) | ((b[i + 1] & 0xFF) << 16) | ((b[i + 2] & 0xFF) << 8) | (b[i + 3] & 0xFF); }

    /** Instruction lengths for opcodes without operands of variable size. */
    private static final int[] LENGTH = new int[256];
    static {
        Arrays.fill(LENGTH, 1);
        for (int op : new int[]{0x10, 0x12, 0x15, 0x16, 0x17, 0x18, 0x19, 0x36, 0x37, 0x38, 0x39, 0x3A, 0xA9, 0xBC}) LENGTH[op] = 2;
        for (int op : new int[]{0x11, 0x13, 0x14, 0x84, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6, 0xB7, 0xB8, 0xBB, 0xBD, 0xC0, 0xC1,
                0xC6, 0xC7}) LENGTH[op] = 3;
        for (int op = 0x99; op <= 0xA8; op++) LENGTH[op] = 3;
        LENGTH[0xC5] = 4;
        LENGTH[0xC8] = 5; LENGTH[0xC9] = 5; LENGTH[0xB9] = 5; LENGTH[0xBA] = 5;
    }
}
