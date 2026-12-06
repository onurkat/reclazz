/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.platform.*;
import de.hybris.platform.converters.Populator;
import de.hybris.platform.converters.impl.*;
import de.hybris.platform.spring.config.*;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.*;
import java.util.*;
import java.util.function.UnaryOperator;
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.FileSystemResource;

/**
 * The restart oracle with the installed SAP Commerce classes and post-processors: converters,
 * modifyPopulatorList and listMergeDirective (as projects write them, with class-only templates),
 * a child converter, configurable populators with modifications, and an alias over a populator.
 * Each generated edit, and each pair, is applied to a warmed context started with the agent's
 * startup capture, and compared with a context built from the saved file. A save that reports
 * no restart and differs is a failure; the inventory of restarts is compared with a baseline.
 */
public final class SapRestartOracleProbe {
    public static void premain(String ignored, Instrumentation agent) {
        agent.addTransformer(new SapListDirectiveTransformer());
    }

    public static class Mark implements Populator<Object, StringBuilder> {
        String value;
        public void setValue(String value) { this.value = value; }
        public void populate(Object source, StringBuilder target) { target.append(value); }
    }
    public static class Upper extends Mark {
        @Override public void populate(Object source, StringBuilder target) { target.append(value.toUpperCase()); }
    }
    public static class Facade {
        Object converter;
        public void setConverter(Object converter) { this.converter = converter; }
    }

    static final String HEAD = "<beans xmlns='http://www.springframework.org/schema/beans'>";
    static String mark(String id, String cls, String value) {
        return "<bean id='" + id + "' class='" + cls + "'><property name='value' value='" + value + "'/></bean>";
    }
    static String converter(String id, String parent, String list) {
        return "<bean id='" + id + "' " + (parent == null ? "class='" + AbstractPopulatingConverter.class.getName() + "'" : "parent='" + parent + "'")
                + "><property name='targetClass' value='java.lang.StringBuilder'/><property name='populators'>" + list + "</property></bean>";
    }

    /** Bean snippets by id, in file order: the world every case starts from. */
    static LinkedHashMap<String, String> world() {
        LinkedHashMap<String, String> w = new LinkedHashMap<>();
        String mark = Mark.class.getName();
        for (String id : List.of("popA", "popB", "popC", "popD", "popUnused")) w.put(id, mark(id, mark, id.substring(3).toLowerCase()));
        w.put("modifyTemplate", "<bean id='modifyTemplate' abstract='true' class='" + ModifyPopulatorList.class.getName() + "'/>");
        w.put("mergeTemplate", "<bean id='mergeTemplate' abstract='true' class='" + ListMergeDirective.class.getName() + "'/>");
        w.put("converter", converter("converter", null, "<list><ref bean='popA'/></list>"));
        // A converter other converters extend, apart from the one directives change.
        w.put("baseConverter", converter("baseConverter", null, "<list><ref bean='popC'/></list>"));
        w.put("childConverter", "<bean id='childConverter' parent='baseConverter'><property name='populators'><list merge='true'><ref bean='popD'/></list></property></bean>");
        w.put("modify", "<bean id='modify' parent='modifyTemplate'><property name='list' ref='converter'/><property name='add' ref='popB'/></bean>");
        w.put("mergedConverter", converter("mergedConverter", null, "<list><ref bean='popA'/><ref bean='popB'/></list>"));
        w.put("merge", "<bean id='merge' parent='mergeTemplate' depends-on='mergedConverter'><property name='listPropertyDescriptor' value='populators'/>"
                + "<property name='add' ref='popC'/><property name='beforeBeanNames'><list><value>popB</value></list></property></bean>");
        w.put("aliasConverter", converter("aliasConverter", null, "<list><ref bean='currentPopulator'/></list>"));
        w.put("alias", "<alias name='popA' alias='currentPopulator'/>");
        w.put("configurable", "<bean id='configurable' class='" + DefaultModifableConfigurablePopulator.class.getName()
                + "'><property name='populators'><map><entry key='K' value-ref='popA'/></map></property></bean>");
        w.put("modification", "<bean id='modification' class='" + de.hybris.platform.converters.config.ConfigurablePopulatorModification.class.getName()
                + "'><property name='target' ref='configurable'/><property name='key' value='K2'/><property name='keyType' value='java.lang.String'/>"
                + "<property name='add' ref='popB'/></bean>");
        w.put("facade", "<bean id='facade' class='" + Facade.class.getName() + "'><property name='converter' ref='converter'/></bean>");
        // A converter whose list is a bean of its own, referenced by name, as some extensions declare it.
        w.put("sharedPopulators", "<bean id='sharedPopulators' class='java.util.ArrayList'><constructor-arg><list><ref bean='popA'/></list></constructor-arg></bean>");
        w.put("refConverter", "<bean id='refConverter' parent='converter'><property name='populators' ref='sharedPopulators'/></bean>");
        return w;
    }

