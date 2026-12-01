/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.transform.KeepBaseline;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;
import java.util.*;
import static org.objectweb.asm.Opcodes.*;

/**
 * Proves that running the physical constructor, with removed dependencies passed as null, followed by the
 * stores of the added dependencies, is equivalent to the saved constructor.
 *
 * <p>The saved constructor is rewritten into the physical layout: retained parameters are matched by name
 * (by unique type when names are not compiled in) and moved to their physical slots, added dependency stores
 * and initializers of new fields are dropped (new fields initialize on first read), and the store of every
 * removed parameter is put back where the physical constructor kept it. The result must digest to the
 * physical constructor, so the physical body is proven to do exactly that and nothing else.
 */
final class SpringConstructorExtension {
    /** An added dependency: the field it initializes, its type, its explicit qualifier and its parameter name. */
    record Slot(String field, String descriptor, String qualifier, String parameter) { }
    /** Added dependencies and the physical parameter indices that the saved constructor no longer takes. */
    /** {@code removed} maps each physical parameter index the saved constructor no longer takes to the field it filled. */
    record Plan(List<Slot> added, Map<Integer,String> removed, boolean debugNamesOnly) { }
    private SpringConstructorExtension() { }

    private record Segment(int start, int end, int parameter, FieldInsnNode store) {
        boolean parameterStore() { return parameter >= 0; }
    }

