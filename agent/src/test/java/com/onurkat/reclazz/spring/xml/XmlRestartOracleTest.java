/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.spring.xml.OracleBeans.*;
import com.onurkat.reclazz.spring.xml.RestartOracle.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Generated Spring XML saves checked against a restart. Each edit of a realistic world, and
 * each pair of edits saved together, must either apply exactly as a restart would or report
 * the restart. A silent difference fails the build. Which saves end in a restart is recorded
 * against a committed baseline, so an edit that stops applying live is caught too.
 */
class XmlRestartOracleTest {
    @TempDir Path tmp;

    static Val lit(Object v) { return new Lit(String.valueOf(v)); }
    static Val ref(String bean) { return new Ref(bean); }
    static ListV list(String... beans) { return new ListV(new ArrayList<>(Arrays.stream(beans).map(b -> (Val) new Ref(b)).toList()), false); }

    /** A file as SAP Commerce projects write them, with one of each holder kind. */
    static World world() {
        World w = new World();
        w.add(new Bean("stepA", StepA.class)).prop("label", lit("a"));
        w.add(new Bean("stepB", StepB.class)).prop("label", lit("b"));
        w.add(new Bean("stepUnused", StepB.class)).prop("label", lit("u"));
        w.add(new Bean("dep", Dep.class)).prop("id", lit("dep"));
        w.add(new Bean("dep2", Dep.class)).prop("id", lit("dep2"));
        LinkedHashMap<String, Val> table = new LinkedHashMap<>(); table.put("a", ref("stepA"));
        w.add(new Bean("service", Service.class)).prop("name", lit("svc")).prop("count", lit(1)).prop("dep", ref("dep"))
                .prop("step", ref("stepA")).prop("steps", list("stepA", "stepB")).prop("table", new MapV(table, false));
        w.add(new Bean("listHolder", ListHolder.class)).prop("steps", list("stepA", "stepB"));
        w.add(new Bean("initHolder", InitHolder.class)).prop("steps", list("stepA", "stepB"));
        w.add(new Bean("postHolder", PostConstructHolder.class)).prop("steps", list("stepA"));
        Bean init = w.add(new Bean("initMethod", InitMethodHolder.class)).prop("label", lit("x")); init.init = "start";
        w.add(new Bean("registry", Registry.class));
        w.add(new Bean("autowired", AutowiredConsumer.class));
        Bean ctor = w.add(new Bean("ctor", CtorHolder.class)); ctor.ctor.add(lit("c")); ctor.ctor.add(ref("dep"));
        w.add(new Bean("factory", CompositeFactory.class)).prop("steps", list("stepA"));
        Bean template = w.add(new Bean("template", ListHolder.class)); template.abstractBean = true; template.prop("steps", list("stepA"));
        Bean child = w.add(new Bean("child", null)); child.parent = "template"; child.prop("steps", new ListV(new ArrayList<>(List.of(ref("stepB"))), true));
        w.aliases.put("currentStep", "stepA");
        w.add(new Bean("aliasUser", Service.class)).prop("step", ref("currentStep"));
        Bean inner = new Bean(null, StepA.class); inner.prop("label", lit("inner"));
        w.add(new Bean("innerHolder", Service.class)).prop("step", new Inner(inner));
        Bean lazy = w.add(new Bean("lazyBean", Service.class)).prop("name", lit("lazy")); lazy.lazy = true;
        w.add(new Bean("depExtra", Dep.class)).prop("id", lit("extra"));
        w.add(new Bean("depList", DepListHolder.class)).prop("deps", list("dep", "depExtra"));
        // A post-processor that sets a property over the XML at startup, as <context:property-override> does.
        w.add(new Bean("overrides", org.springframework.beans.factory.config.PropertyOverrideConfigurer.class))
                .prop("properties", lit("lazyBean.count=5"));
        return w;
    }

    static ListV listOf(World w, String bean, String property) { return (ListV) w.bean(bean).props.get(property); }