    static UnaryOperator<String> replace(String from, String to) {
        return s -> { if (!s.contains(from)) throw new IllegalStateException("edit does not apply: " + from); return s.replace(from, to); };
    }

    /** Named edits: a bean id and how its snippet changes; a null id adds or removes a whole snippet. */
    record Edit(String name, java.util.function.Consumer<LinkedHashMap<String, String>> apply) { }

    static List<Edit> edits() {
        String mark = Mark.class.getName(), upper = Upper.class.getName();
        List<Edit> e = new ArrayList<>();
        e.add(new Edit("converter list add", w -> w.computeIfPresent("converter", (k, s) -> replace("<ref bean='popA'/></list>", "<ref bean='popA'/><ref bean='popC'/></list>").apply(s))));
        e.add(new Edit("converter list replace", w -> w.computeIfPresent("converter", (k, s) -> replace("<ref bean='popA'/>", "<ref bean='popC'/>").apply(s))));
        e.add(new Edit("populator value", w -> w.computeIfPresent("popA", (k, s) -> replace("value='a'", "value='a2'").apply(s))));
        e.add(new Edit("populator class swap", w -> w.computeIfPresent("popA", (k, s) -> replace("class='" + mark + "'", "class='" + upper + "'").apply(s))));
        e.add(new Edit("held populator class swap", w -> w.computeIfPresent("popB", (k, s) -> replace("class='" + mark + "'", "class='" + upper + "'").apply(s))));
        e.add(new Edit("modify add retarget", w -> w.computeIfPresent("modify", (k, s) -> replace("ref='popB'", "ref='popC'").apply(s))));
        e.add(new Edit("modify removed", w -> w.remove("modify")));
        e.add(new Edit("modify added", w -> w.put("modify2", "<bean id='modify2' parent='modifyTemplate'><property name='list' ref='converter'/><property name='add' ref='popC'/></bean>")));
        e.add(new Edit("merge add retarget", w -> w.computeIfPresent("merge", (k, s) -> replace("ref='popC'", "ref='popD'").apply(s))));
        e.add(new Edit("merge position", w -> w.computeIfPresent("merge", (k, s) -> replace("<value>popB</value>", "<value>popA</value>").apply(s))));
        e.add(new Edit("merge removed", w -> w.remove("merge")));
        e.add(new Edit("merge added", w -> w.put("merge2", "<bean id='merge2' parent='mergeTemplate' depends-on='mergedConverter'><property name='listPropertyDescriptor' value='populators'/><property name='add' ref='popD'/></bean>")));
        e.add(new Edit("base converter list add", w -> w.computeIfPresent("baseConverter", (k, s) -> replace("<ref bean='popC'/>", "<ref bean='popC'/><ref bean='popA'/>").apply(s))));
        e.add(new Edit("child converter merged list add", w -> w.computeIfPresent("childConverter", (k, s) -> replace("<ref bean='popD'/>", "<ref bean='popD'/><ref bean='popUnused'/>").apply(s))));
        e.add(new Edit("alias retarget", w -> w.put("alias", "<alias name='popB' alias='currentPopulator'/>")));
        e.add(new Edit("configurable map add", w -> w.computeIfPresent("configurable", (k, s) -> replace("</map>", "<entry key='K3' value-ref='popC'/></map>").apply(s))));
        e.add(new Edit("modification add retarget", w -> w.computeIfPresent("modification", (k, s) -> replace("ref='popB'", "ref='popC'").apply(s))));
        e.add(new Edit("add populator", w -> w.put("popNew", mark("popNew", mark, "new"))));
        e.add(new Edit("remove unused populator", w -> w.remove("popUnused")));
        e.add(new Edit("facade converter retarget", w -> w.computeIfPresent("facade", (k, s) -> replace("ref='converter'", "ref='mergedConverter'").apply(s))));
        e.add(new Edit("converter target class", w -> w.computeIfPresent("converter", (k, s) -> replace("java.lang.StringBuilder", "java.lang.StringBuffer").apply(s))));
        return e;
    }

    // ─── Oracle ───────────────────────────────────────────────────────────────

