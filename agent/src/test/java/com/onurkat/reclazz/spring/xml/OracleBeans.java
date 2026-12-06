/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import java.util.*;

/**
 * The kinds of beans SAP Commerce and Spring projects declare in XML, for the restart oracle:
 * plain services, list and map holders, holders that derive state when they start
 * (InitializingBean, @PostConstruct, init-method), registries that collect by type, autowired
 * collections, constructor injection and a FactoryBean. Only state, no behaviour.
 */
public final class OracleBeans {
    private OracleBeans() { }

    public interface Step { }
    public static class StepA implements Step {
        String label = "a";
        public void setLabel(String label) { this.label = label; }
    }
    public static class StepB implements Step {
        String label = "b";
        public void setLabel(String label) { this.label = label; }
    }
    /** A subclass of StepA: a class swap a list typed to StepA still accepts. */
    public static class StepA2 extends StepA { }

    public static class Dep {
        String id = "dep";
        public void setId(String id) { this.id = id; }
    }

    public static class Service {
        String name = "default";
        int count;
        Dep dep;
        Step step;
        List<Step> steps;
        Map<String, Step> table;
        public void setName(String name) { this.name = name; }
        public void setCount(int count) { this.count = count; }
        public void setDep(Dep dep) { this.dep = dep; }
        public void setStep(Step step) { this.step = step; }
        public void setSteps(List<Step> steps) { this.steps = steps; }
        public void setTable(Map<String, Step> table) { this.table = table; }
    }
    /** A service that replaces another by class, as projects override platform beans. */
    public static class CustomService extends Service { }

    /** A list of something no registry collects, as a converter's populators are. */
    public static class DepListHolder {
        List<Dep> deps = new ArrayList<>();
        public void setDeps(List<Dep> deps) { this.deps = deps; }
    }

    /** Injected by name through @Resource, as SAP Commerce controllers take their facades. */
    public static class ResourceUser {
        @javax.annotation.Resource(name = "checkoutFacade") Service service;
    }

    /** Holds something given as an inner bean. */
    public static class InnerHolder {
        Object inner;
        public void setInner(Object inner) { this.inner = inner; }
    }

    /** Holds a service by name, as facades and controllers do. */
    public static class ServiceUser {
        Service service;
        public void setService(Service service) { this.service = service; }
    }

    public static class ListHolder {
        List<Step> steps = new ArrayList<>();
        public void setSteps(List<Step> steps) { this.steps = steps; }
    }

    /** Derives state from its list when it starts. */
    public static class InitHolder implements org.springframework.beans.factory.InitializingBean {
        List<Step> steps = new ArrayList<>();
        int size = -1;
        public void setSteps(List<Step> steps) { this.steps = steps; }
        @Override public void afterPropertiesSet() { size = steps.size(); }
    }

    public static class PostConstructHolder {
        List<Step> steps = new ArrayList<>();
        int size = -1;
        public void setSteps(List<Step> steps) { this.steps = steps; }
        @javax.annotation.PostConstruct public void start() { size = steps.size(); }
    }

    public static class InitMethodHolder {
        String label = "x";
        String started;
        public void setLabel(String label) { this.label = label; }
        public void start() { started = label; }
    }

    /** Collects every Step once, when it starts, as SAP Commerce registries do. */
    public static class Registry implements org.springframework.context.ApplicationContextAware {
        List<String> names;
        @Override public void setApplicationContext(org.springframework.context.ApplicationContext context) {
            names = new ArrayList<>(new TreeSet<>(context.getBeansOfType(Step.class).keySet()));
        }
    }

    public static class AutowiredConsumer {
        @org.springframework.beans.factory.annotation.Autowired(required = false) List<Step> steps;
    }

    public static class CtorHolder {
        final String name;
        final Dep dep;
        final String extra;
        public CtorHolder(String name, Dep dep) { this(name, dep, null); }
        public CtorHolder(String name) { this(name, null, null); }
        public CtorHolder(String name, Dep dep, String extra) { this.name = name; this.dep = dep; this.extra = extra; }
    }

    public static class Composite {
        final List<Step> steps;
        Composite(List<Step> steps) { this.steps = steps; }
    }
    public static class CompositeFactory implements org.springframework.beans.factory.FactoryBean<Composite> {
        List<Step> steps = new ArrayList<>();
        public void setSteps(List<Step> steps) { this.steps = steps; }
        @Override public Composite getObject() { return new Composite(new ArrayList<>(steps)); }
        @Override public Class<?> getObjectType() { return Composite.class; }
    }
}
