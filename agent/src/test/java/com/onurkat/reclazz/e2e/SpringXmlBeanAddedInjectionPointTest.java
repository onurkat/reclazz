/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e;

import com.onurkat.reclazz.e2e.harness.WatchedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A bean declared in XML, whose class carries no Spring annotation (how most SAP Commerce beans
 * are written), gains a @Value field and an @Autowired field in a Java save. A restart injects
 * both; the reload must too, instead of leaving them null on the running instance.
 */
class SpringXmlBeanAddedInjectionPointTest {
    @TempDir Path tmp;

    @Test void anXmlBeanGetsTheInjectionPointsItsClassGains() throws Exception {
        exercise("dependency", "", "@org.springframework.beans.factory.annotation.Value(\"${probe.limit}\") private String limit; "
                + "@org.springframework.beans.factory.annotation.Autowired @org.springframework.beans.factory.annotation.Qualifier(\"dep\") private StringBuilder dep;",
                "limit + \":\" + dep", "9:dep", "", "");
    }

    @Test void aMissingValueLeavesAllAddedFieldsUnchanged() throws Exception {
        exercise("", "", "@org.springframework.beans.factory.annotation.Value(\"${probe.limit}\") private String a; "
                + "@org.springframework.beans.factory.annotation.Value(\"${probe.missing}\") private String b;",
                "a + \":\" + b", "null:null", "service.b", "probe.missing");
    }

    @Test void anExplicitMissingResourceCannotFallBackToTheOnlyCandidate() throws Exception {
        exercise("", "", "@javax.annotation.Resource(name=\"missing\") private StringBuilder dep;",
                "String.valueOf(dep)", "null", "service.dep", "Resource");
    }

    @Test void aNamedResourceTargetsTheObjectBehindTheProxy() throws Exception {
        exercise("proxy", "", "@javax.annotation.Resource(name=\"dep\") private StringBuilder dependency;",
                "dependency.toString()", "dep", "", "");
    }

    @Test void anAddedPlainSetterBindsOnTheOriginalSingleton() throws Exception {
        exercise("setter","private StringBuilder target;", "@org.springframework.beans.factory.annotation.Autowired public void setDep(StringBuilder value) { this.target=value; }",
                "String.valueOf(target)", "dep", "", "");
    }

    @Test void anUnsafeSetterIsNeverInvoked() throws Exception {
        exercise("", "public int calls;", "@org.springframework.beans.factory.annotation.Autowired public void setDep(StringBuilder dep) { calls++; throw new IllegalStateException(); }",
                "Integer.toString(calls)", "0", "service.setDep", "plain field assignment");
    }

    @Test void xmlPropertyWinsOverAnAddedSetterAnnotation() throws Exception {
        String setter="private String value; public void setValue(String value) { this.value=value; }";
        exercise("override",setter,"@org.springframework.beans.factory.annotation.Value(\"${probe.limit}\") public void setValue(String value) { this.value=value; }",
                "value","xml","","");
    }

    @Test void addedValueAndCacheEditBothReachTheHeldProxy() throws Exception {
        exercise("cache","","@org.springframework.beans.factory.annotation.Value(\"${probe.limit}\") private String limit;",
                "limit","9","","");
    }

