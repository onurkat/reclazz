/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring;

import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.ui.StatusReporter;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.onurkat.reclazz.ui.Failures;
import com.onurkat.reclazz.ui.Plural;
import com.onurkat.reclazz.util.Reflect;

/**
 * Puts changed properties into the running Environment and rebinds the beans
 * that read them.
 *
 * Spring Boot reads a properties file once, at startup, and binds it into
 * objects. Editing the file after that changes nothing at all, which is why
 * changing a timeout or a feature flag has meant a restart even though the
 * value is a field on a bean that is sitting right there.
 *
 * Two steps, both of them things Spring already does to itself. The changed
 * keys go in as a property source ahead of the others, so the Environment
 * answers with the new value. Then every {@code @ConfigurationProperties} bean
 * whose prefix is affected is put back through the binding post-processor, the
 * same one that filled it in at startup.
 *
 * Beyond the post-processor's reach, three more moves: a bean bound through its
 * constructor is destroyed and rebuilt against the updated Environment, a
 * {@code @Value} placeholder field is re-resolved and written directly, and a
 * bean that takes a changed {@code @Value} through its constructor is rebuilt
 * the same way the constructor-bound properties bean is. Scalar field SpEL
 * can use literals and arithmetic/conditional operators over placeholders;
 * application-code access is rejected before live values change. The same subset
 * is supported on scalar constructor parameters of directly constructed singletons
 * and on scalar @Bean factory parameters with verified native creation metadata.
 */
public final class SpringPropertyRebinder {

    private static final String BINDING_POST_PROCESSOR =
            "org.springframework.boot.context.properties.ConfigurationPropertiesBindingPostProcessor";
    private static final String ANNOTATION =
            "org.springframework.boot.context.properties.ConfigurationProperties";

    /** Ours, so a later save replaces it instead of stacking another layer. */
    static final String SOURCE_NAME = "reclazz-reloaded-properties";

    private final List<Object> applicationContexts;

    public SpringPropertyRebinder(List<Object> applicationContexts) {
        this.applicationContexts = applicationContexts;
    }

    /** Lower sources for deleted logger keys; the agent overlay cannot be its own fallback. */
    public Map<String,String> loggerFallbacks(java.util.Collection<String> keys) {
        Map<String,String> result=new LinkedHashMap<>();
        for(String key:keys) {
            String agreed=null;boolean first=true;
            for(Object context:applicationContexts) {
                try {
                    Object environment=PropertyChangeCheck.call(context,"getEnvironment");String value=null;
                    for(Object source:(Iterable<?>)PropertyChangeCheck.call(environment,"getPropertySources")) {
                        if(SOURCE_NAME.equals(PropertyChangeCheck.call(source,"getName")))continue;
                        Object raw=PropertyChangeCheck.call(source,"getProperty",key);
                        if(raw!=null){value=String.valueOf(raw);break;}
                    }
                    if(!first && !java.util.Objects.equals(agreed,value))throw new IllegalStateException("logger lower sources disagree between owners");
                    agreed=value;first=false;
                }catch(Exception failure){throw new IllegalStateException("logger lower sources unavailable",failure);}
            }
            if(agreed!=null)result.put(key,agreed);
        }
        return result;
    }
    public void forgetLoggerOverrides(java.util.Collection<String> keys) {
        for(Object context:applicationContexts)try {
            Object environment=PropertyChangeCheck.call(context,"getEnvironment");
            Object sources=PropertyChangeCheck.call(environment,"getPropertySources");
            Object source=PropertyChangeCheck.call(sources,"get",SOURCE_NAME);
            if(source==null)continue;
            Object values=PropertyChangeCheck.call(source,"getSource");
            if(!(values instanceof Map<?,?> old))throw new IllegalStateException("unknown logger overlay shape");
            Map<String,Object> next=new LinkedHashMap<>();old.forEach((key,value)->{if(!keys.contains(key))next.put(String.valueOf(key),value);});
            ClassLoader loader=environment.getClass().getClassLoader();
            Class<?> type=Class.forName("org.springframework.core.env.MapPropertySource",false,loader);
            Object replacement=type.getConstructor(String.class,Map.class).newInstance(SOURCE_NAME,next);
            PropertyChangeCheck.call(sources,"replace",SOURCE_NAME,replacement);
        }catch(Exception failure){throw new IllegalStateException("logger overlay removal failed",failure);}
    }

    /** Validate first; only completed work can accept the immutable file candidate. */
    public PropertyChangeOutcome apply(Map<String, String> changed) {
        return apply(changed, Runnable::run, () -> { });
    }

    public PropertyChangeOutcome apply(Map<String, String> changed,
                                       java.util.function.Consumer<Runnable> boundary,
                                       Runnable accepted) {
        Map<String, String> candidate = Map.copyOf(changed);
        var check = new PropertyChangeCheck().check(applicationContexts, candidate);
        if (!check.passed()) {
            check.findings().forEach(StatusReporter::warn);
            StatusReporter.warn((check.state() == PropertyChangeOutcome.State.REJECTED
                    ? "Rejected" : "Uncheckable") + ": the running configuration is unchanged. "
                    + Plural.of(candidate.size(), "changed key") + " held until the file binds clean.");
            return PropertyChangeOutcome.held(check.state(), check.findings());
        }
        PropertyChangeOutcome[] result = {PropertyChangeOutcome.held(
                PropertyChangeOutcome.State.NOT_RUN, List.of("Property application did not run"))};
        boundary.accept(() -> {
            for (Object context : applicationContexts) SpringDataSourceCheck.remember(context, candidate);
            result[0] = applyLive(candidate, Map.of(), true, check.selection());
            if (result[0].state() == PropertyChangeOutcome.State.APPLIED) accepted.run();
        });
        if (result[0].state() == PropertyChangeOutcome.State.PARTIAL) {
            result[0].findings().forEach(StatusReporter::warn);
            StatusReporter.warn("Property change partially applied; live values may differ. "
                    + "The file remains pending for the next save.");
        }
        return result[0];
    }

    PropertyChangeOutcome applyLive(Map<String, String> changed, Map<String, Object> resets,
                                    boolean updateSources, ValueSelection selection) {
        // Validate every context before the first live write (file callers also
        // validate before installing their replacement sources).
        try { validateSelection(changed, selection); }
        catch (Exception failure) {
            return PropertyChangeOutcome.held(PropertyChangeOutcome.State.UNCHECKABLE,
                    List.of(Failures.describe(failure)));
        }
        List<String> rebound = new ArrayList<>();
        List<String> rebuilt = new ArrayList<>();
        int valueFields = 0;
        List<String> failures = new ArrayList<>();
        // Read the live consumers before anything is rebuilt: a listener the
        // rebuild below registers again already reads the new value.
        var listenerNotes = ListenerPlaceholderNotes.find(applicationContexts, changed);
        Map<String, Consumer> consumedAtCreation = new LinkedHashMap<>();

        for (Object context : applicationContexts) {
            try {
                if (updateSources && !updateEnvironment(context, changed, true)) continue;
                rebound.addAll(rebind(context, changed, resets, failures, consumedAtCreation));
                valueFields += reinjectValueFields(context, selection.forContext(context, changed), failures);
                rebuilt.addAll(recreateValueConstructorBeans(context, selection.forContext(context, changed), failures, applicationContexts));
            } catch (Throwable t) {
                String finding = context.getClass().getSimpleName() + ": " + Failures.describe(t);
                failures.add(finding);
                RestartLedger.note(context.getClass().getSimpleName(), "property application failed");
            }
        }
        // A pool takes a size or a timeout and cannot take a URL. Asked after
        // the rebind, because the rebind is what makes the properties objects
        // current and the pool's disagreement with them is the whole signal.
        new SpringDataSourceCheck(applicationContexts).report(changed);
        // A @KafkaListener, @RabbitListener or @JmsListener resolved its
        // placeholders when its container was built and keeps consuming what
        // they said then. Named, not rerouted, and never a failure of the save.
        java.util.Set<String> listenerKeys = listenerNotes.report();

        if (valueFields > 0) {
            StatusReporter.success("Re-injected "
                    + Plural.of(valueFields, "@Value field")
                    + " reading the changed propert"
                    + (changed.size() == 1 ? "y" : "ies"));
        }
        if (!rebuilt.isEmpty()) {
            StatusReporter.success("Rebuilt "
                    + Plural.of(rebuilt.size(), "bean")
                    + Plural.word(rebuilt.size(),
                            " that takes a changed @Value at creation: ",
                            " that take a changed @Value at creation: ")
                    + rebuilt);
        }
        List<String> notices = staleConsumerNotices(consumedAtCreation, rebound, rebuilt);
        if (updateSources && failures.isEmpty() && !changed.isEmpty()) {
            for (Object context : applicationContexts) {
                try {
                    Method getter = Reflect.findMethod(context.getClass(), "getEnvironment");
                    if (getter == null) continue;
                    Object environment = getter.invoke(context);
                    if (environment == null) continue;
                    Object source = PropertyChangeCheck.call(PropertyChangeCheck.call(environment, "getPropertySources"), "get", SOURCE_NAME);
                    if (source != null && PropertyChangeCheck.call(source, "getSource") instanceof OverlayValues values)
                        values.accepted = Map.copyOf(values);
                } catch (Exception failure) { failures.add("Overlay acceptance failed: " + Failures.describe(failure)); }
            }
        }
        return new PropertyChangeOutcome(failures.isEmpty() ? PropertyChangeOutcome.State.APPLIED
                : PropertyChangeOutcome.State.PARTIAL, rebound, valueFields, rebuilt, failures, listenerKeys, notices);
    }

