/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.bootstrap.InterfaceCalls.ManagedOperation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/** Binds a newly declared public operation to a captured singleton's existing native Spring proxy. */
public final class SpringJdkServiceReceiver {
    private final WeakReference<Object> bean;
    private final WeakReference<Object> target;
    private final WeakReference<Object> source;
    private final Class<?> advised;
    private final List<WeakReference<Object>> advisors;

    SpringJdkServiceReceiver(Object bean, Object target, Object source, Class<?> advised, Object[] advisors) {
        this.bean = new WeakReference<>(bean);
        this.target = new WeakReference<>(target);
        this.source = new WeakReference<>(source);
        this.advised = advised;
        this.advisors = Arrays.stream(advisors).map(WeakReference::new).toList();
    }

    static boolean standardAdvisor(Object advisor) {
        String type = advisor.getClass().getName();
        return SpringAddedOperations.TX_ADVISOR.equals(type) || SpringAddedOperations.CACHE_ADVISOR.equals(type);
    }

    public boolean hasProxyClass(Class<?> type) {
        Object proxy = bean.get();
        return proxy != null && type == proxy.getClass();
    }

    private boolean includes(String advisorType) {
        return advisors.stream().map(WeakReference::get)
                .anyMatch(advisor -> advisor != null && advisor.getClass().getName().equals(advisorType));
    }

    public static ManagedOperation operation(Class<?> contract, Class<?> owner, String name, String descriptor,
                                            ClassNode incoming, List<SpringJdkServiceReceiver> receivers) throws Exception {
        MethodNode saved = incoming.methods.stream().filter(m -> m.name.equals(name) && m.desc.equals(descriptor))
                .findFirst().orElseThrow();
        ClassLoader loader = owner.getClassLoader();
        var transactions = new ComposedTransactionAnnotations(loader);
        var caches = new ComposedCacheAnnotations(loader);
        if (SpringSecurityAdvice.hasSecurity(incoming.visibleAnnotations, loader)
                || SpringSecurityAdvice.hasSecurity(saved.visibleAnnotations, loader))
            throw new IllegalArgumentException("additional interface operation security policy requires restart");
        if (incoming.visibleAnnotations != null) {
            for (var annotation : incoming.visibleAnnotations) {
                if (!transactions.supported(annotation.desc) && !caches.supported(annotation.desc)
                        && !AddedOperationMetadata.CLASS_METADATA.contains(annotation.desc))
                    throw new IllegalArgumentException("unsupported interface implementation advice metadata");
            }
        }
        if (saved.visibleAnnotations != null) {
            for (var annotation : saved.visibleAnnotations) {
                if (!transactions.supported(annotation.desc) && !caches.supported(annotation.desc)
                        && !annotation.desc.equals("Ljava/lang/Deprecated;"))
                    throw new IllegalArgumentException("unsupported interface operation advice metadata");
            }
        }
        boolean tx = transactions.has(incoming.visibleAnnotations) || transactions.has(saved.visibleAnnotations);
        boolean cache = caches.has(incoming.visibleAnnotations) || caches.has(saved.visibleAnnotations);
        for (var receiver : receivers) {
            if (tx && !receiver.includes(SpringAddedOperations.TX_ADVISOR)) throw new IllegalArgumentException("missing proxy transaction advisor");
            if (cache && !receiver.includes(SpringAddedOperations.CACHE_ADVISOR)) throw new IllegalArgumentException("missing proxy cache advisor");
        }
        MethodType signature = MethodType.fromMethodDescriptorString(descriptor, loader);
        var op = new Operation(owner, name, signature, List.copyOf(receivers));
        MethodHandle call = MethodHandles.lookup().findVirtual(Operation.class, "invoke",
                MethodType.methodType(Object.class, Object.class, Object[].class)).bindTo(op);
        return new ManagedOperation(owner, call.asCollector(Object[].class, signature.parameterCount())
                .asType(signature.insertParameterTypes(0, contract)));
    }

    private record Operation(Class<?> owner, String name, MethodType signature, List<SpringJdkServiceReceiver> receivers) {
        Object invoke(Object proxy, Object[] arguments) throws Throwable {
            if (proxy == null) throw new NullPointerException();
            for (var receiver : receivers) {
                if (receiver.bean.get() != proxy) continue;
                Object current = receiver.advised.getMethod("getTargetSource").invoke(proxy);
                if (current != receiver.source.get() || receiver.target.get() == null
                        || current.getClass().getMethod("getTarget").invoke(current) != receiver.target.get())
                    throw new IllegalStateException("Managed interface target changed; restart to apply");
                Object[] chain = (Object[]) receiver.advised.getMethod("getAdvisors").invoke(proxy);
                if (chain.length != receiver.advisors.size())
                    throw new IllegalStateException("Managed interface advisors changed; restart to apply");
                for (int i = 0; i < chain.length; i++) {
                    if (chain[i] != receiver.advisors.get(i).get())
                        throw new IllegalStateException("Managed interface advisors changed; restart to apply");
                }
                Method method = owner.getMethod(name, signature.parameterArray());
                if (method.getDeclaringClass() != owner || !Modifier.isPublic(method.getModifiers())
                        || Modifier.isStatic(method.getModifiers()) || method.getReturnType() != signature.returnType())
                    throw new NoSuchMethodError(owner.getName() + "." + name + signature);
                // Spring's JdkDynamicAopProxy resolves its AdvisedSupport interceptor chain and
                // ReflectiveMethodInvocation against the original proxy and its static target.
                return Proxy.getInvocationHandler(proxy).invoke(proxy, method, arguments);
            }
            throw new IllegalStateException("Interface receiver is not the captured managed singleton; restart to apply");
        }
    }
}
