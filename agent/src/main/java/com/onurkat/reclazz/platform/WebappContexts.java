/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.platform;

import com.onurkat.reclazz.ui.RestartLedger;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Reloading one web application instead of restarting the server.
 *
 * Some changes only take effect when a web application starts: its
 * {@code WEB-INF/web.xml}, or a class of that application whose shape the
 * running JVM cannot change. A Tomcat context reload starts that one
 * application again with a new class loader, in about two seconds on a SAP
 * Commerce storefront, against close to a minute for the server. Its sessions
 * end. Nothing else in the JVM restarts.
 *
 * It only ever runs when the developer asks for it, for one named context.
 * The reload runs on its own thread without inherited thread locals and with
 * the system class loader as its context loader: run from a request or
 * tenant thread, the SAP Commerce listener refuses to register the thread
 * again and the context stays stopped.
 */
public final class WebappContexts {

    /** Paths that are not a developer's web application to cycle. */
    private static final Set<String> DENIED = Set.of("/hac", "/backoffice");
    private static final Pattern PATH = Pattern.compile("/|(/[A-Za-z0-9._~-]{1,64}){1,4}");
    private static final Pattern CLASS_NAME = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)+");
    static final long DEFAULT_TIMEOUT_MS = 120_000;

    /** Platform administration, served by these extensions whatever path they are mounted at. */
    private static final Pattern DENIED_DOCBASE = Pattern.compile(".*[/\\\\](hac|backoffice)[/\\\\]web[/\\\\]webroot[/\\\\]?");

    static volatile Supplier<List<Object>> source = TomcatContextScanner::allContexts;
    private static final List<Runnable> afterReload = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Work that forgets what the old web application left in the agent, run after each successful reload. */
    public static void afterReload(Runnable cleanup) {
        if (cleanup != null) afterReload.add(cleanup);
    }
    private static final AtomicBoolean busy = new AtomicBoolean();

    private WebappContexts() {}

    /** One context as the developer names it: "/" for the root context. */
    public record Context(String path, String state, String docBase, ClassLoader loader, Object handle) {}

    /** What a reload request ended as. */
    public record Outcome(String status, String path, String state, long millis, int cleared, String detail) {
        public String json() {
            return "{\"status\":\"" + status + "\",\"path\":" + quote(path) + ",\"state\":" + quote(state)
                    + ",\"millis\":" + millis + ",\"cleared\":" + cleared + ",\"sessionsEnded\":"
                    + "ok".equals(status) + ",\"detail\":" + quote(detail) + "}";
        }
    }

    public static String unavailableJson() {
        return new Outcome("unavailable", null, null, 0, 0, "Web application reload is unavailable in this JVM").json();
    }

    public static String failedJson(String path, String detail) {
        return new Outcome("failed", path, null, 0, 0, detail).json();
    }

    public static boolean validPath(String path) {
        return path != null && PATH.matcher(path).matches();
    }

    public static List<Context> list() {
        List<Context> found = new ArrayList<>();
        for (Object handle : source.get()) {
            Context described = describe(handle);
            if (described != null) found.add(described);
        }
        return found;
    }

    /** The contexts a developer may reload, as JSON for the list request. */
    public static String listJson() {
        StringBuilder out = new StringBuilder("{\"status\":\"ok\",\"contexts\":[");
        boolean first = true;
        for (Context c : list()) {
            if (!first) out.append(',');
            first = false;
            out.append("{\"path\":").append(quote(c.path())).append(",\"state\":").append(quote(c.state()))
                    .append(",\"reloadable\":").append(reloadable(c)).append('}');
        }
        return out.append("]}").toString();
    }

    static boolean reloadable(Context c) {
        return "STARTED".equals(c.state()) && !denied(c) && c.loader() != null;
    }

    static boolean denied(Context c) {
        return DENIED.contains(c.path()) || (c.docBase() != null && DENIED_DOCBASE.matcher(c.docBase()).matches());
    }

    /**
     * The one running web application a restart note belongs to, or null.
     * A class counts only when every loaded definition of that name was
     * defined by the same running web application loader; an XML file counts
     * when it lies under that application's {@code WEB-INF}.
     */
    public static String scopeOf(String subject, Instrumentation instrumentation) {
        if (subject == null) return null;
        List<Context> running = new ArrayList<>();
        for (Context c : list()) if (reloadable(c)) running.add(c);
        if (running.isEmpty()) return null;
        if (subject.endsWith(".xml") && looksLikeFile(subject)) return scopeOfFile(subject, running);
        if (instrumentation == null || !CLASS_NAME.matcher(subject).matches()) return null;
        Map<ClassLoader, Context> byLoader = new IdentityHashMap<>();
        for (Context c : running) byLoader.put(c.loader(), c);
        Context owner = null;
        for (Class<?> type : definitions(subject, instrumentation)) {
            if (com.onurkat.reclazz.util.RetiredLoaders.isRetired(type.getClassLoader())) continue;
            Context c = byLoader.get(type.getClassLoader());
            if (c == null || (owner != null && owner != c)) return null;
            owner = c;
        }
        return owner == null ? null : owner.path();
    }

    /**
     * Notes come in bursts: a branch switch can refuse a hundred classes in
     * one batch. One census of the loaded classes serves the whole burst.
     */
    private static final long INDEX_MILLIS = 2_000;
    private record Index(long built, Map<String, List<Class<?>>> names) {}
    private static volatile Index index;

    private static List<Class<?>> definitions(String name, Instrumentation instrumentation) {
        Index current = index;
        long now = System.nanoTime();
        if (current == null || now - current.built() > TimeUnit.MILLISECONDS.toNanos(INDEX_MILLIS)) {
            Map<String, List<Class<?>>> names = new java.util.HashMap<>();
            for (Class<?> type : instrumentation.getAllLoadedClasses())
                names.computeIfAbsent(type.getName(), ignored -> new ArrayList<>(1)).add(type);
            index = current = new Index(now, names);
        }
        return current.names().getOrDefault(name, List.of());
    }

    /** A reload defines new classes; the next note must see them. */
    static void forgetIndex() {
        index = null;
    }

    private static boolean looksLikeFile(String subject) {
        try {
            return Path.of(subject).isAbsolute();
        } catch (RuntimeException notAPath) {
            return false;
        }
    }

    /**
     * A file under one running application's {@code WEB-INF}: its web.xml, or
     * the Spring XML of its web contexts, which that application reads again
     * when it starts. Anything else (the core context's XML, a file outside
     * every docBase) has no single application to reload.
     */
    static String scopeOfFile(String file, List<Context> running) {
        Path real;
        try {
            Path saved = Path.of(file).toAbsolutePath().normalize();
            real = saved.getParent() == null ? saved : saved.getParent().toRealPath().resolve(saved.getFileName());
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
        String owner = null;
        for (Context c : running) {
            if (c.docBase() == null) continue;
            try {
                Path webInf = Path.of(c.docBase()).toRealPath().resolve("WEB-INF");
                if (!real.startsWith(webInf) || real.startsWith(webInf.resolve("lib")) || real.startsWith(webInf.resolve("classes"))) continue;
            } catch (IOException | RuntimeException unreadable) {
                continue;
            }
            if (owner != null) return null;
            owner = c.path();
        }
        return owner;
    }

    public static Outcome reload(String path) {
        return reload(path, DEFAULT_TIMEOUT_MS);
    }

    static Outcome reload(String path, long timeoutMs) {
        if (!validPath(path)) return new Outcome("refused", path, null, 0, 0, "Not a web application path");
        List<Context> matches = new ArrayList<>();
        for (Context c : list()) if (c.path().equals(path)) matches.add(c);
        if (matches.isEmpty()) return new Outcome("refused", path, null, 0, 0, "No web application is deployed at " + path);
        if (matches.size() > 1) return new Outcome("refused", path, null, 0, 0, path + " is deployed more than once; reload it in the container");
        Context target = matches.get(0);
        if (denied(target)) return new Outcome("refused", path, target.state(), 0, 0, path + " is platform administration; Reclazz does not reload it");
        if (!reloadable(target)) return new Outcome("refused", path, target.state(), 0, 0, path + " is " + target.state() + ", not running");
        if (!busy.compareAndSet(false, true)) return new Outcome("busy", path, target.state(), 0, 0, "Another web application reload is still running");

        CompletableFuture<Integer> done = new CompletableFuture<>();
        java.time.Instant requested = java.time.Instant.now();
        Thread worker = new Thread(null, () -> {
            try {
                invoke(target.handle(), "reload");
                // Even when the requester stopped waiting: a finished reload forgets the old application.
                done.complete("STARTED".equals(state(target.handle())) ? afterSuccess(path, requested) : -1);
            } catch (Throwable failure) {
                done.completeExceptionally(failure);
            } finally {
                busy.set(false);
            }
        }, "Reclazz web application reload", 0, false);
        worker.setDaemon(true);
        worker.setContextClassLoader(ClassLoader.getSystemClassLoader());
        long start = System.nanoTime();
        try {
            worker.start();
        } catch (Throwable failure) {
            busy.set(false);
            return new Outcome("failed", path, target.state(), 0, 0, "The reload could not start: " + failure);
        }
        int cleared;
        try {
            cleared = done.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException slow) {
            return new Outcome("unknown", path, state(target.handle()), millis(start), 0,
                    "Still reloading after " + timeoutMs / 1000 + " s; check the server log");
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause() instanceof java.lang.reflect.InvocationTargetException t && t.getCause() != null
                    ? t.getCause() : failure.getCause();
            return new Outcome("failed", path, state(target.handle()), millis(start), 0, "The reload failed: " + cause);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Outcome("unknown", path, state(target.handle()), millis(start), 0, "Interrupted while waiting for the reload");
        }
        String after = state(target.handle());
        if (cleared < 0 || !"STARTED".equals(after)) {
            return new Outcome("failed", path, after, millis(start), 0,
                    "The container returned but " + path + " is " + after + "; see the server log");
        }
        return new Outcome("ok", path, after, millis(start), cleared, "Reloaded " + path + "; its sessions ended");
    }

    private static int afterSuccess(String path, java.time.Instant requested) {
        forgetIndex();
        for (Runnable cleanup : afterReload) {
            try {
                cleanup.run();
            } catch (RuntimeException | LinkageError ignored) {
                // Forgetting is best effort; the reload itself succeeded.
            }
        }
        return RestartLedger.resolveScope(path, requested);
    }

    static Context describe(Object handle) {
        try {
            String path = String.valueOf(invoke(handle, "getPath"));
            if (path.isEmpty()) path = "/";
            String state = String.valueOf(invoke(handle, "getStateName"));
            String docBase = null;
            try {
                Method real = handle.getClass().getMethod("getRealPath", String.class);
                Object value = real.invoke(handle, "/");
                if (value != null) docBase = value.toString();
            } catch (ReflectiveOperationException | RuntimeException noRealPath) {
                // A stopped context has no real path; it is not a reload target anyway.
            }
            ClassLoader loader = null;
            try {
                Object holder = invoke(handle, "getLoader");
                if (holder != null) loader = (ClassLoader) invoke(holder, "getClassLoader");
            } catch (ReflectiveOperationException | RuntimeException noLoader) {
                // Without its loader the context is listed but not offered.
            }
            return new Context(path, state, docBase, loader, handle);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unreadable) {
            return null;
        }
    }

    private static String state(Object handle) {
        try {
            return String.valueOf(invoke(handle, "getStateName"));
        } catch (ReflectiveOperationException | RuntimeException unreadable) {
            return "UNKNOWN";
        }
    }

    private static long millis(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private static Object invoke(Object target, String name) throws ReflectiveOperationException {
        Method m = target.getClass().getMethod(name);
        m.setAccessible(true);
        return m.invoke(target);
    }

    private static String quote(String value) {
        if (value == null) return "null";
        StringBuilder out = new StringBuilder("\"");
        for (char ch : value.toCharArray()) {
            switch (ch) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (ch < 0x20) out.append(String.format("\\u%04x", (int) ch));
                    else out.append(ch);
                }
            }
        }
        return out.append('"').toString();
    }

    /** For tests: the fake container and a clean busy flag. */
    static void useSource(Supplier<List<Object>> contexts) {
        source = contexts;
        busy.set(false);
    }
}
