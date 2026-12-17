/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.platform.ApplicationContextHolder;
import com.onurkat.reclazz.platform.PlatformTenant;
import com.onurkat.reclazz.ui.Failures;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;
import com.onurkat.reclazz.util.Reflect;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.Lock;

/** Rebuilds SAP's priority selection, including the previously suppressed bean handlers. */
public final class SapCommerceMappings {
    private static final String TYPE =
            "de.hybris.platform.commercewebservices.core.request.mapping.handler.CommerceHandlerMapping";
    private static final String OVERRIDE =
            "de.hybris.platform.commerceservices.request.mapping.annotation.RequestMappingOverride";
    private static final String RESTART = "SAP Commerce OCC mappings need a restart";

    private SapCommerceMappings() { }

    static boolean supports(Object mapping) {
        return sdkType(mapping) != null;
    }

    private static Class<?> sdkType(Object mapping) {
        for (Class<?> c = mapping.getClass(); c != null; c = c.getSuperclass()) {
            if (c.getName().equals(TYPE)) return c;
        }
        return null;
    }

    /**
     * Maps the stand-in for the handler methods a reload added to a controller the way the
     * registry maps a handler at startup: {@code detectHandlerMethods} passes every method
     * through the registry's own priority filter. Startup also asks {@code isHandler}
     * (the {@code @ApiVersion} check) first; a controller the registry does not handle
     * gets no mappings, here as after a restart.
     *
     * <p>Refused by name, with nothing left registered: an added {@code @RequestMappingOverride}
     * (it changes the winners the registry read at startup), and an added method the filter
     * drops because an override already owns its mapping (a dropped handler leaves no
     * registration, so no later rebuild could find it again).
     *
     * @param dropStandIns takes out the previous stand-ins of this controller; runs under the lock
     */
    static boolean addEndpoints(Object mapping, Class<?> controller, Object adapter, Runnable dropStandIns) {
        Lock lock = SpringMvcReloader.registryWriteLock(mapping);
        if (lock == null) return refused(mapping, controller, "mapping registry lock unavailable; added endpoints not mapped");
        PlatformTenant.ensureActive(mapping.getClass().getClassLoader());
        lock.lock();
        try {
            ClassLoader loader = mapping.getClass().getClassLoader();
            Method isHandler = Reflect.findMethod(mapping.getClass(), "isHandler", Class.class);
            Method detect = Reflect.findMethod(mapping.getClass(), "detectHandlerMethods", Object.class);
            if (isHandler == null || detect == null) return refused(mapping, controller, "SDK mapping lifecycle unavailable; added endpoints not mapped");
            isHandler.setAccessible(true);
            detect.setAccessible(true);
            @SuppressWarnings("unchecked")
            Class<? extends Annotation> override = (Class<? extends Annotation>) Class.forName(OVERRIDE, false, loader);
            Class<?> requestMapping = Class.forName("org.springframework.web.bind.annotation.RequestMapping", false, loader);
            Method hasAnnotation = Class.forName("org.springframework.core.annotation.AnnotatedElementUtils", false, loader)
                    .getMethod("hasAnnotation", java.lang.reflect.AnnotatedElement.class, Class.class);
            var handlers = new ArrayList<Method>();
            for (Method method : adapter.getClass().getDeclaredMethods()) {
                if (!(Boolean) hasAnnotation.invoke(null, method, requestMapping)) continue;
                if ((Boolean) hasAnnotation.invoke(null, method, override)) {
                    dropStandIns.run();
                    return refused(mapping, controller, "an added @RequestMappingOverride endpoint (" + method.getName()
                            + ") changes OCC priority selection read at startup");
                }
                handlers.add(method);
            }
            dropStandIns.run();
            if (!(Boolean) isHandler.invoke(mapping, controller)) return true;
            try {
                detect.invoke(mapping, adapter);
            } catch (Exception failed) {
                unregisterAdapter(mapping, adapter);
                return refused(mapping, controller, "added endpoints not mapped: " + Failures.describe(failed));
            }
            var registered = new java.util.HashSet<Method>();
            for (Object handler : ((Map<?, ?>) mapping.getClass().getMethod("getHandlerMethods").invoke(mapping)).values()) {
                if (handler.getClass().getMethod("getBean").invoke(handler) == adapter) {
                    registered.add((Method) handler.getClass().getMethod("getMethod").invoke(handler));
                }
            }
            for (Method method : handlers) {
                if (!registered.contains(method)) {
                    unregisterAdapter(mapping, adapter);
                    return refused(mapping, controller, "the added endpoint " + method.getName()
                            + " has the mapping of an OCC @RequestMappingOverride handler");
                }
            }
            RestartLedger.resolve(subject(mapping, controller), RESTART);
            return true;
        } catch (Exception failed) {
            try { unregisterAdapter(mapping, adapter); } catch (Exception cleanup) { failed.addSuppressed(cleanup); }
            return refused(mapping, controller, "added endpoints not mapped: " + Failures.describe(failed));
        } finally {
            lock.unlock();
        }
    }

