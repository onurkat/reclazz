/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.bootstrap.AddedOperationBridge;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;
import com.onurkat.reclazz.util.Reflect;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.ref.WeakReference;
import java.lang.reflect.*;
import java.util.*;

/** Reflective adapter for Spring-owned transaction/cache interceptors on added singleton methods. */
public final class SpringAddedOperations {
    static final String TX_ADVISOR = "org.springframework.transaction.interceptor.BeanFactoryTransactionAttributeSourceAdvisor";
    static final String CACHE_ADVISOR = "org.springframework.cache.interceptor.BeanFactoryCacheOperationSourceAdvisor";
    // AspectJAware is what <aop:config> registers (SAP Commerce core and OCC contexts);
    // AnnotationAware extends it. Their extra XML/aspect advisors are candidates like any
    // other: one that matches an added method refuses it before the body runs.
    private static final Set<String> CREATORS = Set.of(
            "org.springframework.aop.framework.autoproxy.InfrastructureAdvisorAutoProxyCreator",
            "org.springframework.aop.aspectj.autoproxy.AspectJAwareAdvisorAutoProxyCreator",
            "org.springframework.aop.aspectj.annotation.AnnotationAwareAspectJAutoProxyCreator");
    private static final ClassValue<State> states = new ClassValue<>() {
        @Override protected State computeValue(Class<?> type) { return new State(type); }
    };
    private SpringAddedOperations() { }

    public static Set<String> publish(Class<?> owner, byte[] bytes, MethodHandles.Lookup lookup,
                                      List<Object> contexts) throws Exception {
        State state = states.get(owner);
        var plan = AddedOperationMetadata.create(owner, bytes, lookup, state.active);
        state.advised = plan.entries().stream().anyMatch(AddedOperationMetadata.Entry::advised);
        if (!plan.operations() && !state.active) return Set.of();
        state.active = true;
        state.contexts = contexts.stream().map(WeakReference::new).toList();
        state.discover(); // Capture identities before the ordinary bean refresh can replace them.
        state.clearMetadataCaches();
        state.metadata = plan.entries().stream().map(AddedOperationMetadata.Entry::method).toList();
        Map<String, AddedOperationBridge.Invocation> routes = new HashMap<>();
        Set<String> covered = new HashSet<>();
        for (var entry : plan.entries()) {
            routes.put(entry.key(), (receiver, args, direct) -> state.invoke(entry, receiver, args, direct));
            // Unsupported async method shapes still need the scan warning.
            if (!entry.async() || entry.reason() == null)
                covered.add(entry.method().getName() + org.objectweb.asm.Type.getMethodDescriptor(entry.method()));
        }
        for (String removed : state.keys) routes.putIfAbsent(removed, (receiver, args, direct) -> {
            throw refused(owner.getName() + "." + removed, "operation method was removed");
        });
        state.keys = Set.copyOf(routes.keySet());
        AddedOperationBridge.publish(owner, routes);
        reportAtSave(owner, plan, state);
        return Set.copyOf(covered);
    }

