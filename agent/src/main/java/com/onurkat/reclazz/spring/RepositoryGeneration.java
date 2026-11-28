/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.bootstrap.InterfaceCalls.ManagedOperation;
import com.onurkat.reclazz.ui.StatusReporter;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import org.objectweb.asm.Type;

/** Per-contract current repository. Linked callers read the generation on every invocation. */
public final class RepositoryGeneration {
    private RepositoryGeneration() { }
    private static final ClassValue<Slot> SLOTS = new ClassValue<>() {
        @Override protected Slot computeValue(Class<?> contract) { return new Slot(); }
    };
    private static final java.util.concurrent.locks.ReadWriteLock PUBLICATION =
            new java.util.concurrent.locks.ReentrantReadWriteLock();
    private static final class Slot { Prepared live; }
    private static final class Generation {
        final Object receiver;
        final SpringDataInterfaceCandidate candidate;
        final Map<String,MethodHandle> methods;
        int calls;
        boolean retired;
        Generation(Object receiver, SpringDataInterfaceCandidate candidate) throws ReflectiveOperationException {
            this.receiver = receiver;
            this.candidate = candidate;
            var targets = new HashMap<String,MethodHandle>();
            for (var method : candidate.declaration().getDeclaredMethods()) {
                MethodHandle bound = MethodHandles.publicLookup().unreflect(method).bindTo(candidate.repository());
                targets.put(method.getName() + Type.getMethodDescriptor(method), bound.asSpreader(Object[].class,
                        method.getParameterCount()).asType(MethodType.methodType(Object.class, Object[].class)));
            }
            methods = Map.copyOf(targets);
        }
        void close() {
            try { candidate.close(); }
            catch (ReflectiveOperationException failure) { StatusReporter.warn("Repository cleanup failed: " + failure); }
        }
    }

    public static final class Prepared implements AutoCloseable {
        private final Slot slot;
        private final Object context, factory, factoryBean;
        private final String bean;
        private final Generation next;
        private Object listener;
        private volatile boolean closed;
        private final Map<String,ManagedOperation> operations;

        Prepared(Class<?> contract, Object context, Object factory, String bean, Object receiver,
                 SpringDataInterfaceCandidate candidate) throws ReflectiveOperationException {
            slot = SLOTS.get(contract);
            this.context = context;
            this.factory = factory;
            this.bean = bean;
            factoryBean = SpringDataInterfaceCandidate.required(factory, "getSingleton", String.class).invoke(factory, bean);
            next = new Generation(receiver, candidate);
            var sites = new HashMap<String,ManagedOperation>();
            var dispatcher = MethodHandles.lookup().findStatic(RepositoryGeneration.class, "dispatch",
                    MethodType.methodType(Object.class, Slot.class, String.class, Object.class, Object[].class));
            for (var method : candidate.declaration().getDeclaredMethods()) {
                String key = method.getName() + Type.getMethodDescriptor(method);
                var target = MethodHandles.insertArguments(dispatcher, 0, slot, key)
                        .asCollector(Object[].class, method.getParameterCount())
                        .asType(MethodType.methodType(method.getReturnType(),method.getParameterTypes()).insertParameterTypes(0,contract));
                sites.put(key, new ManagedOperation(null,target));
            }
            operations = Map.copyOf(sites);
            ClassLoader loader = contract.getClassLoader();
            Class<?> event = Class.forName("org.springframework.context.event.ContextClosedEvent",false,loader);
            Class<?> api = Class.forName("org.springframework.context.ApplicationListener",false,loader);
            listener = Proxy.newProxyInstance(loader,new Class<?>[]{api},(proxy,method,args) -> {
                return switch (method.getName()) {
                    case "onApplicationEvent" -> {
                        if (event.isInstance(args[0]) && event.getMethod("getApplicationContext").invoke(args[0]) == context)
                            close();
                        yield null;
                    }
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> args[0] == proxy;
                    case "toString" -> "Reclazz repository generation";
                    default -> null;
                };
            });
            SpringDataInterfaceCandidate.required(context,"addApplicationListener",api).invoke(context,listener);
        }
        public Map<String,ManagedOperation> operations() { return operations; }
        public void validate() throws Exception {
            Class<?> contract = next.candidate.declaration().getInterfaces()[0];
            RepositoryAdvice.verifyFactory(factory,bean,contract);
            if (!RepositoryAdvice.chain(next.receiver,contract.getClassLoader()).equals(
                    RepositoryAdvice.chain(next.candidate.repository(),contract.getClassLoader())))
                throw new IllegalStateException("Repository advice changed: " + bean);
            if (closed || !Boolean.TRUE.equals(SpringDataInterfaceCandidate.required(context,"isActive").invoke(context))
                    || factoryBean != SpringDataInterfaceCandidate.required(factory,"getSingleton",String.class).invoke(factory,bean)
                    || next.receiver != SpringDataInterfaceCandidate.required(factory,"getCachedObjectForFactoryBean",String.class).invoke(factory,bean))
                throw new IllegalStateException("Repository registration changed: " + bean);
        }
        @Override public void close() {
            boolean destroy;
            var publication = PUBLICATION.writeLock();
            publication.lock();
            try {
                synchronized (slot) {
                    if (closed) return;
                    closed = true;
                    if (slot.live == this) slot.live = null;
                    next.retired = true;
                    destroy = next.calls == 0;
                }
            } finally { publication.unlock(); }
            if (destroy) next.close();
            try {
                Class<?> api = listener.getClass().getInterfaces()[0];
                SpringDataInterfaceCandidate.required(context,"removeApplicationListener",api).invoke(context,listener);
            } catch (ReflectiveOperationException failure) { StatusReporter.warn("Repository listener cleanup failed: " + failure); }
        }
    }

    /** No query can acquire a partially installed set of repository generations. */
    public static java.util.List<Prepared> installAll(java.util.Collection<Prepared> candidates) {
        if (StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).getCallerClass()
                != com.onurkat.reclazz.reload.RepositoryOperationSave.class)
            throw new IllegalStateException("Repository installation belongs to the completed save");
        var displaced = new java.util.ArrayList<Prepared>();
        var publication = PUBLICATION.writeLock();
        publication.lock();
        try {
            for (Prepared candidate : candidates)
                if (candidate.closed) throw new IllegalStateException("Repository context closed: " + candidate.bean);
            for (Prepared candidate : candidates) {
                if (candidate.slot.live != null) displaced.add(candidate.slot.live);
                candidate.slot.live = candidate;
            }
        } finally { publication.unlock(); }
        return displaced;
    }

    private static Object dispatch(Slot slot,String key,Object receiver,Object[] args) throws Throwable {
        Generation current;
        MethodHandle method;
        var publication = PUBLICATION.readLock();
        publication.lock();
        try {
            synchronized (slot) {
                current = slot.live == null ? null : slot.live.next;
                if (current == null || receiver != current.receiver) throw new IllegalStateException("Repository receiver changed");
                method = current.methods.get(key);
                if (method == null) throw new NoSuchMethodError(key);
                ++current.calls;
            }
        } finally { publication.unlock(); }
        try { return (Object)method.invokeExact(args); }
        finally {
            boolean destroy;
            synchronized (slot) { destroy = --current.calls == 0 && current.retired; }
            if (destroy) current.close();
        }
    }
}
