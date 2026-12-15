/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.transform;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import java.lang.ref.*;
import java.util.*;
import java.security.MessageDigest;
import java.nio.ByteBuffer;

/** Raw user-class fingerprints; weak loader ownership, independent of transformed schemas. */
public final class KeepBaseline {
    private KeepBaseline() { }
    public record Fingerprint(Map<String,Long> constructors, Map<String,Long> methods,
                              Set<String> injection, Set<String> lifecycle,
                              Set<String> fields, Set<String> publicMethods, String annotations,
                              Map<String,String> memberAnnotations, Map<String,Long> initializers,
                              Map<String,String> signatures) {
        public Fingerprint(Map<String,Long> constructors,Map<String,Long> methods,Set<String> injection,Set<String> lifecycle,
                           Set<String> fields,Set<String> publicMethods,String annotations,Map<String,String> memberAnnotations) {
            this(constructors,methods,injection,lifecycle,fields,publicMethods,annotations,memberAnnotations,Map.of());
        }
        public Fingerprint(Map<String,Long> constructors,Map<String,Long> methods,Set<String> injection,Set<String> lifecycle,
                           Set<String> fields,Set<String> publicMethods,String annotations,Map<String,String> memberAnnotations,
                           Map<String,Long> initializers) {
            this(constructors,methods,injection,lifecycle,fields,publicMethods,annotations,memberAnnotations,initializers,Map.of());
        }
    }
    public record Input(Fingerprint old, byte[] newRaw, ConditionSnapshot conditions) {
        public Input(Fingerprint old, byte[] newRaw) { this(old, newRaw, null); }
    }
    public static synchronized Input input(Class<?> type, byte[] raw) {
        Entry entry = entry(type);
        return new Input(entry == null ? null : entry.fingerprint, raw, entry == null ? null : entry.conditions);
    }
    public static synchronized ConditionSnapshot conditions(Class<?> type) {
        Entry entry = entry(type);
        return entry == null ? null : entry.conditions;
    }
    private static Entry entry(Class<?> type) {
        return type == null ? null : owners(type.getClassLoader(),false).get(type.getName().replace('.','/'));
    }
    private static final ReferenceQueue<ClassLoader> COLLECTED = new ReferenceQueue<>();
    private static final Map<LoaderKey,Map<String,Entry>> OWNERS = new HashMap<>();
    private static final class Entry {
        Fingerprint fingerprint;
        ConditionSnapshot conditions;
        String recordMetadata;
        Map<String,Long> physicalConstructors;
        Map<String,Long> physicalInitializers;
        Map<String,Long> logicalRecordConstructors;
        byte[] logicalRecordDeclaration;
        Map<String,Long> logicalRecordInitializers;
        long reloads;
        final boolean witnessedLoad;
        Entry(Fingerprint fingerprint) {
            witnessedLoad = fingerprint != null;
            this.fingerprint=fingerprint;
            this.physicalConstructors=fingerprint==null?null:fingerprint.constructors();
            this.physicalInitializers=fingerprint==null?null:fingerprint.initializers();
        }
    }
    private static volatile java.util.function.Predicate<String> watched = name -> true;
    /** No installed watch inventory means unknown, not immutable. */
    public static void setWatchedPredicate(java.util.function.Predicate<String> predicate) {
        watched=predicate==null ? name -> true : predicate;
    }
    /** An ancestor's creation code is safe only with complete loader-specific history. */
    public static boolean unchangedAncestor(Class<?> type) {
        if(type==null)return false;
        try {
            if(!watched.test(type.getName().replace('.','/')))return true;
            synchronized(KeepBaseline.class) {
                Entry entry=owners(type.getClassLoader(),false).get(type.getName().replace('.','/'));
                return entry!=null && entry.fingerprint!=null && entry.reloads==0;
            }
        } catch(RuntimeException|LinkageError unavailable) { return false; }
    }
    public static synchronized long reloadCount(Class<?> type) {
        if(type==null)return 0;
        Entry entry=owners(type.getClassLoader(),false).get(type.getName().replace('.','/'));
        return entry==null ? 0 : entry.reloads;
    }
    private static final class LoaderKey extends WeakReference<ClassLoader> {
        private final int hash;
        LoaderKey(ClassLoader loader) { super(loader,COLLECTED); hash=System.identityHashCode(loader); }
        public int hashCode() { return hash; }
        public boolean equals(Object other) { return this==other || other instanceof LoaderKey k && get()!=null && get()==k.get(); }
    }
    private static Map<String,Entry> owners(ClassLoader loader, boolean create) {
        Reference<? extends ClassLoader> dead;
        while ((dead=COLLECTED.poll())!=null) OWNERS.remove(dead);
        if (loader==null) return Map.of();
        var key=new LoaderKey(loader);
        return create ? OWNERS.computeIfAbsent(key,k->new HashMap<>()) : OWNERS.getOrDefault(key,Map.of());
    }
    /** Never throws: it runs inside class definition, and missing evidence already selects recreation. */
    public static void capture(ClassLoader loader,String internalName,byte[] raw) {
        if(loader==null)return;
        Fingerprint print; String metadata; ConditionSnapshot conditions;
        try {
            ClassNode node = read(raw);
            print = fingerprint(node);
            metadata = recordMetadataToken(raw);
            conditions = ConditionSnapshot.from(loader, node);
        } catch(RuntimeException|LinkageError unavailable) { return; }
        synchronized(KeepBaseline.class) {
            Entry entry=new Entry(print); entry.recordMetadata=metadata; entry.conditions=conditions;
            owners(loader,true).putIfAbsent(internalName,entry);
        }
    }
    public static synchronized Fingerprint get(Class<?> type) {
        Entry entry=entry(type);
        return entry==null ? null : entry.fingerprint;
    }
    /** A reload-created fingerprint must not turn a pre-watch class into a watched-load admission. */
    public static synchronized boolean witnessedLoad(Class<?> type) {
        Entry entry = type == null ? null : owners(type.getClassLoader(),false).get(type.getName().replace('.','/'));
        return entry != null && entry.witnessedLoad;
    }
    /** Logical framework advancement is not evidence that native constructor bodies landed. */
    public static synchronized boolean constructorBodiesUnchanged(Class<?> type, byte[] raw) {
        if(type==null)return false;
        Entry entry=owners(type.getClassLoader(),false).get(type.getName().replace('.','/'));
        if(entry==null || entry.physicalConstructors==null)return false;
        try {
            Map<String,Long> next=fingerprint(raw).constructors();
            // Added logical overloads are stripped from the VM payload; only physical descriptors matter.
            return entry.physicalConstructors.entrySet().stream()
                    .allMatch(old -> Objects.equals(old.getValue(),next.get(old.getKey())));
        } catch(RuntimeException | LinkageError unavailable) { return false; }
    }
    /**
     * Whether every physical constructor the new source still declares keeps
     * its body. A constructor the source no longer declares is not an edit
     * of one: the removal splice keeps its previous body in the payload, and
     * when that is not possible the reloader names the refusal itself. The
     * strict {@link #constructorBodiesUnchanged} stays the record receipt,
     * where a canonical constructor that went away is the change.
     */
    public static synchronized boolean survivingConstructorBodiesUnchanged(Class<?> type, byte[] raw) {
        if(type==null)return false;
        Entry entry=owners(type.getClassLoader(),false).get(type.getName().replace('.','/'));
        if(entry==null || entry.physicalConstructors==null)return false;
        try {
            Map<String,Long> next=fingerprint(raw).constructors();
            return entry.physicalConstructors.entrySet().stream()
                    .filter(old -> next.containsKey(old.getKey()))
                    .allMatch(old -> Objects.equals(old.getValue(),next.get(old.getKey())));
        } catch(RuntimeException | LinkageError unavailable) { return false; }
    }
    public static synchronized boolean staticInitializerUnchanged(Class<?> type,byte[] raw) {
        if(type==null)return false;
        Entry entry=owners(type.getClassLoader(),false).get(type.getName().replace('.','/'));
        if(entry==null || entry.physicalInitializers==null)return false;
        try {return entry.physicalInitializers.equals(fingerprint(raw).initializers());}
        catch(RuntimeException | LinkageError unavailable){return false;}
    }
    /** Update constructor/initializer proof only after native admission, with raw user bytes. */
    public static synchronized void constructorBodiesApplied(Class<?> type, byte[] raw) {
        if(type==null)return;
        Entry entry=owners(type.getClassLoader(),false).get(type.getName().replace('.','/'));
        if(entry==null)return;
        try {
            Fingerprint admitted=fingerprint(raw);
            Map<String,Long> next=admitted.constructors();
            if(entry.physicalConstructors!=null) {
                // An ordinary class admitted without a constructor its source
                // removed had that constructor's previous body spliced back
                // (the JVM refuses a payload that is missing it), so it keeps
                // the old print. A record's canonical constructor is the
                // record receipt's business, which drops the proof as before.
                if(type.isRecord() && !next.keySet().containsAll(entry.physicalConstructors.keySet())) {
                    entry.physicalConstructors=null;
                    entry.physicalInitializers=admitted.initializers();
                    return;
                }
                Map<String,Long> physical=new TreeMap<>();
                for(var old:entry.physicalConstructors.entrySet())
                    physical.put(old.getKey(),next.containsKey(old.getKey())?next.get(old.getKey()):old.getValue());
                entry.physicalConstructors=Map.copyOf(physical);
            }
            entry.physicalInitializers=admitted.initializers();
        } catch(RuntimeException | LinkageError unavailable) {entry.physicalConstructors=null;entry.physicalInitializers=null;}
    }

