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
import static com.onurkat.reclazz.spring.xml.XmlRestartOracleTest.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The restart oracle on the layout of an SAP Commerce project: a platform file read first, a
 * project file read after it that extends platform beans with {@code parent=} and points
 * platform aliases at its own beans, and a web context whose parent is the core context.
 * Edits touch one file or several at once; each must apply as a restart would or report it.
 */
class XmlRestartOracleScenarioTest {
    @TempDir Path tmp;

    static Scenario scenario() {
        World platform = new World();
        platform.add(new Bean("defaultStep", StepA.class)).prop("label", lit("platform"));
        platform.aliases.put("productStep", "defaultStep");
        platform.add(new Bean("defaultService", Service.class)).prop("name", lit("platform")).prop("step", ref("productStep"))
                .prop("steps", list("productStep"));
        platform.aliases.put("service", "defaultService");
        platform.add(new Bean("platformUser", ServiceUser.class)).prop("service", ref("service"));
        Bean template = platform.add(new Bean("stepsTemplate", ListHolder.class)); template.abstractBean = true; template.prop("steps", list("productStep"));
        Bean serviceTemplate = platform.add(new Bean("serviceTemplate", Service.class)); serviceTemplate.abstractBean = true;
        serviceTemplate.prop("name", lit("template")).prop("step", ref("productStep"));

        World project = new World();
        project.add(new Bean("projectStep", StepB.class)).prop("label", lit("project"));
        Bean projectService = project.add(new Bean("projectService", CustomService.class)); projectService.parent = "defaultService";
        projectService.prop("count", lit(7));
        // Repeats the value its parent sets: removing it changes nothing until the parent changes.
        projectService.prop("name", lit("platform"));
        project.aliases.put("service", "projectService");
        Bean holder = project.add(new Bean("projectHolder", null)); holder.parent = "stepsTemplate";
        holder.prop("steps", new ListV(new ArrayList<>(List.of(ref("projectStep"))), true));

        Bean templated = project.add(new Bean("templatedService", null)); templated.parent = "serviceTemplate"; templated.prop("count", lit(4));
        project.add(new Bean("projectFacade", Service.class)).prop("name", lit("facade")).prop("count", lit(3));
        project.aliases.put("facadeAlias", "projectFacade");
        project.add(new Bean("checkoutFacade", Service.class)).prop("name", lit("checkout"));

        World web = new World();
        web.add(new Bean("webController", ServiceUser.class)).prop("service", ref("projectFacade"));
        web.add(new Bean("checkoutController", ServiceUser.class)).prop("service", ref("checkoutFacade"));
        web.add(new Bean("checkoutResourceController", ResourceUser.class));
        // Through a core alias, and inside an inner bean: both recorded in the web factory only.
        web.add(new Bean("aliasController", ServiceUser.class)).prop("service", ref("facadeAlias"));
        Bean innerUser = new Bean(null, ServiceUser.class); innerUser.prop("service", ref("projectFacade"));
        web.add(new Bean("innerController", InnerHolder.class)).prop("inner", new Inner(innerUser));
        web.add(new Bean("webUser", ServiceUser.class)).prop("service", ref("service"));
        web.add(new Bean("webHolder", ListHolder.class)).prop("steps", list("productStep", "projectStep"));
        web.add(new Bean("webRegistry", Registry.class));
        web.add(new Bean("webStep", StepA.class)).prop("label", lit("web"));
        Bean webTemplated = web.add(new Bean("webTemplated", CustomService.class)); webTemplated.parent = "serviceTemplate";
        Bean webService = web.add(new Bean("webService", null)); webService.parent = "defaultService"; webService.prop("count", lit(2)).prop("name", lit("platform"));
        return new Scenario(new ArrayList<>(List.of(platform, project)), new ArrayList<>(List.of(web)));
    }

    static World platform(Scenario s) { return s.core().get(0); }
    static World project(Scenario s) { return s.core().get(1); }
    static World web(Scenario s) { return s.web().get(0); }