    /** Edits developers make, by name. Each mutates a copy of the world. */
    static LinkedHashMap<String, Consumer<World>> edits() {
        LinkedHashMap<String, Consumer<World>> e = new LinkedHashMap<>();
        e.put("value", w -> w.bean("service").prop("name", lit("svc2")));
        e.put("int value", w -> w.bean("service").prop("count", lit(2)));
        e.put("ref retarget", w -> w.bean("service").prop("dep", ref("dep2")));
        e.put("interface ref retarget", w -> w.bean("service").prop("step", ref("stepB")));
        e.put("remove value property", w -> w.bean("service").props.remove("name"));
        e.put("remove ref property", w -> w.bean("service").props.remove("dep"));
        e.put("list add", w -> listOf(w, "service", "steps").items().add(ref("stepUnused")));
        e.put("list remove", w -> listOf(w, "service", "steps").items().remove(1));
        e.put("list reorder", w -> Collections.reverse(listOf(w, "service", "steps").items()));
        e.put("map add", w -> ((MapV) w.bean("service").props.get("table")).entries().put("b", ref("stepB")));
        e.put("map remove", w -> ((MapV) w.bean("service").props.get("table")).entries().remove("a"));
        e.put("holder list add", w -> listOf(w, "listHolder", "steps").items().add(ref("stepUnused")));
        e.put("init holder list add", w -> listOf(w, "initHolder", "steps").items().add(ref("stepUnused")));
        e.put("postconstruct holder list add", w -> listOf(w, "postHolder", "steps").items().add(ref("stepB")));
        e.put("factory list add", w -> listOf(w, "factory", "steps").items().add(ref("stepB")));
        e.put("merged child list add", w -> listOf(w, "child", "steps").items().add(ref("stepUnused")));
        e.put("parent template list add", w -> listOf(w, "template", "steps").items().add(ref("stepUnused")));
        e.put("add bean", w -> w.add(new Bean("stepC", StepA.class)).prop("label", lit("c")));
        e.put("add holder bean", w -> w.add(new Bean("newHolder", ListHolder.class)).prop("steps", list("stepA")));
        e.put("remove unused bean", w -> w.beans.remove("stepUnused"));
        e.put("rename unused bean", w -> { Bean b = w.beans.remove("stepUnused"); Bean r = new Bean("stepRenamed", StepB.class); r.props.putAll(b.props); w.add(r); });
        e.put("class swap to subclass", w -> w.bean("stepA").cls = StepA2.class.getName());
        e.put("class swap of service", w -> w.bean("service").cls = CustomService.class.getName());
        e.put("class swap to sibling type", w -> w.bean("stepUnused").cls = StepA.class.getName());
        e.put("constructor value", w -> w.bean("ctor").ctor.set(0, lit("c2")));
        e.put("constructor ref", w -> w.bean("ctor").ctor.set(1, ref("dep2")));
        e.put("alias retarget", w -> w.aliases.put("currentStep", "stepB"));
        e.put("alias add", w -> w.aliases.put("otherStep", "stepB"));
        e.put("scope to prototype", w -> w.bean("lazyBean").scope = "prototype");
        e.put("lazy off", w -> w.bean("lazyBean").lazy = null);
        e.put("lazy on", w -> w.bean("listHolder").lazy = true);
        e.put("depends-on add", w -> w.bean("service").dependsOn.add("dep2"));
        e.put("init-method bean value", w -> w.bean("initMethod").prop("label", lit("y")));
        e.put("init-method removed", w -> w.bean("initMethod").init = null);
        e.put("inner bean value", w -> ((Inner) w.bean("innerHolder").props.get("step")).bean().prop("label", lit("inner2")));
        e.put("inner bean to ref", w -> w.bean("innerHolder").prop("step", ref("stepB")));
        e.put("drop from a list and delete the bean", w -> { listOf(w, "depList", "deps").items().remove(1); w.beans.remove("depExtra"); });
        e.put("edit an overridden property", w -> w.bean("lazyBean").prop("count", lit(3)));
        e.put("remove a property next to an overridden one", w -> w.bean("lazyBean").props.remove("name"));
        e.put("constructor argument added", w -> w.bean("ctor").ctor.add(lit("extra")));
        e.put("constructor argument removed", w -> w.bean("ctor").ctor.remove(1));
        e.put("ref to a bean added in the same save", w -> { w.add(new Bean("dep3", Dep.class)).prop("id", lit("dep3")); w.bean("service").prop("dep", ref("dep3")); });
        e.put("list element replaced by a new bean", w -> { w.add(new Bean("stepNew", StepA.class)).prop("label", lit("new")); listOf(w, "service", "steps").items().set(0, ref("stepNew")); });
        e.put("dep list element replaced by a new bean", w -> { w.add(new Bean("depNew", Dep.class)).prop("id", lit("new")); listOf(w, "depList", "deps").items().set(1, ref("depNew")); });
        e.put("map value to a new bean", w -> { w.add(new Bean("stepMapped", StepB.class)).prop("label", lit("m")); ((MapV) w.bean("service").props.get("table")).entries().put("a", ref("stepMapped")); });
        e.put("map value retarget", w -> ((MapV) w.bean("service").props.get("table")).entries().put("a", ref("stepB")));
        e.put("parent removed from a child", w -> { Bean c = w.bean("child"); c.parent = null; c.cls = ListHolder.class.getName(); c.prop("steps", list("stepB")); });
        e.put("template list replaced", w -> w.bean("template").prop("steps", list("stepB", "stepA")));
        e.put("add a template and a bean extending it", w -> {
            Bean t = w.add(new Bean("newTemplate", Service.class)); t.abstractBean = true; t.prop("name", lit("tpl")).prop("dep", ref("dep"));
            Bean c = w.add(new Bean("newTemplated", null)); c.parent = "newTemplate"; c.prop("count", lit(3));
        });
        e.put("remove a template with the bean extending it", w -> { w.beans.remove("child"); w.beans.remove("template"); });
        e.put("template value edited", w -> w.bean("template").prop("steps", list("stepB")));
        e.put("bean declared later in file", w -> { Bean b = w.beans.remove("dep"); w.add(b); });
        return e;
    }

