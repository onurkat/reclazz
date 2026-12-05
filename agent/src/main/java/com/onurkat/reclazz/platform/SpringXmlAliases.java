/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.platform;

import java.lang.ref.WeakReference;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.nio.file.Path;
import java.util.*;

/** Alias declarations observed during native XML parsing, never an alias registry mutator. */
public final class SpringXmlAliases {
    private SpringXmlAliases() { }
    private record Entry(WeakReference<Object> owner, Map<Path, Map<String, String>> files, Map<Path, long[]> order) { }
    /** Reading order across every observed registry: when each file's parse began and ended. */
    private static long sequence;
    private static final long[] UNKNOWN = {-1, -1};
    private static final List<Entry> pending = new ArrayList<>();
    private static final List<Entry> loaded = new ArrayList<>();
    private static final String NON_FILE_ROOT = java.io.File.separator + "reclazz-non-file-xml";

    /**
     * What every other observed resource of this registry declares for the alias, in no
     * particular order; null when the registry was never observed.
     */
    public static synchronized List<String> otherTargets(Object registry, Path path, String alias) {
        Entry entry = find(loaded, registry);
        if (entry == null) return null;
        Path key = key(path);
        List<String> targets = new ArrayList<>();
        entry.files().forEach((file, aliases) -> {
            if (!file.equals(key) && aliases.containsKey(alias)) targets.add(aliases.get(alias));
        });
        return targets;
    }

    /**
     * What a restart would make of {@code alias} once {@code path} declares it: whether this file
     * is read after every other file that declares the alias ({@code wins}), and the target the
     * name has now, which is the last of those other declarations. Null when that cannot be told:
     * the registry or a declaring file was not observed, no other file declares it, or two of the
     * reads overlap (a nested import), so the order of their alias lines is not known.
     */
    public record Override(boolean wins, String liveTarget) { }