    /**
     * A refusal the saved bytes or the captured bean already decide belongs on
     * this save's receipt, not on the first call: the developer sees "restart"
     * when saving instead of a success followed by a failing request. The
     * subject and reason match the call-time note, so the ledger keeps one entry.
     */
    private static void reportAtSave(Class<?> owner, AddedOperationMetadata.Plan plan, State state) {
        List<Binding> bindings;
        synchronized (state) { bindings = List.copyOf(state.bindings); }
        for (var entry : plan.entries()) {
            boolean bound = false;
            for (Binding binding : bindings) {
                Object context = binding.context.get();
                if (binding.bean.get() == null || context == null || !active(context)) continue;
                bound = true;
                String reason = binding.reason != null ? binding.reason : entry.reason();
                if (reason == null)
                    reason = creatorRefusal(binding.factory.get(), entry.transaction() || entry.cache() || entry.security());
                if (reason == null && secured(entry) && !hasSecuredAdvisor(binding.factory.get()))
                    reason = "@Secured on an added method needs Spring Security 6 method security with secured support (securedEnabled or secured-enabled)";
                if (reason != null) noteAtSave(owner.getName() + "." + entry.method().getName() + " [" + binding.name + "]", reason);
            }
            if (!bound && entry.reason() != null) noteAtSave(owner.getName() + "." + entry.method().getName(), entry.reason());
        }
    }
    // A closed context (a stopped or reloaded web application) is kept until
    // collected; nothing calls through it, so it decides nothing about this save.
    private static boolean active(Object context) {
        try { return (boolean) call(context, "isActive"); } catch (Exception unreadable) { return false; }
    }
    private static boolean secured(AddedOperationMetadata.Entry entry) {
        return (SpringModernSecurityAdvice.requiredPolicies(entry.method()) & SpringModernSecurityAdvice.SECURED) != 0;
    }
    /**
     * The call-time auto-proxy creator checks, read once when saving: a method with no
     * operation advice runs without a creator, anything else needs exactly one standard one.
     */
    static String creatorRefusal(Object factory, boolean operationAdvice) {
        if (factory == null) return null;
        try {
            Class<?> creatorType = Class.forName("org.springframework.aop.framework.autoproxy.AbstractAdvisorAutoProxyCreator",
                    false, factory.getClass().getClassLoader());
            String[] names = (String[]) call(factory, "getBeanNamesForType",
                    new Class<?>[]{Class.class, boolean.class, boolean.class}, creatorType, false, false);
            if (names.length == 0 && !operationAdvice) return null;
            if (names.length != 1) return "expected one operation auto-proxy creator";
            Object creator = call(factory, "getBean", new Class<?>[]{String.class}, names[0]);
            return CREATORS.contains(creator.getClass().getName()) ? null : "custom auto-proxy creator";
        } catch (Exception | LinkageError unreadable) {
            return null; // the call-time checks still refuse it
        }
    }
    private static boolean hasSecuredAdvisor(Object factory) {
        if (factory == null) return true; // gone: nothing will call it
        try {
            // The candidate advisors the call itself is matched against, as the
            // application's auto-proxy creator finds them (an advisor a FactoryBean
            // makes, as Spring XML <method-security> does, included).
            Class<?> creatorType = Class.forName("org.springframework.aop.framework.autoproxy.AbstractAdvisorAutoProxyCreator",
                    false, factory.getClass().getClassLoader());
            String[] names = (String[]) call(factory, "getBeanNamesForType",
                    new Class<?>[]{Class.class, boolean.class, boolean.class}, creatorType, false, false);
            if (names.length != 1) return true; // the call-time checks refuse it with their own reason
            Object creator = call(factory, "getBean", new Class<?>[]{String.class}, names[0]);
            for (Object advisor : (List<?>) inherited(creator, "findCandidateAdvisors").invoke(creator))
                if (SpringModernSecurityAdvice.securedAdvisor(advisor)) return true;
            return false;
        } catch (Exception unreadable) {
            return true; // the call-time checks still refuse it
        }
    }
    private static void noteAtSave(String subject, String reason) {
        if (RestartLedger.noteOnce(subject, reason))
            StatusReporter.warn("Added Spring operation refused for " + subject + ": " + reason);
    }

    /**
     * Whether the last save of {@code owner} added a public method that takes
     * transaction, cache, security or async advice of its own. A class whose
     * added methods are all plain has no companion operation metadata to doubt.
     */
    public static boolean addedMethodsNeedAdvice(Class<?> owner) {
        return owner != null && states.get(owner).advised;
    }

    /** Check the original managed receiver identities before any of the three saved classes changes. */
    public static String interfaceReceiverRefusal(Class<?> contract, Class<?> implementation, List<Object> contexts,
                                                  List<SpringJdkServiceReceiver> jdkReceivers, boolean stableTargetType)
            throws ReflectiveOperationException {
        boolean found = false;
        for (Object context : contexts) {
            Object factory = SpringBeans.getBeanFactory(context);
            if (factory == null) continue;
            ClassLoader loader = context.getClass().getClassLoader();
            Class<?> advised = Class.forName("org.springframework.aop.framework.Advised", false, loader);
            Method singleton = factory.getClass().getMethod("getSingleton", String.class);
            boolean ownsReceiver = false;
            boolean allJdk = true;
            for (String name : (String[]) factory.getClass().getMethod("getSingletonNames").invoke(factory)) {
                Object bean = singleton.invoke(factory, name);
                if (!contract.isInstance(bean)) continue;
                boolean jdk = Proxy.isProxyClass(bean.getClass());
                allJdk &= jdk;
                if (jdk && (!advised.isInstance(bean) || Proxy.getInvocationHandler(bean).getClass()
                        != Class.forName("org.springframework.aop.framework.JdkDynamicAopProxy", false, loader)))
                    return "opaque interface proxy";
                if (advised.isInstance(bean)) {
                    if ((boolean) advised.getMethod("isFrozen").invoke(bean)) return "frozen proxy";
                    Object source = advised.getMethod("getTargetSource").invoke(bean);
                    if (!source.getClass().getName().equals("org.springframework.aop.target.SingletonTargetSource"))
                        return "dynamic or custom target source";
                    Object target = source.getClass().getMethod("getTarget").invoke(source);
                    if (target == null || target.getClass() != implementation) return "unknown proxy target";
                    Object[] advisors = (Object[]) advised.getMethod("getAdvisors").invoke(bean);
                    for (Object advisor : advisors) {
                        if (!supported(advisor) || (jdk && !SpringJdkServiceReceiver.standardAdvisor(advisor)))
                            return "additional proxy advisor " + advisor.getClass().getSimpleName();
                    }
                    if (jdk) {
                        Class<?> advisorType = Class.forName("org.springframework.aop.Advisor", false, loader);
                        for (Object advisor : advisors) {
                            String refusal = interceptorRefusal(advisor, advisorType.getMethod("getAdvice").invoke(advisor));
                            if (refusal != null) return refusal;
                        }
                    }
                    if (jdk) jdkReceivers.add(new SpringJdkServiceReceiver(bean, target, source, advised, advisors));
                } else if (bean.getClass() != implementation) {
                    return "opaque proxy or additional implementation";
                }
                ownsReceiver = true;
            }
            if (ownsReceiver) {
                Class<?> advisorType = Class.forName("org.springframework.aop.Advisor", false, loader);
                String[] names = (String[]) factory.getClass()
                        .getMethod("getBeanNamesForType", Class.class, boolean.class, boolean.class)
                        .invoke(factory, advisorType, true, false);
                for (String name : names) {
                    Object candidate = singleton.invoke(factory, name);
                    if (candidate == null || (!supported(candidate)
                            && !(allJdk && stableTargetType && excludesJdkImplementation(candidate, implementation, loader))))
                        return "additional candidate advisor " + name;
                }
                found = true;
            }
        }
        return found ? null : "no managed singleton receiver";
    }

