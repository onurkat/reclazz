/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.example;

import de.hybris.platform.servicelayer.event.impl.AbstractEventListener;
import de.hybris.platform.servicelayer.cluster.ClusterService;
import de.hybris.platform.servicelayer.tenant.TenantService;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
import org.springframework.context.ApplicationListener;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.FileSystemResource;

/** Opt-in actual SDK XML regression. Synthetic services here are NOT live tenant proof. */
public class XmlListenerApp {
    static final Map<String,Integer> added=new HashMap<>(), controls=new HashMap<>();
    public static class Listener extends AbstractEventListener<ProbeEvent> {
        public void startupOnly() {}
        protected void onEvent(ProbeEvent event){added.merge(event.nonce,1,Integer::sum);}
    }
    public static class CustomLifecycle extends AbstractEventListener<ProbeEvent> {
        public void afterPropertiesSet(){throw new AssertionError("custom lifecycle must be refused");}
        protected void onEvent(ProbeEvent event){added.merge(event.nonce,1,Integer::sum);}
    }
    public static class CustomConstructor extends AbstractEventListener<ProbeEvent> {
        private final Object resource=new Object();
        protected void onEvent(ProbeEvent event){added.merge(event.nonce,1,Integer::sum);}
    }
    /** Written the way projects write listeners: the platform template as parent and its own service. */
    public static class ProjectListener extends AbstractEventListener<ProbeEvent> {
        private static final java.util.logging.Logger LOG = java.util.logging.Logger.getLogger(ProjectListener.class.getName());
        private Object helper;
        public void setHelper(Object helper){this.helper=helper;}
        protected void onEvent(ProbeEvent event){if(helper!=null)added.merge(event.nonce,1,Integer::sum);}
    }
    public static class AnnotatedListener extends AbstractEventListener<ProbeEvent> {
        @jakarta.annotation.PostConstruct public void start(){throw new AssertionError("annotated callback must be refused");}
        protected void onEvent(ProbeEvent event){added.merge(event.nonce,1,Integer::sum);}
    }
    public static class OrdinaryInit implements InitializingBean {
        public void afterPropertiesSet(){throw new AssertionError("ordinary lifecycle must be refused");}
    }
    public static class Control implements ApplicationListener<ProbeEvent> {
        public void onApplicationEvent(ProbeEvent event){controls.merge(event.nonce,1,Integer::sum);}
    }
    static final String HEAD="<beans xmlns=\"http://www.springframework.org/schema/beans\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xsi:schemaLocation=\"http://www.springframework.org/schema/beans http://www.springframework.org/schema/beans/spring-beans.xsd\">";
    static String definition(Class<?> type){return "<bean id='newListener' class='"+type.getName()+"'><property name='tenantService' ref='tenantService'/><property name='clusterService' ref='clusterService'/></bean>";}
    static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    static <T> T service(Class<T> type){
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},(p,m,a)->switch(m.getName()){
            case "getCurrentTenantId" -> "junit"; case "getClusterIslandId" -> 0L;
            case "getClusterId" -> 0; case "getClusterGroups" -> Collections.emptyList();
            case "hashCode" -> System.identityHashCode(p);case "equals" -> p==a[0];case "toString" -> "local SDK mechanics service";
            default -> throw new UnsupportedOperationException(m.getName());
        }));
    }
    static GenericApplicationContext baseline(Path xml,boolean observed)throws Exception{
        return baseline(xml, observed, new DefaultListableBeanFactory(), "");
    }
    static GenericApplicationContext baseline(Path xml, boolean observed, DefaultListableBeanFactory factory,
                                               String existingListener) throws Exception {
        Files.writeString(xml,HEAD+existingListener+"<bean id='control' class='"+Control.class.getName()+"'/>"
                +"<bean id='abstractEventListener' class='de.hybris.platform.servicelayer.event.impl.AbstractEventListener' abstract='true'>"
                +"<property name='tenantService' ref='tenantService'/><property name='clusterService' ref='clusterService'/></bean>"
                +"<bean id='helper' class='java.lang.Object'/></beans>");
        var context=new GenericApplicationContext(factory);
        context.getBeanFactory().registerSingleton("tenantService",service(TenantService.class));
        context.getBeanFactory().registerSingleton("clusterService",service(ClusterService.class));
        var reader=new XmlBeanDefinitionReader(context.getDefaultListableBeanFactory());var resource=new FileSystemResource(xml);
        if(observed)Class.forName("com.onurkat.reclazz.platform.SpringXmlAliases").getMethod("begin",Object.class,Object.class).invoke(null,reader,resource);
        reader.loadBeanDefinitions(resource);
        if(observed)Class.forName("com.onurkat.reclazz.platform.SpringXmlResources").getMethod("record",Object.class,Object.class).invoke(null,reader,resource);
        context.refresh();return context;
    }
    static void reload(GenericApplicationContext context,Path xml,boolean hybris)throws Exception{
        Class<?> platform=Class.forName("com.onurkat.reclazz.platform.PlatformContext");
        Class<?> id=Class.forName("com.onurkat.reclazz.platform.PlatformContext$Platform");
        Object kind=id.getField(hybris?"HYBRIS":"GENERIC").get(null);
        Object proxy=Proxy.newProxyInstance(platform.getClassLoader(),new Class<?>[]{platform},(p,m,a)->switch(m.getName()){
            case "getApplicationContext" -> context;case "getPlatformId" -> kind;
            case "hashCode" -> System.identityHashCode(p);case "equals" -> p==a[0];
            case "toString" -> "local SDK platform adapter";default -> null;
        });
        Class<?> reloader=Class.forName("com.onurkat.reclazz.spring.xml.SpringXmlReloader");
        reloader.getMethod("reload",Path.class).invoke(reloader.getConstructor(platform).newInstance(proxy),xml);
    }
    static void append(Path xml,String bean)throws Exception{Files.writeString(xml,Files.readString(xml).replace("</beans>",bean+"</beans>"));}
    static void publish(GenericApplicationContext context,int count){
        String nonce=UUID.randomUUID().toString();context.publishEvent(new ProbeEvent(nonce));
        check(controls.getOrDefault(nonce,0)==1,"existing control expected1");
        check(added.getOrDefault(nonce,0)==count,"new delivery expected"+count+" got"+added.getOrDefault(nonce,0));
    }
    static void absent(GenericApplicationContext context){check(!context.containsBeanDefinition("newListener")&&context.getBeanFactory().getSingleton("newListener")==null,"partial new definition/singleton remains");}
    static void processors(GenericApplicationContext context,boolean proxy,boolean fail){
        var list=context.getDefaultListableBeanFactory().getBeanPostProcessors();int position=-1;
        for(int i=0;i<list.size();i++)if(list.get(i).getClass().getName().equals("org.springframework.context.support.ApplicationListenerDetector"))position=i;
        check(position>=0,"native detector missing");
        if(proxy)list.add(position,new BeanPostProcessor(){
            public Object postProcessAfterInitialization(Object bean,String name){
                if(!name.equals("newListener"))return bean;
                return Proxy.newProxyInstance(bean.getClass().getClassLoader(),new Class<?>[]{ApplicationListener.class},(p,m,a)->switch(m.getName()){
                    case "onApplicationEvent" -> {if(a[0] instanceof ProbeEvent event)((Listener)bean).onApplicationEvent(event);yield null;}
                    case "hashCode" -> System.identityHashCode(p);case "equals" -> p==a[0];case "toString" -> "synthetic listener proxy";
                    default -> throw new UnsupportedOperationException(m.getName());
                });
            }
        });
        if(fail)context.getBeanFactory().addBeanPostProcessor(new BeanPostProcessor(){
            public Object postProcessAfterInitialization(Object bean,String name){if(name.equals("newListener"))throw new IllegalStateException("synthetic failure after detector");return bean;}
        });
    }
    public static class FailingRemovalFactory extends DefaultListableBeanFactory {
        boolean failOnce;
        @Override public void removeBeanDefinition(String name) {
            super.removeBeanDefinition(name);
            if (failOnce && name.equals("newListener")) {
                failOnce = false;
                throw new IllegalStateException("synthetic failure after definition removal");
            }
        }
    }

    static void exerciseRemoval(Path xml) throws Exception {
        Path otherXml = xml.resolveSibling("other-owner-spring.xml");
        String sibling = definition(Listener.class).replace("id='newListener'", "id='startupListener' init-method='startupOnly'");
        var factory = new FailingRemovalFactory();
        var otherFactory = new FailingRemovalFactory();
        try (var owner = baseline(xml, true, factory, sibling); var other = baseline(otherXml, true, otherFactory, "")) {
            String otherOriginal = Files.readString(otherXml);
            String original = Files.readString(xml);
            append(xml, definition(Listener.class));
            reload(owner, xml, true);
            append(otherXml, definition(Listener.class));
            reload(other, otherXml, true);
            publish(owner, 2);
            publish(other, 1);
            Object expected = factory.getSingleton("newListener");
            check(expected != null, "missing admitted listener");
            factory.failOnce = true;
            Files.writeString(xml, original);
            reload(owner, xml, true);
            check(!factory.failOnce, "listener removal never reached definition removal");
            check(factory.getSingleton("newListener") == expected, "rollback did not restore original singleton");
            publish(owner, 2);
            publish(other, 1);

            reload(owner, xml, true);
            absent(owner);
            publish(owner, 1);
            publish(other, 1);
            Object startup = factory.getSingleton("startupListener");
            Files.writeString(xml, original.replace(sibling, ""));
            reload(owner, xml, true);
            check(startup != null && factory.getSingleton("startupListener") == startup, "unsupported startup listener removed");
            publish(owner, 1);

            var otherListener = (Listener) otherFactory.getSingleton("newListener");
            other.removeApplicationListener(otherListener);
            otherFactory.failOnce = true;
            Files.writeString(otherXml, otherOriginal);
            reload(other, otherXml, true);
            publish(other, 0);
            check(otherFactory.failOnce && otherFactory.getSingleton("newListener") == otherListener,
                    "already unregistered listener was altered by removal or rollback");
        } finally {
            Files.deleteIfExists(otherXml);
        }
    }

    private static final String NATIVE_CASTER = "<bean id='applicationEventMulticaster' "
            + "class='de.hybris.platform.servicelayer.event.impl.HybrisApplicationEventMulticaster'/>";
    private static final Map<String,Integer> replacementCalls = new HashMap<>();

    public static class Replacement extends AbstractEventListener<ProbeEvent> {
        protected void onEvent(ProbeEvent event) { replacementCalls.merge(event.nonce, 1, Integer::sum); }
    }

    private static void deliveries(GenericApplicationContext context, int a, int b) {
        String nonce = UUID.randomUUID().toString();
        context.publishEvent(new ProbeEvent(nonce));
        int actualA = added.getOrDefault(nonce, 0);
        int actualB = replacementCalls.getOrDefault(nonce, 0);
        int control = controls.getOrDefault(nonce, 0);
        check(actualA == a && actualB == b && control == 1, "expected A/B/control " + a + "/" + b
                + "/1, observed " + actualA + "/" + actualB + "/" + control);
    }

    public static class TenantAware extends AbstractEventListener<ProbeEvent> implements de.hybris.platform.core.TenantListener {
        public void afterTenantStartUp(de.hybris.platform.core.Tenant tenant) { }
        public void beforeTenantShutDown(de.hybris.platform.core.Tenant tenant) { }
        public void afterSetActivateSession(de.hybris.platform.core.Tenant tenant) { }
        public void beforeUnsetActivateSession(de.hybris.platform.core.Tenant tenant) { }
        protected void onEvent(ProbeEvent event) { added.merge(event.nonce, 1, Integer::sum); }
    }

    public static class Holder {
        private Listener listener;
        public void setListener(Listener listener) { this.listener = listener; }
        public Listener getListener() { return listener; }
    }

    private static void referencedStartupListenerSurvives(Path xml) throws Exception {
        String a = definition(Listener.class);
        for (String reason : List.of("alias", "dependent", "foreign registration", "foreign multicaster", "custom init", "custom destroy", "lazy", "prototype", "tenant listener", "custom caster")) {
            String bean = switch (reason) {
                case "custom init" -> a.replace("<bean ", "<bean init-method='startupOnly' ");
                case "tenant listener" -> definition(TenantAware.class);
                case "custom destroy" -> a.replace("<bean ", "<bean destroy-method='startupOnly' ");
                case "prototype" -> a.replace("<bean ", "<bean scope='prototype' ");
                case "lazy" -> a.replace("<bean ", "<bean lazy-init='true' ");
                default -> a;
            };
            String caster = reason.equals("custom caster") ? "" : NATIVE_CASTER;
            String alias = reason.equals("alias") ? "<alias name='newListener' alias='alternative'/>" : "";
            String holder = reason.equals("dependent") ? "<bean id='holder' class='" + Holder.class.getName()
                    + "'><property name='listener' ref='newListener'/></bean>" : "";
            var factory = new DefaultListableBeanFactory();
            try (var owner = baseline(xml, true, factory, caster + bean + alias + holder);
                 var other = new GenericApplicationContext()) {
                other.refresh();
                Object original = factory.getSingleton("newListener");
                if (reason.equals("dependent"))
                    check(((Holder) factory.getSingleton("holder")).getListener() == original, "holder not wired");
                var registry = Class.forName("com.onurkat.reclazz.platform.ApplicationContextHolder");
                if (reason.startsWith("foreign ")) {
                    if (reason.equals("foreign registration")) other.addApplicationListener((Listener) original);
                    else other.getBean("applicationEventMulticaster", org.springframework.context.event.ApplicationEventMulticaster.class)
                            .addApplicationListener((Listener) original);
                    registry.getMethod("register", Object.class).invoke(null, other);
                }
                try {
                    Files.writeString(xml, Files.readString(xml).replace(bean, ""));
                    reload(owner, xml, true);
                    check(factory.containsBeanDefinition("newListener") && factory.getSingleton("newListener") == original,
                            "unsupported " + reason + " removal mutated the listener");
                    deliveries(owner, 1, 0);
                } finally {
                    if (reason.startsWith("foreign ")) registry.getMethod("clear").invoke(null);
                }
            }
        }
    }

    private static void failedReplacementCreationRestoresStartupListener(Path xml) throws Exception {
        String a = definition(Listener.class);
        var factory = new DefaultListableBeanFactory();
        try (var owner = baseline(xml, true, factory, NATIVE_CASTER + a)) {
            Object original = factory.getSingleton("newListener");
            processors(owner, false, true);
            Files.writeString(xml, Files.readString(xml).replace(a, definition(Replacement.class)));
            reload(owner, xml, true);
            check(factory.getSingleton("newListener") == original, "failed new creation lost startup listener");
            deliveries(owner, 1, 0);
        }
    }

    private static void listenerSwapFailureRestoresOriginalDelivery(Path xml) throws Exception {
        String a = definition(Listener.class);
        var firstFactory = new DefaultListableBeanFactory();
        var secondFactory = new FailingRemovalFactory();
        var registry = Class.forName("com.onurkat.reclazz.platform.ApplicationContextHolder");
        try (var first = baseline(xml, true, firstFactory, NATIVE_CASTER + a);
             var second = baseline(xml, true, secondFactory, NATIVE_CASTER + a)) {
            registry.getMethod("register", Object.class).invoke(null, first);
            registry.getMethod("register", Object.class).invoke(null, second);
            Object oldFirst = firstFactory.getSingleton("newListener"), oldSecond = secondFactory.getSingleton("newListener");
            secondFactory.failOnce = true;
            Files.writeString(xml, Files.readString(xml).replace(a, definition(Replacement.class)));
            reload(first, xml, true);
            check(!secondFactory.failOnce, "second owner rollback not exercised");
            check(firstFactory.getSingleton("newListener") == oldFirst && secondFactory.getSingleton("newListener") == oldSecond,
                    "rollback lost the original singleton");
            deliveries(first, 1, 0);
            deliveries(second, 1, 0);
            reload(first, xml, true);
            deliveries(first, 0, 1);
            deliveries(second, 0, 1);
        } finally {
            registry.getMethod("clear").invoke(null);
        }
    }

    private static void startupListenerRemovalStopsDelivery(Path xml) throws Exception {
        String a = definition(Listener.class);
        try (var owner = baseline(xml, true, new DefaultListableBeanFactory(), NATIVE_CASTER + a)) {
            deliveries(owner, 1, 0);
            Files.writeString(xml, Files.readString(xml).replace(a, ""));
            reload(owner, xml, true);
            deliveries(owner, 0, 0);
            absent(owner);
        }
    }

    private static void startupListenerReplacementPublishesOnlyB(Path xml) throws Exception {
        String a = definition(Listener.class);
        try (var owner = baseline(xml, true, new DefaultListableBeanFactory(), NATIVE_CASTER + a)) {
            deliveries(owner, 1, 0);
            Files.writeString(xml, Files.readString(xml).replace(a, definition(Replacement.class)));
            reload(owner, xml, true);
            deliveries(owner, 0, 1);
            Object b = owner.getBeanFactory().getSingleton("newListener");
            check(b instanceof Replacement, "replacement singleton missing");
            Files.writeString(xml, Files.readString(xml));
            reload(owner, xml, true);
            deliveries(owner, 0, 1);
            check(b == owner.getBeanFactory().getSingleton("newListener"), "resave replaced listener");
        }
    }

    public static void main(String[] args)throws Exception{
        Path xml=Path.of(args[0]);int cases=0;
        List<String> failures = new ArrayList<>();
        try { startupListenerRemovalStopsDelivery(xml); }
        catch (AssertionError failure) { failures.add("startupListenerRemovalStopsDelivery: " + failure.getMessage()); }
        try { startupListenerReplacementPublishesOnlyB(xml); }
        catch (AssertionError failure) { failures.add("startupListenerReplacementPublishesOnlyB: " + failure.getMessage()); }
        check(failures.isEmpty(), String.join(System.lineSeparator(), failures));
        cases += 2;
        referencedStartupListenerSurvives(xml);
        listenerSwapFailureRestoresOriginalDelivery(xml);
        failedReplacementCreationRestoresStartupListener(xml);
        cases += 12;
        try {
            try(var context=baseline(xml,true)){
                append(xml,definition(Listener.class));reload(context,xml,true);publish(context,1);
                Object first=context.getBeanFactory().getSingleton("newListener");check(first!=null,"native singleton absent");
                Files.writeString(xml,Files.readString(xml));reload(context,xml,true);publish(context,1);
                check(first==context.getBeanFactory().getSingleton("newListener"),"identical save replaced listener");cases++;
                System.out.println("PASS first and identical second save: control1/new1 each");
            }
            for(boolean proxy:List.of(false,true))try(var context=baseline(xml,true)){
                processors(context,proxy,true);var before=new ArrayList<>(context.getDefaultListableBeanFactory().getBeanPostProcessors());
                append(xml,definition(Listener.class));reload(context,xml,true);absent(context);publish(context,0);
                check(before.equals(context.getDefaultListableBeanFactory().getBeanPostProcessors()),"temporary capture processor remains/order changed");cases++;
                System.out.println("PASS post-detector failed creation cleanup proxy="+proxy+": control1/new0");
            }
            try(var context=baseline(xml,true)){
                processors(context,true,false);var before=new ArrayList<>(context.getDefaultListableBeanFactory().getBeanPostProcessors());
                append(xml,definition(Listener.class));reload(context,xml,true);absent(context);publish(context,0);
                check(before.equals(context.getDefaultListableBeanFactory().getBeanPostProcessors()),"capture remains");cases++;
                System.out.println("PASS successful proxy construction refused and exact registration removed");
            }
            for(Class<?> type:List.of(CustomLifecycle.class,CustomConstructor.class,OrdinaryInit.class))try(var context=baseline(xml,true)){
                append(xml,definition(type));reload(context,xml,true);absent(context);publish(context,0);cases++;
                System.out.println("PASS unsafe lifecycle/construction refused: "+type.getSimpleName());
            }
            for(boolean observed:List.of(false,true))try(var context=baseline(xml,observed)){
                append(xml,definition(Listener.class));reload(context,xml,false);absent(context);publish(context,0);cases++;
                System.out.println("PASS generic platform no SAP allowance observed="+observed);
            }
            try(var context=baseline(xml,false)){
                append(xml,definition(Listener.class));reload(context,xml,true);absent(context);publish(context,0);cases++;
                System.out.println("PASS unobserved owner no SAP allowance");
            }
            Path other=xml.resolveSibling("other-spring.xml");
            try(var actual=baseline(xml,true);var wrong=baseline(other,true)){
                append(xml,definition(Listener.class));reload(wrong,xml,true);absent(wrong);absent(actual);publish(wrong,0);cases++;
                System.out.println("PASS wrong captured owner cannot confer admission");
            } finally {Files.deleteIfExists(other);}
            try(var context=baseline(xml,true)){
                append(xml,definition(Listener.class));reload(context,xml,true);publish(context,1);
                Object original=context.getBeanFactory().getSingleton("newListener");
                context.getBeanFactory().registerSingleton("otherClusterService",service(ClusterService.class));
                Files.writeString(xml,Files.readString(xml).replace("ref='clusterService'","ref='otherClusterService'"));
                reload(context,xml,true);publish(context,1);
                check(original==context.getBeanFactory().getSingleton("newListener"),"existing listener mutation replaced registration");cases++;
                System.out.println("PASS changed existing listener remains refused and registered once");
            }
            try(var context=baseline(xml,true)){
                append(xml,"<bean id='newListener' class='"+ProjectListener.class.getName()+"' parent='abstractEventListener'>"
                        +"<property name='helper' ref='helper'/></bean>");
                reload(context,xml,true);publish(context,1);
                check(context.getBeanFactory().getSingleton("newListener")!=null,"template listener not created");cases++;
                System.out.println("PASS listener with the platform template as parent and its own property: control1/new1");
            }
            try(var context=baseline(xml,true)){
                append(xml,"<bean id='newListener' class='"+AnnotatedListener.class.getName()+"' parent='abstractEventListener'/>");
                reload(context,xml,true);absent(context);publish(context,0);cases++;
                System.out.println("PASS listener with an annotated callback refused");
            }
            exerciseRemoval(xml); cases++;
            System.out.println("PASS exact listener removal, alternate owner, unsupported sibling and rollback");
            System.out.println(cases+" SDK XML listener cases PASS; real tenant lifecycle UNVERIFIED here");
        } finally {Files.deleteIfExists(xml);}
    }
}