    /** Full record schema proof, called only after the native cohort has actually committed. */
    public static synchronized boolean recordNativeSchemaApplied(Class<?> type,byte[] raw) {
        if(type==null || !type.isRecord())return false;
        Entry entry=owners(type.getClassLoader(),false).get(type.getName().replace('.','/'));
        if(entry==null)return false;
        try {
            ClassNode node=read(raw);
            if((node.access&Opcodes.ACC_RECORD)==0 || !node.name.equals(type.getName().replace('.','/')))return false;
            List<String> incoming=node.recordComponents==null?List.of():node.recordComponents.stream().map(c->c.name+":"+c.descriptor).toList();
            List<String> physical=Arrays.stream(com.onurkat.reclazz.bootstrap.ReflectionBridge.physicalRecordComponents(type))
                    .map(c->c.getName()+":"+Type.getDescriptor(c.getType())).toList();
            if(!incoming.equals(physical))return false;
            Fingerprint admitted=fingerprint(raw);
            Set<String> constructors=new TreeSet<>();
            for(var constructor:com.onurkat.reclazz.bootstrap.ReflectionBridge.physicalDeclaredConstructors(type))
                constructors.add(Type.getConstructorDescriptor(constructor));
            if(!constructors.equals(admitted.constructors().keySet()))return false;
            entry.recordMetadata=recordMetadataToken(raw);
            entry.physicalConstructors=admitted.constructors();entry.physicalInitializers=admitted.initializers();
            entry.logicalRecordConstructors=null;
            entry.logicalRecordDeclaration=null;
            entry.logicalRecordInitializers=null;
            return true;
        }catch(RuntimeException|LinkageError unavailable){return false;}
    }