    static GenericApplicationContext build(Path file, boolean live) throws Exception {
        var ctx = new GenericApplicationContext();
        org.springframework.context.annotation.AnnotationConfigUtils.registerAnnotationConfigProcessors(ctx);
        var reader = new XmlBeanDefinitionReader(ctx);
        reader.setValidating(false);
        var resource = new FileSystemResource(file);
        if (live) {
            SpringXmlAliases.observeReader(reader, SapRestartOracleProbe.class.getClassLoader());
            SpringXmlAliases.begin(reader, resource);
        }
        reader.loadBeanDefinitions(resource);
        if (live) {
            SpringXmlAliases.complete(reader, resource); SpringXmlResources.record(reader, resource);
            // The agent's startup hooks record without attaching sources; the test seam attaches them.
            SpringReflection.clearSources(ctx.getBeanFactory());
        }
        var modify = new ModifyPopulatorListBeanPostProcessor(); modify.setBeanFactory(ctx.getBeanFactory());
        try { modify.getClass().getMethod("initialize").invoke(modify); } catch (NoSuchMethodException absentOnNewerSdk) { }
        var merger = new ListMergeDirectiveBeanPostProcessor(); merger.setBeanFactory(ctx.getBeanFactory());
        if ((Object) merger instanceof org.springframework.beans.factory.InitializingBean callback) callback.afterPropertiesSet();
        var configurable = new ModifableConfigurablePopulatorPostProcessor(); configurable.setBeanFactory(ctx.getBeanFactory());
        ctx.getBeanFactory().addBeanPostProcessor(modify);
        ctx.getBeanFactory().addBeanPostProcessor(merger);
        ctx.getBeanFactory().addBeanPostProcessor(configurable);
        ctx.refresh();
        if (live) ApplicationContextHolder.register(ctx);
        for (String name : ctx.getBeanDefinitionNames())
            if (!ctx.getBeanFactory().getMergedBeanDefinition(name).isAbstract()) ctx.getBean(name);
        return ctx;
    }

    static String render(LinkedHashMap<String, String> w) { return HEAD + String.join("\n", w.values()) + "</beans>"; }

    static boolean described(Object value) {
        String n = value.getClass().getName();
        return n.startsWith(SapRestartOracleProbe.class.getName()) || n.startsWith("de.hybris.platform.converters");
    }

