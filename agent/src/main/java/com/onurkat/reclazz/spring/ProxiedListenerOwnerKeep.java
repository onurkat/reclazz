/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.transform.KeepBaseline;
import com.onurkat.reclazz.ui.RestartLedger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * A listener owner that is an AOP proxy (for example a {@code @KafkaListener}
 * bean that is also {@code @Transactional}) cannot be recreated by the listener
 * reloaders, because its containers receive through the proxy. A save that
 * changes only method bodies does not need that: the redefinition already made
 * the new body live on the proxy's target, and the containers keep dispatching
 * to it. This decides when such a save may keep the bean and its consumers.
 *
 * <p>The reload flags alone are not enough: some reload paths report neither a
 * structural nor an annotation change even when one happened. So the saved bytes
 * are compared with the class's baseline too, and anything beyond method bodies
 * (a member, a field, a constructor, a class or member annotation including its
 * attributes, a generic signature) takes the existing listener-owner path and its named refusal.
 */
final class ProxiedListenerOwnerKeep {
    private ProxiedListenerOwnerKeep() { }

    /**
     * @return the names of the beans kept, or null when the existing listener
     *         owner path must run
     */
    static List<String> keep(List<Object> contexts, Class<?> type, KeepBaseline.Input input,
                             boolean structural, boolean annotationsChanged, Set<String> added) {
        if (type == null || structural|| annotationsChanged || (added != null && !added.isEmpty())) return null;
        if (input == null || input.old() == null || input.newRaw() == null) return null;
        // The baseline advances even when a listener declaration change was
        // refused, so a later body-only save would look clean on top of a
        // pending topics/id change. Until that restart, keep the refusal.
        if (RestartLedger.reasonsFor(type.getName()).stream().anyMatch(r -> r.contains("listener declaration not applied")))
            return null;
        try {
            var old = input.old();
            var next = KeepBaseline.fingerprint(input.newRaw());
            if (!old.annotations().equals(next.annotations())
                    || !old.memberAnnotations().equals(next.memberAnnotations())
                    || !old.methods().keySet().equals(next.methods().keySet())
                    || !old.constructors().keySet().equals(next.constructors().keySet())
                    || !old.fields().equals(next.fields())
                    || !old.signatures().equals(next.signatures())) return null;
            List<String> kept = new ArrayList<>();
            var seen = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
            for (Object context : contexts) {
                Object factory = SpringBeans.getBeanFactory(context);
                if (factory == null || !seen.add(factory)) continue;
                String[] names = (String[]) factory.getClass()
                        .getMethod("getBeanNamesForType", Class.class, boolean.class, boolean.class)
                        .invoke(factory, type, true, false);
                for (String name : names) {
                    Object bean = factory.getClass().getMethod("getSingleton", String.class).invoke(factory, name);
                    // A plain owner, a subclass bean or a bean not yet created keeps its current path.
                    if (bean == null || !aopProxy(factory, bean)) return null;
                    if (!SingletonKeepPolicy.forBean(factory, name, type, input).keep()) return null;
                    kept.add(name);
                }
            }
            return kept.isEmpty() ? null : List.copyOf(kept);
        } catch (Exception | LinkageError unavailable) {
            return null;
        }
    }

    private static boolean aopProxy(Object factory, Object bean) throws Exception {
        Class<?> utils = Class.forName("org.springframework.aop.support.AopUtils", false,
                factory.getClass().getClassLoader());
        return (Boolean) utils.getMethod("isAopProxy", Object.class).invoke(null, bean);
    }
}
