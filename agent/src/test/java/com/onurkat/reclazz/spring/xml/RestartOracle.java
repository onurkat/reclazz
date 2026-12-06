/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.ui.RestartLedger;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.FileSystemResource;

/**
 * Restart as the test oracle for a Spring XML save. A context is built from the files before
 * the save and warmed, the save is applied by the reloader, and a second context is built from
 * the files after the save, as a restart builds it. Every bean of both is compared: its class,
 * its fields, the order and identity of what its collections hold. A save that reports no
 * restart must leave the running context exactly like the restarted one.
 *
 * <p>Worlds are small models of XML files rendered to text, so cases are generated, not written.
 */
final class RestartOracle {
    private RestartOracle() { }

    // ─── Model ────────────────────────────────────────────────────────────────

    sealed interface Val permits Lit, Ref, ListV, MapV, Inner { }
    record Lit(String value) implements Val { }
    record Ref(String bean) implements Val { }
    record ListV(List<Val> items, boolean merge) implements Val { }
    record MapV(LinkedHashMap<String, Val> entries, boolean merge) implements Val { }
    record Inner(Bean bean) implements Val { }

    static final class Bean {
        final String id;
        String cls, parent, scope, init;
        Boolean lazy;
        boolean abstractBean;
        final LinkedHashMap<String, Val> props = new LinkedHashMap<>();
        final List<Val> ctor = new ArrayList<>();
        final List<String> dependsOn = new ArrayList<>();
        Bean(String id, Class<?> cls) { this.id = id; this.cls = cls == null ? null : cls.getName(); }
        Bean prop(String name, Val value) { props.put(name, value); return this; }
        Bean copy() {
            Bean c = new Bean(id, null);
            c.cls = cls; c.parent = parent; c.scope = scope; c.init = init; c.lazy = lazy; c.abstractBean = abstractBean;
            props.forEach((k, v) -> c.props.put(k, RestartOracle.copy(v)));
            ctor.forEach(v -> c.ctor.add(RestartOracle.copy(v)));
            c.dependsOn.addAll(dependsOn);
            return c;
        }
    }

    static Val copy(Val v) {
        if (v instanceof ListV l) return new ListV(new ArrayList<>(l.items().stream().map(RestartOracle::copy).toList()), l.merge());
        if (v instanceof MapV m) {
            LinkedHashMap<String, Val> e = new LinkedHashMap<>();
            m.entries().forEach((k, x) -> e.put(k, copy(x)));
            return new MapV(e, m.merge());
        }
        if (v instanceof Inner i) return new Inner(i.bean().copy());
        return v;
    }

    /** One XML file's beans and aliases, in declaration order. */
    static final class World {
        final LinkedHashMap<String, Bean> beans = new LinkedHashMap<>();
        final LinkedHashMap<String, String> aliases = new LinkedHashMap<>();
        Bean add(Bean bean) { beans.put(bean.id, bean); return bean; }
        Bean bean(String id) { return Objects.requireNonNull(beans.get(id), id); }
        World copy() {
            World w = new World();
            beans.forEach((k, b) -> w.beans.put(k, b.copy()));
            w.aliases.putAll(aliases);
            return w;
        }
        String render() {
            StringBuilder out = new StringBuilder("<beans xmlns='http://www.springframework.org/schema/beans'>\n");
            for (Bean b : beans.values()) out.append(render(b)).append('\n');
            aliases.forEach((alias, name) -> out.append("<alias name='").append(name).append("' alias='").append(alias).append("'/>\n"));
            return out.append("</beans>\n").toString();
        }
        static String render(Bean b) {
            StringBuilder s = new StringBuilder("<bean");
            if (b.id != null) s.append(" id='").append(b.id).append('\'');
            if (b.cls != null) s.append(" class='").append(b.cls).append('\'');
            if (b.parent != null) s.append(" parent='").append(b.parent).append('\'');
            if (b.abstractBean) s.append(" abstract='true'");
            if (b.scope != null) s.append(" scope='").append(b.scope).append('\'');
            if (b.lazy != null) s.append(" lazy-init='").append(b.lazy).append('\'');
            if (b.init != null) s.append(" init-method='").append(b.init).append('\'');
            if (!b.dependsOn.isEmpty()) s.append(" depends-on='").append(String.join(",", b.dependsOn)).append('\'');
            s.append('>');
            for (int i = 0; i < b.ctor.size(); i++) s.append("<constructor-arg index='").append(i).append("'>").append(value(b.ctor.get(i))).append("</constructor-arg>");
            b.props.forEach((name, v) -> s.append("<property name='").append(name).append("'>").append(value(v)).append("</property>"));
            return s.append("</bean>").toString();
        }
        static String value(Val v) {
            if (v instanceof Lit l) return "<value>" + l.value() + "</value>";
            if (v instanceof Ref r) return "<ref bean='" + r.bean() + "'/>";
            if (v instanceof ListV l)
                return "<list" + (l.merge() ? " merge='true'" : "") + ">" + String.join("", l.items().stream().map(World::value).toList()) + "</list>";
            if (v instanceof MapV m) {
                StringBuilder s = new StringBuilder("<map" + (m.merge() ? " merge='true'" : "") + ">");
                m.entries().forEach((k, x) -> s.append("<entry key='").append(k).append("'>").append(value(x)).append("</entry>"));
                return s.append("</map>").toString();
            }
            return render(((Inner) v).bean());
        }
    }

