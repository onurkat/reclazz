/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e;

import com.onurkat.reclazz.e2e.harness.WatchedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class OriginalBeanFactoryRemovalTest {
    @TempDir Path tmp;

    private static final String PART = "@Bean({\"part\",\"partAlias\"}) public Part product(){return new Part();}";
    private static final String CHILD = "@Bean public Child child(Part part){return new Child(part);}";
    private static final String HOLDER = "@Bean public Holder holder(Child child){return new Holder(child);}";
    private static final String DIRECT = "@Bean public Holder holder(Part part){return new Holder(part);}";
    private static final String OVERLOAD = "@Bean(\"part\") public Part product(String other){return new Part();}";
    private static final String APP = """
            package app;
            import java.nio.file.*;
            import org.springframework.context.annotation.*;
            public class App {
                public static void main(String... args) throws Exception {
                    var ctx=new AnnotationConfigApplicationContext(Config.class);
                    var base=ctx.getBean(Base.Product.class);
                    Object held=ctx.containsBean("holder") ? ctx.getBean("holder") : null;
                    System.out.println("READY");
                    for(int i=0;;i++){
                        while(!Files.exists(Path.of(System.getProperty("probe"),"read"+i))){
                            if(Files.deleteIfExists(Path.of(System.getProperty("probe"),"derived")))
                                System.out.println("DERIVED="+ctx.getBean("derived"));
                            Thread.sleep(20);
                        }
                        var factory=ctx.getBeanFactory();
                        String parts;
                        try{parts=ctx.getBeansOfType(Part.class).keySet().toString();}
                        catch(Exception e){parts="lookup-error";}
                        System.out.println("STATE"+i+"="+parts
                            +"/alias="+ctx.containsBean("partAlias")+"/child="+ctx.containsBean("child")
                            +"/closed="+Part.closed+","+Child.closed+","+Base.Product.closed
                            +"/base="+(base==ctx.getBean(Base.Product.class))
                            +"/held="+(held==null || held==factory.getSingleton("holder"))
                            +"/other="+ctx.getBean("other"));
                    }
                }
            }
            """;
    private static String config(String methods,String other){
        return "package app; import org.springframework.context.annotation.*; @Configuration(proxyBeanMethods=false) public class Config extends Base {"
                +"@Bean public String other(){return \""+other+"\";}"+methods+"}";
    }
    private WatchedApp.Builder app(Path path,String methods,String other){
        return WatchedApp.in(path).classpath(WatchedApp.springClasspath()).jvmArgs("-Dprobe="+path)
                .agentArgs("startupDelaySec=1,debounceMs=100")
                .with("Base","package app; public class Base { public static class Product implements AutoCloseable { static int closed; public void close(){closed++;} } @org.springframework.context.annotation.Bean public Product inherited(){return new Product();} }")
                .with("Part","package app; public class Part implements AutoCloseable { static int closed; public void close(){closed++;} }")
                .with("Child","package app; public class Child implements AutoCloseable {static int closed; final Part part; public Child(Part p){part=p;} public void close(){closed++;} }")
                .with("Holder","package app; public record Holder(Object product){}")
                .with("Config",config(methods,other)).with("App",APP);
    }
    private String read(WatchedApp app,Path dir,int n)throws Exception{
        Files.createFile(dir.resolve("read"+n));
        app.awaitOrFail("STATE"+n+"=","missing registry observation");
        return app.latest("STATE"+n+"=").split("=",2)[1];
    }
    private long receipts(WatchedApp app){
        return app.output().stream().filter(s->s.contains("Reloaded app.Config") || s.contains("Structural reload: app.Config")).count();
    }
    private void save(WatchedApp app,String methods,String other)throws Exception{
        long before=receipts(app);
        app.rewrite("Config",config(methods,other));
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
        while(receipts(app)==before && System.nanoTime()<end)Thread.sleep(25);
        assertTrue(receipts(app)>before,app::tail);
    }
    @Test void retiresTheOriginalDefinitionAndAliasAndRestoresThem()throws Exception{
        var d=tmp.resolve("live");
        try(var live=app(d,PART,"old").start()){
            live.awaitWatcherReady();live.awaitOrFail("READY","startup");
            assertTrue(read(live,d,0).startsWith("[part]/alias=true"));
            save(live,"","new");
            assertEquals("[]/alias=false/child=false/closed=1,0,0/base=true/held=true/other=new",read(live,d,1));
            save(live,PART,"new");
            assertEquals("[part]/alias=true/child=false/closed=1,0,0/base=true/held=true/other=new",read(live,d,2));
        }
        var freshDir=tmp.resolve("fresh");
        try(var fresh=app(freshDir,"","new").withoutAgent().start()){
            fresh.awaitOrFail("READY","fresh startup");
            assertEquals("[]/alias=false/child=false/closed=0,0,0/base=true/held=true/other=new",read(fresh,freshDir,0));
        }
    }
    @Test void mixedRemovalStillRebuildsAProductThatReadsAChangedHelper() throws Exception {
        String before = "private String value(){return \"old\";} @Bean public String derived(){return value();}";
        String after = before.replace("\"old\"", "\"new\"");
        try (var live = app(tmp, PART + before, "old").start()) {
            live.awaitWatcherReady();
            live.awaitOrFail("READY", "startup");
            save(live, after, "old");
            Files.createFile(tmp.resolve("derived"));
            assertEquals("DERIVED=new", waitForDerived(live));
            assertTrue(read(live,tmp,0).startsWith("[]/alias=false/"));
        }
    }

    private String waitForDerived(WatchedApp live) throws Exception {
        live.awaitOrFail("DERIVED=", "derived factory lookup");
        return live.latest("DERIVED=");
    }

    @Test void retiresAnUninstantiatedLazyPrototype() throws Exception {
        String lazy = "@Lazy @Scope(\"prototype\") " + PART;
        try (var live = app(tmp, lazy, "old").start()) {
            live.awaitWatcherReady();
            live.awaitOrFail("READY", "startup");
            save(live, "", "old");
            assertEquals("[]/alias=false/child=false/closed=0,0,0/base=true/held=true/other=old", read(live,tmp,0));
        }
    }

    @Test void retiresBothMembersOfAnUnreferencedChain()throws Exception{
        var d=tmp.resolve("chain");
        try(var live=app(d,PART+CHILD,"old").start()){
            live.awaitWatcherReady();live.awaitOrFail("READY","startup");
            save(live,"","old");
            assertEquals("[]/alias=false/child=false/closed=1,1,0/base=true/held=true/other=old",read(live,d,0));
        }
    }
    @Test void preservesAProductWithALiveDependent()throws Exception{
        refused(PART+DIRECT,DIRECT,"holder",false);
    }
    @Test void preservesBothProductsWhenASurvivingSingletonNeedsTheChain()throws Exception{
        refused(PART+CHILD+HOLDER,HOLDER,"holder",true);
    }
    @Test void refusesDeletionWhenAnOverloadStillClaimsTheName()throws Exception{
        refused(PART+OVERLOAD,OVERLOAD,"product",false);
    }
    private void refused(String before,String after,String reason,boolean child)throws Exception{
        try(var live=app(tmp,before,"old").start()){
            live.awaitWatcherReady();live.awaitOrFail("READY","startup");
            save(live,after,"old");
            assertTrue(live.output().stream().anyMatch(s->s.toLowerCase().contains("restart") && s.contains(reason)),live::tail);
            assertEquals("[part]/alias=true/child="+child+"/closed=0,0,0/base=true/held=true/other=old",read(live,tmp,0));
        }
    }
}