    private static void unregisterAdapter(Object mapping, Object adapter) throws Exception {
        Method unregister = Reflect.findMethod(mapping.getClass(), "unregisterMapping", Object.class);
        unregister.setAccessible(true);
        for (var entry : new ArrayList<>(((Map<?, ?>) mapping.getClass().getMethod("getHandlerMethods").invoke(mapping)).entrySet())) {
            Object handler = entry.getValue();
            if (handler.getClass().getMethod("getBean").invoke(handler) == adapter) unregister.invoke(mapping, entry.getKey());
        }
    }

    static boolean rescan(Object mapping, Class<?> controller) {
        return rescan(mapping, controller, false);
    }

    /**
     * Rebuilds the registry the way startup builds it, then maps the stand-ins for added
     * handler methods again, so they pass the priorities just read too.
     *
     * @param controllerSaved the controller was saved: its stand-ins are left out, since the
     *        saved class decides whether it still has added handlers (mapped again afterwards
     *        by {@link #addEndpoints}). A priority change or a rollback keeps every stand-in.
     */
    @SuppressWarnings("unchecked")
    static boolean rescan(Object mapping, Class<?> controller, boolean controllerSaved) {
        Lock lock = SpringMvcReloader.registryWriteLock(mapping);
        if (lock == null) return refused(mapping, controller, "mapping registry lock unavailable; previous mappings retained");
        // The registry reads each handler's priority from the platform
        // configuration, which answers "no tenant active" on the reload thread.
        PlatformTenant.ensureActive(mapping.getClass().getClassLoader());
        lock.lock();
        try {
            Method handlers = mapping.getClass().getMethod("getHandlerMethods");
            Method unregister = Reflect.findMethod(mapping.getClass(), "unregisterMapping", Object.class);
            Method register = Reflect.findMethod(mapping.getClass(), "registerMapping",
                    Object.class, Object.class, Method.class);
            Method initialize = Reflect.findMethod(mapping.getClass(), "initHandlerMethods");
            if (unregister == null || register == null || initialize == null) {
                return refused(mapping, controller, "SDK mapping lifecycle unavailable; previous mappings retained");
            }
            unregister.setAccessible(true);
            register.setAccessible(true);
            initialize.setAccessible(true);
            var field = sdkType(mapping).getDeclaredField("overriddenRequestMapping");
            field.setAccessible(true);
            Map<Object, Object> priorities = (Map<Object, Object>) field.get(mapping);
            Map<Object, Object> oldPriorities = new LinkedHashMap<>(priorities);
            Map<?, ?> current = (Map<?, ?>) handlers.invoke(mapping);
            var saved = new ArrayList<Registration>();
            // Insertion order: stand-ins are mapped again in the order they were first mapped.
            var adapters = new LinkedHashMap<Object, Integer>();
            String ownStandIns = controller.getName() + SpringMvcReloader.ADAPTER_SUFFIX;
            for (var entry : current.entrySet()) {
                Object handler = entry.getValue();
                Object bean = handler.getClass().getMethod("getBean").invoke(handler);
                Method method = (Method) handler.getClass().getMethod("getMethod").invoke(handler);
                boolean standIn = method.getDeclaringClass().getName().contains(SpringMvcReloader.ADAPTER_SUFFIX);
                if (standIn && method.getDeclaringClass() == bean.getClass()) {
                    if (!(controllerSaved && bean.getClass().getName().startsWith(ownStandIns))) adapters.merge(bean, 1, Integer::sum);
                } else if (!(bean instanceof String)) {
                    return refused(mapping, controller, "instance registrations cannot be rediscovered; previous mappings retained");
                }
                saved.add(new Registration(entry.getKey(), bean, method));
            }
            // Resolve all reflection hooks before removing the first mapping.
            var clears = new ArrayList<Method>();
            for (String name : new String[]{"org.springframework.util.ReflectionUtils",
                    "org.springframework.core.annotation.AnnotationUtils"}) {
                clears.add(Class.forName(name, false, mapping.getClass().getClassLoader()).getMethod("clearCache"));
            }
            for (Method clear : clears) clear.invoke(null);
            Method detect = Reflect.findMethod(mapping.getClass(), "detectHandlerMethods", Object.class);
            if (detect == null && !adapters.isEmpty()) {
                return refused(mapping, controller, "SDK mapping lifecycle unavailable; previous mappings retained");
            }
            if (detect != null) detect.setAccessible(true);
            Object hidden = null;
            try {
                for (Registration old : saved) unregister.invoke(mapping, old.mapping());
                priorities.clear();
                initialize.invoke(mapping);
                for (Object adapter : adapters.keySet()) detect.invoke(mapping, adapter);
                // A stand-in mapped before cannot lose to a priority now: its handlers carry no
                // override and the override keys are fixed by the controllers' methods. A
                // controller saved with a new override on the same mapping can, though.
                var counts = new IdentityHashMap<Object, Integer>();
                for (Object handler : ((Map<?, ?>) handlers.invoke(mapping)).values()) {
                    counts.merge(handler.getClass().getMethod("getBean").invoke(handler), 1, Integer::sum);
                }
                for (var adapter : adapters.entrySet()) {
                    if (!adapter.getValue().equals(counts.getOrDefault(adapter.getKey(), 0))) hidden = adapter.getKey();
                }
            } catch (Exception failed) {
                try {
                    for (Object key : new ArrayList<>(((Map<?, ?>) handlers.invoke(mapping)).keySet())) {
                        unregister.invoke(mapping, key);
                    }
                    priorities.clear();
                    priorities.putAll(oldPriorities);
                    for (Registration old : saved) register.invoke(mapping, old.mapping(), old.bean(), old.method());
                } catch (Exception rollback) {
                    failed.addSuppressed(rollback);
                    return refused(mapping, controller, "registry recovery failed: " + Failures.describe(failed)
                            + "; recovery: " + Failures.describe(rollback));
                }
                return refused(mapping, controller, "previous mappings restored after rebuild failure: " + Failures.describe(failed));
            }
            if (hidden != null) {
                return refused(mapping, controller, "an endpoint added by an earlier reload now has the mapping of an OCC "
                        + "@RequestMappingOverride handler (" + hidden.getClass().getName() + ")");
            }
            RestartLedger.resolve(subject(mapping, controller), RESTART);
            return true;
        } catch (Exception failed) {
            return refused(mapping, controller, "mapping inspection failed: " + Failures.describe(failed));
        } finally {
            lock.unlock();
        }
    }