    /** Virtual constructor admission is independent of the VM's unchanged startup constructor proof. */
    public static synchronized boolean recordVirtualSchemaApplied(Class<?> type,byte[] raw) {
        if(type==null || !type.isRecord())return false;
        Entry entry=owners(type.getClassLoader(),false).get(type.getName().replace('.','/'));
        if(entry==null)return false;
        try {
            ClassNode node=read(raw);
            if((node.access&Opcodes.ACC_RECORD)==0 || !node.name.equals(type.getName().replace('.','/')))return false;
            Fingerprint admitted=fingerprint(raw);
            String canonical="("+(node.recordComponents==null?"":node.recordComponents.stream().map(c->c.descriptor).collect(java.util.stream.Collectors.joining()))+")V";
            if(!admitted.constructors().containsKey(canonical))return false;
            byte[] declaration = recordDeclaration(raw);
            entry.logicalRecordConstructors=admitted.constructors();
            entry.logicalRecordInitializers=admitted.initializers();
            entry.logicalRecordDeclaration=declaration;
            return true;
        }catch(RuntimeException|LinkageError unavailable){return false;}
    }

    /** Route later body-only saves through the already-admitted logical record schema. */
    public static synchronized boolean hasVirtualRecordReceipt(Class<?> type) {
        if(type==null||!type.isRecord())return false;
        Entry entry=owners(type.getClassLoader(),false).get(type.getName().replace('.','/'));
        return entry!=null&&entry.logicalRecordConstructors!=null;
    }