    /**
     * Files of a core context in read order (platform first, project after) and, optionally, the
     * files of a web context whose parent is the core context.
     */
    record Scenario(List<World> core, List<World> web) {
        Scenario copy() {
            return new Scenario(new ArrayList<>(core.stream().map(World::copy).toList()), new ArrayList<>(web.stream().map(World::copy).toList()));
        }
    }

    // ─── Running a case ───────────────────────────────────────────────────────

    enum Verdict { LIVE, RESTART, DIVERGED, INVALID }

    record Outcome(Verdict verdict, List<String> differences, List<String> events, List<String> ledger) {
        String describe() {
            return verdict + (differences.isEmpty() ? "" : " differences=" + differences) + " events=" + events + " ledger=" + ledger;
        }
    }

    /**
     * Applies the save before -> after to a warmed context and compares it with a context built
     * from {@code after}. INVALID when a restart itself would fail on {@code after}.
     */
    static Outcome run(XmlAliasDiagnosticsTest save, World before, World after) throws Exception {
        return run(save, new Scenario(List.of(before), List.of()), new Scenario(List.of(after), List.of()));
    }

    /** Every changed file is saved in read order, core files first, as one save of several files. */
    static Outcome run(XmlAliasDiagnosticsTest save, Scenario before, Scenario after) throws Exception {
        return run(save, before, List.of(after));
    }

    /**
     * Saves made one after another: each step is saved over the state the previous one left, and
     * the end must match a restart on the last step. What one save leaves behind (a definition it
     * did not update, a dependency it recorded) shows only in the saves after it.
     */
    static Outcome run(XmlAliasDiagnosticsTest save, Scenario before, List<Scenario> steps) throws Exception {
        Scenario after = steps.get(steps.size() - 1);
        Path freshDir = Files.createDirectories(save.tmp.resolve("restart-" + UUID.randomUUID()));
        GenericApplicationContext freshCore = null, freshWeb = null;
        try {
            try {
                freshCore = build(null, write(freshDir, "core", after.core()), save.annotationProcessing, false);
                if (!after.web().isEmpty()) freshWeb = build(freshCore, write(freshDir, "web", after.web()), save.annotationProcessing, false);
            } catch (org.springframework.beans.BeansException invalidAfterRestart) {
                return new Outcome(Verdict.INVALID, List.of(String.valueOf(invalidAfterRestart.getMostSpecificCause())), List.of(), List.of());
            }
            Map<String, String> expected = snapshot(freshCore, freshWeb);
            Path liveDir = Files.createDirectories(save.tmp.resolve("live"));
            List<Path> core = write(liveDir, "core", before.core()), web = write(liveDir, "web", before.web());
            GenericApplicationContext liveCore = build(null, core, save.annotationProcessing, true);
            save.contexts.add(liveCore);
            GenericApplicationContext liveWeb = null;
            if (!web.isEmpty()) { liveWeb = build(liveCore, web, save.annotationProcessing, true); save.contexts.add(liveWeb); }
            RestartLedger.clear();
            List<String> events = new ArrayList<>();
            try {
                Scenario previous = before;
                for (Scenario step : steps) {
                    for (int i = 0; i < core.size(); i++) events.addAll(saveIfChanged(save, core.get(i), previous.core().get(i), step.core().get(i), liveCore));
                    for (int i = 0; i < web.size(); i++) events.addAll(saveIfChanged(save, web.get(i), previous.web().get(i), step.web().get(i), liveCore));
                    previous = step;
                }
            } catch (RuntimeException failure) {
                return new Outcome(Verdict.DIVERGED, List.of("reload threw " + failure), events, RestartLedger.digest());
            }
            boolean restart = RestartLedger.size() > 0;
            Map<String, String> actual;
            try { actual = snapshot(liveCore, liveWeb); }
            catch (RuntimeException unreadable) { actual = Map.of("<snapshot failed>", unreadable.toString()); }
            List<String> differences = differences(expected, actual);
            Verdict verdict = restart ? Verdict.RESTART : differences.isEmpty() ? Verdict.LIVE : Verdict.DIVERGED;
            return new Outcome(verdict, differences, events, RestartLedger.digest());
        } finally {
            if (freshWeb != null) freshWeb.close();
            if (freshCore != null) freshCore.close();
        }
    }

