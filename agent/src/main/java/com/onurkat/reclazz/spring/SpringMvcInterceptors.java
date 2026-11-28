/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;
import com.onurkat.reclazz.util.Reflect;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/** Replays the native MVC configurer list and replaces each complete global segment by identity. */
final class SpringMvcInterceptors {
    private static final String MVC = "org.springframework.web.servlet.";
    private static final String CONFIG = MVC + "config.annotation.";
    private SpringMvcInterceptors() { }

    static boolean isConfigurer(Class<?> type) {
        try { return Class.forName(CONFIG + "WebMvcConfigurer", false, type.getClassLoader()).isAssignableFrom(type); }
        catch (ClassNotFoundException absent) { return false; }
    }

    private record Edit(Field field, Object owner, Object before, Object after) {
        void publish() throws ReflectiveOperationException {
            require(field.get(owner) == before, "mapping changed during interceptor refresh");
            field.set(owner, after);
        }
    }

    static synchronized void refresh(Class<?> changed, List<Object> contexts, Set<String> added) {
        var edits = new ArrayList<Edit>();
        int applied = 0;
        try {
            for (Object context : contexts) stage(context, changed, added, edits);
            for (Edit edit : edits) { edit.publish(); applied++; }
            if (applied > 0) StatusReporter.info("Spring MVC interceptor lists refreshed for " + changed.getName());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            String reason = com.onurkat.reclazz.ui.Failures.describe(failure);
            for (int i = applied - 1; i >= 0; i--) {
                Edit edit = edits.get(i);
                try { if (edit.field.get(edit.owner) == edit.after) edit.field.set(edit.owner, edit.before); }
                catch (IllegalAccessException rollback) { reason += "; rollback: " + rollback.getMessage(); }
            }
            String message = "Spring MVC interceptor registration requires restart: " + reason;
            RestartLedger.note(changed.getName(), message);
            StatusReporter.warn(message);
        }
    }

    private static void stage(Object context, Class<?> changed, Set<String> added, List<Edit> edits)
            throws ReflectiveOperationException {
        var configs = SpringBeans.existingSingletons(context, CONFIG + "WebMvcConfigurationSupport");
        if (configs.isEmpty()) return;
        List<Object> configurers = SpringBeans.existingSingletons(context, CONFIG + "WebMvcConfigurer");
        // A parent configurer can participate in a child web context.
        ClassLoader loader = configs.get(0).getClass().getClassLoader();
        Class<?> base = Class.forName(CONFIG + "WebMvcConfigurationSupport", false, loader);
        Class<?> delegating = Class.forName(CONFIG + "DelegatingWebMvcConfiguration", false, loader);
        Class<?> registry = Class.forName(CONFIG + "InterceptorRegistry", false, loader);
        Class<?> handler = Class.forName(MVC + "HandlerInterceptor", false, loader);
        Class<?> mapping = Class.forName(MVC + "handler.AbstractHandlerMapping", false, loader);
        Class<?> service = Class.forName("org.springframework.format.support.FormattingConversionService", false, loader);
        Class<?> provider = Class.forName(MVC + "resource.ResourceUrlProvider", false, loader);
        for (Object config : configs) {
            if (!delegating.isInstance(config)) {
                require(configurers.stream().noneMatch(changed::isInstance), "custom MVC configuration");
                continue;
            }
            Object composite = Reflect.readField(config, "configurers");
            Object delegates = Reflect.readField(composite, "delegates");
            require(delegates instanceof List<?>, "unrecognized configurer order");
            List<?> ordered = (List<?>) delegates;
            if (ordered.stream().noneMatch(changed::isInstance)) continue;
            if (added != null && added.stream().anyMatch(s -> s.startsWith("addInterceptors:")))
                require(changed.getMethod("addInterceptors", registry).getDeclaringClass() == changed,
                        "new override is unavailable to native MVC dispatch");
            require(Reflect.findMethod(config.getClass(), "addInterceptors", registry).getDeclaringClass() == delegating,
                    "custom interceptor builder");
            Field cache = publishedField(base, "interceptors");
            Object prior = cache.get(config);
            require(prior instanceof List<?> && !((List<?>)prior).isEmpty(), "native interceptor baseline unavailable");
            Object staging = delegating.getConstructor().newInstance();
            delegating.getMethod("setConfigurers", List.class).invoke(staging, currentDelegates(context, ordered, changed));
            Method get = Reflect.findMethod(base, "getInterceptors", service, provider);
            require(get != null, "unknown native interceptor factory");
            Object conversion = SpringBeans.getBean(context, "mvcConversionService");
            Object urls = SpringBeans.getBean(context, "mvcResourceUrlProvider");
            require(service.isInstance(conversion) && provider.isInstance(urls), "native MVC services unavailable");
            Object[] replacement = (Object[]) get.invoke(staging, conversion, urls);
            require(Arrays.stream(replacement).allMatch(handler::isInstance), "interceptor requires custom adaptation");
            Field adapted = publishedField(mapping, "adaptedInterceptors");
            var mappings = SpringBeans.existingSingletons(context, mapping.getName());
            require(!mappings.isEmpty(), "no active handler mappings");
            for (Object bean : mappings) {
                Object current = adapted.get(bean);
                require(current instanceof List<?>, "unknown mapping interceptor list");
                List<?> old = (List<?>)current;
                int start = uniqueSegment(old, (List<?>)prior);
                var next = new ArrayList<Object>(old.subList(0, start));
                Collections.addAll(next, replacement);
                next.addAll(old.subList(start + ((List<?>)prior).size(), old.size()));
                edits.add(new Edit(adapted, bean, current, next));
            }
            edits.add(new Edit(cache, config, prior, cache.get(staging)));
        }
    }

    // The MVC composite keeps its original receivers even after Spring recreates a configurer.
    private static List<Object> currentDelegates(Object context, List<?> ordered, Class<?> changed)
            throws ReflectiveOperationException {
        var current = new ArrayList<Object>();
        for (Object owner = context; owner != null; owner = owner.getClass().getMethod("getParent").invoke(owner)) {
            for (Object configurer : SpringBeans.existingSingletons(owner, CONFIG + "WebMvcConfigurer")) {
                if (changed.isInstance(configurer)) current.add(configurer);
            }
        }
        var result = new ArrayList<Object>(ordered.size());
        for (Object receiver : ordered) {
            if (!changed.isInstance(receiver) || current.stream().anyMatch(bean -> bean == receiver)) {
                result.add(receiver);
            } else {
                var replacements = current.stream().filter(bean -> bean.getClass() == receiver.getClass()).toList();
                require(replacements.size() == 1, "cannot identify current configurer singleton");
                result.add(replacements.get(0));
            }
        }
        return result;
    }

    private static Field publishedField(Class<?> type, String name) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        require(field.getType() == List.class && Modifier.isVolatile(field.getModifiers()) && field.trySetAccessible(),
                "startup publication hook unavailable for " + name);
        return field;
    }

    private static int uniqueSegment(List<?> list, List<?> segment) {
        int found = -1;
        for (int i = 0; i <= list.size()-segment.size(); i++) {
            int j = 0;
            while (j < segment.size() && list.get(i+j) == segment.get(j)) j++;
            if (j != segment.size()) continue;
            require(found < 0, "ambiguous global interceptor segment");
            found = i;
        }
        require(found >= 0, "global interceptor sequence differs from startup");
        return found;
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalStateException(reason);
    }
}
