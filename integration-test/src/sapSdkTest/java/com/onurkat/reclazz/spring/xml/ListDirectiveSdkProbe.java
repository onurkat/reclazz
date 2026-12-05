/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.platform.*;
import de.hybris.platform.converters.Populator;
import de.hybris.platform.converters.impl.*;
import de.hybris.platform.spring.config.*;
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.FileSystemResource;
import java.nio.file.*;
import java.util.*;

public class ListDirectiveSdkProbe {
    public static class Mark implements Populator<Object,StringBuilder> {
        private String value;
        public void setValue(String value) { this.value=value; }
        public void populate(Object source,StringBuilder target) { target.append(value); }
    }
    public static class Upper implements Populator<Object,StringBuilder> {
        private String value;
        public void setValue(String value) { this.value=value; }
        public void populate(Object source,StringBuilder target) { target.append(value.toUpperCase()); }
    }
    /** Builds state from its list when it starts, so keeping it would differ from a restart. */
    public static class IndexingConverter extends AbstractPopulatingConverter<Object,StringBuilder> {
        int size;
        @Override public void afterPropertiesSet() throws Exception { super.afterPropertiesSet(); size = getPopulators().size(); }
    }
    public static class CustomModify extends ModifyPopulatorList<Object,StringBuilder> { }
    public static class CustomMerge extends ListMergeDirective { }
    static int assertions;
    static final String HEAD="<beans xmlns='http://www.springframework.org/schema/beans'>";
    static String mark(String id) { return "<bean id='"+id+"' class='"+Mark.class.getName()+"'><property name='value' value='"+id+"'/></bean>"; }
    static String converter(String id) { return "<bean id='"+id+"' class='"+AbstractPopulatingConverter.class.getName()+"'><property name='targetClass' value='java.lang.StringBuilder'/><property name='populators'><list><ref bean='A'/></list></property></bean>"; }
    static String xml(boolean merge,String add,String variant) {
        String type=(merge?ListMergeDirective.class:ModifyPopulatorList.class).getName();
        if(variant.equals("subclass")) type=(merge?CustomMerge.class:CustomModify.class).getName();
        String attribute=variant.equals("inherited") ? "parent='template'" : "class='"+type+"'";
        String directive="<bean id='directive' "+attribute+(variant.equals("lazy")?" lazy-init='true'":"")
                +(merge?" depends-on='converter'":"")+">";
        directive += merge ? "<property name='listPropertyDescriptor' value='populators'/><property name='beforeBeanNames'><list><value>A</value></list></property>"
                : "<property name='list' ref='converter'/>";
        return HEAD+mark("plain")+directive+"<property name='add' ref='"+add+"'/></bean></beans>";
    }
    static void require(boolean condition,String message) { assertions++; if(!condition)throw new AssertionError(message); }
    static void equal(String expected,Object value) { assertions++; if(!expected.equals(value.toString())) throw new AssertionError("Expected "+expected+", got "+value); }
    static String output(GenericApplicationContext c) { return ((AbstractPopulatingConverter)c.getBean("converter")).convert(new Object()).toString(); }