    static String describe(Object value, IdentityHashMap<Object, String> names, int depth, boolean root) {
        if (value == null) return "null";
        if (!root && names.containsKey(value)) return "@" + names.get(value);
        if (value instanceof String || value instanceof Number || value instanceof Boolean || value instanceof Enum<?>) return String.valueOf(value);
        if (value instanceof Class<?> c) return c.getName();
        if (value instanceof List<?> list) return "[" + String.join(",", list.stream().map(v -> describe(v, names, depth + 1, false)).toList()) + "]";
        if (value instanceof Collection<?> c) return "{" + String.join(",", new TreeSet<>(c.stream().map(v -> describe(v, names, depth + 1, false)).toList())) + "}";
        if (value instanceof Map<?, ?> map) {
            TreeMap<String, String> sorted = new TreeMap<>();
            map.forEach((k, v) -> sorted.put(describe(k, names, depth + 1, false), describe(v, names, depth + 1, false)));
            return sorted.toString();
        }
        if (!described(value) || depth > 3) return value.getClass().getName();
        StringBuilder s = new StringBuilder(value.getClass().getSimpleName()).append('(');
        for (Class<?> c = value.getClass(); c != null && c != Object.class; c = c.getSuperclass())
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.isSynthetic() || f.getName().startsWith("__reclazz")) continue;
                try { f.setAccessible(true); s.append(f.getName()).append('=').append(describe(f.get(value), names, depth + 1, false)).append(';'); }
                catch (Exception unreadable) { s.append(f.getName()).append("=?;"); }
            }
        return s.append(')').toString();
    }

    static Map<String, String> snapshot(GenericApplicationContext ctx) {
        IdentityHashMap<Object, String> names = new IdentityHashMap<>();
        TreeMap<String, Object> beans = new TreeMap<>();
        for (String name : ctx.getBeanDefinitionNames()) {
            if (ctx.getBeanFactory().getMergedBeanDefinition(name).isAbstract()) continue;
            Object bean = ctx.getBean(name);
            beans.put(name, bean);
            names.putIfAbsent(bean, name);
        }
        TreeMap<String, String> out = new TreeMap<>();
        beans.forEach((name, bean) -> out.put(name, described(bean) ? describe(bean, names, 0, true) : bean.getClass().getName()));
        for (String name : ctx.getBeanDefinitionNames())
            for (String alias : ctx.getBeanFactory().getAliases(name)) out.put("alias " + alias, name);
        return out;
    }

    static String run(Path dir, List<Edit> group) throws Exception {
        LinkedHashMap<String, String> after = world();
        for (Edit edit : group) edit.apply().accept(after);
        Files.createDirectories(dir);
        Path freshFile = dir.resolve("fresh-spring.xml");
        Files.writeString(freshFile, render(after));
        Map<String, String> expected;
        try (var fresh = build(freshFile, false)) { expected = snapshot(fresh); }
        catch (org.springframework.beans.BeansException invalid) { return "INVALID"; }
        Path file = dir.resolve("live-spring.xml");
        Files.writeString(file, render(world()));
        try (var live = build(file, true)) {
            PlatformContext platform = (PlatformContext) java.lang.reflect.Proxy.newProxyInstance(SapRestartOracleProbe.class.getClassLoader(),
                    new Class<?>[]{PlatformContext.class}, (p, m, a) -> switch (m.getName()) {
                        case "getApplicationContext" -> live; case "getPlatformId" -> PlatformContext.Platform.GENERIC; default -> null; });
            com.onurkat.reclazz.ui.RestartLedger.clear();
            Files.writeString(file, render(after));
            new SpringXmlReloader(platform).reloadLoaded(file);
            boolean restart = com.onurkat.reclazz.ui.RestartLedger.size() > 0;
            Map<String, String> actual = snapshot(live);
            List<String> diffs = new ArrayList<>();
            TreeSet<String> keys = new TreeSet<>(expected.keySet()); keys.addAll(actual.keySet());
            for (String key : keys) if (!Objects.equals(expected.get(key), actual.get(key)))
                diffs.add(key + ": restart=" + expected.get(key) + " live=" + actual.get(key));
            if (restart) return "RESTART " + com.onurkat.reclazz.ui.RestartLedger.digest().stream().skip(1)
                    .filter(line -> !line.startsWith("Everything else")).map(String::strip).toList();
            return diffs.isEmpty() ? "LIVE" : "DIVERGED " + diffs;
        } finally {
            ApplicationContextHolder.clear();
            com.onurkat.reclazz.ui.RestartLedger.clear();
        }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        Path baseline = Path.of(args[1]);
        boolean update = args.length > 2 && args[2].equals("update");
        List<Edit> edits = edits();
        List<List<Edit>> plan = new ArrayList<>();
        plan.add(List.of());
        for (Edit e : edits) plan.add(List.of(e));
        for (int i = 0; i < edits.size(); i++) for (int j = i + 1; j < edits.size(); j++) plan.add(List.of(edits.get(i), edits.get(j)));
        StringBuilder inventory = new StringBuilder(), reasons = new StringBuilder();
        List<String> diverged = new ArrayList<>();
        Map<String, Integer> counts = new TreeMap<>();
        int index = 0;
        for (List<Edit> group : plan) {
            String name = group.isEmpty() ? "unchanged" : String.join(" + ", group.stream().map(Edit::name).toList());
            String verdict;
            try { verdict = run(dir.resolve("case" + index++), group); }
            catch (IllegalStateException conflicting) { continue; }
            String kind = verdict.split(" ")[0];
            counts.merge(kind, 1, Integer::sum);
            if (kind.equals("DIVERGED")) diverged.add(name + " -> " + verdict);
            inventory.append(kind).append('\t').append(name).append('\n');
            if (kind.equals("RESTART")) reasons.append(name).append('\t').append(verdict.substring(8)).append('\n');
        }
        System.out.println("[sap-restart-oracle] " + counts);
        Files.writeString(baseline.resolveSibling("sap-restart-oracle-reasons.txt").getFileName().toString().isEmpty() ? dir.resolve("r") : dir.resolve("reasons.tsv"), reasons);
        if (System.getProperty("oracle.reasons") != null) Files.writeString(Path.of(System.getProperty("oracle.reasons")), reasons);
        if (!diverged.isEmpty()) throw new AssertionError(diverged.size() + " silent differences from a restart:\n" + String.join("\n", diverged));
        if (update) { Files.writeString(baseline, inventory); return; }
        if (!Files.isRegularFile(baseline)) throw new AssertionError("no baseline at " + baseline);
        String expected = Files.readString(baseline);
        if (!expected.equals(inventory.toString())) {
            Path now = dir.resolve("inventory.tsv"); Files.writeString(now, inventory);
            throw new AssertionError("The SAP restart inventory changed; compare " + baseline + " with " + now);
        }
        System.out.println("PASS: SAP restart oracle, " + plan.size() + " saves");
    }
}