    /**
     * The registry reads each {@code @RequestMappingOverride} priority from the
     * configuration once, when it is built, and drops the handlers that lose.
     * A changed priority property was applied to the configuration and changed
     * nothing: the handler that lost at startup kept losing. Every registry
     * with a handler whose priority comes from one of the changed keys is
     * rebuilt, which reads the priorities again.
     *
     * @return how many registries were rebuilt
     */
    public static int reselect(Collection<String> changedKeys) {
        if (changedKeys == null || changedKeys.isEmpty()) return 0;
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        int rebuilt = 0;
        for (Object context : ApplicationContextHolder.getAllContexts()) {
            for (Object mapping : mappings(context)) {
                if (!seen.add(mapping)) continue;
                Class<?> controller = controllerUsing(mapping, changedKeys);
                if (controller == null) continue;
                if (rescan(mapping, controller)) {
                    StatusReporter.success("OCC handler priorities read again for " + controller.getName());
                    rebuilt++;
                }
            }
        }
        return rebuilt;
    }

    private static List<Object> mappings(Object context) {
        Class<?> type;
        try {
            // The loader fixed when the context was refreshed. The context's own
            // getClassLoader falls back to the calling thread's, which on the
            // reload thread is the agent's and cannot see OCC.
            Object factory = context.getClass().getMethod("getBeanFactory").invoke(context);
            ClassLoader loader = (ClassLoader) factory.getClass().getMethod("getBeanClassLoader").invoke(factory);
            type = Class.forName(TYPE, false, loader);
        } catch (Throwable notOcc) {
            return List.of();
        }
        try {
            // Existing singletons only. Allowing eager initialisation creates
            // lazy factory beans to learn their type, and on the reload thread
            // a request- or tenant-scoped one throws: measured on SAP Commerce,
            // where that left every priority change unapplied without a word.
            Map<?, ?> beans = (Map<?, ?>) context.getClass()
                    .getMethod("getBeansOfType", Class.class, boolean.class, boolean.class)
                    .invoke(context, type, false, false);
            return new ArrayList<>(beans.values());
        } catch (Throwable unreadable) {
            StatusReporter.warn("The OCC handler registry could not be read after a priority property changed ("
                    + Failures.describe(unreadable) + "); the previous selection stays until a restart.");
            RestartLedger.note("OCC handler priorities", "not read again after a priority property changed");
            return List.of();
        }
    }

