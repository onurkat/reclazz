/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e.harness;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

public abstract class ConditionalFactoryCases {
    @TempDir Path tmp;

    private static final String APP = """
        package app;
        import java.nio.file.*;
        import org.springframework.context.annotation.*;
        public class App {
            public static void main(String[] args) throws Exception {
                var dir=Path.of(System.getProperty("probe.dir"));
                var c=new AnnotationConfigApplicationContext();
                c.getEnvironment().setActiveProfiles("on");
                Object original=new Object();
                c.getBeanFactory().registerSingleton("existing",original);
                c.scan("app"); c.refresh();
                System.out.println("READY");
                while(!Files.exists(dir.resolve("read")))Thread.sleep(30);
                Object item=c.containsBean("item")?c.getBean("item"):null;
                if(c.containsBean("added")) {
                    System.out.println("CONFIG_CLASS="+c.getBean("added").getClass().getName()+" DEFINITION="+
                            c.getBeanFactory().getBeanDefinition("added").getBeanClassName());
                    if(c.containsBean("holder")) System.out.println("ITEMS="+((Object[])c.getBean("holder")).length);
                    if(c.containsBean("holder")) System.out.println("PRODUCT_CLASS="+item.getClass().getName()+
                            " HOLDER_VALUE="+((Object[])c.getBean("holder"))[0].getClass().getName());
                }
                System.out.println("TAG="+item);
                System.out.println("VALUES="+c.containsBean("added")+"/"+(item!=null)+"/"+
                    (item!=null && c.containsBean("alternate") && c.getBean("alternate")==item)+"/"+
                    (item!=null && c.containsBean("holder") && ((Object[])c.getBean("holder"))[0]==item)+"/"+
                    c.containsBean("off")+"/"+c.containsBean("offAlias")+"/"+(original==c.getBean("existing"))+
                    "/"+c.containsBean("sibling"));
            }
        }
        """;

    private static String config(String annotations, String methods) {
        return "package app; import org.springframework.context.annotation.*; import org.springframework.boot.autoconfigure.condition.*; "+
               annotations+" public class Added {"+methods+"}";
    }

    private static final String FACTORIES = """
        @Bean({"item","alternate"}) public Object item(){ return new StringBuilder("value"); }
        @Bean({"off","offAlias"}) @Profile("off") public String off(){ return "unused"; }
        """;

    private String read(WatchedApp app, Path dir) throws Exception {
        Files.createFile(dir.resolve("read"));
        app.awaitOrFail("VALUES=", "missing registry observation");
        return app.latest("VALUES=");
    }

    private WatchedApp.Builder fixture(Path dir) {
        return WatchedApp.in(dir).classpath(WatchedApp.springClasspath()).with("App",APP)
            .jvmArgs("-Dprobe.dir="+dir,"-Dprobe.enabled=true")
            .agentArgs("startupDelaySec=1,debounceMs=100");
    }

    private void compare(String source, String expected, String receipt) throws Exception {
        Path freshDir=Files.createDirectory(tmp.resolve("fresh")), liveDir=Files.createDirectory(tmp.resolve("live"));
        try(var fresh=fixture(freshDir).with("Added",source).withoutAgent().start()) {
            fresh.awaitOrFail("READY","fresh boot");
            assertEquals(expected, read(fresh,freshDir));
        }
        try(var live=fixture(liveDir).start()) {
            live.awaitOrFail("READY","warm context");live.awaitWatcherReady();
            live.rewrite("Added",source);
            live.awaitOrFail(receipt,"registration decision");
            assertEquals(expected,read(live,liveDir),live.tail());
        }
    }

    private void plainStartup(String annotation, boolean sameInstance) throws Exception {
        String source=config(annotation,"@Bean public Object item(){return new Object();} "+
                "@Bean public Object[] holder(){return new Object[]{item()};}");
        String expected="VALUES=true/true/false/"+sameInstance+"/false/false/true/false";
        for (String mode : new String[]{"fresh","attached"}) {
            Path dir=Files.createDirectory(tmp.resolve(mode));
            var builder=fixture(dir).with("Added",source);
            if (mode.equals("fresh")) builder.withoutAgent();
            try (var app=builder.start()) {
                app.awaitOrFail("READY","startup control "+mode);
                assertEquals(expected,read(app,dir),app.tail());
            }
        }
    }

    @Test protected void unconditionalFullStartupUsesSingleton() throws Exception {
        plainStartup("@Configuration",true);
    }

    @Test protected void unconditionalLiteStartupKeepsDirectCalls() throws Exception {
        plainStartup("@Configuration(proxyBeanMethods=false)",false);
    }

    @Test protected void startupConfigurationKeepsOneProduct() throws Exception {
        String source=config("@Configuration @ConditionalOnProperty(name=\"probe.enabled\", havingValue=\"true\")",
                FACTORIES+"@Bean public Object[] holder(){return new Object[]{item()};}");
        try(var app=fixture(tmp).with("Added",source).start()) {
            app.awaitOrFail("READY","startup with the agent");
            assertEquals("VALUES=true/true/true/true/false/false/true/false",read(app,tmp),app.tail());
        }
    }

    @Test protected void enabledRegistersFactoryAndAlias() throws Exception {
        compare(config("@Configuration @ConditionalOnProperty(name=\"probe.enabled\", havingValue=\"true\")", FACTORIES+
                "@Bean public Object[] holder(){return new Object[]{item()};}"),
                "VALUES=true/true/true/true/false/false/true/false","New bean registered: 'added'");
    }

    @Test protected void liteExpressionRegistersInjectedProduct() throws Exception {
        compare(config("@Configuration(proxyBeanMethods=false) @ConditionalOnExpression(\"\u0024{probe.enabled:false}\")",FACTORIES+
                "@Bean public Object[] holder(@org.springframework.beans.factory.annotation.Qualifier(\"item\") Object product){return new Object[]{product};}"),
                "VALUES=true/true/true/true/false/false/true/false","New bean registered: 'added'");
    }