    /** Ordinary methods can change independently after the logical declarations and initializers are admitted. */
    public static synchronized boolean requiresVirtualRecordPublication(Class<?> owner, byte[] raw) {
        if (!hasVirtualRecordReceipt(owner)) return false;
        Entry entry = owners(owner.getClassLoader(), false).get(owner.getName().replace('.', '/'));
        if (!Arrays.equals(entry.logicalRecordDeclaration, recordDeclaration(raw))) return true;
        Fingerprint changed = fingerprint(raw);
        return !entry.logicalRecordConstructors.equals(changed.constructors())
                || !entry.logicalRecordInitializers.equals(changed.initializers());
    }

    private static byte[] recordDeclaration(byte[] raw) {
        ClassWriter declaration = new ClassWriter(0);
        new ClassReader(raw).accept(declaration, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
        return declaration.toByteArray();
    }

    /** Consult only a committed virtual record receipt; ordinary physical checks keep their old semantics. */
    public static synchronized boolean recordLogicalConstructorBodiesUnchanged(Class<?> type,byte[] raw) {
        if(type==null)return false;
        Entry entry=owners(type.getClassLoader(),false).get(type.getName().replace('.','/'));
        if(entry==null || entry.logicalRecordConstructors==null)return false;
        try{return entry.logicalRecordConstructors.equals(fingerprint(raw).constructors());}
        catch(RuntimeException|LinkageError unavailable){return false;}
    }

    /** A fingerprint that cannot be read drops the old one: a stale baseline must not decide the next reload. */
    public static void advance(Class<?> type,byte[] raw) {
        if(type==null || type.getClassLoader()==null)return;
        String name=type.getName().replace('.','/');
        synchronized(KeepBaseline.class) {
            owners(type.getClassLoader(),true).computeIfAbsent(name,k->new Entry(null)).reloads++;
        }
        Fingerprint print; String metadata; ConditionSnapshot conditions;
        try {
            ClassNode node = read(raw);
            print = fingerprint(node);
            metadata = recordMetadataToken(raw);
            conditions = ConditionSnapshot.from(type.getClassLoader(), node);
        } catch(RuntimeException|LinkageError unavailable) { print=null; metadata=null; conditions=null; }
        synchronized(KeepBaseline.class) {
            var owned=owners(type.getClassLoader(),true);
            Entry entry = owned.get(name);
            entry.fingerprint=print; entry.recordMetadata=metadata; entry.conditions=conditions;
        }
    }
    /** Byte-only metadata comparison: erased descriptors alone cannot describe a record contract. */
    public static synchronized boolean recordMetadataChanged(Class<?> type,byte[] raw) {
        if(type==null)return false;
        Entry entry=owners(type.getClassLoader(),false).get(type.getName().replace('.','/'));
        return entry!=null && entry.recordMetadata!=null && !entry.recordMetadata.equals(recordMetadataToken(raw));
    }
    private static String recordMetadataToken(byte[] raw) {
        ClassReader reader=new ClassReader(raw);
        ClassNode shape=new ClassNode();reader.accept(shape,ClassReader.SKIP_CODE|ClassReader.SKIP_DEBUG|ClassReader.SKIP_FRAMES);
        if((shape.access&Opcodes.ACC_RECORD)==0)return null;
        Set<String> fields=new HashSet<>(),accessors=new HashSet<>();
        if(shape.recordComponents!=null)for(var component:shape.recordComponents) {
            fields.add(component.name+":"+component.descriptor);accessors.add(component.name+"()"+component.descriptor);
        }
        ClassWriter writer=new ClassWriter(0);
        reader.accept(new ClassVisitor(Opcodes.ASM9,writer) {
            @Override public FieldVisitor visitField(int access,String name,String descriptor,String signature,Object value) {
                return fields.contains(name+":"+descriptor)?super.visitField(access,name,descriptor,signature,value):null;
            }
            @Override public MethodVisitor visitMethod(int access,String name,String descriptor,String signature,String[] exceptions) {
                return name.equals("<init>")||accessors.contains(name+descriptor)?super.visitMethod(access,name,descriptor,signature,exceptions):null;
            }
            @Override public void visitInnerClass(String name,String outer,String inner,int access) { }
            @Override public void visitNestHost(String host) { }
            @Override public void visitNestMember(String member) { }
            @Override public void visitPermittedSubclass(String subclass) { }
            @Override public void visitAttribute(Attribute attribute) { }
        },ClassReader.SKIP_CODE|ClassReader.SKIP_DEBUG|ClassReader.SKIP_FRAMES);
        // This normalized metadata is an identity token, never a JVM definition payload.
        return Base64.getEncoder().encodeToString(writer.toByteArray());
    }
    public static ClassNode read(byte[] raw) {
        ClassNode c=new ClassNode(); new ClassReader(raw).accept(c,ClassReader.SKIP_DEBUG|ClassReader.SKIP_FRAMES); return c;
    }
    public static Fingerprint fingerprint(byte[] raw) { return fingerprint(read(raw)); }
    private static Fingerprint fingerprint(ClassNode c) {
        Map<String,Long> ctors=new TreeMap<>(), methods=new TreeMap<>(), initializers=new TreeMap<>();
        Map<String,String> members=new TreeMap<>();
        // Generic signatures: erasure hides a List<A> -> List<B> parameter edit that listener adapters infer types from.
        Map<String,String> signatures=new TreeMap<>();
        if(c.signature!=null)signatures.put("<class>",c.signature);
        Set<String> injection=new TreeSet<>(), lifecycle=new TreeSet<>(), fields=new TreeSet<>(), publics=new TreeSet<>();
        for(FieldNode f:c.fields) {
            if((f.access&Opcodes.ACC_STATIC)==0) fields.add(f.name+":"+f.desc);
            if(f.signature!=null)signatures.put("field "+f.name+":"+f.desc,f.signature);
            String metadata=annotations(f.visibleAnnotations)+annotations(f.invisibleAnnotations);
            if(!metadata.isEmpty())members.put(f.name+":"+f.desc,metadata);
            points(f.name+":"+f.desc,f.visibleAnnotations,injection,lifecycle);
            points(f.name+":"+f.desc,f.invisibleAnnotations,injection,lifecycle);
        }
        for(MethodNode m:c.methods) {
            String key=m.name+":"+m.desc;
            if(m.name.equals("<init>")) ctors.put(m.desc,digest(m));
            else if(m.name.equals("<clinit>"))initializers.put(m.desc,digest(m));
            else {
                // A business-body edit can remove a compiler-generated lambda helper.
                // Creation callbacks are user-declared; synthetic members are not creation signatures.
                if ((m.access & Opcodes.ACC_SYNTHETIC) == 0) methods.put(key,digest(m));
                if((m.access&Opcodes.ACC_PUBLIC)!=0) publics.add(key);
            }
            if((m.access&Opcodes.ACC_SYNTHETIC)==0) {
                if(m.signature!=null)signatures.put(key,m.signature);
                String metadata=annotations(m.visibleAnnotations)+annotations(m.invisibleAnnotations);
                if(m.visibleParameterAnnotations!=null) for(int i=0;i<m.visibleParameterAnnotations.length;i++) {
                    String parameter=annotations(m.visibleParameterAnnotations[i]);
                    if(!parameter.isEmpty())metadata+="visible@"+i+parameter;
                }
                if(m.invisibleParameterAnnotations!=null) for(int i=0;i<m.invisibleParameterAnnotations.length;i++) {
                    String parameter=annotations(m.invisibleParameterAnnotations[i]);
                    if(!parameter.isEmpty())metadata+="invisible@"+i+parameter;
                }
                if(!metadata.isEmpty())members.put(key,metadata);
            }
            points(key,m.visibleAnnotations,injection,lifecycle);
            points(key,m.invisibleAnnotations,injection,lifecycle);
            if(m.visibleParameterAnnotations!=null) for(int i=0;i<m.visibleParameterAnnotations.length;i++)
                points(key+"@"+i,m.visibleParameterAnnotations[i],injection,lifecycle);
            if(m.invisibleParameterAnnotations!=null) for(int i=0;i<m.invisibleParameterAnnotations.length;i++)
                points(key+"@"+i,m.invisibleParameterAnnotations[i],injection,lifecycle);
            if(m.name.equals("afterPropertiesSet")||m.name.equals("destroy")) lifecycle.add(key);
        }
        return new Fingerprint(Map.copyOf(ctors),Map.copyOf(methods),Set.copyOf(injection),Set.copyOf(lifecycle),
                Set.copyOf(fields),Set.copyOf(publics),annotations(c.visibleAnnotations)+annotations(c.invisibleAnnotations),Map.copyOf(members),Map.copyOf(initializers),Map.copyOf(signatures));
    }
    public static boolean injection(String desc) {
        return Set.of("Lorg/springframework/beans/factory/annotation/Autowired;","Lorg/springframework/beans/factory/annotation/Value;",
                "Ljavax/annotation/Resource;","Ljakarta/annotation/Resource;","Ljavax/inject/Inject;","Ljakarta/inject/Inject;").contains(desc);
    }
    public static boolean lifecycle(String desc) {
        return Set.of("Ljavax/annotation/PostConstruct;","Ljakarta/annotation/PostConstruct;",
                "Ljavax/annotation/PreDestroy;","Ljakarta/annotation/PreDestroy;").contains(desc);
    }
    private static void points(String key,List<AnnotationNode> nodes,Set<String> injection,Set<String> lifecycle) {
        if(nodes==null)return;
        for(var a:nodes) {
            if(injection(a.desc)) injection.add(key+"="+a.desc+value(a.values));
            if(lifecycle(a.desc)) lifecycle.add(key+"="+a.desc+value(a.values));
        }
    }
    private static String annotations(List<AnnotationNode> nodes) {
        if(nodes==null)return "";
        var result=new TreeSet<String>(); for(var a:nodes)result.add(a.desc+value(a.values)); return result.toString();
    }
    private static String value(Object o) {
        if(o instanceof AnnotationNode a)return a.desc+value(a.values);
        if(o instanceof List<?> l)return l.stream().map(KeepBaseline::value).toList().toString();
        if(o instanceof String[] a)return Arrays.toString(a);
        return String.valueOf(o);
    }
    /** Canonical method-only constant pool; debug data and frames never participate. */
    public static long digest(MethodNode m) {
        ClassWriter w=new ClassWriter(0);
        w.visit(Opcodes.V17,Opcodes.ACC_PUBLIC,"Fingerprint",null,"java/lang/Object",null);
        MethodVisitor v=w.visitMethod(m.access,m.name,m.desc,null,null);
        v.visitCode();
        m.instructions.resetLabels();
        for(var t:m.tryCatchBlocks)t.accept(v);
        for(AbstractInsnNode insn:m.instructions)if(!(insn instanceof FrameNode)&&!(insn instanceof LineNumberNode))insn.accept(v);
        v.visitMaxs(0,0); v.visitEnd(); w.visitEnd();
        try { return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(w.toByteArray())).getLong(); }
        catch(java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