    public static void main(String[] args) throws Exception {
        Path dir=Path.of(args[0]); Files.createDirectories(dir);
        for(boolean merge:List.of(false,true)) for(String variant:List.of("normal","inherited","subclass","lazy","shared")) {
            Path file=dir.resolve(merge?"merge.xml":"modify.xml"); Files.writeString(file,xml(merge,"B",variant));
            String template="<bean id='template' abstract='true' class='"+(merge?ListMergeDirective.class:ModifyPopulatorList.class).getName()+"'/>";
            String shared=variant.equals("shared") ? (merge
                    ? "<bean id='shared' class='"+ListMergeDirective.class.getName()+"' depends-on='converter'><property name='listPropertyDescriptor' value='populators'/><property name='add' ref='C'/></bean>"
                    : "<bean id='shared' class='"+ModifyPopulatorList.class.getName()+"'><property name='list' ref='converter'/><property name='add' ref='C'/></bean>") : "";
            Path base=dir.resolve("base.xml");Files.writeString(base,HEAD+mark("A")+mark("B")+mark("C")+mark("D")+converter("converter")+converter("unrelated")+template+shared+"</beans>");
            try(var ctx=new GenericApplicationContext()) {
                var reader=new XmlBeanDefinitionReader(ctx);reader.setValidating(false);reader.loadBeanDefinitions(new FileSystemResource(base));var resource=new FileSystemResource(file);reader.loadBeanDefinitions(resource);SpringXmlResources.record(reader,resource);
                var modify=new ModifyPopulatorListBeanPostProcessor();modify.setBeanFactory(ctx.getBeanFactory());
                // Older SDKs initialize the strategy through this public @PostConstruct callback;
                // newer SDKs initialize it lazily. These processors are installed manually here.
                try { modify.getClass().getMethod("initialize").invoke(modify); }
                catch (NoSuchMethodException absentOnNewerSdk) { }
                var merger=new ListMergeDirectiveBeanPostProcessor();merger.setBeanFactory(ctx.getBeanFactory());
                if ((Object)merger instanceof org.springframework.beans.factory.InitializingBean callback)
                    callback.afterPropertiesSet();
                ctx.getBeanFactory().addBeanPostProcessor(merge?merger:modify);
                ctx.refresh();ApplicationContextHolder.register(ctx);
                PlatformContext platform=(PlatformContext)java.lang.reflect.Proxy.newProxyInstance(ListDirectiveSdkProbe.class.getClassLoader(),new Class<?>[]{PlatformContext.class},(p,m,a)->switch(m.getName()){case "getApplicationContext"->ctx;case "getPlatformId"->PlatformContext.Platform.GENERIC;default->null;});
                var reloader=new SpringXmlReloader(platform);
                String original=variant.equals("shared") ? (merge?"BAC":"ACB") : (merge?"BA":variant.equals("lazy")?"A":"AB");
                equal(original,output(ctx));
                com.onurkat.reclazz.ui.RestartLedger.clear();
                reloader.reloadLoaded(file);
                require(com.onurkat.reclazz.ui.RestartLedger.digest().equals(List.of("Nothing from this session needs a restart.")), "unchanged directive must stay quiet");
                Object directive=ctx.getBeanFactory().getSingleton("directive");
                require((directive==null)==variant.equals("lazy"), "lazy directive initialization changed");
                Object definition=((org.springframework.beans.factory.support.AbstractBeanDefinition)ctx.getBeanFactory().getBeanDefinition("directive")).cloneBeanDefinition();
                // Without the startup capture the agent installs, a shared list cannot be verified and keeps
                // the restart here; R40SharedDirectivesProbe (shared-replay) covers it with the capture.
                if(!merge && (variant.equals("normal") || variant.equals("inherited"))) {
                    // An exact eager ModifyPopulatorList, written with its class or with a class-only
                    // template as parent (how projects write it): add/remove edits apply to the live list.
                    boolean sharedList=variant.equals("shared");
                    for(int round=0;round<2;round++) {
                        com.onurkat.reclazz.ui.RestartLedger.clear();
                        Files.writeString(file,xml(false,"C",variant));reloader.reloadLoaded(file);
                        require(com.onurkat.reclazz.ui.RestartLedger.digest().equals(List.of("Nothing from this session needs a restart.")), "applied directive edit must not ask for a restart");
                        require(ctx.getBeanFactory().getSingleton("directive")==directive, "directive identity changed");
                        require(directive.getClass().getMethod("getAdd").invoke(directive)==ctx.getBean("C"), "directive add not updated");
                        equal(sharedList?"ACC":"AC",output(ctx));
                    }
                    com.onurkat.reclazz.ui.RestartLedger.clear();
                    Files.writeString(file,xml(false,"B",variant).replace("</bean></beans>","<property name='remove' ref='A'/></bean></beans>"));reloader.reloadLoaded(file);
                    require(com.onurkat.reclazz.ui.RestartLedger.digest().equals(List.of("Nothing from this session needs a restart.")), "remove edit must apply");
                    equal(sharedList?"CB":"B",output(ctx));
                    com.onurkat.reclazz.ui.RestartLedger.clear();
                    Files.writeString(file,xml(false,"B",variant).replace("ref='converter'","ref='unrelated'"));reloader.reloadLoaded(file);
                    require(com.onurkat.reclazz.ui.RestartLedger.digest().stream().anyMatch(s -> s.contains("SAP list directive edit requires restart")), "target list change must still ask for a restart");
                    equal(sharedList?"CB":"B",output(ctx));
                    com.onurkat.reclazz.ui.RestartLedger.clear();
                    Files.writeString(file,xml(false,"B",variant));reloader.reloadLoaded(file);
                    // The removed populator comes back at the end, so a shared list's order can differ from boot.
                    equal(sharedList?"CAB":"AB",output(ctx));
                    equal("A",((AbstractPopulatingConverter)ctx.getBean("unrelated")).convert(new Object()));
                    System.out.println(variant+" MODIFY edit applied to the live list: "+output(ctx));
                    continue;
                }
                if(merge && (variant.equals("normal") || variant.equals("inherited"))) {
                    boolean sharedList=variant.equals("shared");
                    Files.writeString(file,xml(true,"D",variant));reloader.reloadLoaded(file);
                    require(com.onurkat.reclazz.ui.RestartLedger.digest().equals(List.of("Nothing from this session needs a restart.")),"merge replacement applies");
                    equal(sharedList?"DAC":"DA",output(ctx));require(ctx.getBeanFactory().getSingleton("directive")==directive,"merge identity unchanged");
                    Files.writeString(file,xml(true,"D",variant).replace("beforeBeanNames","afterBeanNames"));reloader.reloadLoaded(file);
                    require(com.onurkat.reclazz.ui.RestartLedger.digest().equals(List.of("Nothing from this session needs a restart.")),"merge position applies");equal(sharedList?"ACD":"AD",output(ctx));
                    Files.writeString(file,xml(true,"B",variant));reloader.reloadLoaded(file);equal(original,output(ctx));
                    String blocked=sharedList?xml(true,"C",variant):xml(true,"A",variant);
                    com.onurkat.reclazz.ui.RestartLedger.clear();Files.writeString(file,blocked);reloader.reloadLoaded(file);
                    require(com.onurkat.reclazz.ui.RestartLedger.digest().stream().anyMatch(line->line.contains("SAP list directive edit requires restart")),"ambiguous addition retains diagnostic");equal(original,output(ctx));
                    require(directive.getClass().getMethod("getAdd").invoke(directive)==ctx.getBean("B"),"refused merge leaves directive intact");
                    com.onurkat.reclazz.ui.RestartLedger.clear();Files.writeString(file,xml(true,"B",variant).replace("depends-on='converter'","depends-on='unrelated'"));reloader.reloadLoaded(file);
                    require(com.onurkat.reclazz.ui.RestartLedger.digest().stream().anyMatch(line->line.contains("SAP list directive edit requires restart")),"merge target metadata remains diagnostic");equal(original,output(ctx));
                    com.onurkat.reclazz.ui.RestartLedger.clear();Files.writeString(file,xml(true,"B",variant).replace("value='plain'","value='updated'"));reloader.reloadLoaded(file);
                    require(com.onurkat.reclazz.ui.RestartLedger.digest().equals(List.of("Nothing from this session needs a restart.")),"restored merge and unrelated edit apply");
                    var out=new StringBuilder();((Mark)ctx.getBean("plain")).populate(new Object(),out);equal("updated",out);equal(original,output(ctx));equal("A",((AbstractPopulatingConverter)ctx.getBean("unrelated")).convert(new Object()));
                    System.out.println(variant+" MERGE edit/position/revert applied: "+output(ctx));continue;
                }
                for(String changed:List.of(xml(merge,"C",variant), xml(merge,"C",variant))) {
                    com.onurkat.reclazz.ui.RestartLedger.clear();
                    Files.writeString(file,changed);reloader.reloadLoaded(file);
                    require(com.onurkat.reclazz.ui.RestartLedger.digest().stream().anyMatch(s -> s.contains("SAP list directive edit requires restart")), "missing directive restart diagnostic");
                    if(merge&&variant.equals("shared"))require(com.onurkat.reclazz.ui.RestartLedger.digest().stream().anyMatch(s->s.contains("shared")),"restart names the other directive");
                    require(ctx.getBeanFactory().getSingleton("directive")==directive, "directive identity/lazy state changed");
                    if(directive!=null) require(directive.getClass().getMethod("getAdd").invoke(directive)==ctx.getBean("B"), "live directive must not mutate");
                    require(definition.equals(ctx.getBeanFactory().getBeanDefinition("directive")), "original definition must not mutate");
                    equal(original,output(ctx));
                }
                // Order/remove properties and depends-on changes must also be rejected.
                String alternate=merge ? xml(true,"B",variant).replace("<value>A</value>","<value>C</value>")
                        : xml(false,"B",variant).replace("</bean></beans>","<property name='remove' ref='A'/></bean></beans>");
                for(String changed:List.of(alternate, merge ? xml(true,"B",variant).replace("depends-on='converter'","depends-on='unrelated'")
                        : xml(false,"B",variant).replace("ref='converter'","ref='unrelated'"))) {
                    com.onurkat.reclazz.ui.RestartLedger.clear();Files.writeString(file,changed);reloader.reloadLoaded(file);
                    require(com.onurkat.reclazz.ui.RestartLedger.digest().stream().anyMatch(s -> s.contains("SAP list directive edit requires restart")), "missing metadata restart diagnostic");
                    equal(original,output(ctx));
                }
                com.onurkat.reclazz.ui.RestartLedger.clear();Files.writeString(file,xml(merge,"B",variant));reloader.reloadLoaded(file);
                require(com.onurkat.reclazz.ui.RestartLedger.digest().equals(List.of("Nothing from this session needs a restart.")), "restored original XML must stay quiet");
                System.out.println(variant+" "+(merge?"MERGE":"MODIFY")+" edit refused; original converted output preserved: "+output(ctx));
                equal("A",((AbstractPopulatingConverter)ctx.getBean("unrelated")).convert(new Object()));
                // A refused directive does not prevent an unrelated ordinary property edit.
                Files.writeString(file,xml(merge,"C",variant).replace("value='plain'","value='updated'"));
                reloader.reloadLoaded(file);
                var out=new StringBuilder();((Mark)ctx.getBean("plain")).populate(new Object(),out);
                equal("updated",out);equal(original,output(ctx));
            } finally {ApplicationContextHolder.clear();}
        }
        addedDirectives(dir);
        childConverterKeepsTheRestart(dir);
        classSwapKeepsTheConverter(dir);
        inheritedConverterLists(dir);
        startupModifications(dir);
        System.out.println("PASS: "+assertions+" list directive assertions; Spring "+org.springframework.core.SpringVersion.getVersion());
    }