    public static synchronized Override override(List<Object> registries, Path path, String alias) {
        // The registries' records together: a reader records under a context or its factory.
        Map<Path, Map<String, String>> files = new HashMap<>();
        Map<Path, long[]> order = new HashMap<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Object registry : registries) {
            Entry entry = registry == null || !seen.add(registry) ? null : find(loaded, registry);
            if (entry == null) continue;
            for (var file : entry.files().entrySet()) if (files.putIfAbsent(file.getKey(), file.getValue()) != null) return null;
            order.putAll(entry.order());
        }
        Path key = key(path);
        long[] own = order.get(key);
        if (own == null || own == UNKNOWN) return null;
        List<Map.Entry<long[], String>> others = new ArrayList<>();
        for (var file : files.entrySet()) {
            if (file.getKey().equals(key) || !file.getValue().containsKey(alias)) continue;
            long[] read = order.get(file.getKey());
            if (read == null || read == UNKNOWN) return null;
            others.add(Map.entry(read, file.getValue().get(alias)));
        }
        if (others.isEmpty()) return null;
        others.sort(Comparator.comparingLong(e -> e.getKey()[0]));
        for (int i = 1; i < others.size(); i++)
            if (others.get(i - 1).getKey()[1] > others.get(i).getKey()[0]) return null;
        boolean wins = true;
        for (var other : others) {
            if (other.getKey()[0] > own[1]) wins = false;
            else if (other.getKey()[1] >= own[0]) return null;
        }
        return new Override(wins, others.get(others.size() - 1).getValue());
    }

    /** The alias baseline of a file a save newly imported; its read order is not known. */
    public static synchronized void adopt(Object registry, Path path, Map<String, String> aliases) {
        entry(loaded, registry).files().putIfAbsent(key(path), Map.copyOf(aliases));
    }

    public static synchronized void begin(Object reader, Object resource) {
        try {
            SpringSecurityXmlResources.begin(reader, resource);
            Path path = path(resource);
            if (path != null) {
                Entry staged = entry(pending, reader);
                staged.files().put(path, new LinkedHashMap<>());
                staged.order().put(path, new long[]{++sequence, 0});
            }
        } catch (Throwable ignored) { /* Observation must not affect application parsing. */ }
    }

    public static void alias(Object context, String name, String alias) {
        try { record(call(context, "getReader"), call(context, "getResource"), name, alias); }
        catch (Throwable ignored) { }
    }

    public static void component(Object context, Object component) {
        try { component(call(context, "getReader"), call(context, "getResource"), component); }
        catch (Throwable ignored) { }
    }

    private static void component(Object reader, Object resource, Object component) throws Exception {
        SpringSecurityXmlResources.component(reader, resource, component);
        // Standard BeanComponentDefinition exposes its BeanDefinitionHolder aliases.
        // Other namespace components do not necessarily represent a named bean.
        try {
            String[] aliases = (String[]) call(component, "getAliases");
            if (aliases != null) for (String alias : aliases)
                record(reader, resource, (String) call(component, "getBeanName"), alias);
        } catch (NoSuchMethodException notABeanHolder) { }
    }

    private static synchronized void record(Object reader, Object resource, String name, String alias) throws Exception {
        Path path = path(resource);
        if (path != null) entry(pending, reader).files()
                .computeIfAbsent(path, unused -> new LinkedHashMap<>()).put(alias, name);
    }

    /** Publish only after the native reader successfully returns. Failed parses keep the old baseline. */
    public static synchronized void complete(Object reader, Object resource) {
        SpringSecurityXmlResources.complete(reader, resource);
        try {
            Path path = path(resource);
            Entry staged = find(pending, reader);
            if (path == null || staged == null) return;
            Map<String, String> aliases = staged.files().remove(path);
            long[] read = staged.order().remove(path);
            if (aliases != null) {
                Entry owner = entry(loaded, call(reader, "getRegistry"));
                owner.files().put(path, Map.copyOf(aliases));
                // A file read twice into one registry (imported again) registers its aliases twice;
                // which read decides is not tracked, so its order becomes unknown.
                if (read != null) owner.order().put(path, owner.order().containsKey(path) ? UNKNOWN : new long[]{read[0], ++sequence});
            }
        } catch (Throwable ignored) { }
    }

    /** Null means no successful observation; an empty map is a known alias-free resource. */
    public static synchronized Map<String, String> snapshot(Object registry, Path path) {
        Entry entry = find(loaded, registry);
        return entry == null ? null : entry.files().get(key(path));
    }

    public static void published(List<Object> registries, Path path, String alias, String target) {
        published(registries, path, alias, null, target);
    }

    /** Advance only the accepted name, preserving pending removals and retargets in this file. */
    public static synchronized void published(List<Object> registries, Path path, String alias, String previous, String target) {
        Path key = key(path);
        var updates = new IdentityHashMap<Entry, Map<String, String>>();
        for (Object registry : registries) {
            Entry owner = find(loaded, registry);
            Map<String, String> baseline = owner == null ? null : owner.files().get(key);
            if (baseline == null || !Objects.equals(baseline.get(alias), previous))
                throw new IllegalStateException("alias ownership baseline changed");
            var next = new LinkedHashMap<>(baseline);
            if (target == null) next.remove(alias); else next.put(alias, target);
            updates.put(owner, Map.copyOf(next));
        }
        updates.forEach((owner, next) -> owner.files().put(key, next));
    }

    /** Only for agent-owned sandbox readers. Never replaces an application's event listener. */
    public static void observeReader(Object reader, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> source = Class.forName("org.springframework.beans.factory.parsing.SourceExtractor", false, loader);
        Object extractor = Proxy.newProxyInstance(loader, new Class<?>[]{source}, (proxy, method, args) ->
                method.getName().equals("extractSource") ? args[1] : objectMethod(proxy, method.getName(), args));
        reader.getClass().getMethod("setSourceExtractor", source).invoke(reader, extractor);
        Class<?> events = Class.forName("org.springframework.beans.factory.parsing.ReaderEventListener", false, loader);
        Object listener = Proxy.newProxyInstance(loader, new Class<?>[]{events}, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) return objectMethod(proxy, method.getName(), args);
            Object definition = args[0];
            if (method.getName().equals("aliasRegistered"))
                record(reader, call(definition, "getSource"), (String) call(definition, "getBeanName"),
                        (String) call(definition, "getAlias"));
            else if (method.getName().equals("componentRegistered"))
                component(reader, call(definition, "getSource"), definition);
            return null;
        });
        reader.getClass().getMethod("setEventListener", events).invoke(reader, listener);
    }

    private static Object objectMethod(Object proxy, String name, Object[] args) {
        return switch (name) {
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == args[0];
            case "toString" -> "Reclazz XML alias observer";
            default -> null;
        };
    }
    private static Object call(Object target, String method) throws ReflectiveOperationException {
        return target.getClass().getMethod(method).invoke(target);
    }
    private static Path path(Object resource) throws Exception {
        if (resource == null) return null;
        URL url = (URL) call(resource, "getURL");
        if ("file".equals(url.getProtocol())) return key(Path.of(url.toURI()));
        // A jar's XML (a platform default) is never saved, but its declarations decide what a
        // removed project alias resolves to after a restart. Keep them under a key no file has.
        String key = url.toExternalForm().replaceAll("[^A-Za-z0-9._-]", "_");
        String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(url.toExternalForm().getBytes(java.nio.charset.StandardCharsets.UTF_8)), 0, 12);
        return Path.of(NON_FILE_ROOT, (key.length() > 180 ? key.substring(key.length() - 180) : key) + "_" + digest)
                .toAbsolutePath().normalize();
    }
    /**
     * One key per file however it is reached: SAP Commerce extensions are often symlinked, and
     * the watcher reports the link path while the class path loads the real one.
     */
    private static Path key(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        try {
            // The folder, not the file: an editor's atomic save can leave the file briefly absent.
            Path parent = absolute.getParent();
            return parent == null ? absolute.toRealPath() : parent.toRealPath().resolve(absolute.getFileName());
        } catch (java.io.IOException | RuntimeException missing) {
            return absolute;
        }
    }

    private static Entry find(List<Entry> entries, Object owner) {
        entries.removeIf(entry -> entry.owner().get() == null);
        for (Entry entry : entries) if (entry.owner().get() == owner) return entry;
        return null;
    }
    private static Entry entry(List<Entry> entries, Object owner) {
        Entry found = find(entries, owner);
        if (found != null) return found;
        Entry created = new Entry(new WeakReference<>(owner), new HashMap<>(), new HashMap<>());
        entries.add(created); return created;
    }
}