    @Test protected void inactiveClassLeavesProductsAbsent() throws Exception {
        compare(config("@Configuration @Profile(\"off\")",FACTORIES),
                "VALUES=false/false/false/false/false/false/true/false","conditions did not match");
    }

    @Test protected void secondFactoryAndAliasShareOneSingleton() throws Exception {
        String methods=FACTORIES+"@Bean public Object[] holder(){return new Object[]{other()};} "+
                "@Bean public Object other(){return item();}";
        compare(config("@Configuration @Profile(\"on\")",methods),
                "VALUES=true/true/true/true/false/false/true/false","New bean registered: 'added'");
    }

    @Test protected void editedLazyFactoryUsesNewBodyAndOneSingleton() throws Exception {
        editedLazyFactory(false);
    }

    @Test protected void editedFactoryCallerInCompanionUsesSameSingleton() throws Exception {
        editedLazyFactory(true);
    }

    private void editedLazyFactory(boolean structural) throws Exception {
        String prefix="@Bean @Lazy public StringBuilder item(){return new StringBuilder(";
        String suffix=");} @Bean @Lazy public Object[] holder(){return new Object[]{item()};}";
        String before=config("@Configuration",prefix+"\"old\""+suffix);
        String after=config("@Configuration",prefix+"\"new\""+suffix);
        if (structural) {
            after=after.replace("new Object[]{item()}", "new Object[]{item(),marker()}")
                    .replace("public class Added {","public class Added { public int marker(){return 2;}");
        }
        for (String mode : new String[]{"fresh","attached"}) {
            Path dir=Files.createDirectory(tmp.resolve(mode));
            var builder=fixture(dir).with("Added",mode.equals("fresh")?after:before);
            if(mode.equals("fresh")) builder.withoutAgent();
            try(var app=builder.start()) {
                app.awaitOrFail("READY","startup control");
                if(mode.equals("attached")) {
                    app.awaitWatcherReady();
                    app.rewrite("Added",after);
                    app.awaitOrFail(structural ? "Structural reload: app.Added" : "Reloaded app.Added",
                            "edited factory body");
                }
                assertEquals("VALUES=true/true/false/true/false/false/true/false",read(app,dir),app.tail());
                assertEquals("TAG=new",app.latest("TAG="),app.tail());
                assertEquals("ITEMS="+(structural?2:1),app.latest("ITEMS="),app.tail());
            }
        }
    }

    @Test protected void ordinarySubclassSelfCallUsesOverrideOnce() throws Exception {
        try(var app=WatchedApp.in(tmp)
                .with("Base","package app; public class Base { int steps; protected int value(){return ++steps;} public int self(){return value();} }")
                .with("Child","package app; public class Child extends Base { @Override protected int value(){return 10+super.value();} }")
                .with("App","package app; public class App { public static void main(String[] a){ Base b=new Child(); System.out.println(\"PLAIN=\"+b.self()+\"/\"+b.steps+\"/\"+new Base().self()); } }")
                .start()) {
            app.awaitOrFail("PLAIN=", "ordinary virtual invocation");
            assertEquals("PLAIN=11/1/1",app.latest("PLAIN="),app.tail());
        }
    }

    private void refused(String annotations,String methods,String expectedReason) throws Exception {
        try(var app=fixture(tmp).start()) {
            app.awaitOrFail("READY","warm context");app.awaitWatcherReady();
            app.rewrite("Added",config(annotations,methods));
            // Both the old success and the new refusal are terminal and allow inspection.
            for(int i=0;i<200 && app.output().stream().noneMatch(s->s.contains("New bean registered: 'added'")||
                    s.contains("app.Added") && s.contains("restart required"));i++) Thread.sleep(50);
            assertEquals("VALUES=false/false/false/false/false/false/true/false",read(app,tmp),app.tail());
            assertTrue(app.output().stream().anyMatch(s->s.contains(expectedReason)&&s.contains("restart required")),app.tail());
            assertFalse(app.output().stream().anyMatch(s->s.contains("New bean registered: 'added'")),app.tail());
        }
    }

    @Test protected void unsupportedConfigurationLeavesRegistryUntouched() throws Exception {
        refused("@Configuration @Profile(\"on\") @Import(java.util.ArrayList.class)",FACTORIES,"@Import");
    }

    @Test protected void refusesInfrastructureBeforePublishingSibling() throws Exception {
        refused("@Configuration @Profile(\"on\")",FACTORIES+"@Bean static org.springframework.beans.factory.config.BeanFactoryPostProcessor infra(){return factory->{};}","infra");
    }

    @Test protected void refusesNestedConfiguration() throws Exception {
        refused("@Configuration @Profile(\"on\")",FACTORIES+"@Configuration public static class Inner {}","nested");
    }

    @Test protected void refusesScopedProxy() throws Exception {
        refused("@Configuration @Profile(\"on\")",FACTORIES+"@Bean @Scope(value=\"prototype\",proxyMode=ScopedProxyMode.TARGET_CLASS) String sibling(){return \"x\";}","scope");
    }

    @Test protected void collisionPreservesOriginalSingleton() throws Exception {
        refused("@Configuration @Profile(\"on\")", FACTORIES+"@Bean({\"sibling\",\"existing\"}) String collision(){return \"x\";}","existing");
    }

    @Test protected void failedEagerProductRollsBack() throws Exception {
        refused("@Configuration @Profile(\"on\")", FACTORIES+"@Bean String sibling(){throw new IllegalStateException(\"fixture creation failed\");}","fixture creation failed");
    }
}
