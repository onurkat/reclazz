/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.agent;

import com.onurkat.reclazz.ext.PremiumModules;
import com.onurkat.reclazz.platform.PlatformContext;
import com.onurkat.reclazz.spring.SpringNewBeanRegistrar;
import com.onurkat.reclazz.spring.SpringReloadOrchestrator;
import com.onurkat.reclazz.ui.ReloadEffects;
import com.onurkat.reclazz.ui.StatusReporter;
import com.onurkat.reclazz.watcher.ChangeEvent;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class ClassReloadEntryTest {
    private static class Loaded { }
    private static final String LOADED = Loaded.class.getName();
    private static final String NEW_BEAN = "com.example.NewComponent";
    @TempDir Path dir;

    private final Map<Field, Object> replaced = new LinkedHashMap<>();
    private final List<String> calls = new ArrayList<>();
    private final List<String> messages = new ArrayList<>();
    private final StatusReporter.StatusListener listener = (level, message) -> messages.add(level + " " + message);
    private SpringReloadOrchestrator spring;
    private ClassReloader reloader;
    private ClassReloader.ReloadResult result = ClassReloader.ReloadResult.success(true, false);
    private boolean breakRegistration;

    @BeforeEach void setUp() throws Exception {
        var platform = (PlatformContext) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{PlatformContext.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "resolveClassName" -> ((Path) args[0]).getFileName().toString().replace(".class", "");
                    case "getAllApplicationContexts" -> List.of();
                    default -> null;
                });
        var inst = (Instrumentation) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{Instrumentation.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getAllLoadedClasses")) return new Class<?>[]{Loaded.class};
                    throw new AssertionError(method.getName());
                });
        replace("instrumentation", inst);
        replace("platformContext", platform);
        replace("transformContext", null);
        replace("structuralReloader", null);
        spring = new SpringReloadOrchestrator(platform) {
            @Override public SpringNewBeanRegistrar.Outcome registerNewBeanClass(String name, byte[] bytes) {
                calls.add("register " + name);
                if (breakRegistration) {
                    ReloadEffects.note("failed registration effect");
                    throw new LinkageError("missing registration dependency");
                }
                return SpringNewBeanRegistrar.Outcome.REGISTERED;
            }
            @Override public void onClassReloaded(String name, Class<?> type, boolean structural, boolean annotations,
                    boolean added, Set<String> signatures, byte[] bytes, com.onurkat.reclazz.transform.KeepBaseline.Input baseline) {
                calls.add("framework " + name);
                ReloadEffects.note("framework effect");
            }
        };
        reloader = new ClassReloader(inst) {
            @Override public ReloadResult reload(String name, byte[] bytes, Class<?> owner) {
                assertSame(Loaded.class, owner);
                calls.add("reload " + name);
                ReloadEffects.note("hot-swap effect");
                return result;
            }
        };
        StatusReporter.addListener(listener);
        SessionReport.resetForTests();
    }

    @AfterEach void tearDown() throws Exception {
        StatusReporter.removeListener(listener);
        for (var entry : replaced.entrySet()) entry.getKey().set(null, entry.getValue());
        ReloadEffects.end();
        SessionReport.resetForTests();
    }

    private void replace(String name, Object value) throws Exception {
        Field field = ReclazzAgent.class.getDeclaredField(name);
        field.setAccessible(true);
        replaced.put(field, field.get(null));
        field.set(null, value);
    }

    private byte[] bytes(String name) throws Exception {
        if (name.equals(LOADED)) {
            try (var input = Loaded.class.getResourceAsStream("ClassReloadEntryTest$Loaded.class")) {
                return Objects.requireNonNull(input).readAllBytes();
            }
        }
        var writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
        writer.visitAnnotation("Lorg/springframework/stereotype/Component;", true).visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private void single(String name, byte[] bytes) throws Exception {
        var event = new ChangeEvent(dir.resolve(name + ".class"), ChangeEvent.Type.MODIFIED, "fixture", null);
        if (bytes != null) event = event.withBytes(bytes);
        Method handler = ReclazzAgent.class.getDeclaredMethod("handleClassFileChange", ChangeEvent.class,
                ClassReloader.class, SpringReloadOrchestrator.class, PremiumModules.class);
        handler.setAccessible(true);
        handler.invoke(null, event, reloader, spring, null);
    }

    private void batch(String... names) throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        Map<String, String> sources = new HashMap<>();
        for (String name : names) {
            entries.put(name, bytes(name));
            sources.put(name, dir.resolve(name + ".java").toString());
        }
        Method handler = ReclazzAgent.class.getDeclaredMethod("applyCompiledClasses", Map.class, Map.class,
                Set.class, ClassReloader.class, SpringReloadOrchestrator.class, PremiumModules.class, int.class);
        handler.setAccessible(true);
        handler.invoke(null, entries, sources, Set.of(), reloader, spring, null, 0);
    }

    private void save(String name, boolean compiled) throws Exception {
        if (compiled) batch(name);
        else single(name, bytes(name));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void loadedClassGetsOneFrameworkRefreshAndReceipt(boolean compiled) throws Exception {
        save(LOADED, compiled);
        assertEquals(List.of("reload " + LOADED, "framework " + LOADED), calls);
        var receipts = messages.stream().filter(m -> m.contains("Reloaded ") && m.contains("ClassReloadEntryTest")).toList();
        assertEquals(1, receipts.size(), messages.toString());
        assertTrue(receipts.get(0).contains("hot-swap effect"), receipts.toString());
        assertTrue(receipts.get(0).contains("framework effect"), receipts.toString());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void neverLoadedComponentIsRegisteredWithoutHotSwap(boolean compiled) throws Exception {
        save(NEW_BEAN, compiled);
        assertEquals(List.of("register " + NEW_BEAN), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void structuralAdviceIsReportedOnceOnlyWhenPresent(boolean compiled) throws Exception {
        for (String advice : Arrays.asList("Inspect the changed hierarchy", null, "  ")) {
            result = ClassReloader.ReloadResult.failure("structural refusal", true);
            result.setStructuralChangeAdvice(advice);
            messages.clear();
            save(LOADED, compiled);
            var failures = messages.stream().filter(m -> m.startsWith("ERROR Hot-swap failed for ")).toList();
            assertEquals(List.of("ERROR Hot-swap failed for " + LOADED + ": structural refusal"), failures);
            var warnings = messages.stream().filter(m -> m.startsWith("WARN ")).toList();
            assertEquals(advice == null || advice.isBlank() ? List.of() : List.of("WARN " + advice), warnings);
        }
    }

    @Test void unreadableClassStopsBeforeRegistrationOrReload() throws Exception {
        single(NEW_BEAN, null);
        assertTrue(calls.isEmpty());
        assertTrue(messages.stream().anyMatch(m -> m.contains("Failed to read class file") && m.contains(NEW_BEAN)));
    }

    @Test void failingRegistrationDoesNotLoseTheNextCompiledClass() throws Exception {
        breakRegistration = true;
        batch(NEW_BEAN, LOADED);
        assertEquals(List.of("register " + NEW_BEAN, "reload " + LOADED, "framework " + LOADED), calls);
        assertTrue(messages.stream().anyMatch(m -> m.contains(NEW_BEAN) && m.contains("missing registration dependency")));
        assertTrue(messages.stream().anyMatch(m -> m.contains("Batch summary: 1/2") && m.contains("1 failed")));
        assertFalse(messages.stream().anyMatch(m -> m.contains("Reloaded ") && m.contains("failed registration effect")));
        assertNoOpenEffects();
    }

    @Test void failedSingleRegistrationClosesItsEffects() throws Exception {
        breakRegistration = true;
        single(NEW_BEAN, bytes(NEW_BEAN));
        assertNoOpenEffects();
    }

    private static void assertNoOpenEffects() {
        ReloadEffects.note("probe for an open effects record");
        assertEquals("", ReloadEffects.end());
    }

    @Test void failedCompiledHotSwapCountsOnceInHealth() throws Exception {
        result = ClassReloader.ReloadResult.failure("rejected bytes", false);
        batch(LOADED);
        assertTrue(SessionReport.lines(0, 0, 0).stream().anyMatch(line -> line.endsWith(", and 1 failure.")));
    }
}