    private void exercise(String mode,String original,String addition,String expression,String expected,String subject,String reason) throws Exception {
        Path props = Files.writeString(tmp.resolve("app.properties"), "probe.limit=9\n");
        String xmlProperty=mode.equals("override") ? "<property name='value' value='xml'/>" : "";
        String proxy=mode.equals("proxy") ? "<bean class='org.springframework.aop.framework.autoproxy.BeanNameAutoProxyCreator'><property name='beanNames' value='service'/><property name='proxyTargetClass' value='true'/></bean>" : "";
        Path xml = Files.writeString(tmp.resolve("beans.xml"),
                "<beans xmlns='http://www.springframework.org/schema/beans'>"
                + "<bean class='org.springframework.context.support.PropertySourcesPlaceholderConfigurer'>"
                + "<property name='location' value='file:" + props + "'/></bean>"
                + "<bean id='dep' class='java.lang.StringBuilder'><constructor-arg value='dep'/></bean>"
                + proxy + "<bean id='service' class='app.Service'>"+xmlProperty+"</bean>"
                + "<bean id='holder' class='app.Holder'><property name='service' ref='service'/></bean></beans>");
        String previousCache=mode.equals("cache") ? "@org.springframework.cache.annotation.Cacheable(\"old\")" : "";
        String nextCache=mode.equals("cache") ? "@org.springframework.cache.annotation.Cacheable(\"new\")" : "";
        String next=mode.equals("override") ? "private String value; "+addition : original+" "+addition;
        String cp=WatchedApp.springClasspath()+java.io.File.pathSeparator+Path.of(javax.annotation.Resource.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        try (var app = WatchedApp.in(tmp).classpath(cp)
                .jvmArgs("-Ddefs=" + xml, "-Dtest.dir=" + tmp, "-Dtest.mode="+mode)
                .with("Service", SERVICE.formatted(original,previousCache,"\"none\""))
                .with("Holder", HOLDER)
                .with("App", APP).start()) {
            app.awaitOrFail("READY=none", "the plain XML bean did not start");
            app.awaitWatcherReady();
            app.rewrite("Service", SERVICE.formatted(next,nextCache,expression));
            app.awaitOrFail("app.Service (", "reload receipt missing");
            Files.createFile(tmp.resolve("probe"));
            app.awaitOrFail("VALUE=", "probe missing");
            String line=app.latest("VALUE=");
            assertEquals("VALUE="+expected+"|"+expected,line.substring(line.indexOf("VALUE=")),app.tail());
            if(reason.isEmpty()) {
                assertTrue(app.output().stream().noneMatch(v->v.contains("Restart required")),app.tail());
            } else {
                assertTrue(app.output().stream().anyMatch(v->v.contains(subject) && v.contains(reason)),app.tail());
                app.awaitOrFail("NOTES=1", "expected exactly one restart concern");
            }
            if(mode.equals("proxy") || mode.equals("cache")) app.awaitOrFail("PROXY=true","fixture must exercise a proxy");
            if(mode.equals("dependency") || mode.equals("setter")) app.awaitOrFail("DEPENDENT=true","factory lost the injected dependency edge");
            if(mode.equals("cache")) app.awaitOrFail("NEWCACHE=true","new cache operation did not run");
            if(mode.equals("override")) app.awaitOrFail("FRESH=xml","fresh context must give XML precedence");
        }
    }

    private static final String SERVICE = """
        package app;
        public class Service {
            %s
            %s public String describe() { return %s; }
        }
        """;
    private static final String HOLDER = """
        package app;
        public class Holder {
            private Service service;
            public void setService(Service service) { this.service = service; }
            public Service service() { return service; }
        }
        """;
    private static final String APP = """
        package app;
        import java.nio.file.*;
        import org.springframework.context.annotation.AnnotationConfigUtils;
        import org.springframework.context.support.GenericApplicationContext;
        import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
        import org.springframework.core.io.FileSystemResource;
        public class App {
            @org.springframework.context.annotation.Configuration
            @org.springframework.cache.annotation.EnableCaching(proxyTargetClass=true)
            static class Caching {
                @org.springframework.context.annotation.Bean public org.springframework.cache.CacheManager cacheManager() {
                    return new org.springframework.cache.concurrent.ConcurrentMapCacheManager("old","new");
                }
            }
            public static void main(String[] args) throws Exception {
                Thread.currentThread().setContextClassLoader(ClassLoader.getSystemClassLoader());
                var context = new GenericApplicationContext();
                AnnotationConfigUtils.registerAnnotationConfigProcessors(context);
                if ("cache".equals(System.getProperty("test.mode"))) new org.springframework.context.annotation.AnnotatedBeanDefinitionReader(context).register(Caching.class);
                var reader = new XmlBeanDefinitionReader(context); reader.setValidating(false);
                reader.loadBeanDefinitions(new FileSystemResource(System.getProperty("defs")));
                context.refresh();
                System.out.println("READY=" + context.getBean("service", Service.class).describe());
                var held=context.getBean("holder",Holder.class).service();
                System.out.println("PROXY="+org.springframework.aop.support.AopUtils.isAopProxy(held));
                Path dir = Path.of(System.getProperty("test.dir"));
                while (!Files.exists(dir.resolve("probe"))) Thread.sleep(20);
                // The bean the context hands out, and the one a holder took at startup.
                System.out.println("VALUE=" + context.getBean("service", Service.class).describe()
                        + "|" + held.describe());
                System.out.println("DEPENDENT="+java.util.Arrays.asList(context.getBeanFactory().getDependentBeans("dep")).contains("service"));
                System.out.println("NOTES="+Class.forName("com.onurkat.reclazz.ui.RestartLedger",true,ClassLoader.getSystemClassLoader()).getMethod("size").invoke(null));
                if ("cache".equals(System.getProperty("test.mode"))) {
                    var manager=context.getBean(org.springframework.cache.CacheManager.class);
                    System.out.println("NEWCACHE="+(manager.getCache("new").get(org.springframework.cache.interceptor.SimpleKey.EMPTY)!=null));
                }
                if ("override".equals(System.getProperty("test.mode"))) {
                    var fresh=new GenericApplicationContext();
                    AnnotationConfigUtils.registerAnnotationConfigProcessors(fresh);
                    var r=new XmlBeanDefinitionReader(fresh);r.setValidating(false);r.loadBeanDefinitions(new FileSystemResource(System.getProperty("defs")));
                    fresh.refresh();
                    System.out.println("FRESH="+fresh.getBean("service",Service.class).describe());
                    fresh.close();
                }
                while (true) Thread.sleep(100);
            }
        }
        """;
}