    static LinkedHashMap<String, Consumer<Scenario>> edits() {
        LinkedHashMap<String, Consumer<Scenario>> e = new LinkedHashMap<>();
        e.put("project: override a platform alias", s -> project(s).aliases.put("productStep", "projectStep"));
        e.put("project: drop the service override", s -> project(s).aliases.remove("service"));
        e.put("project: value on a bean with a platform parent", s -> project(s).bean("projectService").prop("name", lit("project")));
        e.put("project: drop a value its parent sets the same", s -> project(s).bean("projectService").props.remove("name"));
        e.put("project: list on a bean with a platform parent", s -> project(s).bean("projectService").prop("steps", list("projectStep")));
        e.put("project: merged list add", s -> ((ListV) project(s).bean("projectHolder").props.get("steps")).items().add(ref("productStep")));
        e.put("project: remove a property of a bean the web context holds", s -> project(s).bean("projectFacade").props.remove("count"));
        e.put("project: class swap of a facade the web context holds", s -> project(s).bean("checkoutFacade").cls = CustomService.class.getName());
        e.put("project: class swap of a facade a web inner bean holds", s -> project(s).bean("projectFacade").cls = CustomService.class.getName());
        e.put("project: remove a property of a bean with a platform parent", s -> project(s).bean("projectService").props.remove("count"));
        e.put("project: add a step", s -> project(s).add(new Bean("extraStep", StepA.class)).prop("label", lit("extra")));
        e.put("project: class of a bean with a platform parent", s -> project(s).bean("projectService").cls = Service.class.getName());
        e.put("platform: value a project child repeats", s -> platform(s).bean("defaultService").prop("name", lit("platform2")));
        e.put("platform: list a project child inherits", s -> ((ListV) platform(s).bean("defaultService").props.get("steps")).items().add(ref("projectStep")));
        e.put("platform: template list a project child merges", s -> ((ListV) platform(s).bean("stepsTemplate").props.get("steps")).items().add(ref("projectStep")));
        e.put("platform: template value its children take", s -> platform(s).bean("serviceTemplate").prop("name", lit("template2")));
        e.put("platform: template reference its children take", s -> platform(s).bean("serviceTemplate").prop("step", ref("projectStep")));
        e.put("platform: template property added", s -> platform(s).bean("serviceTemplate").prop("count", lit(9)));
        e.put("platform: template property removed", s -> platform(s).bean("serviceTemplate").props.remove("name"));
        e.put("project: drop the value a templated bean sets", s -> project(s).bean("templatedService").props.remove("count"));
        e.put("platform: retarget its own alias", s -> platform(s).aliases.put("productStep", "projectStep"));
        e.put("web: list add of a core bean", s -> ((ListV) web(s).bean("webHolder").props.get("steps")).items().add(ref("defaultStep")));
        e.put("web: point a user at the platform service", s -> web(s).bean("webUser").prop("service", ref("defaultService")));
        e.put("web: add a step its registry collects", s -> web(s).add(new Bean("webStep2", StepB.class)).prop("label", lit("web2")));
        e.put("web: shadow a core bean name", s -> web(s).add(new Bean("projectStep", StepA.class)).prop("label", lit("shadow")));
        e.put("web: remove a property of a bean whose new parent the same save adds", s -> {
            web(s).bean("webService").props.remove("count");
            web(s).add(new Bean("defaultService", Service.class)).prop("name", lit("web parent"));
        });
        e.put("web: remove a property of a bean with a core parent", s -> web(s).bean("webService").props.remove("count"));
        e.put("web: alias over a core alias", s -> web(s).aliases.put("service", "defaultService"));
        return e;
    }

    record Case(String name, Outcome outcome) { }

