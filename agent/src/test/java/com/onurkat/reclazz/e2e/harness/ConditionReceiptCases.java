/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e.harness;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

public abstract class ConditionReceiptCases {
    @TempDir Path tmp;
    private static final String ON = "@ConditionalOnProperty(name=\"study.flag\", havingValue=\"on\")";
    private static final String OFF = "@ConditionalOnProperty(name=\"study.flag\", havingValue=\"off\")";
    private static final String PROGRAM = """
            package app;
            import java.nio.file.*;
            import org.springframework.context.annotation.AnnotationConfigApplicationContext;
            public class App {
                public static void main(String[] args) throws Exception {
                    var ctx = new AnnotationConfigApplicationContext();
                    ctx.register(Config.class, Ordinary.class);
                    ctx.refresh();
                    Object old = ctx.containsBean("item") ? ctx.getBean("item") : null;
                    var registry=ctx.getDefaultListableBeanFactory();
                    Object definition=old==null?null:registry.getBeanDefinition("item");
                    Object unrelated=ctx.getBean(Ordinary.class);
                    System.out.println("READY="+(old!=null));
                    while(!Files.exists(Path.of(System.getProperty("probe.dir"),"inspect"))) Thread.sleep(15);
                    Object now = ctx.containsBean("item") ? ctx.getBean("item") : null;
                    Object currentDefinition=now==null?null:registry.getBeanDefinition("item");
                    System.out.println("OBS="+(now!=null)+"/"+(definition==currentDefinition)+"/"+(unrelated==ctx.getBean(Ordinary.class)));
                    System.out.println("SAME_PRODUCT="+(old==now));
                    if(Boolean.getBoolean("probe.agent")){
                        var ledger=Class.forName("com.onurkat.reclazz.ui.RestartLedger");
                        System.out.println("LEDGER="+ledger.getMethod("digest").invoke(null));
                    }
                }
            }
            """;
    private static final String COMPOSED = """
            package app;
            import java.lang.annotation.*;
            import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
            @Retention(RetentionPolicy.RUNTIME)
            @ConditionalOnProperty(name="study.flag",havingValue="on")
            public @interface Switch {
                @interface Criterion { String value(); }
                Criterion rule();
            }
            """;
    private String source(boolean owner, String annotation, int marker) {
        return "package app; import org.springframework.context.annotation.*; "+
                "import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty; "+
                "@Configuration(proxyBeanMethods=false) "+(owner?annotation:"")+" public class Config { "+
                "@Bean "+(owner?"":annotation)+" public Object item(){return new Object();} "+
                "public int marker(){return "+marker+";} }";
    }
    private WatchedApp.Builder fixture(Path dir, String source, boolean attached) {
        var b=WatchedApp.in(dir).classpath(WatchedApp.springClasspath()).agentArgs("startupDelaySec=1,debounceMs=100")
                .jvmArgs("-Dprobe.dir="+dir,"-Dprobe.agent="+attached,"-Dstudy.flag=on")
                .with("Ordinary","package app; public class Ordinary {}").with("Switch",COMPOSED).with("Config",source).with("App",PROGRAM);
        return attached?b:b.withoutAgent();
    }
    private void check(boolean owner,String before,String after,boolean old,boolean fresh,boolean note) throws Exception {
        String revised=source(owner,after,before.equals(after)?2:1);
        Path clean=Files.createDirectory(tmp.resolve("fresh"));
        try(var app=fixture(clean,revised,false).start()) {
            app.awaitOrFail("READY="+fresh,"fresh decision");
            Files.createFile(clean.resolve("inspect"));
            app.awaitOrFail("OBS="+fresh+"/true/true","fresh graph");
        }
        Path live=Files.createDirectory(tmp.resolve("live"));
        try(var app=fixture(live,source(owner,before,1),true).start()) {
            app.awaitOrFail("READY="+old,"initial decision");
            app.awaitWatcherReady();
            int mark=app.output().size();
            app.rewrite("Config",revised);
            app.awaitOrFail("Reloaded app.Config","save receipt");
            if (before.equals(after)) {
                int secondSave = app.output().size();
                app.rewrite("Config", source(owner, after, 3));
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
                while (app.output().stream().skip(secondSave).noneMatch(line -> line.contains("Reloaded app.Config"))) {
                    if (System.nanoTime() >= deadline) fail("Second save receipt missing. " + app.tail());
                    Thread.sleep(50);
                }
            }
            Files.createFile(live.resolve("inspect"));
            app.awaitOrFail("LEDGER=","ledger inspection");
            assertEquals("OBS="+old+"/true/true",app.latest("OBS="),app.tail());
            String changed = before.startsWith("@Switch") ? "@Switch" : "@ConditionalOnProperty";
            String reason=changed+" changed on app.Config"+(owner?"":"#item")+": restart to apply";
            if (!note) {
                assertFalse(app.latest("LEDGER=").contains(" changed on app.Config"), app.tail());
                assertFalse(app.output().stream().skip(mark).anyMatch(l -> l.contains(" changed on app.Config")), app.tail());
            }
            assertEquals(note,app.latest("LEDGER=").contains(reason), app.tail());
            assertEquals(note,app.output().stream().skip(mark).filter(l->!l.contains("LEDGER=")).anyMatch(l->l.contains(reason)),app.tail());
        }
    }
    @Test protected void nestedComposedValueChange() throws Exception {
        check(false,"@Switch(rule=@Switch.Criterion(\"old\"))","@Switch(rule=@Switch.Criterion(\"new\"))",true,true,true);
    }
    @Test protected void unrelatedAnnotationChange() throws Exception {check(false,"@Deprecated "+ON,ON,true,true,false);}
    @Test protected void classDisabledToEnabled() throws Exception {check(true,OFF,ON,false,true,true);}
    @Test protected void classEnabledToDisabled() throws Exception {check(true,ON,OFF,true,false,true);}
    @Test protected void methodDisabledToEnabled() throws Exception {check(false,OFF,"",false,true,true);}
    @Test protected void methodEnabledToDisabled() throws Exception {check(false,"",OFF,true,false,true);}
    @Test protected void unchangedConditionAndBodyEdit() throws Exception {check(false,ON,ON,true,true,false);}
}
