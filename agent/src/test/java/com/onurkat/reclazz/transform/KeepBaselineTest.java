/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.transform;

import com.onurkat.reclazz.spring.SingletonKeepPolicy;


import org.junit.jupiter.api.Test;
import java.lang.ref.WeakReference;
import java.util.*;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import static org.junit.jupiter.api.Assertions.*;

class KeepBaselineTest {
    static class Loader extends ClassLoader {
        Class<?> define(byte[] bytes){return defineClass("example.Baseline",bytes,0,bytes.length);}
    }
    private static byte[] bytes(int constant) {
        var w=new ClassWriter(0);w.visit(Opcodes.V17,Opcodes.ACC_PUBLIC,"example/Baseline",null,"java/lang/Object",null);
        var m=w.visitMethod(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"value","()I",null,null);
        m.visitCode();m.visitLdcInsn(constant);m.visitInsn(Opcodes.IRETURN);m.visitMaxs(1,0);m.visitEnd();w.visitEnd();return w.toByteArray();
    }
    /** example/Baseline with the given constructors, each pushing its constant before super(). */
    private static byte[] constructors(Map<String,Integer> bodies) {
        var w=new ClassWriter(0);w.visit(Opcodes.V17,Opcodes.ACC_PUBLIC,"example/Baseline",null,"java/lang/Object",null);
        for(var body:bodies.entrySet()) {
            var m=w.visitMethod(Opcodes.ACC_PUBLIC,"<init>",body.getKey(),null,null);
            m.visitCode();m.visitLdcInsn(body.getValue());m.visitInsn(Opcodes.POP);
            m.visitVarInsn(Opcodes.ALOAD,0);m.visitMethodInsn(Opcodes.INVOKESPECIAL,"java/lang/Object","<init>","()V",false);
            m.visitInsn(Opcodes.RETURN);m.visitMaxs(1,Type.getArgumentsAndReturnSizes(body.getKey())>>2);m.visitEnd();
        }
        w.visitEnd();return w.toByteArray();
    }

    /**
     * A constructor the source removed is not an edited one: the removal
     * splice keeps its previous body. One both versions declare, with a new
     * body, still is. The strict check keeps treating the removal as a change,
     * which the record receipt depends on.
     */
    @Test void survivingConstructorCheckIgnoresRemovedDescriptorsOnly() {
        var loader=new Loader();byte[] old=constructors(Map.of("(Ljava/lang/String;)V",1));Class<?> type=loader.define(old);
        KeepBaseline.capture(loader,"example/Baseline",old);
        byte[] replaced=constructors(Map.of("(Ljava/lang/String;Ljava/lang/String;)V",2));
        assertTrue(KeepBaseline.survivingConstructorBodiesUnchanged(type,replaced));
        assertFalse(KeepBaseline.constructorBodiesUnchanged(type,replaced));
        byte[] edited=constructors(Map.of("(Ljava/lang/String;)V",3,"(Ljava/lang/String;Ljava/lang/String;)V",2));
        assertFalse(KeepBaseline.survivingConstructorBodiesUnchanged(type,edited));
        // Admitted with the removed constructor's previous body spliced back:
        // its print is kept, and the next save that still lacks it is no edit.
        KeepBaseline.constructorBodiesApplied(type,replaced);
        assertTrue(KeepBaseline.survivingConstructorBodiesUnchanged(type,replaced));
        assertTrue(KeepBaseline.constructorBodiesUnchanged(type,old));
    }

    private static MethodNode callback(boolean wider) {
        MethodNode method = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callback", "()V", null, null);
        LabelNode start = new LabelNode(), narrowEnd = new LabelNode(), wideEnd = new LabelNode(), handler = new LabelNode();
        method.instructions.add(start); method.instructions.add(new InsnNode(Opcodes.NOP));
        method.instructions.add(narrowEnd); method.instructions.add(new InsnNode(Opcodes.NOP));
        method.instructions.add(wideEnd); method.instructions.add(new InsnNode(Opcodes.RETURN));
        method.instructions.add(handler); method.instructions.add(new InsnNode(Opcodes.ATHROW));
        method.tryCatchBlocks.add(new TryCatchBlockNode(start, wider ? wideEnd : narrowEnd, handler, "java/lang/RuntimeException"));
        return method;
    }
    @Test void exceptionHandlerBoundariesParticipateInCreationBodyDigest() {
        assertNotEquals(KeepBaseline.digest(callback(false)), KeepBaseline.digest(callback(true)),
                "creation behavior changes when the same instructions have different catch coverage");
        MethodNode repeated = callback(false);
        assertEquals(KeepBaseline.digest(repeated), KeepBaseline.digest(repeated),
                "resetting labels must keep a second fingerprint stable");
    }