    /** SAP applies a ModifyPopulatorList to converters extending its target too; removing it there must keep the restart. */
    static void childConverterKeepsTheRestart(Path dir) throws Exception {
        Path file = dir.resolve("child.xml");
        String directive = "<bean id='added' class='" + ModifyPopulatorList.class.getName() + "'><property name='list' ref='converter'/><property name='add' ref='B'/></bean>";
        Path base = dir.resolve("child-base.xml");
        Files.writeString(base, HEAD + mark("A") + mark("B") + converter("converter")
                + "<bean id='childConverter' parent='converter'/></beans>");
        Files.writeString(file, HEAD + mark("plain") + directive + "</beans>");
        try (var ctx = new GenericApplicationContext()) {
            var reader = new XmlBeanDefinitionReader(ctx); reader.setValidating(false);
            reader.loadBeanDefinitions(new FileSystemResource(base));
            var resource = new FileSystemResource(file); reader.loadBeanDefinitions(resource); SpringXmlResources.record(reader, resource);
            var modify = new ModifyPopulatorListBeanPostProcessor(); modify.setBeanFactory(ctx.getBeanFactory());
            try { modify.getClass().getMethod("initialize").invoke(modify); } catch (NoSuchMethodException absentOnNewerSdk) { }
            ctx.getBeanFactory().addBeanPostProcessor(modify);
            ctx.refresh(); ApplicationContextHolder.register(ctx);
            PlatformContext platform = (PlatformContext) java.lang.reflect.Proxy.newProxyInstance(ListDirectiveSdkProbe.class.getClassLoader(), new Class<?>[]{PlatformContext.class}, (p, m, a) -> switch (m.getName()) { case "getApplicationContext" -> ctx; case "getPlatformId" -> PlatformContext.Platform.GENERIC; default -> null; });
            com.onurkat.reclazz.ui.RestartLedger.clear();
            Files.writeString(file, HEAD + mark("plain") + "</beans>"); new SpringXmlReloader(platform).reloadLoaded(file);
            require(ctx.getBeanFactory().containsBeanDefinition("added"), "a directive whose target has a child converter is kept");
            require(com.onurkat.reclazz.ui.RestartLedger.digest().stream().anyMatch(s -> s.contains("childConverter")), "the restart names the child converter: "
                    + com.onurkat.reclazz.ui.RestartLedger.digest());
            equal("AB", output(ctx));
            System.out.println("removed MODIFY with a child converter keeps the restart: " + output(ctx));
        } finally { ApplicationContextHolder.clear(); }
    }