    private static List<Path> write(Path dir, String kind, List<World> worlds) throws Exception {
        List<Path> paths = new ArrayList<>();
        for (int i = 0; i < worlds.size(); i++) {
            Path path = dir.resolve(kind + i + "-spring.xml");
            Files.writeString(path, worlds.get(i).render());
            paths.add(path);
        }
        return paths;
    }

    private static List<String> saveIfChanged(XmlAliasDiagnosticsTest save, Path path, World before, World after, GenericApplicationContext primary) throws Exception {
        String text = after.render();
        if (text.equals(before.render())) return List.of();
        Files.writeString(path, text);
        save.reloadKeepingLedger(path, primary);
        return List.copyOf(save.events);
    }

    /** A context as the agent sees one at startup: files recorded, aliases observed, registered. */
    static GenericApplicationContext build(GenericApplicationContext parent, List<Path> files, boolean annotations, boolean live) throws Exception {
        var context = parent == null ? new GenericApplicationContext() : new GenericApplicationContext(parent);
        if (annotations) org.springframework.context.annotation.AnnotationConfigUtils.registerAnnotationConfigProcessors(context);
        if (live) {
            var reader = new XmlAliasDiagnosticsTest.ObservedReader(context);
            reader.setValidating(false);
            com.onurkat.reclazz.platform.SpringXmlAliases.observeReader(reader, RestartOracle.class.getClassLoader());
            for (Path path : files) {
                var resource = new FileSystemResource(path);
                com.onurkat.reclazz.platform.SpringXmlAliases.begin(reader, resource);
                reader.loadBeanDefinitions(resource);
                com.onurkat.reclazz.platform.SpringXmlResources.record(reader, resource);
            }
            // The agent's startup hooks record without attaching sources; the test seam attaches them.
            SpringReflection.clearSources(context.getBeanFactory());
        } else {
            var reader = new XmlBeanDefinitionReader(context);
            reader.setValidating(false);
            for (Path path : files) reader.loadBeanDefinitions(new FileSystemResource(path));
        }
        context.refresh();
        if (live) com.onurkat.reclazz.platform.ApplicationContextHolder.register(context);
        warm(context);
        return context;
    }

    /** Creates every lazy singleton too, so both sides compare created objects. */
    static void warm(GenericApplicationContext context) {
        for (String name : context.getBeanDefinitionNames())
            if (!context.getBeanFactory().getMergedBeanDefinition(name).isAbstract() && context.getBeanFactory().getMergedBeanDefinition(name).isSingleton())
                context.getBean(name);
    }

    // ─── Snapshots ────────────────────────────────────────────────────────────

    static Map<String, String> snapshot(GenericApplicationContext context) {
        return snapshot(context, null);
    }