    private static final class State {
        final Class<?> owner;
        final List<Binding> bindings = new ArrayList<>();
        volatile List<WeakReference<Object>> contexts = List.of();
        volatile Set<String> keys = Set.of();
        boolean active;
        volatile boolean advised;
        List<Method> metadata = List.of();
        State(Class<?> owner) { this.owner = owner; }

        synchronized void discover() throws Exception {
            bindings.removeIf(b -> b.bean.get() == null || b.context.get() == null);
            for (var reference : contexts) {
                Object context = reference.get();
                if (context == null || !(boolean) call(context, "isActive")) continue;
                Object factory = SpringBeans.getBeanFactory(context);
                if (factory == null) continue;
                ClassLoader loader = context.getClass().getClassLoader();
                Class<?> advised = Class.forName("org.springframework.aop.framework.Advised", false, loader);
                for (String name : (String[]) call(factory, "getSingletonNames")) {
                    Object bean = call(factory, "getSingleton", new Class<?>[]{String.class}, name);
                    if (bean == null || !owner.isInstance(bean)) continue;
                    bindings.removeIf(b -> b.bean.get() == bean);
                    Object target = bean;
                    String reason = null;
                    if (advised.isInstance(bean)) {
                        Object source = advised.getMethod("getTargetSource").invoke(bean);
                        if ((boolean) advised.getMethod("isFrozen").invoke(bean)) reason = "frozen proxy";
                        else if (!source.getClass().getName().equals("org.springframework.aop.target.SingletonTargetSource"))
                            reason = "dynamic or custom target source";
                        else {
                            target = call(source, "getTarget");
                            if (target == null || target.getClass() != owner) reason = "nested proxy or subclass target";
                        }
                    } else if (bean.getClass() != owner) reason = "opaque proxy or subclass bean";
                    bindings.add(new Binding(name, new WeakReference<>(bean), new WeakReference<>(target),
                            new WeakReference<>(factory), new WeakReference<>(context), reason));
                }
            }
        }

        synchronized Binding binding(Object receiver) throws Exception {
            Binding match = match(receiver);
            if (match != null) return match;
            discover();
            return match(receiver);
        }

        // A caller may hand us the bean (proxy) or the unwrapped target: a
        // scheduled or event task added to a proxied bean invokes the method on
        // the target, and either identity names the same binding.
        private Binding match(Object receiver) {
            for (Binding binding : bindings) if (binding.bean.get() == receiver) return binding;
            for (Binding binding : bindings) if (binding.target.get() == receiver) return binding;
            return null;
        }