    static Plan assignments(ClassNode owner, java.lang.reflect.Constructor<?> original, KeepBaseline.Fingerprint baseline) {
        String physical = Type.getConstructorDescriptor(original);
        List<MethodNode> constructors = owner.methods.stream().filter(m -> m.name.equals("<init>")).toList();
        require(constructors.size() == 1, "multiple constructors");
        MethodNode constructor = constructors.get(0);
        require(constructor.tryCatchBlocks.isEmpty() && constructor.signature == null, "generic or guarded constructor");
        Type[] old = Type.getArgumentTypes(physical), args = Type.getArgumentTypes(constructor.desc);
        String[] oldNames = physicalNames(original), newNames = savedNames(constructor, args);
        int[] mapped = match(old, args, oldNames, newNames);
        boolean[] retained = new boolean[old.length];
        for (int i = 0; i < args.length; i++) {
            if (mapped[i] < 0) continue;
            retained[mapped[i]] = true;
            var parameter = original.getParameters()[mapped[i]];
            String qualifier = null;
            for (var annotation : parameter.getDeclaredAnnotations()) {
                require(annotation.annotationType().getName().equals("org.springframework.beans.factory.annotation.Qualifier"),
                        "unsupported existing dependency annotation");
                try { qualifier = (String) annotation.annotationType().getMethod("value").invoke(annotation); }
                catch (ReflectiveOperationException unavailable) { throw new IllegalArgumentException(unavailable); }
            }
            require(Objects.equals(qualifier, qualifier(constructor, i)), "existing dependency qualifier changed");
        }
        int[] newSlots = slots(args), oldSlots = slots(old);
        Map<Integer,Integer> parameterAt = new HashMap<>();
        for (int i = 0; i < args.length; i++) parameterAt.put(newSlots[i], i);

        var code = Arrays.stream(constructor.instructions.toArray()).filter(n -> n.getOpcode() >= 0).toList();
        var frames = frames(owner, constructor);
        require(!code.isEmpty() && self(code.get(0)), "different superclass initialization");
        InsnList rebuilt = new InsnList();
        rebuilt.add(new VarInsnNode(ALOAD, 0));
        int at = 1;
        Set<Integer> superArguments = new HashSet<>();
        while (at < code.size() && code.get(at) instanceof VarInsnNode load && load.var != 0 && parameterAt.containsKey(load.var)) {
            int index = parameterAt.get(load.var);
            superArguments.add(index);
            require(mapped[index] >= 0 && load.getOpcode() == args[index].getOpcode(ILOAD), "constructor delegates or runs custom logic");
            rebuilt.add(new VarInsnNode(load.getOpcode(), oldSlots[mapped[index]]));
            at++;
        }
        require(at < code.size() && code.get(at) instanceof MethodInsnNode call && call.getOpcode() == INVOKESPECIAL
                && call.name.equals("<init>") && call.owner.equals(owner.superName), "constructor delegates or runs custom logic");
        rebuilt.add(code.get(at++).clone(Map.of()));

        List<Segment> segments = new ArrayList<>();
        while (at < code.size() - 1) {
            Segment segment = segment(owner, code, at, frames, parameterAt, args);
            segments.add(segment);
            at = segment.end + 1;
        }
        require(at == code.size() - 1 && code.get(at).getOpcode() == RETURN, "constructor contains non-assignment logic");

        List<Slot> added = new ArrayList<>();
        Set<String> fields = new HashSet<>();
        Set<Integer> stored = new HashSet<>();
        FieldInsnNode[] physicalStore = new FieldInsnNode[old.length];
        boolean storesPlaced = false;
        for (Segment segment : segments) {
            FieldInsnNode field = segment.store;
            require(fields.add(field.name), "field assigned twice in constructor: " + field.name);
            boolean physicalField = baseline.fields().contains(field.name + ":" + field.desc);
            boolean declared = owner.fields.stream().anyMatch(f -> f.name.equals(field.name) && f.desc.equals(field.desc) && (f.access & ACC_STATIC) == 0);
            if (!segment.parameterStore()) {
                // A physical field keeps its initializer inside the physical constructor; a new field runs its own on first read.
                require(declared, "constructor initializes an undeclared field: " + field.name);
                if (physicalField) for (int i = segment.start; i <= segment.end; i++) rebuilt.add(code.get(i).clone(Map.of()));
                continue;
            }
            int index = segment.parameter;
            require(stored.add(index), "dependency assigned twice: " + field.name);
            if (mapped[index] >= 0) {
                physicalStore[mapped[index]] = field;
            } else {
                require(args[index].getSort() == Type.OBJECT && field.desc.equals(args[index].getDescriptor()) && !physicalField && declared,
                        "new argument must initialize a new dependency field");
                added.add(new Slot(field.name, field.desc, qualifier(constructor, index), newNames == null ? null : newNames[index]));
            }
            if (!storesPlaced) {
                storesPlaced = true;
                rebuilt.add(new InsnNode(NOP)); // placeholder replaced by the physical store block
            }
        }
        for (int i = 0; i < args.length; i++)
            require(stored.contains(i) || superArguments.contains(i), "constructor contains unused dependencies");
        Map<Integer,String> removed = new TreeMap<>();
        InsnList block = new InsnList();
        for (int j = 0; j < old.length; j++) {
            if (!retained[j]) {
                require(old[j].getSort() == Type.OBJECT || old[j].getSort() == Type.ARRAY, "removed scalar constructor argument");
                physicalStore[j] = removedField(owner, baseline, old[j], oldNames == null ? null : oldNames[j], physicalStore);
                if (physicalStore[j] == null) continue; // A parameter only passed to super(...) fails the digest below.
                removed.put(j, physicalStore[j].name);
            } else if (physicalStore[j] == null) continue;
            block.add(new VarInsnNode(ALOAD, 0));
            block.add(new VarInsnNode(old[j].getOpcode(ILOAD), oldSlots[j]));
            block.add(new FieldInsnNode(PUTFIELD, owner.name, physicalStore[j].name, physicalStore[j].desc));
        }
        AbstractInsnNode placeholder = null;
        for (var n : rebuilt) if (n.getOpcode() == NOP) placeholder = n;
        if (placeholder != null) { rebuilt.insert(placeholder, block); rebuilt.remove(placeholder); }
        else rebuilt.add(block);
        rebuilt.add(new InsnNode(RETURN));

        var proof = new MethodNode(constructor.access, "<init>", physical, null, null);
        proof.instructions = rebuilt;
        require(Objects.equals(baseline.constructors().get(physical), KeepBaseline.digest(proof)),
                "previous constructor work changed");
        // Without MethodParameters, Spring 5.3 still reads names from debug info and Spring 6 does not: a tie that
        // the parameter name could break is then version dependent.
        boolean debugNamesOnly = newNames == null && constructor.localVariables != null && !constructor.localVariables.isEmpty();
        return new Plan(List.copyOf(added), Collections.unmodifiableMap(removed), debugNamesOnly);
    }