    /**
     * Name every bean that was built from a properties bean this save rebound
     * and is still holding what it read at creation. Nothing rebuilds them: a
     * client or a pool made from a URL keeps that URL, so the save says so and
     * the restart ledger keeps it, instead of reporting the change as complete.
     */
    private static List<String> staleConsumerNotices(Map<String, Consumer> consumedAtCreation,
                                                     List<String> rebound, List<String> rebuilt) {
        List<String> notices = new ArrayList<>();
        for (Map.Entry<String, Consumer> consumer : consumedAtCreation.entrySet()) {
            String name = consumer.getKey();
            // Rebound or rebuilt in this same save: it already has the new values.
            if (rebound.contains(name) || rebuilt.contains(name)) continue;
            // Keeps the properties bean itself (rebound in place, or re-pointed
            // to the replacement): it reads the new values when it next asks.
            if (holdsProperties(consumer.getValue().context(), name, consumer.getValue().properties())) continue;
            String prefix = consumer.getValue().prefix();
            String properties = prefix.isEmpty() ? "the changed properties" : "the \"" + prefix + "\" properties";
            String notice = name + " was built from " + properties
                    + " at startup and keeps the old values until a restart";
            notices.add(notice);
            RestartLedger.note(name, "built from " + properties + " at startup and keeps the old values");
            StatusReporter.warn(notice + ".");
        }
        return notices;
    }

    void validateSelection(Map<String, String> changed, ValueSelection selection) throws Exception {
        if (selection == null) throw new IllegalStateException("Missing @Value selection");
        for (Object context : applicationContexts) {
            Method getter = Reflect.findMethod(context.getClass(), "getEnvironment");
            if (getter != null && getter.invoke(context) != null) selection.forContext(context, changed);
        }
    }

    /**
     * Write the new value into every singleton field whose {@code @Value}
     * placeholder reads a changed key.
     *
     * <p>Spring resolves {@code @Value} once, at injection time, and nothing
     * re-reads it: the Environment could hold the new value forever and the
     * field would keep the old one. The fields are found by sweeping the live
     * singletons, matching the placeholder text against the changed keys, and
     * resolving through the bean factory's own embedded-value resolver, so the
     * default syntax and nesting behave exactly as they did at startup.
     *
     * <p>Field SpEL uses the same restricted evaluator as the precheck; it
     * cannot reach application beans or methods. A direct-placeholder
     * {@code @Value} constructor parameter has no field to write into; it is answered
     * by {@link #recreateValueConstructorBeans}, the same way the
     * constructor-bound properties bean is.
     */
    private static int reinjectValueFields(Object context, java.util.function.Predicate<String> affected,
                                           List<String> failures) throws Exception {
        int injected = 0;
        Object factory = SpringBeans.getBeanFactory(context);
        Object converter = PropertyChangeCheck.call(factory, "getTypeConverter");
        for (ValueTarget target : valueTargets(context, affected)) {
            if (target.field() == null) continue;
            try {
                Object resolved = PropertyChangeCheck.call(factory, "resolveEmbeddedValue", target.expression());
                resolved = PropertyValueExpression.evaluate(context, target, resolved);
                // Pass the field so the converter honours its generic element
                // types, so an inline list or map converts each element.
                Object converted = PropertyChangeCheck.call(converter, "convertIfNecessary",
                        resolved, target.type(), target.field());
                target.field().setAccessible(true);
                target.field().set(target.bean(), converted);
                injected++;
            } catch (Throwable failure) {
                failures.add(target.member() + ": " + Failures.describe(failure));
                RestartLedger.note(target.member(), "@Value field could not take the changed property");
            }
        }
        return injected;
    }

    record ValueTarget(Object bean, java.lang.reflect.Field field, Class<?> type,
                       String expression, String member, String unsupportedReason) { }

    /** One sweep defines the targets both checking and live application handle. */
    static List<ValueTarget> valueTargets(Object context, Map<String, String> changed) throws Exception {
        return valueTargets(context, changed, null);
    }

    static List<ValueTarget> valueTargets(Object context, Map<String, String> changed, Object environment) throws Exception {
        return valueTargets(context, new PropertyValueDependencies(context, changed, environment));
    }

