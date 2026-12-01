/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.e2e;

import com.onurkat.reclazz.e2e.harness.WatchedApp;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The everyday constructor-injection edits on a live service that Lombok's
 * {@code @RequiredArgsConstructor} (or a hand-written assignment-only
 * constructor) produces: a dependency inserted in the middle of the field
 * list, a dependency removed, and a class whose final fields have
 * initializers. Only the owner is saved; its dependencies and its consumer are
 * already live. The expected values are what a restart gives.
 */
class SpringConstructorDependencyEditReloadTest {
    @TempDir Path tmp;

    private static String service(String name, String value) {
        return "package app; @org.springframework.stereotype.Service public class " + name
                + " implements Letter { public String read(){return \"" + value + "\";} }";
    }

    /** Lombok-style owner: fields in declaration order, one constructor assigning them in that order. */
    private static String owner(String fields, String parameters, String body, String describe) {
        return "package app;\n@org.springframework.stereotype.Service\npublic class Owner {\n" + fields
                + "\n    public Owner(" + parameters + ") {" + body + "}\n"
                + "    public String describe() { " + describe + " }\n}\n";
    }

    private static final String TWO_FIELDS = "    private final Alpha alpha;\n    private final Beta beta;";
    private static final String TWO_PARAMETERS = "Alpha alpha, Beta beta";
    private static final String TWO_STORES = "this.alpha = alpha; this.beta = beta;";
    private static final String CACHE = "    private final java.util.Map<String,String> cache = new java.util.concurrent.ConcurrentHashMap<>();\n";