    /** The field a removed parameter was stored into: by the parameter's name, or the only gone field of its type. */
    private static FieldInsnNode removedField(ClassNode owner, KeepBaseline.Fingerprint baseline, Type type, String name, FieldInsnNode[] taken) {
        Set<String> used = new HashSet<>();
        for (var f : taken) if (f != null) used.add(f.name);
        List<String> candidates = new ArrayList<>();
        for (String field : baseline.fields()) {
            int colon = field.indexOf(':');
            String fieldName = field.substring(0, colon);
            if (!field.substring(colon + 1).equals(type.getDescriptor()) || used.contains(fieldName)) continue;
            if (fieldName.equals(name)) {
                // Still declared (now injected by @Autowired or a setter, say): the physical constructor would leave it null.
                require(owner.fields.stream().noneMatch(f -> f.name.equals(fieldName)),
                        "removed constructor dependency " + fieldName + " is still a field; restart to apply");
                return new FieldInsnNode(PUTFIELD, owner.name, fieldName, type.getDescriptor());
            }
            if (owner.fields.stream().noneMatch(f -> f.name.equals(fieldName))) candidates.add(fieldName);
        }
        return candidates.size() == 1 ? new FieldInsnNode(PUTFIELD, owner.name, candidates.get(0), type.getDescriptor()) : null;
    }

    /** One {@code this.f = <value>} statement starting on an empty stack at {@code start}. */
    private static Segment segment(ClassNode owner, List<AbstractInsnNode> code, int start, Map<AbstractInsnNode,Frame<SourceValue>> frames,
                                   Map<Integer,Integer> parameterAt, Type[] args) {
        Frame<SourceValue> first = frames.get(code.get(start));
        require(self(code.get(start)) && first != null && first.getStackSize() == 0, "constructor body contains logic");
        if (start + 2 < code.size() && code.get(start + 1) instanceof VarInsnNode load && load.var != 0
                && parameterAt.containsKey(load.var) && code.get(start + 2) instanceof FieldInsnNode store
                && store.getOpcode() == PUTFIELD && store.owner.equals(owner.name)) {
            int index = parameterAt.get(load.var);
            require(load.getOpcode() == args[index].getOpcode(ILOAD), "unsupported constructor assignment");
            return new Segment(start, start + 2, index, store);
        }
        // A field initializer: a value built without this, parameters, locals or branches.
        for (int i = start + 1; i < code.size(); i++) {
            AbstractInsnNode n = code.get(i);
            if (n instanceof FieldInsnNode store && store.getOpcode() == PUTFIELD) {
                // The receiver must be the statement's own this, never a value the expression produced.
                Frame<SourceValue> frame = frames.get(n);
                require(store.owner.equals(owner.name) && i > start + 1 && frame != null && frame.getStackSize() == 2
                        && frame.getStack(0).insns.size() == 1 && frame.getStack(0).insns.contains(code.get(start)),
                        "constructor body contains logic");
                return new Segment(start, i, -1, store);
            }
            require(pure(owner, code, i), "constructor body contains logic");
        }
        throw new IllegalArgumentException("constructor body contains logic");
    }

    private static boolean pure(ClassNode owner, List<AbstractInsnNode> code, int i) {
        AbstractInsnNode n = code.get(i);
        int op = n.getOpcode();
        if (op >= ACONST_NULL && op <= LDC) return true;
        if (n instanceof TypeInsnNode type) return (op == NEW || op == CHECKCAST) && !type.desc.equals(owner.name);
        if (op == DUP) return code.get(i - 1).getOpcode() == NEW;
        if (n instanceof FieldInsnNode field) return op == GETSTATIC && !field.owner.equals(owner.name);
        if (n instanceof MethodInsnNode call) {
            if (call.owner.equals(owner.name)) return false;
            return op == INVOKESTATIC || op == INVOKEVIRTUAL || op == INVOKEINTERFACE
                    || op == INVOKESPECIAL && call.name.equals("<init>");
        }
        return false;
    }

