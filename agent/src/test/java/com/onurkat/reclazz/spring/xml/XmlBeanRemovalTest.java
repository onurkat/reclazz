/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.platform.ApplicationContextHolder;
import com.onurkat.reclazz.platform.SpringXmlAliases;
import com.onurkat.reclazz.ui.RestartLedger;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.*;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.FileSystemResource;
import static org.junit.jupiter.api.Assertions.*;

class XmlBeanRemovalTest {
    @TempDir Path tmp;
    final XmlAliasDiagnosticsTest save = new XmlAliasDiagnosticsTest();
    @BeforeEach void setup() { save.tmp=tmp; save.reset(); }
    @AfterEach void close() { save.close(); }
    public static class Unused { }
    public static class Consumer { public void setValue(Object value) { } }
    public static class Processor implements BeanPostProcessor { }
    public static class Factory implements FactoryBean<Object> {
        public Object getObject() { return new Object(); }
        public Class<?> getObjectType() { return Object.class; }
    }
    static String bean(Class<?> type, String flags) {
        return "<bean id='unused' class='" + type.getName() + "' " + flags + "/>";
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void unusedSingletonDisappearsLikeAColdStart(boolean lazy) throws Exception {
        Path xml=save.write("beans.xml", bean(Unused.class, "lazy-init='" + lazy + "'"));
        var c=new GenericApplicationContext(); save.contexts.add(c);
        c.refresh(); // A definition loaded after refresh can be eager yet never requested.
        load(c, xml);
        assertFalse(c.getBeanFactory().containsSingleton("unused"));
        save.write("beans.xml",""); save.reload(xml,c);
        assertFalse(c.containsBeanDefinition("unused"), save.events.toString());
        assertThrows(NoSuchBeanDefinitionException.class, () -> c.getBean("unused"));
        var cold=save.context(xml);
        assertThrows(NoSuchBeanDefinitionException.class, () -> cold.getBean("unused"));
    }

    private void load(GenericApplicationContext c, Path xml) throws Exception {
        var reader=new XmlAliasDiagnosticsTest.ObservedReader(c); reader.setValidating(false);
        SpringXmlAliases.observeReader(reader,getClass().getClassLoader());
        reader.loadBeanDefinitions(new FileSystemResource(xml));
        ApplicationContextHolder.register(c);
    }

    @ParameterizedTest @ValueSource(strings={"heldByReference","prototype","alias","ref","parent","postprocessor","factory","init"})
    void refusedRemovalKeepsOriginalDefinitionAndSingleton(String kind) throws Exception {
        String flags=kind.equals("prototype") ? "scope='prototype'" : "lazy-init='true'";
        if (kind.equals("init")) flags+=" init-method='toString'";
        String target=bean(switch(kind) { case "postprocessor" -> Processor.class; case "factory" -> Factory.class; default -> Unused.class; }, flags);
        String extra=switch(kind) {
            case "alias" -> "<alias name='unused' alias='alternate'/>";
            case "ref" -> "<bean id='holder' lazy-init='true' class='"+Consumer.class.getName()+"'><property name='value' ref='unused'/></bean>";
            case "heldByReference" -> "<bean id='keeper' lazy-init='true' class='"+Consumer.class.getName()+"'><property name='value' ref='other'/></bean>"
                    + "<bean id='other' class='"+Unused.class.getName()+"'/>";
            case "parent" -> "<bean id='child' parent='unused' lazy-init='true'/>";
            default -> "";
        };
        Path xml=save.write("beans.xml",target+extra);
        var c=save.context(xml); var factory=c.getDefaultListableBeanFactory();
        if (kind.equals("heldByReference")) {
            // Created and injected: Spring records the consumer as a dependent.
            c.getBean("unused"); factory.registerDependentBean("unused", "keeper");
        }
        Object raw=factory.getBeanDefinition("unused"), singleton=factory.getSingleton("unused");
        save.write("beans.xml",extra); save.reload(xml,c);
        assertSame(raw,factory.getBeanDefinition("unused")); assertSame(singleton,factory.getSingleton("unused"));
        assertTrue(RestartLedger.digest().stream().anyMatch(v -> v.contains("unused")),save.events.toString());
    }

    @Test void aCreatedBeanNothingHoldsIsRemovedInEveryOwner() throws Exception {
        Path xml=save.write("beans.xml",bean(Unused.class,"lazy-init='true'"));
        var first=save.context(xml);var second=save.context(xml);
        second.getBean("unused");
        save.write("beans.xml","");save.reload(xml,first);
        for (var c : java.util.List.of(first, second)) {
            assertFalse(c.containsBeanDefinition("unused"), save.events.toString());
            assertFalse(c.getBeanFactory().containsSingleton("unused"));
        }
        assertTrue(RestartLedger.digest().stream().noneMatch(v -> v.contains("unused")), RestartLedger.digest().toString());
    }

    public static class Registry implements org.springframework.context.ApplicationContextAware {
        java.util.Map<String, Unused> entries;
        @Override public void setApplicationContext(org.springframework.context.ApplicationContext context) { entries = context.getBeansOfType(Unused.class); }
    }
    public static class Injected {
        @org.springframework.beans.factory.annotation.Autowired(required=false) java.util.List<Unused> all;
    }

    public static class Messaging {
        @org.springframework.context.event.EventListener public void on(org.springframework.context.event.ContextClosedEvent event) { }
    }
    public static class Aware implements org.springframework.context.ApplicationContextAware {
        @Override public void setApplicationContext(org.springframework.context.ApplicationContext context) { }
    }

    @ParameterizedTest @ValueSource(strings={"annotated","aware"})
    void aCreatedBeanThatMayHaveRegisteredItselfKeepsTheRestart(String kind) throws Exception {
        Path xml=save.write("beans.xml",bean(kind.equals("annotated") ? Messaging.class : Aware.class,""));
        var c=save.context(xml); var factory=c.getDefaultListableBeanFactory();
        Object singleton=factory.getSingleton("unused");
        assertNotNull(singleton);
        save.write("beans.xml",""); save.reload(xml,c);
        assertSame(singleton,factory.getSingleton("unused"), save.events.toString());
        assertTrue(RestartLedger.digest().stream().anyMatch(v -> v.contains("unused")),save.events.toString());
    }

    @ParameterizedTest @ValueSource(strings={"registry","byType"})
    void aCreatedBeanSomethingMayStillHoldKeepsTheRestart(String kind) throws Exception {
        save.annotationProcessing = true;
        String holder = "<bean id='holder' class='" + (kind.equals("registry") ? Registry.class : Injected.class).getName() + "'/>";
        Path xml=save.write("beans.xml",bean(Unused.class,"")+holder);
        var c=save.context(xml); var factory=c.getDefaultListableBeanFactory();
        Object singleton=factory.getSingleton("unused");
        assertNotNull(singleton);
        save.write("beans.xml",holder); save.reload(xml,c);
        assertSame(singleton,factory.getSingleton("unused"), save.events.toString());
        assertTrue(RestartLedger.digest().stream().anyMatch(v -> v.contains("unused")),save.events.toString());
    }

    static class PausingFactory extends DefaultListableBeanFactory {
        Runnable atRemoval;
        @Override public void removeBeanDefinition(String name) {
            if (atRemoval!=null && name.equals("unused")) atRemoval.run();
            super.removeBeanDefinition(name);
        }
    }
    @Test void racingLookupCannotPublishSingletonAfterRemoval() throws Exception {
        Path xml=save.write("beans.xml",bean(Unused.class,"lazy-init='true'"));
        var f=new PausingFactory();var c=new GenericApplicationContext(f);save.contexts.add(c);
        load(c,xml);c.refresh();
        var read=new FutureTask<>(() -> c.getBean("unused"));var reader=new Thread(read);
        f.atRemoval=() -> {
            reader.start();
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
            while(System.nanoTime()<until) {
                if(reader.getState()==Thread.State.BLOCKED &&
                        Arrays.stream(reader.getStackTrace()).anyMatch(v->v.getMethodName().equals("markBeanAsCreated"))) return;
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
            throw new AssertionError("lookup did not block at creation admission");
        };
        save.write("beans.xml","");save.reload(xml,c);
        assertFalse(f.containsBeanDefinition("unused"),save.events.toString());
        assertInstanceOf(NoSuchBeanDefinitionException.class,assertThrows(ExecutionException.class,()->read.get(5,TimeUnit.SECONDS)).getCause());
        assertFalse(f.containsSingleton("unused"));
    }
}