    record Case(String name, Outcome outcome) { }

    List<Case> runAll(boolean pairs) throws Exception {
        var edits = new ArrayList<>(edits().entrySet());
        List<Case> cases = new ArrayList<>();
        List<List<Map.Entry<String, Consumer<World>>>> plan = new ArrayList<>();
        for (var e : edits) plan.add(List.of(e));
        if (pairs) for (int i = 0; i < edits.size(); i++) for (int j = i + 1; j < edits.size(); j++) plan.add(List.of(edits.get(i), edits.get(j)));
        int index = 0;
        for (var group : plan) {
            World after = world();
            try {
                for (var e : group) e.getValue().accept(after);
            } catch (RuntimeException conflicting) {
                continue; // two edits of the same thing that cannot both be made (remove, then rename)
            }
            var save = new XmlAliasDiagnosticsTest();
            save.tmp = Files.createDirectories(tmp.resolve("case" + index++));
            save.annotationProcessing = true;
            save.reset();
            try {
                cases.add(new Case(String.join(" + ", group.stream().map(Map.Entry::getKey).toList()), RestartOracle.run(save, world(), after)));
            } finally {
                save.close();
            }
        }
        return cases;
    }

    @Test void theWorldItselfBuildsAndAnUnchangedSaveIsLive() throws Exception {
        var save = new XmlAliasDiagnosticsTest();
        save.tmp = tmp; save.annotationProcessing = true; save.reset();
        try {
            Outcome outcome = RestartOracle.run(save, world(), world());
            assertEquals(Verdict.LIVE, outcome.verdict(), outcome.describe());
        } finally { save.close(); }
    }

    @Test void everySingleEditAppliesAsARestartWouldOrReportsTheRestart() throws Exception {
        check(runAll(false), "singles");
    }

    @Test void everyPairOfEditsSavedTogetherAppliesAsARestartWouldOrReportsTheRestart() throws Exception {
        check(runAll(true), "pairs");
    }

    /**
     * Saves of three to five edits at once, drawn with fixed seeds so a failure reproduces. Only
     * silent differences fail here; the inventory of these is not kept.
     */
    /**
     * Each edit saved, then undone by a second save, as developers try something and take it
     * back. The end is the file the server started with, which the server must match.
     */
    @Test void everyEditUndoneByTheNextSaveNeverDiffersSilently() throws Exception {
        List<String> diverged = new ArrayList<>();
        int index = 0;
        for (var edit : edits().entrySet()) {
            World changed = world();
            try { edit.getValue().accept(changed); } catch (RuntimeException conflicting) { continue; }
            var save = new XmlAliasDiagnosticsTest();
            save.tmp = Files.createDirectories(tmp.resolve("undo" + index++));
            save.annotationProcessing = true;
            save.reset();
            try {
                Outcome outcome = RestartOracle.run(save, new Scenario(List.of(world()), List.of()),
                        List.of(new Scenario(List.of(changed), List.of()), new Scenario(List.of(world()), List.of())));
                if (outcome.verdict() == Verdict.DIVERGED) diverged.add(edit.getKey() + ", then undone -> " + outcome.describe());
            } finally { save.close(); }
        }
        assertTrue(diverged.isEmpty(), diverged.size() + " silent differences from a restart:\n" + String.join("\n\n", diverged));
    }

