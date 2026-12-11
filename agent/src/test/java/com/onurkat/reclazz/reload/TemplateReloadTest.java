/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.reload;

import com.onurkat.reclazz.bootstrap.TemplateEngineRegistry;
import com.onurkat.reclazz.watcher.ChangeKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;

import java.io.IOException;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A template is data, not code. The engine parsed it once and will serve that
 * copy until something drops it, so editing a template did nothing to a
 * running application: the one change that looks like it should be the easiest
 * to see was the one that needed a restart.
 *
 * Measured against real engines before writing this. With Freemarker's own
 * update delay set the way production sets it, and Thymeleaf caching on,
 * neither picked up an edited template; with the agent attached both did.
 *
 * The only hard part is reaching the engine, which application code or Spring
 * builds and keeps private. It registers itself from a rewritten constructor,
 * so the pieces that can quietly stop working are the classification, the
 * watch list, and the registration, and those are what this pins.
 */
class TemplateReloadTest {

    @BeforeEach
    @AfterEach
    void isolate() {
        TemplateEngineRegistry.clearForTests();
    }

    // ── The change has to be recognised at all ────────────────────────────

    @Test
    void templateFilesAreClassifiedAsTemplates() {
        assertEquals(ChangeKind.TEMPLATE, ChangeKind.of("greeting.ftl"));
        assertEquals(ChangeKind.TEMPLATE, ChangeKind.of("greeting.ftlh"));
        assertEquals(ChangeKind.TEMPLATE, ChangeKind.of("card.html"));
        assertEquals(ChangeKind.TEMPLATE, ChangeKind.of("card.htm"));
    }

    /**
     * The XML kinds share the directory and some of the naming. Sending a
     * Spring context to the template reloader would clear nothing and, worse,
     * stop it reaching the reloader that does the work.
     */
    @Test
    void theOtherKindsAreNotSweptUp() {
        assertEquals(ChangeKind.SPRING_XML, ChangeKind.of("demo-spring.xml"));
        assertEquals(ChangeKind.CODEGEN_XML, ChangeKind.of("demo-items.xml"));
        assertEquals(ChangeKind.CLASS_FILE, ChangeKind.of("Demo.class"));
        assertEquals(ChangeKind.IMPEX, ChangeKind.of("data.impex"));
    }

    @Test
    void theWatcherAcceptsTemplateExtensions() {
        // The watcher reports what ChangeKind claims, so this is the one
        // place to ask; it used to read the watcher's own extension list out
        // of its source, which was the second list that has since gone.
        for (String ext : List.of(".ftl", ".ftlh", ".html", ".htm")) {
            String sample = "order" + ext;
            assertTrue(com.onurkat.reclazz.watcher.ChangeKind.watched(sample),
                    ext + " must be watched, or the change never reaches the reloader");
            assertEquals(com.onurkat.reclazz.watcher.ChangeKind.TEMPLATE,
                    com.onurkat.reclazz.watcher.ChangeKind.of(sample), ext + " is a template");
        }
    }

    // ── Reaching the engine ───────────────────────────────────────────────

    @Test
    void bothEnginesAreIntercepted() throws IOException {
        List<String> constants = stringsIn(
                "com/onurkat/reclazz/transform/TemplateInterceptTransformer");

        assertTrue(constants.contains("org/thymeleaf/TemplateEngine"),
                "Thymeleaf is the common one in Spring Boot. Found: " + constants);
        assertTrue(constants.contains("freemarker/template/Configuration"),
                "Freemarker holds its cache on Configuration. Found: " + constants);
    }