    /**
     * A directive a save adds after startup, written as projects write it (parent="template"):
     * it reaches the already created converter as a restart would, without a restart note; one
     * whose list another directive also changes keeps the restart, as the order is not known.
     */
    static void addedDirectives(Path dir) throws Exception {
        for (boolean merge : List.of(false, true)) for (boolean shared : List.of(false, true)) {
            Path file = dir.resolve("added.xml");
            Files.writeString(file, HEAD + mark("plain") + "</beans>");
            String template = "<bean id='template' abstract='true' class='" + (merge ? ListMergeDirective.class : ModifyPopulatorList.class).getName() + "'/>";
            String other = !shared ? "" : merge
                    ? "<bean id='shared' class='" + ListMergeDirective.class.getName() + "' depends-on='converter'><property name='listPropertyDescriptor' value='populators'/><property name='add' ref='C'/></bean>"
                    : "<bean id='shared' class='" + ModifyPopulatorList.class.getName() + "'><property name='list' ref='converter'/><property name='add' ref='C'/></bean>";
            Path base = dir.resolve("added-base.xml");
            Files.writeString(base, HEAD + mark("A") + mark("B") + mark("C") + converter("converter") + template + other + "</beans>");
            try (var ctx = new GenericApplicationContext()) {
                var reader = new XmlBeanDefinitionReader(ctx); reader.setValidating(false);
                reader.loadBeanDefinitions(new FileSystemResource(base));
                var resource = new FileSystemResource(file); reader.loadBeanDefinitions(resource); SpringXmlResources.record(reader, resource);
                var modify = new ModifyPopulatorListBeanPostProcessor(); modify.setBeanFactory(ctx.getBeanFactory());
                try { modify.getClass().getMethod("initialize").invoke(modify); } catch (NoSuchMethodException absentOnNewerSdk) { }
                var merger = new ListMergeDirectiveBeanPostProcessor(); merger.setBeanFactory(ctx.getBeanFactory());
                if ((Object) merger instanceof org.springframework.beans.factory.InitializingBean callback) callback.afterPropertiesSet();
                ctx.getBeanFactory().addBeanPostProcessor(merge ? merger : modify);
                ctx.refresh(); ApplicationContextHolder.register(ctx);
                PlatformContext platform = (PlatformContext) java.lang.reflect.Proxy.newProxyInstance(ListDirectiveSdkProbe.class.getClassLoader(), new Class<?>[]{PlatformContext.class}, (p, m, a) -> switch (m.getName()) { case "getApplicationContext" -> ctx; case "getPlatformId" -> PlatformContext.Platform.GENERIC; default -> null; });
                var reloader = new SpringXmlReloader(platform);
                String before = output(ctx);
                String directive = merge
                        ? "<bean id='added' parent='template' depends-on='converter'><property name='listPropertyDescriptor' value='populators'/><property name='add' ref='B'/></bean>"
                        : "<bean id='added' parent='template'><property name='list' ref='converter'/><property name='add' ref='B'/></bean>";
                com.onurkat.reclazz.ui.RestartLedger.clear();
                Files.writeString(file, HEAD + mark("plain") + directive + "</beans>"); reloader.reloadLoaded(file);
                if (merge && shared) {
                    require(com.onurkat.reclazz.ui.RestartLedger.digest().stream().anyMatch(s -> s.contains("added")), "a shared list keeps the restart");
                    equal(before, output(ctx));
                    require(!ctx.getBeanFactory().containsBeanDefinition("added"), "a refused directive is rolled back");
                } else if (shared) {
                    // SAP applies it at the end of the list on creation; after a restart its place can differ.
                    require(com.onurkat.reclazz.ui.RestartLedger.digest().stream().anyMatch(s -> s.contains("added") && s.contains("shared")),
                            "a shared list notes the possible difference: " + com.onurkat.reclazz.ui.RestartLedger.digest());
                    equal(before + "B", output(ctx));
                } else {
                    require(com.onurkat.reclazz.ui.RestartLedger.digest().equals(List.of("Nothing from this session needs a restart.")),
                            "an added directive applies without a restart note: " + com.onurkat.reclazz.ui.RestartLedger.digest());
                    equal(before + "B", output(ctx));
                }
                System.out.println("added " + (merge ? "MERGE" : "MODIFY") + (shared ? " beside another directive" : "") + ": " + output(ctx));
                if (ctx.getBeanFactory().containsSingleton("added")) {
                    // Removing the directive again: its addition leaves the list, as a restart without it.
                    com.onurkat.reclazz.ui.RestartLedger.clear();
                    Files.writeString(file, HEAD + mark("plain") + "</beans>"); reloader.reloadLoaded(file);
                    if (shared) {
                        require(ctx.getBeanFactory().containsBeanDefinition("added"), "a shared list keeps the directive");
                        require(com.onurkat.reclazz.ui.RestartLedger.digest().stream().anyMatch(s -> s.contains("added")), "a shared list keeps the restart on removal");
                    } else {
                        require(!ctx.getBeanFactory().containsBeanDefinition("added"), "the removed directive is gone");
                        equal(before, output(ctx));
                        require(com.onurkat.reclazz.ui.RestartLedger.digest().equals(List.of("Nothing from this session needs a restart.")),
                                "removing a directive asks for no restart: " + com.onurkat.reclazz.ui.RestartLedger.digest());
                    }
                    System.out.println("removed " + (merge ? "MERGE" : "MODIFY") + (shared ? " beside another directive" : "") + ": " + output(ctx));
                }
            } finally { ApplicationContextHolder.clear(); }
        }
    }
    /**
     * A populator's class changes while a converter holds it and a directive added another
     * populator at startup: the converter keeps its instance and the directive's populator, and
     * the new populator takes the old one's place, as a restart builds the list.
     */
    static void classSwapKeepsTheConverter(Path dir) throws Exception {
        Path file = dir.resolve("swap.xml");
        String populator = "<bean id='A' class='%s'><property name='value' value='a'/></bean>";
        Files.writeString(file, HEAD + populator.formatted(Mark.class.getName()) + "</beans>");
        Path base = dir.resolve("swap-base.xml");
        Files.writeString(base, HEAD + mark("B") + converter("converter")
                + "<bean id='template' abstract='true' class='" + ModifyPopulatorList.class.getName() + "'/>"
                + "<bean id='directive' parent='template'><property name='list' ref='converter'/><property name='add' ref='B'/></bean></beans>");
        try (var ctx = new GenericApplicationContext()) {
            var reader = new XmlBeanDefinitionReader(ctx); reader.setValidating(false);
            var resource = new FileSystemResource(file); reader.loadBeanDefinitions(resource); SpringXmlResources.record(reader, resource);
            reader.loadBeanDefinitions(new FileSystemResource(base));
            var modify = new ModifyPopulatorListBeanPostProcessor(); modify.setBeanFactory(ctx.getBeanFactory());
            try { modify.getClass().getMethod("initialize").invoke(modify); } catch (NoSuchMethodException absentOnNewerSdk) { }
            ctx.getBeanFactory().addBeanPostProcessor(modify);
            ctx.refresh(); ApplicationContextHolder.register(ctx);
            PlatformContext platform = (PlatformContext) java.lang.reflect.Proxy.newProxyInstance(ListDirectiveSdkProbe.class.getClassLoader(), new Class<?>[]{PlatformContext.class}, (p, m, a) -> switch (m.getName()) { case "getApplicationContext" -> ctx; case "getPlatformId" -> PlatformContext.Platform.GENERIC; default -> null; });
            Object converter = ctx.getBean("converter");
            equal("aB", output(ctx));
            com.onurkat.reclazz.ui.RestartLedger.clear();
            Files.writeString(file, HEAD + populator.formatted(Upper.class.getName()) + "</beans>");
            new SpringXmlReloader(platform).reloadLoaded(file);
            require(com.onurkat.reclazz.ui.RestartLedger.size() == 0, "a class swap under a converter needs no restart: " + com.onurkat.reclazz.ui.RestartLedger.digest());
            require(converter == ctx.getBean("converter"), "the converter keeps its instance");
            equal("AB", output(ctx));
            require(Arrays.asList(ctx.getBeanFactory().getDependentBeans("A")).contains("converter"), "the dependency is registered again");
            System.out.println("class swap under a converter with a directive: " + output(ctx));
        } finally { ApplicationContextHolder.clear(); }
        // A converter subclass with its own startup code is not kept.
        Files.writeString(file, HEAD + populator.formatted(Mark.class.getName()) + "</beans>");
        Files.writeString(base, HEAD + mark("B") + converter("converter").replace(AbstractPopulatingConverter.class.getName(), IndexingConverter.class.getName()) + "</beans>");
        try (var ctx = new GenericApplicationContext()) {
            var reader = new XmlBeanDefinitionReader(ctx); reader.setValidating(false);
            var resource = new FileSystemResource(file); reader.loadBeanDefinitions(resource); SpringXmlResources.record(reader, resource);
            reader.loadBeanDefinitions(new FileSystemResource(base));
            ctx.refresh(); ApplicationContextHolder.register(ctx);
            PlatformContext platform = (PlatformContext) java.lang.reflect.Proxy.newProxyInstance(ListDirectiveSdkProbe.class.getClassLoader(), new Class<?>[]{PlatformContext.class}, (p, m, a) -> switch (m.getName()) { case "getApplicationContext" -> ctx; case "getPlatformId" -> PlatformContext.Platform.GENERIC; default -> null; });
            Object converter = ctx.getBean("converter");
            com.onurkat.reclazz.ui.RestartLedger.clear();
            Files.writeString(file, HEAD + populator.formatted(Upper.class.getName()) + "</beans>");
            new SpringXmlReloader(platform).reloadLoaded(file);
            require(converter == ctx.getBean("converter"), "the converter is not replaced by a refused swap");
            equal("a", output(ctx));
            require(com.onurkat.reclazz.ui.RestartLedger.digest().stream().anyMatch(s -> s.contains("bean A")), "a converter with its own startup code keeps the restart: "
                    + com.onurkat.reclazz.ui.RestartLedger.digest());
            System.out.println("class swap under a converter with its own startup code keeps the restart");
        } finally { ApplicationContextHolder.clear(); }
    }
    static PlatformContext platform(GenericApplicationContext ctx) {
        return (PlatformContext) java.lang.reflect.Proxy.newProxyInstance(ListDirectiveSdkProbe.class.getClassLoader(), new Class<?>[]{PlatformContext.class}, (p, m, a) -> switch (m.getName()) { case "getApplicationContext" -> ctx; case "getPlatformId" -> PlatformContext.Platform.GENERIC; default -> null; });
    }
    static boolean noted(String text) { return com.onurkat.reclazz.ui.RestartLedger.digest().stream().anyMatch(s -> s.contains(text)); }