    static List<ValueTarget> valueTargets(Object context, java.util.function.Predicate<String> affected) throws Exception {
        List<ValueTarget> targets = new ArrayList<>();
        Object factory = SpringBeans.getBeanFactory(context);
        @SuppressWarnings("unchecked")
        Class<? extends java.lang.annotation.Annotation> annotation =
                (Class<? extends java.lang.annotation.Annotation>) Class.forName(
                        "org.springframework.beans.factory.annotation.Value", true, context.getClass().getClassLoader());
        Method value = annotation.getMethod("value");
        for (String name : (String[]) PropertyChangeCheck.call(factory, "getSingletonNames")) {
            Object singleton = PropertyChangeCheck.call(factory, "getSingleton", name);
            if (singleton == null) continue;
            Object bean = unwrapAopProxy(singleton);
            Class<?> type = userClass(bean.getClass());
            for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                for (java.lang.reflect.Field field : c.getDeclaredFields()) {
                    var found = field.getAnnotation(annotation);
                    if (found == null) continue;
                    String expression = (String) value.invoke(found);
                    if (affected.test(expression))
                        targets.add(new ValueTarget(bean, field, field.getType(), expression, name + "." + field.getName(), null));
                }
            }
            var factoryValues = SpringFactoryValues.inspect(factory, name, singleton, annotation, value, affected);
            if (factoryValues != null) {
                targets.addAll(factoryValues.targets());
                // The factory, not a constructor on its returned class, owns
                // argument resolution. Even an unrelated save follows this rule.
                continue;
            }
            // Recreation re-evaluates every argument, not just the one whose
            // property changed. Validate the unchanged @Value arguments too.
            boolean computedConstructor = hasConstructorExpression(type, annotation, value)
                    && takesChangedValue(type, affected, annotation, value);
            String unsupported = computedConstructor
                    ? constructorExpressionProblem(factory, name, singleton, type) : null;
            for (var constructor : type.getDeclaredConstructors()) {
                var parameters = constructor.getParameters();
                for (int i = 0; i < parameters.length; i++) {
                    var found = parameters[i].getAnnotation(annotation);
                    if (found == null) continue;
                    String expression = (String) value.invoke(found);
                    if (computedConstructor || affected.test(expression))
                        targets.add(new ValueTarget(bean, null, parameters[i].getType(), expression,
                                name + ".<init>[" + i + "]", unsupported));
                }
            }
        }
        return targets;
    }

    /**
     * Rebuild every singleton that takes a changed {@code @Value} through its
     * constructor.
     *
     * <p>A constructor parameter has no field to write the new value into: by
     * the time the bean exists the value has already been passed in, and
     * whatever the constructor did with it (stored it, derived something from
     * it, handed it to a client it built) is not something a field write can
     * undo. That is the same shape as a constructor-bound
     * {@code @ConfigurationProperties} bean, and it gets the same answer:
     * the instance is not mutated, it is replaced. Destroying and re-creating
     * the singleton runs the constructor Spring ran at startup, this time
     * against an Environment that already holds the new value, and the
     * stale-reference sweep re-points the holders of the old instance.
     *
     * <p>Beans the post-processor already rebound are skipped: a
     * {@code @ConfigurationProperties} class is {@link #rebind}'s to handle,
     * and rebuilding it here as well would throw away the instance that path
     * just filled in.
     */
    private static List<String> recreateValueConstructorBeans(Object context,
                                                              java.util.function.Predicate<String> affected, List<String> failures, List<Object> contexts) {
        List<String> rebuilt = new ArrayList<>();
        java.util.Set<String> coordinated = new java.util.HashSet<>();
        try {
            Object beanFactory = SpringBeans.getBeanFactory(context);
            Method getSingletonNames = Reflect.findMethod(beanFactory.getClass(), "getSingletonNames");
            Method getSingleton = Reflect.findMethod(beanFactory.getClass(), "getSingleton", String.class);
            if (getSingletonNames == null || getSingleton == null) return rebuilt;

            ClassLoader loader = context.getClass().getClassLoader();
            @SuppressWarnings("unchecked")
            Class<? extends java.lang.annotation.Annotation> valueAnnotation =
                    (Class<? extends java.lang.annotation.Annotation>) Class.forName(
                            "org.springframework.beans.factory.annotation.Value", true, loader);
            Method valueMember = valueAnnotation.getMethod("value");

            Class<? extends java.lang.annotation.Annotation> propertiesAnnotation = null;
            try {
                @SuppressWarnings("unchecked")
                Class<? extends java.lang.annotation.Annotation> found =
                        (Class<? extends java.lang.annotation.Annotation>) Class.forName(
                                ANNOTATION, true, loader);
                propertiesAnnotation = found;
            } catch (Throwable notSpringBoot) {
                // No @ConfigurationProperties on this loader, so no bean here
                // can be one, and nothing needs skipping.
            }

            for (String name : (String[]) getSingletonNames.invoke(beanFactory)) {
                // A helper transaction may already have reconstructed this owner
                // against the new Environment. Do not destroy its fresh consumer again.
                if (coordinated.contains(name)) continue;
                Object bean;
                try {
                    bean = getSingleton.invoke(beanFactory, name);
                } catch (Throwable notNow) {
                    continue;
                }
                if (bean == null) continue;

                Class<?> type = userClass(unwrapAopProxy(bean).getClass());
                var factoryValues = SpringFactoryValues.inspect(beanFactory, name, bean,
                        valueAnnotation, valueMember, affected);
                if (factoryValues != null) {
                    if (factoryValues.targets().isEmpty()) continue;
                    if (factoryValues.targets().stream().anyMatch(target -> target.unsupportedReason() != null))
                        failures.add(name + ": @Value factory creation policy changed after validation");
                    else if (rebuildSingleton(context, name, type, contexts, coordinated)) rebuilt.add(name);
                    else failures.add(name + ": @Value factory bean could not be rebuilt");
                    continue;
                }
                if (propertiesAnnotation != null && type.getAnnotation(propertiesAnnotation) != null) {
                    continue;
                }
                if (!takesChangedValue(type, affected, valueAnnotation, valueMember)) continue;

                if (rebuildSingleton(context, name, type, contexts, coordinated)) rebuilt.add(name);
                else failures.add(name + ": @Value constructor bean could not be rebuilt");
            }
        } catch (Throwable notSpringShaped) {
            failures.add(context.getClass().getSimpleName() + ": " + Failures.describe(notSpringShaped));
        }
        return rebuilt;
    }

    /**
     * Whether any constructor of this class takes a {@code @Value} reading one
     * of the changed keys.
     *
     * <p>Direct-placeholder selection retains its conservative sweep of every
     * constructor. A bean declaring constructor SpEL must additionally pass
     * constructorExpressionProblem in the precheck: a single constructor and
     * Spring's cached creation policy must agree before any live mutation.
     */
    static boolean takesChangedValue(Class<?> type, Map<String, String> changed,
                                     Class<? extends java.lang.annotation.Annotation> valueAnnotation,
                                     Method valueMember) {
        return takesChangedValue(type, expression -> referencesChangedKey(expression, changed),
                valueAnnotation, valueMember);
    }

    private static boolean takesChangedValue(Class<?> type, java.util.function.Predicate<String> affected,
                                     Class<? extends java.lang.annotation.Annotation> valueAnnotation,
                                     Method valueMember) {
        for (java.lang.reflect.Constructor<?> constructor : type.getDeclaredConstructors()) {
            for (java.lang.annotation.Annotation[] parameter : constructor.getParameterAnnotations()) {
                for (java.lang.annotation.Annotation annotation : parameter) {
                    if (!valueAnnotation.isInstance(annotation)) continue;
                    String expression;
                    try {
                        expression = String.valueOf(valueMember.invoke(annotation));
                    } catch (Throwable oneParameter) {
                        // A parameter whose annotation cannot be read is not a
                        // reason to rebuild the bean.
                        continue;
                    }
                    // A failed dependency trace must reach the precheck as
                    // uncheckable, rather than silently skipping this bean.
                    if (affected.test(expression)) return true;
                }
            }
        }
        return false;
    }

    private static boolean hasConstructorExpression(Class<?> type,
            Class<? extends java.lang.annotation.Annotation> annotation, Method value) throws Exception {
        for (var constructor : type.getDeclaredConstructors()) {
            for (var parameter : constructor.getParameters()) {
                var found = parameter.getAnnotation(annotation);
                if (found != null && PropertyValueExpression.isExpression((String) value.invoke(found))) return true;
            }
        }
        return false;
    }

    /** Prove Spring will re-resolve this constructor, rather than call a factory or supplier. */
    private static String constructorExpressionProblem(Object factory, String name, Object singleton, Class<?> type) {
        try {
            if (PropertyTransactionProxy.target(singleton, factory.getClass().getClassLoader()).getClass() != type)
                return "computed constructor metadata does not describe the creation target";
            if (type.getDeclaredConstructors().length != 1)
                return "computed constructor parameters require exactly one constructor";
            for (var annotation : type.getAnnotations()) {
                if (annotation.annotationType().getName().equals(ANNOTATION))
                    return "@ConfigurationProperties uses its own constructor binding path";
            }
            if (!Boolean.TRUE.equals(PropertyChangeCheck.call(factory, "containsBeanDefinition", name)))
                return "computed constructor parameters require a bean definition, not a manual singleton";
            Object definition = PropertyChangeCheck.call(factory, "getMergedBeanDefinition", name);
            if (!Boolean.TRUE.equals(PropertyChangeCheck.call(definition, "isSingleton")))
                return "computed constructor parameters require singleton scope";
            if (PropertyChangeCheck.call(definition, "getFactoryMethodName") != null
                    || PropertyChangeCheck.call(definition, "getFactoryBeanName") != null)
                return "computed constructor parameters do not support factory methods";
            if (PropertyChangeCheck.call(definition, "getInstanceSupplier") != null)
                return "computed constructor parameters do not support instance suppliers";
            if (!type.getName().equals(PropertyChangeCheck.call(definition, "getBeanClassName")))
                return "bean definition does not directly construct the live class";
            if (Boolean.TRUE.equals(PropertyChangeCheck.call(definition, "hasConstructorArgumentValues"))
                    || Boolean.TRUE.equals(PropertyChangeCheck.call(definition, "hasMethodOverrides")))
                return "explicit constructor arguments or method overrides are unsupported";
            // Spring's constructor cache is read only. A prepared argument is
            // resolved again by ConstructorResolver; a resolved value is reused.
            var constructor = type.getDeclaredConstructors()[0];
            if (!constructor.equals(Reflect.readField(definition, "resolvedConstructorOrFactoryMethod"))
                    || Reflect.readField(definition, "resolvedConstructorArguments") != null
                    || !(Reflect.readField(definition, "preparedConstructorArguments") instanceof Object[] prepared)
                    || prepared.length != constructor.getParameterCount())
                return "Spring's re-resolvable constructor arguments could not be verified";
            return null;
        } catch (Throwable failure) {
            return "constructor creation policy could not be verified: " + Failures.describe(failure);
        }
    }

    /** Replace the singleton and re-point what held it, or say why it stayed. */
    private static boolean rebuildSingleton(Object context, String beanName, Class<?> type, List<Object> contexts, java.util.Set<String> coordinated) {
        try {
            var refresh = SpringBeanReloader.destroyAndRefreshBean(context, beanName, contexts);
            Object[] pair = refresh.instances();
            if (pair == null || pair[1] == null) {
                RestartLedger.note(beanName,
                        "a @Value construction parameter that could not be rebuilt in place");
                StatusReporter.warn(beanName + " takes a changed @Value at creation "
                        + "and could not be rebuilt in place. A restart is what applies it.");
                return false;
            }
            coordinated.addAll(refresh.names());
            if (pair[0] != null && pair[0] != pair[1]) {
                java.util.IdentityHashMap<Object, Object> replaced = new java.util.IdentityHashMap<>();
                replaced.put(pair[0], pair[1]);
                SpringBeanReloader.healStaleReferences(java.util.List.of(context), replaced);
            }
            return true;
        } catch (Throwable t) {
            RestartLedger.note(beanName,
                    "a @Value construction parameter that could not be rebuilt in place");
            StatusReporter.warn("Rebuilding " + beanName + " (" + type.getSimpleName()
                    + ") failed (" + (Failures.describe(t) == null ? t.getClass().getSimpleName() : Failures.describe(t))
                    + "); the old bean may already be destroyed. "
                    + "A restart is what applies the new one.");
            return false;
        }
    }

    /** Whether the placeholder text reads any of the changed keys. */
    static boolean referencesChangedKey(String expression, Map<String, String> changed) {
        if (expression == null || !expression.contains("${")) return false;
        for (String key : changed.keySet()) {
            if (expression.contains("${" + key + "}")
                    || expression.contains("${" + key + ":")) {
                return true;
            }
        }
        return false;
    }

    /** The bean behind an AOP proxy, or the bean itself when there is none. */
    private static Object unwrapAopProxy(Object bean) {
        try {
            Object current = bean;
            for (int depth = 0; depth < 5; depth++) {
                Method getTargetSource = Reflect.findMethod(current.getClass(), "getTargetSource");
                if (getTargetSource == null || !current.getClass().getName().contains("$")) {
                    return current;
                }
                Object targetSource = getTargetSource.invoke(current);
                if (targetSource == null) return current;
                Method getTarget = Reflect.findMethod(targetSource.getClass(), "getTarget");
                if (getTarget == null) return current;
                Object target = getTarget.invoke(targetSource);
                if (target == null || target == current) return current;
                current = target;
            }
            return current;
        } catch (Throwable notAProxy) {
            return bean;
        }
    }

    /**
     * Adds the changed keys ahead of every other source.
     *
     * Editing the source the value came from would be closer to what the
     * developer wrote, but there is no reliable way back to it: a key can come
     * from a file, an environment variable or a command line, and Boot names
     * those sources differently across versions. Overriding is honest about
     * what happened and is undone by the restart that reloads the file anyway.
     */
    /** Keep retry provenance in the owned map, without retaining a Context. */
    static final class OverlayValues extends LinkedHashMap<String, Object> {
        Map<String, Object> accepted;
        OverlayValues(Map<String, Object> current, Map<String, Object> accepted) {
            super(current); this.accepted = Map.copyOf(accepted);
        }
    }

    boolean updateEnvironment(Object context, Map<String, String> changed) throws Exception {
        return updateEnvironment(context, changed, false);
    }

    private boolean updateEnvironment(Object context, Map<String, String> changed, boolean pending) throws Exception {
        Method getEnvironment = Reflect.findMethod(context.getClass(), "getEnvironment");
        if (getEnvironment == null) return false;
        Object environment = getEnvironment.invoke(context);
        if (environment == null) return false;

        Method getPropertySources = Reflect.findMethod(environment.getClass(), "getPropertySources");
        if (getPropertySources == null) return false;
        Object sources = getPropertySources.invoke(environment);

        Map<String, Object> values = new LinkedHashMap<>();
        Object existing = invokeIfPresent(sources, "get", SOURCE_NAME);
        Map<String, Object> accepted = Map.of();
        if (existing != null) {
            Object source = existing.getClass().getMethod("getSource").invoke(existing);
            if (source instanceof Map<?, ?> previous) {
                for (var entry : previous.entrySet()) values.put(String.valueOf(entry.getKey()), entry.getValue());
                accepted = previous instanceof OverlayValues overlay ? overlay.accepted : Map.copyOf(values);
            }
        }
        values.putAll(changed);
        if (pending) values = new OverlayValues(values, accepted);

        Class<?> mapSource = Class.forName("org.springframework.core.env.MapPropertySource",
                true, environment.getClass().getClassLoader());
        Object replacement = mapSource.getConstructor(String.class, Map.class)
                .newInstance(SOURCE_NAME, values);

        Class<?> propertySource = Class.forName("org.springframework.core.env.PropertySource",
                true, environment.getClass().getClassLoader());
        if (existing != null) {
            sources.getClass().getMethod("replace", String.class, propertySource)
                    .invoke(sources, SOURCE_NAME, replacement);
        } else {
            sources.getClass().getMethod("addFirst", propertySource).invoke(sources, replacement);
        }
        return true;
    }

    private List<String> rebind(Object context, Map<String, String> changed, Map<String, Object> resets,
                                List<String> failures, Map<String, Consumer> consumedAtCreation) throws Exception {
        List<String> rebound = new ArrayList<>();

        ClassLoader loader = context.getClass().getClassLoader();
        Class<?> annotation;
        try { annotation = Class.forName(ANNOTATION, true, loader); }
        catch (ClassNotFoundException noBoot) { return rebound; }

        @SuppressWarnings("unchecked")
        Map<String, Object> beans = (Map<String, Object>) context.getClass()
                .getMethod("getBeansWithAnnotation", Class.class)
                .invoke(context, annotation);
        if (beans.isEmpty()) return rebound;

        Object postProcessor;
        try {
            postProcessor = context.getClass().getMethod("getBean", String.class)
                    .invoke(context, BINDING_POST_PROCESSOR);
        } catch (Throwable notBoot) {
            failures.add("ConfigurationProperties binding post-processor unavailable: " + Failures.describe(notBoot));
            return rebound;
        }
        Method rebindMethod = postProcessor.getClass()
                .getMethod("postProcessBeforeInitialization", Object.class, String.class);

        for (Map.Entry<String, Object> bean : beans.entrySet()) {
            String prefix = prefixOf(context, bean.getKey(), bean.getValue(), annotation);
            if (!affects(changed.keySet(), prefix)) continue;

            rebindBean(context, bean, prefix, postProcessor, rebindMethod, resets, failures, consumedAtCreation, rebound);
        }
        return rebound;
    }

    private static void rebindBean(Object context, Map.Entry<String, Object> bean, String prefix, Object postProcessor,
                                   Method rebindMethod, Map<String, Object> resets, List<String> failures,
                                   Map<String, Consumer> consumedAtCreation, List<String> rebound) throws Exception {
        ClassLoader loader = context.getClass().getClassLoader();
        // Asked to rebind one of these, the post-processor returns without
        // complaint and without doing anything, so the check has to happen
        // here. There is nothing to write a new value into, but there is a
        // bean definition to build a new instance from: the Environment
        // already holds the changed keys at this point, so destroying and
        // re-creating the singleton binds the new values through the same
        // constructor path startup used, and the stale-reference sweep
        // re-points the fields that held the old instance.
        Boolean constructorBound = boundThroughConstructor(context, bean.getKey(), bean.getValue());
        if (constructorBound == null) {
            // Neither Boot's own record of the bind method nor the class
            // shape says how this bean was bound. Rebinding it anyway could
            // report a value it never took, so it is left to a restart.
            failures.add(bean.getKey() + ": could not tell how Spring Boot binds this bean; "
                    + "a restart applies the change");
            RestartLedger.note(bean.getKey(),
                    "properties under \"" + prefix + "\" that only a restart can bind");
            StatusReporter.warn("Could not tell how Spring Boot binds " + bean.getKey()
                    + ". A restart is what applies the change.");
            return;
        }
        // Read before the rebind: rebuilding the bean scrubs these edges.
        List<String> consumers = creationConsumers(context, bean.getKey(), bean.getValue());
        if (constructorBound) {
            String problem = recreateConstructorBound(context, bean.getKey(), prefix);
            if (problem == null) {
                rebound.add(bean.getKey());
                for (String consumer : consumers) consumedAtCreation.put(consumer, new Consumer(context, bean.getKey(), prefix));
            } else failures.add(bean.getKey() + (problem.startsWith("is ") ? " " : ": ") + problem);
            return;
        }

        try {
            if (resets.containsKey(bean.getKey())) {
                Class.forName("org.springframework.beans.BeanUtils", true, loader)
                        .getMethod("copyProperties", Object.class, Object.class)
                        .invoke(null, resets.get(bean.getKey()), unwrapAopProxy(bean.getValue()));
            } else rebindMethod.invoke(postProcessor, bean.getValue(), bean.getKey());
            rebound.add(bean.getKey());
            for (String consumer : consumers) consumedAtCreation.put(consumer, new Consumer(context, bean.getKey(), prefix));
        } catch (Throwable t) {
            String detail = bindingFailure(t);
            failures.add(bean.getKey() + ": " + detail);
            RestartLedger.note(bean.getKey(),
                    "properties under \"" + prefix + "\" that could not be rebound");
            StatusReporter.warn("Could not rebind " + bean.getKey() + ": " + detail + ". A restart is required.");
        }
    }

    private static String bindingFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause.getClass().getName().equals("org.springframework.boot.context.properties.bind.validation.BindValidationException")) {
                try {
                    var validation = (Iterable<?>) PropertyChangeCheck.call(cause, "getValidationErrors");
                    List<String> errors = new ArrayList<>();
                    for (Object error : validation) {
                        Method field = Reflect.findMethod(error.getClass(), "getField");
                        String subject = field == null ? "bean" : String.valueOf(field.invoke(error));
                        errors.add(subject + " (" + PropertyChangeCheck.call(error, "getCode") + ")");
                    }
                    return "validation failed for " + String.join(", ", errors);
                } catch (Exception unknown) { break; }
            }
            if (cause.getCause() == cause) break;
        }
        return Failures.describe(failure);
    }

    /** Both fingerprints describe user bytecode, including on consecutive virtual saves. */
    public static boolean addedBindableMember(com.onurkat.reclazz.transform.KeepBaseline.Fingerprint old,
                                              com.onurkat.reclazz.transform.KeepBaseline.Fingerprint current) {
        if (old == null || current == null) return false;
        if (!old.fields().containsAll(current.fields())) return true;
        if (old.methods().keySet().containsAll(current.methods().keySet())) return false;
        for (String method : current.methods().keySet()) {
            if (method.startsWith("set") && method.indexOf(':') > 3 && method.endsWith(")V")
                    && !old.methods().containsKey(method)
                    && org.objectweb.asm.Type.getArgumentTypes(method.substring(method.indexOf(':') + 1)).length == 1) return true;
        }
        return false;
    }

    public void rebindAddedMember(Class<?> changed) throws Exception {
        List<String> failures = new ArrayList<>();
        for (Object context : applicationContexts) {
            ClassLoader loader = context.getClass().getClassLoader();
            Class<?> annotation;
            try { annotation = Class.forName(ANNOTATION, false, loader); }
            catch (ClassNotFoundException noBoot) { continue; }
            var factory = SpringBeans.getBeanFactory(context);
            if (!Boolean.TRUE.equals(PropertyChangeCheck.call(factory, "containsSingleton", BINDING_POST_PROCESSOR))) continue;
            String[] names = (String[]) context.getClass().getMethod("getBeanNamesForAnnotation", Class.class)
                    .invoke(context, annotation);
            List<String> rebound = new ArrayList<>();
            Map<String, Consumer> consumers = new LinkedHashMap<>();
            Map<String, Object> owners = new LinkedHashMap<>();
            for (String name : names) {
                Object bean = PropertyChangeCheck.call(factory, "getSingleton", name);
                if (bean != null && reaches(userClass(unwrapAopProxy(bean).getClass()), changed, new java.util.HashSet<>())) {
                    owners.put(name, bean);
                }
            }
            if (owners.isEmpty()) continue;
            Object processor = context.getClass().getMethod("getBean", String.class).invoke(context, BINDING_POST_PROCESSOR);
            Object binder = Reflect.readField(processor, "binder");
            clearCachedBinderType(loader, changed, binder);
            com.onurkat.reclazz.bootstrap.JacksonBridge.registerBoundProperties(changed);
            // Boot creates its own validator factory, outside the context's Validator beans.
            Object validator = Reflect.readField(binder, "jsr303Validator");
            Object delegate = Reflect.readField(validator, "delegate");
            Object validatorFactory = Reflect.readField(delegate, "validatorFactory");
            if (validatorFactory != null) SpringValidatorReloader.clearConstraintCaches(validatorFactory, changed);
            Method bind = processor.getClass().getMethod("postProcessBeforeInitialization", Object.class, String.class);
            for (var owner : owners.entrySet()) {
                rebindBean(context, owner, prefixOf(context, owner.getKey(), owner.getValue(), annotation),
                        processor, bind, Map.of(), failures, consumers, rebound);
            }
            staleConsumerNotices(consumers, rebound, List.of());
            if (!rebound.isEmpty()) com.onurkat.reclazz.ui.ReloadEffects.note("configuration properties rebound: " + String.join(", ", rebound));
        }
        if (!failures.isEmpty()) throw new IllegalStateException(String.join(", ", failures));
    }

    /** Walk declared property types without calling application getters or creating a nested object. */
    private static boolean reaches(Class<?> type, Class<?> changed, java.util.Set<Class<?>> visited) {
        if (changed.isAssignableFrom(type)) return true;
        if (type.getClassLoader() == null || type.isEnum() || type.isArray() || !visited.add(type)) return false;
        for (Method getter : type.getMethods()) {
            if (java.lang.reflect.Modifier.isStatic(getter.getModifiers()) || getter.getParameterCount() != 0
                    || getter.getReturnType() == void.class || getter.getDeclaringClass() == Object.class) continue;
            String name = getter.getName();
            boolean property = (name.startsWith("get") && name.length() > 3)
                    || (name.startsWith("is") && name.length() > 2 && getter.getReturnType() == boolean.class);
            if (property && reaches(getter.getReturnType(), changed, visited)) return true;
        }
        return false;
    }

    private static void clearCachedBinderType(ClassLoader loader, Class<?> changed, Object propertiesBinder) throws Exception {
        Class<?> bean = Class.forName("org.springframework.boot.context.properties.bind.JavaBeanBinder$Bean", false, loader);
        var resolvedType = Reflect.findField(bean, "resolvedType");
        if (resolvedType == null) throw new NoSuchFieldException("JavaBeanBinder cached bean type");
        java.lang.reflect.Field cachedField;
        try { cachedField = bean.getDeclaredField("cached"); }
        catch (NoSuchFieldException noStaticCache) {
            // Boot 4's Context shares the owning Binder's cache across binds.
            Object binder = Reflect.readField(propertiesBinder, "binder");
            if (binder == null) return;
            if (!(Reflect.readField(binder, "cache") instanceof Map<?, ?> cache)) {
                throw new IllegalStateException("Spring Boot Binder cache is unavailable");
            }
            Object descriptions = cache.get(bean);
            if (descriptions == null) return;
            if (!(descriptions instanceof Map<?, ?> entries)) {
                throw new IllegalStateException("Spring Boot JavaBeanBinder cache has an unknown shape");
            }
            for (var entry : entries.entrySet()) {
                Object description = entry.getValue();
                if (resolvedType.get(description) instanceof Class<?> type && changed.isAssignableFrom(type)) {
                    entries.remove(entry.getKey(), description);
                }
            }
            return;
        }
        var cached = java.lang.invoke.MethodHandles.privateLookupIn(bean, java.lang.invoke.MethodHandles.lookup())
                .unreflectVarHandle(cachedField);
        Object entry = cached.getVolatile();
        if (entry == null) return;
        if (resolvedType.get(entry) instanceof Class<?> type && changed.isAssignableFrom(type)) {
            cached.compareAndSet(entry, null);
        }
    }

    /**
     * Whether the bean was filled in through its constructor, which leaves
     * nothing to write a new value into.
     *
     * A record is the common shape, and an explicitly annotated constructor
     * the other. Both are asking for immutability, and immutability is kept:
     * the instance is never mutated, it is replaced, the way every other
     * immutable value gets a new state.
     */
    static boolean isConstructorBound(Object bean) {
        Class<?> type = userClass(bean.getClass());
        if (type.isRecord()) return true;

        for (java.lang.reflect.Constructor<?> constructor : type.getDeclaredConstructors()) {
            for (java.lang.annotation.Annotation annotation : constructor.getAnnotations()) {
                // By simple name: Spring Boot has moved this annotation
                // between packages across versions, and both spellings mean
                // the same thing here.
                if (annotation.annotationType().getSimpleName().equals("ConstructorBinding")) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Where Boot records its bind method on a bean definition: Boot 3 and 4, then Boot 2.6 and 2.7. */
    private static final List<String> BIND_METHOD_ATTRIBUTES = List.of(
            "org.springframework.boot.context.properties.bind.BindMethod",
            "org.springframework.boot.context.properties.ConfigurationPropertiesBean$BindMethod");

    /**
     * Whether Boot bound this bean through its constructor, which is the same
     * as asking whether its binding post-processor will skip it.
     *
     * <p>Boot decides that once, when it registers the bean, and writes the
     * answer onto the bean definition (an attribute keyed by its BindMethod
     * type since 2.6; a dedicated definition class before that). The binding
     * post-processor reads exactly that and returns without doing anything
     * for a value object. Reading the same thing here covers every shape Boot
     * binds through a constructor: a record, an annotated constructor, a
     * class-level {@code @ConstructorBinding} on Boot 2, and on Boot 3 a class
     * with a single parameterized constructor and no annotation at all.
     *
     * @return true for a value object, false for a bean the post-processor
     *         rebinds, null when neither Boot nor the class shape says which
     */
    static Boolean boundThroughConstructor(Object context, String name, Object bean) {
        if (isConstructorBound(bean)) return true;
        ClassLoader loader = context.getClass().getClassLoader();
        try {
            Object factory = SpringBeans.getBeanFactory(context);
            if (factory != null && Boolean.TRUE.equals(PropertyChangeCheck.call(factory, "containsBeanDefinition", name))) {
                Object definition = PropertyChangeCheck.call(factory, "getBeanDefinition", name);
                if (definition.getClass().getName().endsWith(".ConfigurationPropertiesValueObjectBeanDefinition"))
                    return true;
                for (String key : BIND_METHOD_ATTRIBUTES) {
                    Object method = PropertyChangeCheck.call(definition, "getAttribute", key);
                    if (method != null) return "VALUE_OBJECT".equals(method.toString());
                }
                // A Boot that records the bind method marks every value object
                // it registers; no mark means the post-processor binds this one.
                if (present("org.springframework.boot.context.properties.BindMethodAttribute", loader)
                        || present("org.springframework.boot.context.properties.ConfigurationPropertiesBean$BindMethod", loader))
                    return false;
            }
        } catch (Throwable unreadable) {
            // Fall through to the class shape.
        }
        // Without Boot's answer, only a class that can be built empty and
        // filled in afterwards is safe to hand to the post-processor.
        for (var constructor : userClass(unwrapAopProxy(bean).getClass()).getDeclaredConstructors())
            if (constructor.getParameterCount() == 0) return false;
        return null;
    }

    private static Method required(Class<?> type, String name, Class<?>... args) throws NoSuchMethodException {
        Method found = Reflect.findMethod(type, name, args);
        if (found == null) throw new NoSuchMethodException(type.getName() + "." + name);
        found.setAccessible(true);
        return found;
    }

    private static boolean present(String type, ClassLoader loader) {
        try { Class.forName(type, false, loader); return true; }
        catch (Throwable absent) { return false; }
    }

    /** A bean built from a rebound properties bean: which context, which properties bean, which prefix. */
    record Consumer(Object context, String properties, String prefix) { }

    private static final String CONFIGURATION_CLASS =
            "org.springframework.context.annotation.ConfigurationClassPostProcessor.configurationClass";

    /**
     * The beans that may have built something from this properties bean's
     * values: those that took it as a constructor or factory method argument,
     * and the products of a configuration class that holds it (its @Bean
     * methods read it, and what they built is what keeps the values; the class
     * itself is never named). A bean that only keeps a field and reads it on
     * each call is not a candidate, and candidates that turn out to keep the
     * properties bean itself are dropped after the rebind. When how a bean
     * took it cannot be read, it is a candidate, since saying nothing is the
     * failure this guards against.
     */
    static List<String> creationConsumers(Object context, String name, Object bean) {
        List<String> consumers = new ArrayList<>();
        try {
            Object factory = SpringBeans.getBeanFactory(context);
            if (factory == null) return consumers;
            Class<?> type = userClass(unwrapAopProxy(bean).getClass());
            for (String dependent : (String[]) PropertyChangeCheck.call(factory, "getDependentBeans", name)) {
                if (frameworkOrRefreshed(factory, dependent)) continue;
                List<String> products = configurationProducts(factory, dependent);
                if (products != null) {
                    for (String product : products)
                        if (!product.equals(name) && !consumers.contains(product)
                                && !frameworkOrRefreshed(factory, product)
                                && factoryMethodReads(factory, product, dependent, type)) consumers.add(product);
                    continue;
                }
                if (takesAtCreation(factory, dependent, type) && !consumers.contains(dependent)) consumers.add(dependent);
            }
        } catch (Throwable unreadable) {
            // No dependency information: nothing to name.
        }
        return consumers;
    }

    /**
     * Whether the @Bean method that made {@code product} reads the properties
     * bean: a field of its type, a parameter of its type, or a call on it. A
     * configuration class can hold the properties and still have @Bean methods
     * that never touch them; those products took nothing from it. When the
     * method or its bytecode cannot be found, the answer is yes.
     */
    static boolean factoryMethodReads(Object factory, String product, String configuration, Class<?> propertiesType) {
        try {
            Object definition = PropertyChangeCheck.call(factory, "getMergedBeanDefinition", product);
            Object resolved = PropertyChangeCheck.call(definition, "getResolvedFactoryMethod");
            List<Method> candidates = new ArrayList<>();
            if (resolved instanceof Method method) candidates.add(method);
            else {
                Object methodName = PropertyChangeCheck.call(definition, "getFactoryMethodName");
                Object owner = PropertyChangeCheck.call(factory, "getType", configuration);
                if (methodName == null || !(owner instanceof Class<?> ownerType)) return true;
                for (Method method : userClass(ownerType).getDeclaredMethods())
                    if (method.getName().equals(methodName)) candidates.add(method);
            }
            if (candidates.isEmpty()) return true;
            java.util.Set<String> names = new java.util.HashSet<>();
            for (Class<?> c = propertiesType; c != null && c != Object.class; c = c.getSuperclass()) {
                names.add(org.objectweb.asm.Type.getInternalName(c));
                for (Class<?> i : c.getInterfaces()) names.add(org.objectweb.asm.Type.getInternalName(i));
            }
            for (Method method : candidates) if (methodReads(method, names)) return true;
            return false;
        } catch (Throwable unreadable) {
            return true;
        }
    }

    /** How deep calls from a @Bean method into its own class are followed. */
    private static final int CALL_DEPTH = 3;

    /** One method of the configuration class: whether it reads the properties itself, and what it calls in the class. */
    private record MethodScan(boolean reads, List<String> calls) { }

    /**
     * Whether the @Bean method reads the properties, itself or through the
     * methods of its own class it calls (a private {@code buildClient()}),
     * followed up to {@link #CALL_DEPTH} calls deep. Another @Bean method is not
     * followed: what it makes is its own product. A callee that cannot be found
     * counts as reading.
     */
    private static boolean methodReads(Method method, java.util.Set<String> propertiesNames) throws java.io.IOException {
        Class<?> owner = method.getDeclaringClass();
        ClassLoader loader = owner.getClassLoader() != null ? owner.getClassLoader() : ClassLoader.getSystemClassLoader();
        byte[] bytes;
        try (var in = loader.getResourceAsStream(owner.getName().replace('.', '/') + ".class")) {
            if (in == null) return true;
            bytes = in.readAllBytes();
        }
        String ownerName = org.objectweb.asm.Type.getInternalName(owner);
        Map<String, MethodScan> scans = scanMethods(bytes, ownerName, propertiesNames);
        java.util.Set<String> beanMethods = new java.util.HashSet<>();
        for (Method declared : owner.getDeclaredMethods())
            for (var annotation : declared.getAnnotations())
                if (annotation.annotationType().getName().equals("org.springframework.context.annotation.Bean"))
                    beanMethods.add(declared.getName() + org.objectweb.asm.Type.getMethodDescriptor(declared));

        String start = method.getName() + org.objectweb.asm.Type.getMethodDescriptor(method);
        java.util.Set<String> visited = new java.util.HashSet<>(List.of(start));
        List<String> level = List.of(start);
        for (int depth = 0; depth <= CALL_DEPTH && !level.isEmpty(); depth++) {
            List<String> next = new ArrayList<>();
            for (String key : level) {
                MethodScan scan = scans.get(key);
                if (scan == null || scan.reads()) return true;
                if (depth == CALL_DEPTH) continue;
                for (String callee : scan.calls())
                    if (!beanMethods.contains(callee) && visited.add(callee)) next.add(callee);
            }
            level = next;
        }
        return false;
    }

    /** Every method of the class, keyed by name and descriptor. */
    private static Map<String, MethodScan> scanMethods(byte[] bytes, String ownerName, java.util.Set<String> propertiesNames) {
        Map<String, MethodScan> scans = new java.util.HashMap<>();
        new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc, String signature,
                                                               String[] exceptions) {
                // The local slots that hold parameters of the properties type.
                java.util.Set<Integer> slots = new java.util.HashSet<>();
                int slot = (access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0 ? 0 : 1;
                for (var parameter : org.objectweb.asm.Type.getArgumentTypes(desc)) {
                    if (parameter.getSort() == org.objectweb.asm.Type.OBJECT
                            && propertiesNames.contains(parameter.getInternalName())) slots.add(slot);
                    slot += parameter.getSize();
                }
                boolean[] reads = {false};
                List<String> calls = new ArrayList<>();
                String key = name + desc;
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                    @Override public void visitFieldInsn(int opcode, String fieldOwner, String fieldName, String fieldDesc) {
                        var type = org.objectweb.asm.Type.getType(fieldDesc);
                        if (type.getSort() == org.objectweb.asm.Type.OBJECT && propertiesNames.contains(type.getInternalName()))
                            reads[0] = true;
                    }
                    @Override public void visitVarInsn(int opcode, int var) {
                        if (opcode == org.objectweb.asm.Opcodes.ALOAD && slots.contains(var)) reads[0] = true;
                    }
                    @Override public void visitMethodInsn(int opcode, String callOwner, String callName, String callDesc,
                                                          boolean isInterface) {
                        if (propertiesNames.contains(callOwner)) reads[0] = true;
                        else if (callOwner.equals(ownerName) && !callName.equals("<init>")) calls.add(callName + callDesc);
                    }
                    @Override public void visitEnd() {
                        scans.put(key, new MethodScan(reads[0], List.copyOf(calls)));
                    }
                };
            }
        }, org.objectweb.asm.ClassReader.SKIP_DEBUG | org.objectweb.asm.ClassReader.SKIP_FRAMES);
        return scans;
    }

    /** The beans a configuration class's @Bean methods made, or null when the bean is not one. */
    private static List<String> configurationProducts(Object factory, String candidate) throws Exception {
        List<String> products = new ArrayList<>();
        for (String other : (String[]) PropertyChangeCheck.call(factory, "getBeanDefinitionNames")) {
            Object definition = PropertyChangeCheck.call(factory, "getBeanDefinition", other);
            if (candidate.equals(PropertyChangeCheck.call(definition, "getFactoryBeanName"))) products.add(other);
        }
        if (!products.isEmpty()) return products;
        if (!Boolean.TRUE.equals(PropertyChangeCheck.call(factory, "containsBeanDefinition", candidate))) return null;
        Object own = PropertyChangeCheck.call(factory, "getBeanDefinition", candidate);
        return PropertyChangeCheck.call(own, "getAttribute", CONFIGURATION_CLASS) != null ? products : null;
    }

    /**
     * Whether the bean keeps the properties bean in one of its fields. Such a
     * bean was rebound in place along with it, or re-pointed to its
     * replacement, so it reads the new values when it next asks.
     */
    static boolean holdsProperties(Object context, String name, String propertiesName) {
        try {
            Object factory = SpringBeans.getBeanFactory(context);
            Object properties = PropertyChangeCheck.call(factory, "getSingleton", propertiesName);
            Object singleton = PropertyChangeCheck.call(factory, "getSingleton", name);
            if (properties == null || singleton == null) return false;
            Object target = unwrapAopProxy(properties);
            Object holder = unwrapAopProxy(singleton);
            for (Class<?> c = holder.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (java.lang.reflect.Field field : c.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                    if (!field.getType().isAssignableFrom(target.getClass())
                            && !field.getType().isAssignableFrom(properties.getClass())) continue;
                    try { field.setAccessible(true); }
                    catch (RuntimeException closed) { continue; }
                    Object value = field.get(holder);
                    if (value == properties || value == target) return true;
                }
            }
        } catch (Throwable unreadable) {
            // Cannot tell: keep the notice.
        }
        return false;
    }

    /**
     * Beans that are not the application's to act on: what Spring defined or an
     * {@code @AutoConfiguration} class made (Boot's Jackson mapper and its
     * customizer, which the Jackson refresh already rebuilds, a task executor
     * builder, a Boot-defined pool), and a HikariCP pool from anywhere, which
     * the pool check already matches against the changed keys and switches.
     * Naming them would bury the application beans a developer can act on.
     */
    static boolean frameworkOrRefreshed(Object factory, String dependent) {
        try {
            Object singleton = PropertyChangeCheck.call(factory, "getSingleton", dependent);
            // A HikariCP pool is switched or reported by the pool check; any other data source keeps its URL.
            if (singleton != null && HikariPoolSwap.unwrap(singleton) != null) return true;
            if (!Boolean.TRUE.equals(PropertyChangeCheck.call(factory, "containsBeanDefinition", dependent)))
                return singleton != null && framework(userClass(unwrapAopProxy(singleton).getClass()));
            Object definition = PropertyChangeCheck.call(factory, "getMergedBeanDefinition", dependent);
            Object resource = PropertyChangeCheck.call(definition, "getResourceDescription");
            if (resource != null) {
                String described = String.valueOf(resource).replace('/', '.');
                if (described.contains("org.springframework.")) return true;
            }
            Object factoryBean = PropertyChangeCheck.call(definition, "getFactoryBeanName");
            if (factoryBean != null) {
                Object owner = PropertyChangeCheck.call(factory, "getType", String.valueOf(factoryBean));
                if (owner instanceof Class<?> ownerType && framework(userClass(ownerType))) return true;
            }
            Object method = PropertyChangeCheck.call(definition, "getResolvedFactoryMethod");
            if (method instanceof Method factoryMethod && framework(factoryMethod.getDeclaringClass())) return true;
            Object className = PropertyChangeCheck.call(definition, "getBeanClassName");
            if (className != null && frameworkName(String.valueOf(className))) return true;
            return singleton != null && framework(userClass(unwrapAopProxy(singleton).getClass()))
                    && factoryBean == null && method == null;
        } catch (Throwable unreadable) {
            return false;
        }
    }

    private static boolean framework(Class<?> type) {
        if (type == null) return false;
        if (frameworkName(type.getName())) return true;
        for (var annotation : type.getAnnotations())
            if (annotation.annotationType().getName().equals("org.springframework.boot.autoconfigure.AutoConfiguration"))
                return true;
        return false;
    }

    private static boolean frameworkName(String name) {
        return name.startsWith("org.springframework.");
    }

    private static boolean takesAtCreation(Object factory, String dependent, Class<?> type) {
        try {
            if (!Boolean.TRUE.equals(PropertyChangeCheck.call(factory, "containsBeanDefinition", dependent))) return true;
            Object definition = PropertyChangeCheck.call(factory, "getMergedBeanDefinition", dependent);
            if (PropertyChangeCheck.call(definition, "getFactoryMethodName") != null) {
                Object method = PropertyChangeCheck.call(definition, "getResolvedFactoryMethod");
                if (!(method instanceof Method factoryMethod)) return true;
                for (Class<?> parameter : factoryMethod.getParameterTypes())
                    if (parameter.isAssignableFrom(type)) return true;
                return false;
            }
            Object singleton = PropertyChangeCheck.call(factory, "getSingleton", dependent);
            Class<?> owner = singleton != null ? userClass(unwrapAopProxy(singleton).getClass())
                    : (Class<?>) PropertyChangeCheck.call(definition, "getBeanClass");
            for (var constructor : owner.getDeclaredConstructors())
                for (Class<?> parameter : constructor.getParameterTypes())
                    if (parameter.isAssignableFrom(type)) return true;
            return false;
        } catch (Throwable unreadable) {
            return true;
        }
    }

    /**
     * Replace a constructor-bound properties bean with one built from the
     * updated Environment, and re-point every field that held the old one.
     *
     * <p>The failure mode is the state this path used to be the only answer
     * for: the old instance keeps serving and the log says a restart applies
     * the change. What can no longer happen silently is the middle ground,
     * where the bean is rebuilt but its holders keep the old object; the sweep
     * that heals class-reload refreshes runs here too, and holders it cannot
     * reach (a value copied out of the bean into a local or a derived field)
     * were never reachable by any rebind either.
     *
     * <p>Only the properties bean itself is replaced. Destroying it through the
     * bean factory would destroy every bean built from it as well (a pool, an
     * HTTP client) while other beans still hold those, turning a stale value
     * into a closed resource. So the new instance is bound detached, through
     * Boot's own binder (the same bind the check already validated),
     * initialized, and swapped into the singleton registry in place; the
     * dependency graph is untouched, and only the old properties bean's own
     * destroy callback, if it has one, runs. Beans built from it keep the old
     * values and are named for a restart by the caller.
     */
    private static String recreateConstructorBound(Object context, String beanName, String prefix) {
        try {
            Object factory = SpringBeans.getBeanFactory(context);
            Object previous = PropertyChangeCheck.call(factory, "getSingleton", beanName);
            if (previous == null) {
                // Not a singleton: nothing is held, and the next lookup binds afresh.
                RestartLedger.note(beanName,
                        "properties under \"" + prefix + "\" that only a constructor can take");
                StatusReporter.warn(beanName + " takes its properties through its constructor "
                        + "and could not be rebuilt in place. A restart is what applies them.");
                return "it takes its properties through its constructor and could not be rebuilt in place; "
                        + "restart to apply";
            }
            String method = factoryMethodOf(factory, beanName);
            if (method != null) {
                // Its own @Bean method built it, so Boot's binder cannot build a
                // replacement, and calling the method again is not this save's to do.
                String reason = "is created by an @Bean method (" + method + "); Reclazz cannot rebind it "
                        + "in place, restart to apply";
                RestartLedger.note(beanName, "properties under \"" + prefix + "\" on a bean an @Bean method creates");
                StatusReporter.warn(beanName + " " + reason + ".");
                return reason;
            }
            Class<?> type = userClass(unwrapAopProxy(previous).getClass());
            Object bound = PropertyChangeCheck.bindRecordCandidate(context, beanName, previous);
            if (bound == null || bound == previous || !type.isInstance(bound))
                throw new IllegalStateException("the binder did not produce a new " + type.getSimpleName());

            ClassLoader loader = context.getClass().getClassLoader();
            Class<?> rootDefinition = Class.forName("org.springframework.beans.factory.support.RootBeanDefinition", false, loader);
            Method initialize = required(factory.getClass(), "initializeBean", Object.class, String.class);
            Method merged = required(factory.getClass(), "getMergedBeanDefinition", String.class);
            Method registerDisposable = required(factory.getClass(), "registerDisposableBeanIfNecessary",
                    String.class, Object.class, rootDefinition);
            java.lang.reflect.Field singletonsField = Reflect.findField(factory.getClass(), "singletonObjects");
            java.lang.reflect.Field disposablesField = Reflect.findField(factory.getClass(), "disposableBeans");
            if (singletonsField == null || disposablesField == null)
                throw new NoSuchFieldException("singleton registry internals");
            singletonsField.setAccessible(true);
            disposablesField.setAccessible(true);
            if (!(singletonsField.get(factory) instanceof java.util.concurrent.ConcurrentMap<?, ?> rawSingletons))
                throw new IllegalStateException("singleton registry is not a concurrent map");
            if (!(disposablesField.get(factory) instanceof Map<?, ?> rawDisposables))
                throw new IllegalStateException("disposable bean registry is not a map");
            @SuppressWarnings("unchecked")
            var singletons = (java.util.concurrent.ConcurrentMap<String, Object>) rawSingletons;
            @SuppressWarnings("unchecked")
            var disposables = (Map<String, Object>) rawDisposables;

            Object next = initialize.invoke(factory, bound, beanName);
            if (next == null || !type.isInstance(unwrapAopProxy(next)))
                throw new IllegalStateException("initialization changed the type of " + beanName);
            Object definition = merged.invoke(factory, beanName);
            Object oldDisposable;
            synchronized (disposables) { oldDisposable = disposables.remove(beanName); }
            try {
                singletons.compute(beanName, (name, current) -> {
                    if (current != previous) throw new IllegalStateException(beanName + " changed during the bind");
                    return next;
                });
            } catch (RuntimeException changed) {
                if (oldDisposable != null) synchronized (disposables) { disposables.putIfAbsent(beanName, oldDisposable); }
                throw changed;
            }
            registerDisposable.invoke(factory, beanName, next, definition);
            if (oldDisposable != null) {
                // The old properties bean's own callback only, never a dependent's.
                try { PropertyChangeCheck.call(oldDisposable, "destroy"); }
                catch (Throwable failure) {
                    StatusReporter.warn("The replaced " + beanName + " did not close cleanly: " + Failures.describe(failure));
                }
            }

            java.util.IdentityHashMap<Object, Object> replaced = new java.util.IdentityHashMap<>();
            replaced.put(previous, next);
            int healed = SpringBeanReloader.healStaleReferences(java.util.List.of(context), replaced);
            StatusReporter.success(beanName + " rebuilt through its constructor with the "
                    + "new values" + (healed > 0
                    ? "; re-pointed " + Plural.of(healed, "reference") + " to it" : ""));
            return null;
        } catch (Throwable t) {
            if (t instanceof java.lang.reflect.InvocationTargetException wrapped && wrapped.getCause() != null)
                t = wrapped.getCause();
            RestartLedger.note(beanName,
                    "properties under \"" + prefix + "\" that only a constructor can take");
            String reason = Failures.describe(t) == null ? t.getClass().getSimpleName() : Failures.describe(t);
            StatusReporter.warn("Rebuilding " + beanName + " failed (" + reason
                    + "); the values it already holds cannot be replaced. "
                    + "A restart is what applies them.");
            return "rebuilding it failed (" + reason + "); restart to apply";
        }
    }

    /** The @Bean method a bean comes from, or null when Spring creates it from its class. */
    private static String factoryMethodOf(Object factory, String beanName) {
        try {
            Object definition = PropertyChangeCheck.call(factory, "getMergedBeanDefinition", beanName);
            Object method = PropertyChangeCheck.call(definition, "getFactoryMethodName");
            return method == null ? null : String.valueOf(method);
        } catch (Throwable unreadable) {
            return null;
        }
    }

    /**
     * The prefix of a bean whose {@code @ConfigurationProperties} may sit on its {@code @Bean} factory method rather than
     * its class (Boot's own {@code dataSource} is one: {@code spring.datasource.hikari}). Reading only the class made such
     * a bean bind "the root", so every property save rebound it and validated it as a removal target (R37).
     */
    static String prefixOf(Object context, String name, Object bean, Class<?> annotation) {
        String own = prefixOf(bean, annotation);
        if (!own.isEmpty() || userClass(unwrapAopProxy(bean).getClass()).getAnnotation(
                annotation.asSubclass(java.lang.annotation.Annotation.class)) != null) return own;
        try {
            Object found = context.getClass().getMethod("findAnnotationOnBean", String.class, Class.class)
                    .invoke(context, name, annotation);
            if (found == null) return own;
            Object prefix = annotation.getMethod("prefix").invoke(found);
            if (prefix != null && !String.valueOf(prefix).isEmpty()) return String.valueOf(prefix);
            Object value = annotation.getMethod("value").invoke(found);
            return value == null ? "" : String.valueOf(value);
        } catch (Throwable unreadable) {
            return own;
        }
    }

    /** The prefix the bean asked for, or "" when it binds the root. */
    static String prefixOf(Object bean, Class<?> annotation) {
        try {
            Class<?> type = userClass(bean.getClass());
            Object found = type.getAnnotation(annotation.asSubclass(java.lang.annotation.Annotation.class));
            if (found == null) return "";

            // Through the annotation interface, not the proxy's own class:
            // what answers here is a generated implementation whose methods
            // are only reachable that way.
            Object prefix = annotation.getMethod("prefix").invoke(found);
            if (prefix != null && !String.valueOf(prefix).isEmpty()) return String.valueOf(prefix);
            Object value = annotation.getMethod("value").invoke(found);
            return value == null ? "" : String.valueOf(value);
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * A proxied bean's own class carries no annotations; the class it was
     * generated from does.
     */
    private static Class<?> userClass(Class<?> type) {
        return type.getName().contains("$$") && type.getSuperclass() != null
                ? type.getSuperclass()
                : type;
    }

    /** A bean binding the root prefix is affected by anything. */
    static boolean affects(java.util.Set<String> changedKeys, String prefix) {
        if (prefix == null || prefix.isEmpty()) return true;
        for (String key : changedKeys) {
            if (key.startsWith(prefix)) return true;
        }
        return false;
    }

    private static Object invokeIfPresent(Object target, String method, String argument) {
        try {
            return target.getClass().getMethod(method, String.class).invoke(target, argument);
        } catch (Throwable notThere) {
            return null;
        }
    }
}