    @Test
    void theEngineRegistersItselfFromItsConstructor() throws IOException {
        var transformer = new com.onurkat.reclazz.transform.TemplateInterceptTransformer();
        for (String target : List.of("org/thymeleaf/TemplateEngine", "freemarker/template/Configuration")) {
            var source = new org.objectweb.asm.ClassWriter(0);
            source.visit(org.objectweb.asm.Opcodes.V17, org.objectweb.asm.Opcodes.ACC_PUBLIC,
                    target, null, "java/lang/Object", null);
            var ctor = source.visitMethod(1, "<init>", "()V", null, null);
            ctor.visitCode();
            ctor.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 0);
            ctor.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            ctor.visitInsn(org.objectweb.asm.Opcodes.RETURN);
            ctor.visitMaxs(1, 1); ctor.visitEnd();
            var late = source.visitMethod(1, "initialize", "()V", null, null);
            late.visitCode(); late.visitInsn(org.objectweb.asm.Opcodes.RETURN); late.visitMaxs(0, 1); late.visitEnd();
            source.visitEnd();
            byte[] bytes = transformer.transform(getClass().getClassLoader(), target, null, null, source.toByteArray());
            assertNotNull(bytes, target);
            var rewritten = new ClassNode();
            new ClassReader(bytes).accept(rewritten, 0);
            int registrations = 0;
            for (var method : rewritten.methods) for (var insn : method.instructions) {
                if (!(insn instanceof MethodInsnNode call) || !call.owner.equals("com/onurkat/reclazz/bootstrap/TemplateEngineRegistry")) continue;
                assertEquals("<init>", method.name);
                assertEquals("register", call.name);
                assertEquals("(Ljava/lang/Object;)V", call.desc);
                assertEquals(org.objectweb.asm.Opcodes.INVOKESTATIC, call.getOpcode());
                var receiver = assertInstanceOf(org.objectweb.asm.tree.VarInsnNode.class, call.getPrevious());
                assertEquals(org.objectweb.asm.Opcodes.ALOAD, receiver.getOpcode());
                assertEquals(0, receiver.var);
                assertEquals(org.objectweb.asm.Opcodes.RETURN, call.getNext().getOpcode());
                registrations++;
            }
            assertEquals(1, registrations, target);
        }
    }

    /**
     * Frame computation resolves types, and resolving types loads classes from
     * inside a transform, which is how a class ends up permanently
     * uninstrumented. Adding two instructions does not need frames.
     */
    @Test
    void theInterceptDoesNotRecomputeFrames() throws IOException {
        List<String> calls = callsIn("com/onurkat/reclazz/transform/TemplateInterceptTransformer");
        assertTrue(calls.stream().noneMatch(c -> c.endsWith("Class.forName")),
                "loading a class from inside a transform costs that class its "
                + "instrumentation. Calls: " + calls);
    }

    // ── Clearing, and staying quiet when there is nothing to clear ────────

    @Test
    void anApplicationWithNoTemplateEngineHearsNothing() {
        assertEquals(0, new TemplateReloader().reload("card.html"),
                "plenty of applications have .html files and no engine; claiming "
                + "a reload there would be a lie");
    }

    @Test
    void anUnrecognisedObjectIsNotMistakenForAnEngine() {
        TemplateEngineRegistry.register("not an engine");
        assertEquals(0, new TemplateReloader().reload("card.html"),
                "the registry is weakly typed by necessity; the reloader must "
                + "check what it is holding");
    }

    @Test
    void nullIsIgnoredRatherThanStored() {
        TemplateEngineRegistry.register(null);
        assertEquals(0, TemplateEngineRegistry.size(),
                "a constructor that failed halfway must not leave a null behind");
    }

    /**
     * An application may build several engines and discard most of them. A
     * hot-reload tool holding the discarded ones alive would be a leak in
     * exactly the long-running process it is meant to help.
     */
    @Test
    void theRegistryHoldsEnginesWeakly() throws InterruptedException {
        var ref = registeredEngine();
        long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (ref.get() != null && System.nanoTime() < end) {
            System.gc();
            Thread.sleep(20);
        }
        assertNull(ref.get());
        assertEquals(0, TemplateEngineRegistry.size());
    }

    private static java.lang.ref.WeakReference<Object> registeredEngine() {
        Object engine = new Object();
        TemplateEngineRegistry.register(engine);
        assertSame(engine, TemplateEngineRegistry.snapshot()[0]);
        return new java.lang.ref.WeakReference<>(engine);
    }

    private static ClassNode parse(String internalName) throws IOException {
        String path = "agent/build/classes/java/main/" + internalName + ".class";
        if (!new java.io.File(path).isFile()) {
            path = "build/classes/java/main/" + internalName + ".class";
        }
        java.io.File f = new java.io.File(path);
        if (!f.isFile()) fail(internalName + " is not compiled at " + path);
        ClassNode node = new ClassNode();
        new ClassReader(java.nio.file.Files.readAllBytes(f.toPath())).accept(node, 0);
        return node;
    }

    /** Includes inner classes: the adapters carry most of the constants. */
    private static List<String> stringsIn(String internalName) throws IOException {
        List<String> all = new java.util.ArrayList<>(stringsInOne(internalName));
        for (String inner : innerClassesOf(internalName)) {
            all.addAll(stringsInOne(inner));
        }
        return all;
    }

    private static List<String> innerClassesOf(String internalName) {
        java.io.File dir = new java.io.File("agent/build/classes/java/main/"
                + internalName.substring(0, internalName.lastIndexOf('/')));
        if (!dir.isDirectory()) {
            dir = new java.io.File("build/classes/java/main/"
                    + internalName.substring(0, internalName.lastIndexOf('/')));
        }
        String simple = internalName.substring(internalName.lastIndexOf('/') + 1);
        String prefix = internalName.substring(0, internalName.lastIndexOf('/') + 1);
        java.io.File[] files = dir.listFiles();
        if (files == null) return List.of();
        return java.util.Arrays.stream(files)
                .map(java.io.File::getName)
                .filter(n -> n.startsWith(simple + "$") && n.endsWith(".class"))
                .map(n -> prefix + n.substring(0, n.length() - 6))
                .collect(Collectors.toList());
    }

    private static List<String> stringsInOne(String internalName) throws IOException {
        ClassNode node = parse(internalName);
        return node.methods.stream()
                .flatMap(m -> java.util.Arrays.stream(m.instructions.toArray()))
                .filter(i -> i instanceof LdcInsnNode)
                .map(i -> ((LdcInsnNode) i).cst)
                .filter(c -> c instanceof String)
                .map(Object::toString)
                .collect(Collectors.toList());
    }

    private static List<String> callsIn(String internalName) throws IOException {
        List<String> all = new java.util.ArrayList<>(callsInOne(internalName));
        for (String inner : innerClassesOf(internalName)) {
            all.addAll(callsInOne(inner));
        }
        return all;
    }

    private static List<String> callsInOne(String internalName) throws IOException {
        ClassNode node = parse(internalName);
        return node.methods.stream()
                .flatMap(m -> java.util.Arrays.stream(m.instructions.toArray()))
                .filter(i -> i instanceof MethodInsnNode)
                .map(i -> ((MethodInsnNode) i).owner + "." + ((MethodInsnNode) i).name)
                .collect(Collectors.toList());
    }
}