    private static Map<AbstractInsnNode,Frame<SourceValue>> frames(ClassNode owner, MethodNode constructor) {
        Frame<SourceValue>[] frames;
        try { frames = new Analyzer<>(new SourceInterpreter()).analyze(owner.name, constructor); }
        catch (AnalyzerException unreadable) { throw new IllegalArgumentException("constructor bytecode not analyzable", unreadable); }
        Map<AbstractInsnNode,Frame<SourceValue>> result = new IdentityHashMap<>();
        for (int i = 0; i < frames.length; i++) if (frames[i] != null) result.put(constructor.instructions.get(i), frames[i]);
        return result;
    }

    private static int[] slots(Type[] types) {
        int[] slots = new int[types.length];
        int local = 1;
        for (int i = 0; i < types.length; i++) { slots[i] = local; local += types[i].getSize(); }
        return slots;
    }

    private static String[] physicalNames(java.lang.reflect.Constructor<?> original) {
        var parameters = original.getParameters();
        String[] names = new String[parameters.length];
        for (int i = 0; i < names.length; i++) {
            if (!parameters[i].isNamePresent()) return null;
            names[i] = parameters[i].getName();
        }
        return names;
    }

    private static String[] savedNames(MethodNode constructor, Type[] args) {
        String[] names = new String[args.length];
        if (constructor.parameters != null && constructor.parameters.size() == args.length) {
            for (int i = 0; i < names.length; i++) {
                names[i] = constructor.parameters.get(i).name;
                if (names[i] == null) return null;
            }
            return names;
        }
        return null;
    }

    /** Saved parameter index to physical parameter index, or -1 for an added dependency. */
    private static int[] match(Type[] old, Type[] args, String[] oldNames, String[] newNames) {
        int[] mapped = new int[args.length];
        Arrays.fill(mapped, -1);
        if (oldNames != null && newNames != null) {
            require(new HashSet<>(Arrays.asList(newNames)).size() == newNames.length, "duplicate parameter names");
            for (int i = 0; i < args.length; i++) for (int j = 0; j < old.length; j++) {
                if (!newNames[i].equals(oldNames[j])) continue;
                require(args[i].equals(old[j]), "dependency " + newNames[i] + " changed its type");
                mapped[i] = j;
            }
            return mapped;
        }
        for (int i = 0; i < args.length; i++) {
            int saved = 0, physical = 0, at = -1;
            for (Type t : args) if (t.equals(args[i])) saved++;
            for (int j = 0; j < old.length; j++) if (old[j].equals(args[i])) { physical++; at = j; }
            if (physical == 0) continue;
            require(saved == 1 && physical == 1, "parameter names are unavailable and " + args[i].getClassName()
                    + " is taken more than once; compile with -parameters");
            mapped[i] = at;
        }
        // A type that is gone from the saved constructor but repeated in the physical one is just as ambiguous.
        for (int j = 0; j < old.length; j++) {
            int physical = 0;
            for (Type t : old) if (t.equals(old[j])) physical++;
            require(physical == 1, "parameter names are unavailable and " + old[j].getClassName()
                    + " is taken more than once; compile with -parameters");
        }
        return mapped;
    }

    private static String qualifier(MethodNode constructor, int index) {
        var annotations = constructor.visibleParameterAnnotations;
        String result = null;
        if (annotations != null && annotations[index] != null) for (var a : annotations[index]) {
            require(a.desc.equals("Lorg/springframework/beans/factory/annotation/Qualifier;")
                    && a.values != null && a.values.size() == 2 && "value".equals(a.values.get(0))
                    && a.values.get(1) instanceof String && !((String) a.values.get(1)).isBlank(), "unsupported dependency annotation");
            result = (String) a.values.get(1);
        }
        return result;
    }

    private static boolean self(AbstractInsnNode n) {
        return n instanceof VarInsnNode v && v.getOpcode() == ALOAD && v.var == 0;
    }

    static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalArgumentException(reason);
    }
}