        Object invoke(AddedOperationMetadata.Entry entry, Object receiver, Object[] args, MethodHandle direct) throws Throwable {
            Objects.requireNonNull(receiver);
            Binding binding = binding(receiver);
            if (binding == null) {
                // A prototype/unmanaged instance cannot be distinguished from a known service by type alone.
                // Do not infer transaction ownership for it, or silently execute an annotated operation.
                if (entry.transaction() || entry.cache() || entry.async() || entry.security()) throw refused(owner.getName(), "receiver is not a captured singleton bean");
                return body(direct, receiver, args);
            }
            String subject = owner.getName() + "." + entry.method().getName() + " [" + binding.name + "]";
            Object context = binding.context.get(), factory = binding.factory.get(), target = binding.target.get();
            if (context == null || factory == null || target == null || !(boolean) call(context, "isActive"))
                throw refused(subject, "application context or target is no longer live");
            if (binding.reason != null) throw refused(subject, binding.reason);
            if (entry.reason() != null) throw refused(subject, entry.reason());
            ClassLoader loader = context.getClass().getClassLoader();
            Class<?> advised = Class.forName("org.springframework.aop.framework.Advised", false, loader);
            Object asyncAdvisor = null;
            Object exposure = null;
            Method exposedMethod = null;
            Object bean = binding.bean.get();
            if (entry.async()) asyncAdvisor = SpringAsyncAdvice.advisor(factory, loader);
            if (advised.isInstance(bean)) {
                if ((boolean) advised.getMethod("isFrozen").invoke(bean)) throw refused(subject, "frozen proxy");
                Object source = advised.getMethod("getTargetSource").invoke(bean);
                if (!source.getClass().getName().equals("org.springframework.aop.target.SingletonTargetSource"))
                    throw refused(subject, "dynamic or custom target source");
                if (call(source, "getTarget") != target) throw refused(subject, "proxy target changed after capture");
                int advisorIndex = 0;
                boolean proxyStartsWithAsync = false;
                for (Object advisor : (Object[]) advised.getMethod("getAdvisors").invoke(bean)) {
                    if (SpringAsyncAdvice.isAdvisor(advisor) && !entry.async()) {
                        // A plain added method still takes this advisor's advice when its pointcut
                        // matches (class-level or meta-annotated @Async, a custom async annotation
                        // type): never run it synchronously on the caller thread.
                        if (advisorIndex != 0) throw refused(subject, "async proxy advisor must occur once and first");
                        if (SpringAsyncAdvice.applies(advisor, owner, entry.method(), loader))
                            throw refused(subject, "asynchronous advice applies to the added method (class-level or custom async annotation)");
                        proxyStartsWithAsync = true;
                    } else if (SpringAsyncAdvice.isAdvisor(advisor)) {
                        if (advisorIndex != 0) throw refused(subject, "async proxy advisor must occur once and first");
                        if (asyncAdvisor == null) asyncAdvisor = SpringAsyncAdvice.advisor(factory, loader);
                        if (advisor != asyncAdvisor) throw refused(subject, "foreign async proxy advisor");
                        proxyStartsWithAsync = true;
                    } else if (!supported(advisor) && advisor == Class.forName("org.springframework.aop.interceptor.ExposeInvocationInterceptor", false, loader)
                            .getField("ADVISOR").get(null)) {
                        exposedMethod = logicalMethod(owner, entry.method());
                        if (advisorIndex != (proxyStartsWithAsync ? 1 : 0) || exposedMethod == null)
                            throw advisorRefused(subject, entry.method(), "unresolved native invocation exposure");
                        exposure = Class.forName("org.springframework.aop.Advisor", false, loader).getMethod("getAdvice").invoke(advisor);
                    } else if (!supported(advisor) && !entry.constrained() && methodValidation(advisor, loader)) {
                        // Method validation on a @Validated owner: the added method declares
                        // no constraint, @Valid or @Validated, so validating it is a no-op.
                    } else if (!supported(advisor) && !excludesAddedMethod(advisor, owner, entry.method(), loader)) {
                        throw advisorRefused(subject, entry.method(), "additional proxy advisor " + advisorName(advisor, loader));
                    }
                    advisorIndex++;
                }
            }
            Class<?> creatorType = Class.forName("org.springframework.aop.framework.autoproxy.AbstractAdvisorAutoProxyCreator", false, loader);
            String[] names = (String[]) call(factory, "getBeanNamesForType",
                    new Class<?>[]{Class.class, boolean.class, boolean.class}, creatorType, false, false);
            var advice = new ArrayList<Object>();
            if (entry.async()) advice.add(SpringAsyncAdvice.interceptor(asyncAdvisor, entry.method(), owner, loader));
            if (exposure != null) advice.add(exposure);
            if (names.length == 0 && !entry.transaction() && !entry.cache() && !entry.security())
                return new Invocation(entry.method(), target, args, direct, advice, loader, exposure, exposedMethod).proceed();
            if (names.length != 1) throw refused(subject, "expected one operation auto-proxy creator");
            Object creator = call(factory, "getBean", new Class<?>[]{String.class}, names[0]);
            if (!CREATORS.contains(creator.getClass().getName())) throw refused(subject, "custom auto-proxy creator");
            var applicable = new ArrayList<Object>();
            boolean transaction = false, cache = false, security = false;
            int securityPolicies = 0;
            Set<Object> securityAdvisors = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Object advisor : (List<?>) inherited(creator, "findCandidateAdvisors").invoke(creator)) {
                if (!supported(advisor)) {
                    if (excludesAddedMethod(advisor, owner, entry.method(), loader)) continue;
                    throw advisorRefused(subject, entry.method(), "additional candidate advisor " + advisorName(advisor, loader));
                }
                if (SpringSecurityAdvice.isAdvisor(advisor)) {
                    SpringSecurityAdvice.interceptor(advisor);
                    securityAdvisors.add(advisor);
                }
                SpringModernSecurityAdvice.Advice modern = null;
                if (SpringModernSecurityAdvice.isAdvisor(advisor)) {
                    modern = SpringModernSecurityAdvice.inspect(advisor);
                    securityAdvisors.add(advisor);
                }
                Class<?> matchingType = modern == null ? owner : entry.method().getDeclaringClass();
                Object pointcut = Class.forName("org.springframework.aop.PointcutAdvisor", false, loader).getMethod("getPointcut").invoke(advisor);
                Class<?> pointcutType = Class.forName("org.springframework.aop.Pointcut", false, loader);
                Object filter = pointcutType.getMethod("getClassFilter").invoke(pointcut);
                Class<?> filterType = Class.forName("org.springframework.aop.ClassFilter", false, loader);
                Object matcher = pointcutType.getMethod("getMethodMatcher").invoke(pointcut);
                Class<?> matcherType = Class.forName("org.springframework.aop.MethodMatcher", false, loader);
                if ((boolean) matcherType.getMethod("isRuntime").invoke(matcher)) throw refused(subject, "runtime operation pointcut");
                // Unsupported result/filter advice must not be bypassed by using
                // saved metadata instead of the original target class for matching.
                if (modern != null && modern.inactiveOnly()
                        && (boolean) filterType.getMethod("matches", Class.class).invoke(filter, owner)
                        && (boolean) matcherType.getMethod("matches", Method.class, Class.class).invoke(matcher, entry.method(), owner))
                    throw refused(subject, "unsupported matching modern security advice");
                if (!(boolean) filterType.getMethod("matches", Class.class).invoke(filter, matchingType)) continue;
                if ((boolean) matcherType.getMethod("matches", Method.class, Class.class).invoke(matcher, entry.method(), matchingType)) {
                    if (modern != null && modern.inactiveOnly()) throw refused(subject, "unsupported matching modern security advice");
                    applicable.add(advisor);
                    transaction |= advisor.getClass().getName().equals(TX_ADVISOR);
                    cache |= advisor.getClass().getName().equals(CACHE_ADVISOR);
                    security |= SpringSecurityAdvice.isAdvisor(advisor) || modern != null;
                    securityPolicies |= modern == null ? (SpringSecurityAdvice.isAdvisor(advisor) ? 3 : 0) : modern.policies();
                }
            }
            if (advised.isInstance(bean)) for (Object advisor : (Object[]) advised.getMethod("getAdvisors").invoke(bean))
                if ((SpringSecurityAdvice.isAdvisor(advisor) || SpringModernSecurityAdvice.isAdvisor(advisor)) && !securityAdvisors.contains(advisor))
                    throw refused(subject, "foreign security proxy advisor");
            if (entry.security() && !security) throw refused(subject, "no matching standard security advisor");
            int requiredPolicies = SpringModernSecurityAdvice.requiredPolicies(entry.method());
            if ((securityPolicies & requiredPolicies) != requiredPolicies)
                throw refused(subject, "no matching advisor for each required pre/post security policy");
            if (entry.transaction() && !transaction) throw refused(subject, "no matching transaction advisor");
            if (entry.cache() && !cache) throw refused(subject, "no matching cache advisor");
            List<?> sorted = (List<?>) inherited(creator, "sortAdvisors", List.class).invoke(creator, applicable);
            Class<?> advisorType = Class.forName("org.springframework.aop.Advisor", false, loader);
            for (Object advisor : sorted) {
                Object interceptor = advisorType.getMethod("getAdvice").invoke(advisor);
                if (SpringSecurityAdvice.isAdvisor(advisor)) {
                    advice.add(SpringSecurityAdvice.interceptor(advisor));
                    continue;
                }
                if (SpringModernSecurityAdvice.isAdvisor(advisor)) {
                    advice.add(SpringModernSecurityAdvice.inspect(advisor).interceptor());
                    continue;
                }
                String unsupported = interceptorRefusal(advisor, interceptor);
                if (unsupported != null) throw refused(subject, unsupported);
                advice.add(interceptor);
            }
            return new Invocation(entry.method(), target, args, direct, advice, loader, exposure, exposedMethod).proceed();
        }