    /**
     * The first handler type whose priority is read from one of the keys, the
     * way the registry names it. On OCC the registry sits in the dispatcher's
     * context and the controllers in its parent, so the parents are searched.
     */
    @SuppressWarnings("unchecked")
    private static Class<?> controllerUsing(Object mapping, Collection<String> keys) {
        String[] names;
        Object context;
        Method find, userClass, isHandler, getType, priorityProperty;
        Class<? extends Annotation> override;
        try {
            ClassLoader loader = mapping.getClass().getClassLoader();
            override = (Class<? extends Annotation>) Class.forName(OVERRIDE, false, loader);
            priorityProperty = override.getMethod("priorityProperty");
            find = Class.forName("org.springframework.core.annotation.AnnotationUtils", false, loader)
                    .getMethod("findAnnotation", Method.class, Class.class);
            userClass = Class.forName("org.springframework.util.ClassUtils", false, loader)
                    .getMethod("getUserClass", Class.class);
            isHandler = Reflect.findMethod(mapping.getClass(), "isHandler", Class.class);
            context = mapping.getClass().getMethod("getApplicationContext").invoke(mapping);
            if (isHandler == null || context == null) return null;
            isHandler.setAccessible(true);
            getType = context.getClass().getMethod("getType", String.class, boolean.class);
            Class<?> listable = Class.forName("org.springframework.beans.factory.ListableBeanFactory", false, loader);
            names = (String[]) Class.forName("org.springframework.beans.factory.BeanFactoryUtils", false, loader)
                    .getMethod("beanNamesForTypeIncludingAncestors", listable, Class.class)
                    .invoke(null, context, Object.class);
        } catch (Throwable unreadable) {
            StatusReporter.warn("A changed OCC priority could not be matched to its handlers ("
                    + Failures.describe(unreadable) + "); the previous selection stays until a restart.");
            RestartLedger.note("OCC handler priorities", "not read again after a priority property changed");
            return null;
        }
        for (String name : names) {
            try {
                Class<?> type = (Class<?>) getType.invoke(context, name, false);
                if (type == null || !(Boolean) isHandler.invoke(mapping, type)) continue;
                Class<?> user = (Class<?>) userClass.invoke(null, type);
                for (Class<?> c = user; c != null && c != Object.class; c = c.getSuperclass()) {
                    for (Method method : c.getDeclaredMethods()) {
                        Annotation found = (Annotation) find.invoke(null, method, override);
                        if (found == null) continue;
                        String key = (String) priorityProperty.invoke(found);
                        if (key.isEmpty()) {
                            key = "requestMappingOverride." + method.getDeclaringClass().getName()
                                    + "." + method.getName() + ".priority";
                        }
                        if (keys.contains(key)) return user;
                    }
                }
            } catch (Throwable unresolvable) {
                // One definition whose type cannot be resolved; it is not a handler the registry has.
            }
        }
        return null;
    }

    private static String subject(Object mapping, Class<?> controller) {
        // One web context recovering must not clear another context's concern.
        return controller.getName() + " (OCC registry " + Integer.toHexString(System.identityHashCode(mapping)) + ")";
    }

    private static boolean refused(Object mapping, Class<?> controller, String detail) {
        StatusReporter.warn(RESTART + " for " + controller.getName() + ": " + detail);
        RestartLedger.note(subject(mapping, controller), RESTART);
        return false;
    }

    private record Registration(Object mapping, Object bean, Method method) { }
}