    /**
     * Two edits saved one after the other, drawn with fixed seeds: the second save starts from
     * what the first left on the server.
     */
    @Test void editsSavedOneAfterAnotherNeverDifferSilently() throws Exception {
        var edits = new ArrayList<>(edits().entrySet());
        List<String> diverged = new ArrayList<>();
        int runs = 0;
        for (long seed = 1; seed <= 400; seed++) {
            Random random = new Random(seed);
            var first = edits.get(random.nextInt(edits.size()));
            var second = edits.get(random.nextInt(edits.size()));
            World one = world(), two = world();
            try { first.getValue().accept(one); first.getValue().accept(two); second.getValue().accept(two); }
            catch (RuntimeException conflicting) { continue; }
            var save = new XmlAliasDiagnosticsTest();
            save.tmp = Files.createDirectories(tmp.resolve("sequence" + seed));
            save.annotationProcessing = true;
            save.reset();
            try {
                Outcome outcome = RestartOracle.run(save, new Scenario(List.of(world()), List.of()),
                        List.of(new Scenario(List.of(one), List.of()), new Scenario(List.of(two), List.of())));
                runs++;
                if (outcome.verdict() == Verdict.DIVERGED)
                    diverged.add("seed " + seed + ": " + first.getKey() + ", then " + second.getKey() + " -> " + outcome.describe());
            } finally { save.close(); }
        }
        System.out.println("[restart-oracle] sequences: " + runs);
        assertTrue(diverged.isEmpty(), diverged.size() + " silent differences from a restart:\n" + String.join("\n\n", diverged));
    }

    @Test void randomGroupsOfEditsSavedTogetherNeverDifferSilently() throws Exception {
        var edits = new ArrayList<>(edits().entrySet());
        List<String> diverged = new ArrayList<>();
        int runs = 0;
        for (long seed = 1; seed <= 150; seed++) {
            Random random = new Random(seed);
            int size = 3 + random.nextInt(3);
            List<Map.Entry<String, Consumer<World>>> group = new ArrayList<>(edits);
            Collections.shuffle(group, random);
            group = group.subList(0, size);
            World after = world();
            try { for (var e : group) e.getValue().accept(after); }
            catch (RuntimeException conflicting) { continue; }
            var save = new XmlAliasDiagnosticsTest();
            save.tmp = Files.createDirectories(tmp.resolve("random" + seed));
            save.annotationProcessing = true;
            save.reset();
            try {
                Outcome outcome = RestartOracle.run(save, world(), after);
                runs++;
                if (outcome.verdict() == Verdict.DIVERGED)
                    diverged.add("seed " + seed + ": " + group.stream().map(Map.Entry::getKey).toList() + " -> " + outcome.describe());
            } finally { save.close(); }
        }
        System.out.println("[restart-oracle] random groups: " + runs);
        assertTrue(diverged.isEmpty(), diverged.size() + " silent differences from a restart:\n" + String.join("\n\n", diverged));
    }

    private void check(List<Case> cases, String kind) throws Exception {
        StringBuilder inventory = new StringBuilder(), reasons = new StringBuilder();
        List<String> diverged = new ArrayList<>();
        EnumMap<Verdict, Integer> counts = new EnumMap<>(Verdict.class);
        for (Case c : cases) {
            counts.merge(c.outcome().verdict(), 1, Integer::sum);
            inventory.append(c.outcome().verdict()).append('\t').append(c.name()).append('\n');
            if (c.outcome().verdict() == Verdict.RESTART)
                reasons.append(c.name()).append('\t').append(String.join(" | ", c.outcome().ledger().stream().skip(1)
                        .filter(line -> !line.startsWith("Everything else")).toList())).append('\n');
            if (c.outcome().verdict() == Verdict.DIVERGED) diverged.add(c.name() + " -> " + c.outcome().describe());
        }
        Path report = Path.of("build", "reports", "restart-oracle");
        Files.createDirectories(report);
        Files.writeString(report.resolve(kind + ".tsv"), inventory);
        Files.writeString(report.resolve(kind + "-restart-reasons.tsv"), reasons);
        System.out.println("[restart-oracle] " + kind + ": " + counts);
        assertTrue(diverged.isEmpty(), diverged.size() + " silent differences from a restart:\n" + String.join("\n\n", diverged));
        RestartBaseline.compare(kind, inventory.toString());
    }
}