        void clearMetadataCaches() throws Exception {
            for (var reference : contexts) {
                Object context = reference.get();
                if (context == null || !(boolean) call(context, "isActive")) continue;
                Object factory = SpringBeans.getBeanFactory(context);
                if (factory == null) continue;
                for (String name : (String[]) call(factory, "getSingletonNames")) {
                    Object bean = call(factory, "getSingleton", new Class<?>[]{String.class}, name);
                    if (bean == null) continue;
                    SpringAsyncAdvice.forget(bean, metadata);
                    SpringSecurityAdvice.forget(bean, metadata);
                    SpringModernSecurityAdvice.forget(bean, metadata);
                    String type = bean.getClass().getName();
                    if (type.equals("org.springframework.cache.interceptor.CacheInterceptor"))
                        inherited(bean, "clearMetadataCache").invoke(bean);
                    if (type.equals("org.springframework.cache.annotation.AnnotationCacheOperationSource")
                            || type.equals("org.springframework.transaction.annotation.AnnotationTransactionAttributeSource"))
                        SpringOperationSourceReloader.clearAttributeCache(bean);
                }
            }
        }
    }

    private static final class Invocation {
        final Method metadata;
        final Object target;
        final Object[] args;
        final MethodHandle direct;
        final List<Object> advice;
        final Method invoke;
        final Object spi;
        final Object exposure, exposedSpi;
        int index;
        Invocation(Method metadata, Object target, Object[] args, MethodHandle direct, List<Object> advice, ClassLoader loader, Object exposure, Method exposedMethod) throws Exception {
            this.metadata = metadata; this.target = target; this.args = args; this.direct = direct; this.advice = advice;
            Class<?> type = Class.forName("org.aopalliance.intercept.MethodInvocation", false, loader);
            invoke = Class.forName("org.aopalliance.intercept.MethodInterceptor", false, loader).getMethod("invoke", type);
            this.exposure = exposure;
            spi = invocationProxy(type, metadata);
            exposedSpi = exposure == null ? null : invocationProxy(type, exposedMethod);
        }
        private Object invocationProxy(Class<?> type, Method reportedMethod) {
            return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, parameters) -> switch (method.getName()) {
                case "getMethod", "getStaticPart" -> reportedMethod;
                case "getThis" -> target;
                case "getArguments" -> args;
                case "proceed" -> proceed();
                case "toString" -> "Reclazz operation " + metadata.getName();
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == parameters[0];
                default -> throw new UnsupportedOperationException(method.toString());
            });
        }
        Object proceed() throws Throwable {
            if (index == advice.size()) return body(direct, target, args);
            Object interceptor = advice.get(index++);
            try { return invoke.invoke(interceptor, interceptor == exposure ? exposedSpi : spi); }
            catch (InvocationTargetException failure) { throw failure.getCause(); }
        }
    }

    // Reflection on the added method and the saved schema need not list annotations in
    // the same order; a type appears at most once per element, so compare them as sets.
    private static boolean sameAnnotations(java.lang.annotation.Annotation[] a, java.lang.annotation.Annotation[] b) {
        return a.length == b.length && Set.of(a).equals(Set.of(b));
    }
    private static boolean sameParameterAnnotations(java.lang.annotation.Annotation[][] a, java.lang.annotation.Annotation[][] b) {
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) if (!sameAnnotations(a[i], b[i])) return false;
        return true;
    }
    private static Method logicalMethod(Class<?> owner, Method saved) {
        for (Method method : com.onurkat.reclazz.bootstrap.ReflectionBridge.addedMethods(owner)) {
            if (method.getDeclaringClass() == owner && method.getName().equals(saved.getName())
                    && method.getReturnType() == saved.getReturnType()
                    && Arrays.equals(method.getParameterTypes(), saved.getParameterTypes())
                    && sameAnnotations(method.getDeclaredAnnotations(), saved.getDeclaredAnnotations())
                    && sameParameterAnnotations(method.getParameterAnnotations(), saved.getParameterAnnotations())
                    && Set.of(owner.getDeclaredAnnotations()).equals(Set.of(saved.getDeclaringClass().getDeclaredAnnotations()))) return method;
        }
        return null;
    }

    /** Only absent candidates reach this check. An attached nonstandard advisor always holds the save. */
    private static boolean excludesJdkImplementation(Object advisor, Class<?> implementation, ClassLoader loader) {
        try {
            Class<?> xmlAdvisor = Class.forName("org.springframework.aop.support.DefaultBeanFactoryPointcutAdvisor", false, loader);
            Class<?> aspectAdvisor = Class.forName("org.springframework.aop.aspectj.AspectJPointcutAdvisor", false, loader);
            if (advisor.getClass() != xmlAdvisor && advisor.getClass() != aspectAdvisor) return false;
            Class<?> api = Class.forName("org.springframework.aop.Pointcut", false, loader);
            Object pointcut = Class.forName("org.springframework.aop.PointcutAdvisor", false, loader)
                    .getMethod("getPointcut").invoke(advisor);
            Class<?> expressionType = Class.forName("org.springframework.aop.aspectj.AspectJExpressionPointcut", false, loader);
            Class<?> composed = Class.forName("org.springframework.aop.support.ComposablePointcut", false, loader);
            if (pointcut == null || (pointcut.getClass() != expressionType && pointcut.getClass() != composed)) return false;
            // XML aspect advice uses a ComposablePointcut with the expression's class filter
            // and an additional method matcher. Retain the actual factory objects for both checks.
            Object filter = api.getMethod("getClassFilter").invoke(pointcut);
            Object matcher = api.getMethod("getMethodMatcher").invoke(pointcut);
            if (filter.getClass() != expressionType || (boolean) Class.forName("org.springframework.aop.MethodMatcher", false, loader)
                    .getMethod("isRuntime").invoke(matcher)) return false;
            Object expression = expressionType.getMethod("getPointcutExpression").invoke(filter);
            Object parsed = expression.getClass().getMethod("getUnderlyingPointcut").invoke(expression);
            if (!staticExecutionPointcut(parsed)) return false;
            return !(boolean) Class.forName("org.springframework.aop.ClassFilter", false, loader)
                    .getMethod("matches", Class.class).invoke(filter, implementation);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    static boolean excludesAddedMethod(Object advisor, Class<?> owner, Method saved, ClassLoader loader) {
        if (advisor.getClass().getName().equals(JCACHE_ADVISOR)) return withoutJCacheOperation(advisor, saved, loader);
        String type = advisor.getClass().getName();
        if (!ASPECTJ_ADVISORS.contains(type)) return false;
        try {
            // <aop:aspect> wraps its expression with a filter that only narrows it
            // (never the aspect itself); the expression decides whether it can match.
            Object pointcut = type.equals("org.springframework.aop.aspectj.AspectJPointcutAdvisor")
                    ? Class.forName("org.springframework.aop.aspectj.AbstractAspectJAdvice", false, loader)
                            .getMethod("getPointcut").invoke(Class.forName("org.springframework.aop.Advisor", false, loader)
                                    .getMethod("getAdvice").invoke(advisor))
                    : Class.forName("org.springframework.aop.PointcutAdvisor", false, loader).getMethod("getPointcut").invoke(advisor);
            Class<?> expressionType = Class.forName("org.springframework.aop.aspectj.AspectJExpressionPointcut", false, loader);
            if (pointcut.getClass() != expressionType) return false;
            Object expression = expressionType.getMethod("getPointcutExpression").invoke(pointcut);
            // The bean(name) designator needs the bean-creation thread's context. Its
            // apparent negative on a request thread cannot justify excluding an advisor.
            Object parsed = expression.getClass().getMethod("getUnderlyingPointcut").invoke(expression);
            if (!staticExecutionPointcut(parsed)) return false;
            Method logical = logicalMethod(owner, saved);
            if (logical == null) return false;
            // A negative proof must refer to the saved method on the real owner. A dynamic
            // match which still depends on the receiver or arguments stays unresolved.
            Object shadow = Class.forName("org.aspectj.weaver.tools.PointcutExpression", false, loader)
                    .getMethod("matchesMethodExecution", Method.class).invoke(expression, logical);
            if (!(boolean) Class.forName("org.aspectj.weaver.tools.ShadowMatch", false, loader)
                    .getMethod("neverMatches").invoke(shadow)) return false;
            if (!(boolean) expressionType.getMethod("matches", Class.class).invoke(pointcut, owner)) return true;
            return !(boolean) expressionType.getMethod("matches", Method.class, Class.class).invoke(pointcut, logical, owner);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unresolved) {
            return false;
        }
    }

    // @Aspect methods, <aop:aspect> advice and <aop:advisor> with an AspectJ expression.
    private static final Set<String> ASPECTJ_ADVISORS = Set.of(
            "org.springframework.aop.aspectj.annotation.InstantiationModelAwarePointcutAdvisorImpl",
            "org.springframework.aop.aspectj.AspectJPointcutAdvisor",
            "org.springframework.aop.support.DefaultBeanFactoryPointcutAdvisor");
    private static final String JCACHE_ADVISOR = "org.springframework.cache.jcache.interceptor.BeanFactoryJCacheOperationSourceAdvisor";
    private static final Set<String> JCACHE_SOURCES = Set.of(
            "org.springframework.cache.jcache.interceptor.DefaultJCacheOperationSource",
            "org.springframework.cache.jcache.interceptor.AnnotationJCacheOperationSource");

    /**
     * {@code <cache:annotation-driven>} with JSR-107 on the classpath (SAP Commerce OCC)
     * adds a JCache advisor. Its standard source finds an operation only from a
     * {@code javax.cache.annotation} cache annotation declared on the method itself, so
     * an added method that has none cannot match it. A custom source can, so it stays.
     */
    private static boolean withoutJCacheOperation(Object advisor, Method saved, ClassLoader loader) {
        try {
            Object pointcut = Class.forName("org.springframework.aop.PointcutAdvisor", false, loader)
                    .getMethod("getPointcut").invoke(advisor);
            Object source;
            var field = Reflect.findField(pointcut.getClass(), "cacheOperationSource");
            if (field != null) source = field.get(pointcut);
            else {
                Method getter = Reflect.findMethod(pointcut.getClass(), "getCacheOperationSource");
                if (getter == null) return false;
                getter.setAccessible(true);
                source = getter.invoke(pointcut);
            }
            if (source == null || !JCACHE_SOURCES.contains(source.getClass().getName())) return false;
            for (var annotation : saved.getDeclaredAnnotations())
                if (annotation.annotationType().getName().startsWith("javax.cache.annotation.")) return false;
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unresolved) {
            return false;
        }
    }

    private static boolean staticExecutionPointcut(Object node) throws ReflectiveOperationException {
        Class<?> type = node.getClass();
        return switch (type.getName()) {
            case "org.aspectj.weaver.patterns.KindedPointcut", "org.aspectj.weaver.patterns.WithinPointcut",
                 "org.aspectj.weaver.patterns.WithinAnnotationPointcut", "org.aspectj.weaver.patterns.AnnotationPointcut" -> true;
            case "org.aspectj.weaver.patterns.AndPointcut", "org.aspectj.weaver.patterns.OrPointcut" ->
                    staticExecutionPointcut(type.getMethod("getLeft").invoke(node))
                            && staticExecutionPointcut(type.getMethod("getRight").invoke(node));
            case "org.aspectj.weaver.patterns.NotPointcut" ->
                    staticExecutionPointcut(type.getMethod("getNegatedPointcut").invoke(node));
            default -> false;
        };
    }

    /** Spring's own method-validation advisor (MethodValidationPostProcessor, Boot's filtered variant included). */
    private static boolean methodValidation(Object advisor, ClassLoader loader) {
        try {
            Class<?> type = Class.forName("org.springframework.aop.Advisor", false, loader);
            if (!type.isInstance(advisor)) return false;
            Object advice = type.getMethod("getAdvice").invoke(advisor);
            return advice != null && advice.getClass().getName()
                    .equals("org.springframework.validation.beanvalidation.MethodValidationInterceptor");
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            return false;
        }
    }

    private static String advisorName(Object advisor, ClassLoader loader) {
        String name = advisor.getClass().getName();
        try {
            Class<?> aspect = Class.forName("org.springframework.aop.aspectj.AspectJPrecedenceInformation", false, loader);
            if (aspect.isInstance(advisor)) return name + " (" + aspect.getMethod("getAspectName").invoke(advisor) + ")";
        } catch (ReflectiveOperationException ignored) {
            // A missing display name does not change the refusal.
        }
        return name;
    }

    private static IllegalStateException advisorRefused(String subject, Method method, String cause) {
        String key = subject + " " + org.objectweb.asm.Type.getMethodDescriptor(method);
        String reason = cause + ". Restart to apply the application's native advice chain.";
        String message = "Added Spring operation refused for " + key + ": " + reason;
        if (RestartLedger.noteOnce(key, reason)) StatusReporter.warn(message);
        return new IllegalStateException(message);
    }

    static String interceptorRefusal(Object advisor, Object interceptor) throws ReflectiveOperationException {
        boolean tx = advisor.getClass().getName().equals(TX_ADVISOR);
        String expected = tx ? "org.springframework.transaction.interceptor.TransactionInterceptor"
                : "org.springframework.cache.interceptor.CacheInterceptor";
        if (interceptor == null || !interceptor.getClass().getName().equals(expected)) return "custom operation interceptor";
        Object source = interceptor.getClass().getMethod(tx ? "getTransactionAttributeSource" : "getCacheOperationSource")
                .invoke(interceptor);
        String sourceType = tx ? "org.springframework.transaction.annotation.AnnotationTransactionAttributeSource"
                : "org.springframework.cache.annotation.AnnotationCacheOperationSource";
        return source != null && source.getClass().getName().equals(sourceType) ? null : "custom operation metadata source";
    }

    private static boolean supported(Object advisor) {
        String name = advisor.getClass().getName();
        return name.equals(TX_ADVISOR) || name.equals(CACHE_ADVISOR) || SpringSecurityAdvice.isAdvisor(advisor) || SpringModernSecurityAdvice.isAdvisor(advisor);
    }
    private static Object body(MethodHandle direct, Object target, Object[] args) throws Throwable {
        Object[] all = new Object[args.length + 1]; all[0] = target;
        System.arraycopy(args, 0, all, 1, args.length);
        return direct.invokeWithArguments(all);
    }
    private static IllegalStateException refused(String subject, String reason) {
        String message = "Added Spring operation refused for " + subject + ": " + reason;
        StatusReporter.warn(message); RestartLedger.note(subject, reason);
        return new IllegalStateException(message);
    }
    private static Object call(Object object, String name, Class<?>[] types, Object... args) throws Exception {
        return object.getClass().getMethod(name, types).invoke(object, args);
    }
    private static Object call(Object object, String name) throws Exception { return call(object, name, new Class<?>[0]); }
    private static Method inherited(Object object, String name, Class<?>... types) throws NoSuchMethodException {
        for (Class<?> type = object.getClass(); type != null; type = type.getSuperclass()) {
            try { Method method = type.getDeclaredMethod(name, types); method.setAccessible(true); return method; }
            catch (NoSuchMethodException next) { /* inherited framework API */ }
        }
        throw new NoSuchMethodException(name);
    }
    private record Binding(String name, WeakReference<Object> bean, WeakReference<Object> target,
                           WeakReference<Object> factory, WeakReference<Object> context, String reason) { }
}