    private static final String CALLER = """
            package app;
            @org.springframework.stereotype.Service
            public class Caller {
                final Owner owner;
                public Caller(Owner owner){this.owner=owner;}
                public String read(){return owner.describe();}
            }
            """;
    private static final String APP = """
            package app;
            import org.springframework.context.annotation.AnnotationConfigApplicationContext;
            import java.nio.file.*;
            public class App {
                public static void main(String[] args) throws Exception {
                    var context = new AnnotationConfigApplicationContext("app");
                    var original = context.getBean(Owner.class);
                    var held = context.getBean(Caller.class);
                    System.out.println("ORIGINAL="+held.read());
                    while(!Files.exists(Path.of(System.getProperty("probe")))) Thread.sleep(20);
                    while(true){
                        var current = context.getBean(Owner.class);
                        System.out.println("RESULT="+held.read()+":"+(original==current)+":"
                                +java.util.Arrays.asList(context.getBeanFactory().getDependentBeans("beta")).contains("owner")+":"
                                +(held.owner==current)+":"
                                +java.util.Arrays.asList(context.getBeanFactory().getDependentBeans("gamma")).contains("owner"));
                        Thread.sleep(200);
                    }
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"insert", "insertWithoutNames", "remove", "cache", "sameTypeNamed", "sameTypeWithoutNames", "logic",
            "nameTieBreak", "insertThenRemove", "removeThenRestore", "removeToAutowiredField", "removeKeepsInjectedEdge"})
    void ownerOnlyConstructorEditMatchesRestart(String scenario) throws Exception {
        Path probe = tmp.resolve("check");
        boolean cache = scenario.equals("cache");
        boolean names = !scenario.endsWith("WithoutNames");
        String autowiredBeta = "    @org.springframework.beans.factory.annotation.Autowired private Beta beta;";
        // Gamma arrives through the constructor (a Letter, chosen by name), Beta through a field; Beta is a Letter too.
        boolean injectedEdge = scenario.equals("removeKeepsInjectedEdge");
        String baseline = injectedEdge
                ? owner("    private final Alpha alpha;\n    private final Letter gamma;\n" + autowiredBeta, "Alpha alpha, Letter gamma",
                        "this.alpha = alpha; this.gamma = gamma;", "return alpha.read()+gamma.read()+beta.read();")
                : owner((cache ? CACHE : "") + TWO_FIELDS, TWO_PARAMETERS, TWO_STORES,
                        (cache ? "cache.put(\"seen\",\"x\"); " : "") + "return alpha.read()+beta.read();");
        var builder = WatchedApp.in(tmp).classpath(WatchedApp.springClasspath()).jvmArgs("-Dprobe=" + probe)
                .with("App", APP).with("Caller", CALLER).with("Owner", baseline)
                .with("Letter", "package app; public interface Letter { String read(); }")
                .with("Alpha", service("Alpha", "a")).with("Beta", service("Beta", "b")).with("Gamma", service("Gamma", "g"));
        if (names) builder.javacOptions("-parameters");
        try (var app = builder.start()) {
            app.awaitOrFail(injectedEdge ? "ORIGINAL=agb" : "ORIGINAL=ab", "baseline injection missing");
            app.awaitWatcherReady();
            String inserted = "    private final Alpha alpha;\n    private final Gamma gamma;\n    private final Beta beta;";
            String edited = switch (scenario) {
                // Beta and Gamma are both Letters: Spring picks the bean named like the parameter.
                case "nameTieBreak" -> owner("    private final Alpha alpha;\n    private final Letter gamma;\n    private final Beta beta;",
                        "Alpha alpha, Letter gamma, Beta beta", "this.alpha = alpha; this.gamma = gamma; this.beta = beta;",
                        "return alpha.read()+gamma.read()+beta.read();");
                case "insert", "insertWithoutNames", "insertThenRemove" -> owner(inserted, "Alpha alpha, Gamma gamma, Beta beta",
                        "this.alpha = alpha; this.gamma = gamma; this.beta = beta;", "return alpha.read()+gamma.read()+beta.read();");
                case "remove", "removeThenRestore" -> owner("    private final Alpha alpha;", "Alpha alpha", "this.alpha = alpha;", "return alpha.read();");
                // An existing initialized field stays, a new initialized field arrives with the new dependency.
                case "cache" -> owner(CACHE + "    private final java.util.List<String> log = new java.util.ArrayList<>();\n" + inserted,
                        "Alpha alpha, Gamma gamma, Beta beta", "this.alpha = alpha; this.gamma = gamma; this.beta = beta;",
                        "return \"c\"+cache.size()+\"l\"+log.size()+\":\"+alpha.read()+gamma.read()+beta.read();");
                case "sameTypeNamed", "sameTypeWithoutNames" -> owner("    private final Alpha first;\n" + TWO_FIELDS,
                        "Alpha first, Alpha alpha, Beta beta", "this.first = first; this.alpha = alpha; this.beta = beta;",
                        "return first.read()+alpha.read()+beta.read();");
                // Beta moves from the constructor to field injection: the physical constructor would leave it null.
                case "removeToAutowiredField" -> owner("    private final Alpha alpha;\n" + autowiredBeta, "Alpha alpha",
                        "this.alpha = alpha;", "return alpha.read()+beta.read();");
                case "removeKeepsInjectedEdge" -> owner("    private final Alpha alpha;\n" + autowiredBeta, "Alpha alpha",
                        "this.alpha = alpha;", "return alpha.read()+beta.read();");
                case "logic" -> owner(inserted, "Alpha alpha, Gamma gamma, Beta beta",
                        "this.alpha = alpha; if (gamma.read().isEmpty()) throw new IllegalStateException(); this.gamma = gamma; this.beta = beta;",
                        "return alpha.read()+gamma.read()+beta.read();");
                default -> throw new IllegalArgumentException(scenario);
            };
            app.rewrite("Owner", edited);
            String refusal = switch (scenario) {
                case "sameTypeWithoutNames" -> "parameter names are unavailable";
                case "logic" -> "constructor body contains logic";
                case "removeToAutowiredField" -> "removed constructor dependency beta is still a field; restart to apply";
                default -> null;
            };
            if (refusal != null) {
                app.awaitOrFail("constructor dependency change on app.Owner requires restart", "missing named refusal");
                assertTrue(app.output().stream().anyMatch(line -> line.contains("constructor dependency change on app.Owner requires restart")
                        && line.contains(refusal)), "refusal does not name its reason: " + app.tail());
            } else {
                app.awaitOrFail("Structural reload: app.Owner", "owner class was not reloaded");
            }
            Files.createFile(probe);
            String expected = switch (scenario) {
                case "insert", "insertWithoutNames", "nameTieBreak", "insertThenRemove" -> "RESULT=agb:false:true:true:true";
                case "remove", "removeThenRestore" -> "RESULT=a:false:false:true:false";
                // Only the removed gamma edge goes; the field-injected beta edge stays, as after a restart.
                case "removeKeepsInjectedEdge" -> "RESULT=ab:false:true:true:false";
                case "cache" -> "RESULT=c0l0:agb:false:true:true:true";
                case "sameTypeNamed" -> "RESULT=aab:false:true:true:false";
                default -> "RESULT=ab:true:true:true:false";
            };
            app.awaitOrFail(expected, "consumer, owner identity, dependency edges or field state differ from a restart");
            if (scenario.equals("insertThenRemove") || scenario.equals("removeThenRestore")) {
                // A second save on the already re-created owner goes back to the original constructor.
                app.rewrite("Owner", baseline);
                app.awaitOrFail("RESULT=ab:false:true:true:false", "second save on the re-created owner differs from a restart");
            }
        }
    }
}