    List<Case> runAll(boolean pairs) throws Exception {
        var edits = new ArrayList<>(edits().entrySet());
        List<List<Map.Entry<String, Consumer<Scenario>>>> plan = new ArrayList<>();
        for (var e : edits) plan.add(List.of(e));
        if (pairs) for (int i = 0; i < edits.size(); i++) for (int j = i + 1; j < edits.size(); j++) plan.add(List.of(edits.get(i), edits.get(j)));
        List<Case> cases = new ArrayList<>();
        int index = 0;
        for (var group : plan) {
            Scenario after = scenario();
            try { for (var e : group) e.getValue().accept(after); }
            catch (RuntimeException conflicting) { continue; }
            var save = new XmlAliasDiagnosticsTest();
            save.tmp = Files.createDirectories(tmp.resolve("case" + index++));
            save.annotationProcessing = true;
            save.reset();
            try {
                cases.add(new Case(String.join(" + ", group.stream().map(Map.Entry::getKey).toList()), RestartOracle.run(save, scenario(), after)));
            } finally { save.close(); }
        }
        return cases;
    }

    @Test void theScenarioBuildsAndAnUnchangedSaveIsLive() throws Exception {
        var save = new XmlAliasDiagnosticsTest();
        save.tmp = tmp; save.annotationProcessing = true; save.reset();
        try {
            Outcome outcome = RestartOracle.run(save, scenario(), scenario());
            assertEquals(Verdict.LIVE, outcome.verdict(), outcome.describe());
        } finally { save.close(); }
    }

    @Test void everyScenarioEditAppliesAsARestartWouldOrReportsTheRestart() throws Exception {
        check(runAll(false), "scenario-singles");
    }

    @Test void everyPairOfScenarioEditsAppliesAsARestartWouldOrReportsTheRestart() throws Exception {
        check(runAll(true), "scenario-pairs");
    }

    /**
     * Saves of three to five edits at once, drawn with fixed seeds so a failure reproduces. Only
     * silent differences fail here; the inventory of these is not kept.
     */
    /** Each edit saved and undone by the next save; then every ordered pair saved one after the other. */
    @Test void editsUndoneOrFollowedByAnotherSaveNeverDifferSilently() throws Exception {
        var edits = new ArrayList<>(edits().entrySet());
        List<String> diverged = new ArrayList<>();
        int runs = 0, index = 0;
        List<List<Map.Entry<String, Consumer<Scenario>>>> plan = new ArrayList<>();
        for (var e : edits) plan.add(Arrays.asList(e, null));
        for (var a : edits) for (var b : edits) plan.add(List.of(a, b));
        for (var pair : plan) {
            Scenario one = scenario(), two = scenario();
            try {
                pair.get(0).getValue().accept(one);
                if (pair.get(1) != null) { pair.get(0).getValue().accept(two); pair.get(1).getValue().accept(two); }
            } catch (RuntimeException conflicting) { continue; }
            var save = new XmlAliasDiagnosticsTest();
            save.tmp = Files.createDirectories(tmp.resolve("sequence" + index++));
            save.annotationProcessing = true;
            save.reset();
            try {
                Outcome outcome = RestartOracle.run(save, scenario(), List.of(one, two));
                runs++;
                if (outcome.verdict() == Verdict.DIVERGED)
                    diverged.add(pair.get(0).getKey() + ", then " + (pair.get(1) == null ? "undone" : pair.get(1).getKey()) + " -> " + outcome.describe());
            } finally { save.close(); }
        }
        System.out.println("[restart-oracle] scenario sequences: " + runs);
        assertTrue(diverged.isEmpty(), diverged.size() + " silent differences from a restart:\n" + String.join("\n\n", diverged));
    }

    @Test void randomGroupsOfEditsSavedTogetherNeverDifferSilently() throws Exception {
        var edits = new ArrayList<>(edits().entrySet());
        List<String> diverged = new ArrayList<>();
        int runs = 0;
        for (long seed = 1; seed <= 150; seed++) {
            Random random = new Random(seed);
            int size = 3 + random.nextInt(3);
            List<Map.Entry<String, Consumer<Scenario>>> group = new ArrayList<>(edits);
            Collections.shuffle(group, random);
            group = group.subList(0, size);
            Scenario after = scenario();
            try { for (var e : group) e.getValue().accept(after); }
            catch (RuntimeException conflicting) { continue; }
            var save = new XmlAliasDiagnosticsTest();
            save.tmp = Files.createDirectories(tmp.resolve("random" + seed));
            save.annotationProcessing = true;
            save.reset();
            try {
                Outcome outcome = RestartOracle.run(save, scenario(), after);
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