    /**
     * A converter list edit keeps the restart when SAP Commerce applied a parent's directive to the
     * converter too, or when another converter takes its list from the edited one.
     */
    static void inheritedConverterLists(Path dir) throws Exception {
        String child = "<bean id='child' parent='converter'><property name='populators'><list merge='true'><ref bean='%s'/></list></property></bean>";
        for (boolean parentDirective : List.of(true, false)) {
            Path file = dir.resolve("inherited.xml");
            Path base = dir.resolve("inherited-base.xml");
            String directive = "<bean id='template' abstract='true' class='" + ModifyPopulatorList.class.getName() + "'/>"
                    + "<bean id='directive' parent='template'><property name='list' ref='converter'/><property name='add' ref='B'/></bean>";
            if (parentDirective) {
                Files.writeString(base, HEAD + mark("A") + mark("B") + mark("C") + mark("D") + converter("converter") + directive + "</beans>");
                Files.writeString(file, HEAD + child.formatted("C") + "</beans>");
            } else {
                Files.writeString(base, HEAD + mark("A") + mark("B") + mark("C") + mark("D") + "<bean id='child' parent='converter'/></beans>");
                Files.writeString(file, HEAD + converter("converter") + "</beans>");
            }
            try (var ctx = new GenericApplicationContext()) {
                var reader = new XmlBeanDefinitionReader(ctx); reader.setValidating(false);
                var resource = new FileSystemResource(file); reader.loadBeanDefinitions(resource); SpringXmlResources.record(reader, resource);
                reader.loadBeanDefinitions(new FileSystemResource(base));
                var modify = new ModifyPopulatorListBeanPostProcessor(); modify.setBeanFactory(ctx.getBeanFactory());
                try { modify.getClass().getMethod("initialize").invoke(modify); } catch (NoSuchMethodException absentOnNewerSdk) { }
                ctx.getBeanFactory().addBeanPostProcessor(modify);
                ctx.refresh(); ApplicationContextHolder.register(ctx);
                String edited = parentDirective ? "child" : "converter";
                String before = ((AbstractPopulatingConverter) ctx.getBean(edited)).convert(new Object()).toString();
                com.onurkat.reclazz.ui.RestartLedger.clear();
                Files.writeString(file, HEAD + (parentDirective ? child.formatted("D") : converter("converter").replace("<ref bean='A'/>", "<ref bean='A'/><ref bean='D'/>")) + "</beans>");
                new SpringXmlReloader(platform(ctx)).reloadLoaded(file);
                equal(before, ((AbstractPopulatingConverter) ctx.getBean(edited)).convert(new Object()));
                require(noted(parentDirective ? "changes parent converter" : "extends 'converter'"),
                        "the inherited list keeps the restart: " + com.onurkat.reclazz.ui.RestartLedger.digest());
                System.out.println((parentDirective ? "child converter under a parent's directive" : "converter with a child") + " keeps the restart: " + before);
            } finally { ApplicationContextHolder.clear(); }
        }
    }