    /**
     * Bean name to a description of the object: class, fields, and references by bean name.
     * With a web context, its beans are prefixed "web:" and references into the core context
     * keep the core bean's name.
     */
    static Map<String, String> snapshot(GenericApplicationContext core, GenericApplicationContext web) {
        IdentityHashMap<Object, String> names = new IdentityHashMap<>();
        TreeMap<String, Object> objects = new TreeMap<>();
        Map<String, GenericApplicationContext> owners = new HashMap<>();
        for (var pair : web == null ? List.of(Map.entry("", core)) : List.of(Map.entry("", core), Map.entry("web:", web))) {
            var context = pair.getValue();
            var factory = context.getBeanFactory();
            for (String name : context.getBeanDefinitionNames()) {
                var definition = factory.getMergedBeanDefinition(name);
                if (definition.isAbstract() || !ours(definition.getBeanClassName())) continue;
                Object bean = definition.isSingleton() ? context.getBean(name) : null;
                objects.put(pair.getKey() + name, bean);
                owners.put(pair.getKey() + name, context);
                if (bean != null) names.putIfAbsent(bean, pair.getKey() + name);
            }
        }
        TreeMap<String, String> out = new TreeMap<>();
        for (var entry : objects.entrySet()) {
            var context = owners.get(entry.getKey());
            String local = entry.getKey().startsWith("web:") ? entry.getKey().substring(4) : entry.getKey();
            var definition = context.getBeanFactory().getMergedBeanDefinition(local);
            String scope = definition.isSingleton() ? "" : " scope=" + definition.getScope();
            Object bean = entry.getValue() != null ? entry.getValue() : context.getBean(local);
            out.put(entry.getKey(), describe(bean, names, 0, true) + scope);
        }
        for (var pair : web == null ? List.of(Map.entry("", core)) : List.of(Map.entry("", core), Map.entry("web:", web))) {
            var factory = pair.getValue().getBeanFactory();
            for (String name : pair.getValue().getBeanDefinitionNames())
                for (String alias : factory.getAliases(name)) out.put(pair.getKey() + "alias " + alias, name);
            // What a name resolves to from this context, through parents too (an alias in a parent).
            for (String alias : new String[]{"service", "productStep", "currentStep"})
                if (pair.getValue().containsBean(alias)) {
                    Object target = pair.getValue().getBean(alias);
                    out.put(pair.getKey() + "resolves " + alias, String.valueOf(names.getOrDefault(target, target.getClass().getName())));
                }
        }
        return out;
    }

    static boolean ours(String className) {
        return className != null && className.startsWith(OracleBeans.class.getName());
    }

    static String describe(Object value, IdentityHashMap<Object, String> names, int depth, boolean root) {
        if (value == null) return "null";
        if (!root && names.containsKey(value)) return "@" + names.get(value);
        if (value instanceof String || value instanceof Number || value instanceof Boolean || value instanceof Character || value instanceof Enum<?>)
            return String.valueOf(value);
        if (value instanceof Class<?> c) return c.getName();
        if (value instanceof List<?> list)
            return "[" + String.join(",", list.stream().map(v -> describe(v, names, depth + 1, false)).toList()) + "]";
        if (value instanceof Collection<?> collection)
            return "{" + String.join(",", new TreeSet<>(collection.stream().map(v -> describe(v, names, depth + 1, false)).toList())) + "}";
        if (value instanceof Map<?, ?> map) {
            TreeMap<String, String> sorted = new TreeMap<>();
            map.forEach((k, v) -> sorted.put(describe(k, names, depth + 1, false), describe(v, names, depth + 1, false)));
            return sorted.toString();
        }
        String type = value.getClass().getName();
        if (!type.startsWith(OracleBeans.class.getName()) || depth > 4) return type;
        StringBuilder s = new StringBuilder(value.getClass().getSimpleName()).append('(');
        for (Class<?> c = value.getClass(); c != null && c != Object.class; c = c.getSuperclass())
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic() || field.getName().startsWith("__reclazz")) continue;
                field.setAccessible(true);
                try { s.append(field.getName()).append('=').append(describe(field.get(value), names, depth + 1, false)).append(';'); }
                catch (IllegalAccessException unreadable) { s.append(field.getName()).append("=?;"); }
            }
        return s.append(')').toString();
    }

    static List<String> differences(Map<String, String> expected, Map<String, String> actual) {
        List<String> out = new ArrayList<>();
        TreeSet<String> keys = new TreeSet<>(expected.keySet());
        keys.addAll(actual.keySet());
        for (String key : keys) {
            String e = expected.get(key), a = actual.get(key);
            if (!Objects.equals(e, a)) out.add(key + ": restart=" + e + " live=" + a);
        }
        return out;
    }
}
