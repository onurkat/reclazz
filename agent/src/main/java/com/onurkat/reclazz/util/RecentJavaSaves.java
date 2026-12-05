/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.util;

import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Java sources the watcher saw saved, recorded before anything in the same save is handled.
 * A Spring XML file saved with them may name a setter that only their compile brings, and can
 * wait for it instead of being refused.
 */
public final class RecentJavaSaves {
    private RecentJavaSaves() { }

    /** Long enough for a compile and its reload; a save older than this is not "the same save". */
    static final long WINDOW_MILLIS = 120_000;
    private static final ConcurrentHashMap<String, Long> SAVED = new ConcurrentHashMap<>();

    public static void record(Path source) {
        long now = System.currentTimeMillis();
        SAVED.put(source.toAbsolutePath().normalize().toString().replace('\\', '/'), now);
        SAVED.values().removeIf(time -> now - time > WINDOW_MILLIS);
    }

    /** A class that was reloaded has its save in its bytes: a setter still missing then is not on its way. */
    public static void reloaded(String className) {
        String top = className.contains("$") ? className.substring(0, className.indexOf('$')) : className;
        String suffix = "/" + top.replace('.', '/') + ".java";
        SAVED.keySet().removeIf(path -> path.endsWith(suffix));
    }

    /**
     * The class in the chain from {@code type} up whose source has a save its loaded bytes do not
     * include (a setter can be added to a superclass), or null.
     */
    public static Class<?> pendingInChain(Class<?> type) {
        for (Class<?> c = type; c != null && c != Object.class && c.getClassLoader() != null; c = c.getSuperclass())
            if (savedRecently(c) || uncompiledSource(c)) return c;
        return null;
    }

    /** Whether the source of a class (its top-level class's file) was saved within the window. */
    public static boolean savedRecently(Class<?> type) {
        Class<?> top = type;
        while (top.getEnclosingClass() != null) top = top.getEnclosingClass();
        String suffix = "/" + top.getName().replace('.', '/') + ".java";
        long now = System.currentTimeMillis();
        for (var entry : SAVED.entrySet())
            if (entry.getKey().endsWith(suffix) && now - entry.getValue() <= WINDOW_MILLIS) return true;
        return false;
    }

    /**
     * Whether the class has a saved source change its loaded bytes do not include yet: its
     * source, found next to the class output it was loaded from, is newer than its class file.
     * Independent of the order in which the watcher reports the Java and XML saves.
     */
    public static boolean uncompiledSource(Class<?> type) {
        try {
            Class<?> top = type;
            while (top.getEnclosingClass() != null) top = top.getEnclosingClass();
            var source = top.getProtectionDomain() == null ? null : top.getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null || !"file".equals(source.getLocation().getProtocol())) return false;
            Path output = Path.of(source.getLocation().toURI());
            String relative = top.getName().replace('.', '/');
            Path classFile = output.resolve(relative + ".class");
            if (!java.nio.file.Files.isRegularFile(classFile)) return false;
            long compiled = java.nio.file.Files.getLastModifiedTime(classFile).toMillis();
            for (Path root : sourceRoots(output)) {
                Path saved = root.resolve(relative + ".java");
                if (java.nio.file.Files.isRegularFile(saved) && java.nio.file.Files.getLastModifiedTime(saved).toMillis() > compiled) return true;
            }
            return false;
        } catch (Exception | LinkageError unknown) {
            return false;
        }
    }

    /** Source roots that build into a class output directory, by common layouts. */
    static java.util.List<Path> sourceRoots(Path output) {
        java.util.List<Path> roots = new java.util.ArrayList<>();
        String path = output.toString().replace('\\', '/');
        Path parent = output.getParent();
        if (parent == null) return roots;
        if (path.endsWith("/web/webroot/WEB-INF/classes")) roots.add(parent.getParent().getParent().resolve("src"));   // SAP Commerce web
        else if (output.getFileName().toString().equals("classes")) {
            roots.add(parent.resolve("src"));                       // SAP Commerce extension
            roots.add(parent.resolve("testsrc"));
            roots.add(parent.getParent() == null ? parent : parent.getParent().resolve("src/main/java")); // Maven target/classes
        }
        if (path.endsWith("/build/classes/java/main")) roots.add(parent.getParent().getParent().getParent().resolve("src/main/java")); // Gradle
        return roots;
    }

    /** For tests. */
    public static void clear() { SAVED.clear(); }
}