    /** A configurable populator modification changed its target's map at startup: editing it, or the name it adds, keeps the restart. */
    @SuppressWarnings("unchecked")
    static void startupModifications(Path dir) throws Exception {
        String type = de.hybris.platform.converters.config.ConfigurablePopulatorModification.class.getName();
        String modification = "<bean id='modification' class='" + type + "'><property name='target' ref='configurable'/>"
                + "<property name='key' value='K2'/><property name='keyType' value='java.lang.String'/><property name='add' ref='%s'/></bean>";
        for (String variant : List.of("edit", "alias", "target")) {
            boolean alias = variant.equals("alias");
            Path file = dir.resolve("modification.xml");
            Path base = dir.resolve("modification-base.xml");
            // As in SAP Commerce: the name the modification adds is a platform alias a project can point elsewhere.
            String configurable = "<bean id='configurable' class='" + de.hybris.platform.converters.impl.DefaultModifableConfigurablePopulator.class.getName()
                    + "'><property name='populators'><map><entry key='K' value-ref='B'/>%s</map></property></bean>";
            boolean target = variant.equals("target");
            Files.writeString(base, HEAD + mark("defaultA") + "<alias name='defaultA' alias='A'/>" + mark("B")
                    + (target ? "" : configurable.formatted("")) + "</beans>");
            Files.writeString(file, HEAD + (target ? configurable.formatted("") : "") + modification.formatted("A") + "</beans>");
            try (var ctx = new GenericApplicationContext()) {
                var reader = new XmlBeanDefinitionReader(ctx); reader.setValidating(false);
                // Record aliases as the agent's startup hooks do, so an alias edit reaches its own checks.
                SpringXmlAliases.observeReader(reader, ListDirectiveSdkProbe.class.getClassLoader());
                for (Path path : List.of(base, file)) {
                    var resource = new FileSystemResource(path);
                    SpringXmlAliases.begin(reader, resource);
                    reader.loadBeanDefinitions(resource);
                    SpringXmlAliases.complete(reader, resource);
                    SpringXmlResources.record(reader, resource);
                }
                org.springframework.context.annotation.AnnotationConfigUtils.registerAnnotationConfigProcessors(ctx);
                var processor = new de.hybris.platform.converters.impl.ModifableConfigurablePopulatorPostProcessor();
                processor.setBeanFactory(ctx.getBeanFactory());
                ctx.getBeanFactory().addBeanPostProcessor(processor);
                ctx.refresh(); ApplicationContextHolder.register(ctx);
                var method = de.hybris.platform.converters.impl.DefaultModifableConfigurablePopulator.class.getDeclaredMethod("getPopulators");
                method.setAccessible(true);
                Map<Object, Object> map = (Map<Object, Object>) method.invoke(ctx.getBean("configurable"));
                Object startup = map.get("K2");
                require(startup == ctx.getBean("A"), "the modification added A at startup: " + map);
                com.onurkat.reclazz.ui.RestartLedger.clear();
                Files.writeString(file, HEAD + (target ? configurable.formatted("<entry key='K3' value-ref='B'/>") + modification.formatted("A")
                        : alias ? modification.formatted("A") + "<alias name='B' alias='A'/>" : modification.formatted("B")) + "</beans>");
                new SpringXmlReloader(platform(ctx)).reloadLoaded(file);
                map = (Map<Object, Object>) method.invoke(ctx.getBean("configurable"));
                require(map.get("K2") == startup, "the configurable populator keeps what the modification added: " + map);
                Object add = ((de.hybris.platform.converters.config.ConfigurablePopulatorModification<?, ?, ?>) ctx.getBean("modification")).getAdd();
                require(add == startup, "the modification itself is not changed alone: " + add);
                require(alias ? noted("applied the alias at startup") : target ? noted("configurable") : noted("SAP Commerce directive edit requires restart"),
                        variant + " keeps the restart: " + com.onurkat.reclazz.ui.RestartLedger.digest());
                System.out.println("configurable populator " + variant + " keeps the restart: " + com.onurkat.reclazz.ui.RestartLedger.digest());
            } finally { ApplicationContextHolder.clear(); }
        }
    }
}