    @Test void captureIsFirstDefinitionAndSuccessfulAdvanceChangesIt() {
        var loader=new Loader();byte[] old=bytes(1), next=bytes(2);Class<?> type=loader.define(old);
        KeepBaseline.capture(loader,"example/Baseline",old);
        var before=KeepBaseline.get(type);
        KeepBaseline.capture(loader,"example/Baseline",next);
        assertEquals(before,KeepBaseline.get(type),"a redefine observation cannot advance baseline");
        KeepBaseline.advance(type,next);
        assertNotEquals(before,KeepBaseline.get(type));
    }
    @Test void sameNameInDifferentLoadersHasSeparateBaseline() {
        var a=new Loader();var b=new Loader();var ca=a.define(bytes(1));var cb=b.define(bytes(2));
        KeepBaseline.capture(a,"example/Baseline",bytes(1));KeepBaseline.capture(b,"example/Baseline",bytes(2));
        assertNotEquals(KeepBaseline.get(ca),KeepBaseline.get(cb));
    }
    @Test void absentBaselineFailsClosed() {
        var l=new Loader();var c=l.define(bytes(1));
        assertNull(KeepBaseline.get(c));
        assertFalse(SingletonKeepPolicy.compare(new KeepBaseline.Input(KeepBaseline.get(c),bytes(2)),Set.of(),false).keep());
    }
    @org.junit.jupiter.api.AfterEach void resetWatchedPredicate() { KeepBaseline.setWatchedPredicate(null); }
    @Test void advanceWithUnreadableBytesKeepsReloadHistory() {
        var loader=new Loader();var raw=bytes(1);var type=loader.define(raw);
        KeepBaseline.capture(loader,"example/Baseline",raw);
        assertTrue(KeepBaseline.unchangedAncestor(type));
        KeepBaseline.advance(type,new byte[]{0});
        assertEquals(1,KeepBaseline.reloadCount(type));assertNull(KeepBaseline.get(type));
        KeepBaseline.capture(loader,"example/Baseline",raw);
        assertFalse(KeepBaseline.unchangedAncestor(type),"recapture must not erase reload history");
        KeepBaseline.advance(type,bytes(2));
        assertEquals(2,KeepBaseline.reloadCount(type));
        assertFalse(KeepBaseline.unchangedAncestor(type));
    }
    @Test void watchedWithoutBaselineIsNotEvidence() {
        var type=new Loader().define(bytes(1));
        assertFalse(KeepBaseline.unchangedAncestor(type));
        KeepBaseline.setWatchedPredicate(name->false);
        assertTrue(KeepBaseline.unchangedAncestor(type));
    }
    @Test void sameNameInAnotherLoaderDoesNotSupplyEvidence() {
        var a=new Loader();var b=new Loader();byte[] raw=bytes(1);
        var ca=a.define(raw);var cb=b.define(raw);
        KeepBaseline.capture(a,"example/Baseline",raw);
        assertTrue(KeepBaseline.unchangedAncestor(ca));assertFalse(KeepBaseline.unchangedAncestor(cb));
        KeepBaseline.capture(b,"example/Baseline",raw);KeepBaseline.advance(ca,raw);
        assertFalse(KeepBaseline.unchangedAncestor(ca));assertTrue(KeepBaseline.unchangedAncestor(cb));
    }
    @Test void predicateDefaultFailsClosed() {
        KeepBaseline.setWatchedPredicate(null);
        assertFalse(KeepBaseline.unchangedAncestor(String.class));
        assertFalse(KeepBaseline.unchangedAncestor(null));
        KeepBaseline.setWatchedPredicate(name->{throw new IllegalStateException("unavailable");});
        assertFalse(KeepBaseline.unchangedAncestor(String.class));
        KeepBaseline.setWatchedPredicate(name->false);
        assertTrue(KeepBaseline.unchangedAncestor(String.class),"known bootstrap library class is external");
    }
    private static WeakReference<ClassLoader> temporaryLoader() {
        var l=new Loader();l.define(bytes(1));KeepBaseline.capture(l,"example/Baseline",bytes(1));return new WeakReference<>(l);
    }
    @Test void fingerprintDoesNotRetainItsLoader()throws Exception {
        var weak=temporaryLoader();
        for(int i=0;i<60&&weak.get()!=null;i++){System.gc();Thread.sleep(20);}
        assertNull(weak.get(),"baseline must not strongly retain the defining loader");
    }
    @Test void unreadableBytesNeverThrowFromCaptureAndDropBaselineOnAdvance() {
        var loader=new Loader();byte[] good=bytes(1);Class<?> type=loader.define(good);
        byte[] garbage={(byte)0xCA,(byte)0xFE,(byte)0xBA,(byte)0xBE,0,0};
        assertDoesNotThrow(()->KeepBaseline.capture(loader,"example/Other",garbage),
                "capture runs inside class definition and must never fail the transform");
        KeepBaseline.capture(loader,"example/Baseline",good);
        assertNotNull(KeepBaseline.get(type));
        assertDoesNotThrow(()->KeepBaseline.advance(type,garbage));
        assertNull(KeepBaseline.get(type),"an unreadable new definition must not leave the stale baseline deciding");
    }
}
