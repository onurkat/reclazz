/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.platform.ApplicationContextHolder;
import com.onurkat.reclazz.platform.HybrisPlatformContext;
import com.onurkat.reclazz.platform.PlatformContext;
import com.onurkat.reclazz.platform.PlatformTenant;
import com.onurkat.reclazz.platform.SpringXmlResources;
import com.onurkat.reclazz.ui.StatusReporter;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import com.onurkat.reclazz.ui.RestartLedger;
import com.onurkat.reclazz.util.Reflect;

/**
 * Reloads {@code *-spring.xml} changes into a running Spring context without
 * restarting the server.
 *
 * <h2>Supported changes</h2>
 * <ul>
 *   <li><b>Property value mutations</b> on existing singleton beans. Applied
 *       in place via reflection setters, the bean is NOT destroyed and
 *       recreated, so BeanPostProcessors don't re-run, autowired consumers
 *       keep holding the same instance, and they see the new value on the
 *       next method call. {@code <ref>}, {@code ${placeholder}}, {@code <list>},
 *       SpEL etc. are resolved through Spring's own
 *       {@code BeanDefinitionValueResolver}.</li>
 *   <li><b>New bean registration</b> for beans whose shape is safe
 *       (ordinary singleton, no constructor-args or infrastructure role).
 *       Native creation runs InitializingBean or a declared init-method. {@code registerBeanDefinition} + {@code getBean}
 *      , if instantiation fails, the partial state is rolled back.</li>
 *   <li>Selected existing constructor/factory/lifecycle edits use native
 *       recreation and direct holder repair through {@link XmlBeanRecreator}.</li>
 * </ul>
 *
 * <h2>Not supported</h2>
 * Bean removal, class changes, unsupported constructor/factory/lifecycle shapes,
 * BeanPostProcessors and {@code DisposableBean} implementers. Existing
 * {@code InitializingBean} property edits retain their lifecycle guard. Any such change is collected into a single warning asking
 * the user to restart, the live context stays untouched.
 *
 * <h2>Caveats surfaced to the user</h2>
 * When a brand-new bean is added live, existing {@code @Autowired} consumers
 * won't see it until they're re-resolved or the server restarts (Spring does
 * not re-inject autowired collections on the fly). The reloader prints a
 * note after every new-bean registration so this isn't a surprise.
 *
 * <h2>Failure isolation</h2>
 * Parse errors leave the live context untouched. Apply errors are caught
 * per property and reported as unsafe; other supported changes can still apply.
 * Failed updates to instantiated beans retain their previous raw definition
 * value. Application setter side effects are not rolled back.
 */
public final class SpringXmlReloader {

    private final PlatformContext platformContext;
    private static final class PendingXml {
        final java.util.Set<String> names = new java.util.LinkedHashSet<>();
        boolean setter;
        final java.util.Set<String> properties = new java.util.LinkedHashSet<>();
        java.util.concurrent.ScheduledFuture<?> warning;
    }
    private final java.util.Map<Path, PendingXml> pendingClasses = new java.util.LinkedHashMap<>();
    private java.util.concurrent.ScheduledExecutorService waitTimer;
    private String retryingClass;

    public synchronized void setClassWaitTimer(java.util.concurrent.ScheduledExecutorService timer) {
        waitTimer = timer;
    }

    private void discardHold(Path path) {
        PendingXml hold = pendingClasses.remove(path);
        if (hold != null && hold.warning != null) hold.warning.cancel(false);
    }

    /** Holds the file until the class arrives; false on the retry that class itself started. */
    private boolean awaitClass(Path xml, String className) {
        if (className.equals(retryingClass)) return false;
        PendingXml hold = pendingClasses.computeIfAbsent(xml, ignored -> new PendingXml());
        hold.names.add(className);
        if (waitTimer != null && hold.warning == null)
            hold.warning = waitTimer.schedule(() -> reportWait(xml, hold), 10, java.util.concurrent.TimeUnit.SECONDS);
        return true;
    }

    private synchronized void reportWait(Path path, PendingXml hold) {
        if (pendingClasses.get(path) != hold) return;
        String reason = hold.properties.isEmpty()
                ? "references " + String.join(", ", hold.names) + " that is not compiled yet; it is applied when that class is compiled"
                : "sets " + String.join(", ", hold.properties) + ", which " + String.join(", ", hold.names)
                        + " does not have yet; check the property name, otherwise it is applied when that class is compiled with it";
        StatusReporter.warn(path.getFileName() + " " + reason);
        // Still waiting for a setter its Java save should have brought: it stays listed until applied.
        if (hold.setter) RestartLedger.note(path.getFileName().toString(), "not applied: " + reason, path.toAbsolutePath().toString());
    }

    /** Files whose property failed for a missing setter of a class, to try again when that class is reloaded. */
    private final java.util.Map<String, java.util.Set<Path>> laterRetries = new java.util.LinkedHashMap<>();

    /** Retry when a missing class or setter in this save arrives; what is still missing is held again. */
    public synchronized void classReady(String className) {
        var ready = new java.util.ArrayList<>(pendingClasses.entrySet().stream()
                // Each arrival retries the file: a hold that never resolves must not block the others.
                .filter(entry -> entry.getValue().names.remove(className))
                .map(java.util.Map.Entry::getKey).toList());
        var later = laterRetries.remove(className);
        if (later != null) for (Path path : later) if (!ready.contains(path)) ready.add(path);
        String previous = retryingClass;
        try {
            retryingClass = className;
            for (Path path : ready) {
                discardHold(path);
                if (java.nio.file.Files.isRegularFile(path)) reload(path);
            }
        } finally {
            retryingClass = previous;
        }
    }
    private final com.onurkat.reclazz.platform.XmlBeanLifecycle beanLifecycle;
    private final java.util.function.Consumer<java.util.Set<Path>> processRegistrations;

    public SpringXmlReloader(PlatformContext platformContext) {
        this(platformContext, paths -> { });
    }

    /** Publication remains behind the caller's optional-module admission. */
    public SpringXmlReloader(PlatformContext platformContext,
                            java.util.function.Consumer<java.util.Set<Path>> processRegistrations) {
        this(platformContext, processRegistrations, com.onurkat.reclazz.platform.XmlBeanLifecycle.NONE);
    }

    public SpringXmlReloader(PlatformContext platformContext,
                            java.util.function.Consumer<java.util.Set<Path>> processRegistrations,
                            com.onurkat.reclazz.platform.XmlBeanLifecycle beanLifecycle) {
        this.platformContext = platformContext;
        this.processRegistrations = java.util.Objects.requireNonNull(processRegistrations);
        this.beanLifecycle = java.util.Objects.requireNonNull(beanLifecycle);
    }

    /** Native platform values for exact XML scalar placeholders; no definition mutation. */
    public void reapplyPlaceholderProperties(java.util.Map<String,String> values) {
        XmlPlaceholderProperties.apply(java.util.Map.copyOf(values), gatherCandidateContexts());
    }

    /** Entry for filenames recognized by captured resource identity, never by bean names. */
    public synchronized void reloadLoaded(Path xmlPath) {
        discardHold(xmlPath);
        List<Object> candidates = gatherCandidateContexts();
        List<Object> owners = SpringXmlResources.owners(xmlPath, candidates);
        if (owners.isEmpty()) {
            StatusReporter.info("Spring XML " + xmlPath.getFileName() + ", no active owner; nothing applied");
            return;
        }
        var resolvedDocuments = new java.util.IdentityHashMap<Object, org.w3c.dom.Document>();
        if (platformContext instanceof HybrisPlatformContext) {
            var missing = new java.util.LinkedHashSet<String>();
            for (Object owner : owners) {
                Object factory = SpringReflection.getBeanFactory(owner);
                if (factory == null) continue;
                try {
                    ClassLoader loader = (ClassLoader) factory.getClass().getMethod("getBeanClassLoader").invoke(factory);
                    var check = XmlReferenceClasses.inspect(xmlPath, loader, factory);
                    missing.addAll(check.missing());
                    if (check.resolvedDocument() != null) resolvedDocuments.put(owner, check.resolvedDocument());
                } catch (ReflectiveOperationException failure) {
                    StatusReporter.warn("Spring XML: application bean classloader unavailable");
                    return;
                }
            }
            if (holdReferences(xmlPath, missing)) return;
        }
        List<OwnerChange> changes = new ArrayList<>();
        for (Object context : owners) {
            Object factory = SpringReflection.getBeanFactory(context);
            if (factory == null) continue;
            try {
                ClassLoader loader = (ClassLoader) factory.getClass().getMethod("getBeanClassLoader").invoke(factory);
                Object temporary = SpringReflection.newTempBeanFactory(loader);
                Object environment = context.getClass().getMethod("getEnvironment").invoke(context);
                // Parsed the way the context parsed it, or SAP's lazy web beans
                // read as a lazy-init edit. SAP's reader reads the tenant's config.
                Class<?> documentReader = SpringXmlResources.documentReader(xmlPath, context);
                if (documentReader != null) PlatformTenant.ensureActive(loader);
                if (temporary != null && SpringReflection.loadXml(temporary, xmlPath.toFile(), loader, environment,
                        documentReader, missing -> awaitClass(xmlPath, missing), resolvedDocuments.get(context))) {
                    SpringReflection.inheritLiveDefinitions(temporary, factory);
                    changes.add(new OwnerChange(temporary, context, factory,
                            owners.size() == 1 ? "" : " [context " + (owners.indexOf(context) + 1) + "/" + owners.size() + "]", true,
                            documentReader == null ? null : loader));
                }
            } catch (ReflectiveOperationException failure) {
                StatusReporter.warn("Spring XML: application bean classloader unavailable");
            }
        }
        applyToOwners(xmlPath, changes, owners, candidates);
        // Every owner and added singleton is visible before evaluating sibling names.
        processRegistrations.accept(com.onurkat.reclazz.platform.SapProcessDefinitions.registeredFrom(xmlPath));
    }

    private boolean holdReferences(Path path, java.util.Set<String> missing) {
        if (missing.isEmpty()) return false;
        PendingXml hold = pendingClasses.computeIfAbsent(path, ignored -> new PendingXml());
        hold.names.addAll(missing);
        if (waitTimer != null && hold.warning == null)
            hold.warning = waitTimer.schedule(() -> reportWait(path, hold), 10, java.util.concurrent.TimeUnit.SECONDS);
        StatusReporter.info("Spring XML " + path.getFileName() + " waiting for referenced classes: " + String.join(", ", missing));
        return true;
    }

    /** The start of the note for a saved file no running context loaded. */
    static final String NOT_LOADED = "not applied: no running context loaded this file";

    public synchronized void reload(Path xmlPath) {
        discardHold(xmlPath);
        if (!SpringXmlResources.owners(xmlPath, gatherCandidateContexts()).isEmpty()) {
            reloadLoaded(xmlPath);
            return;
        }
        // Gather all candidate application contexts. On Hybris there are
        // usually multiple (platform tenant context, web storefront contexts,
        // backoffice context, etc.), we have to target the one that owns
        // THIS XML file's beans, not just the first one captured.
        List<Object> candidates = gatherCandidateContexts();
        if (candidates.isEmpty()) {
            StatusReporter.info("Spring XML changed: " + xmlPath.getFileName()
                    + ", no live ApplicationContext yet, change will apply on next startup");
            return;
        }

        // Use the application's bean loader; Spring itself may live in a
        // parent that cannot see application classes. The shared parse path
        // requires candidate contexts using the same Spring classes.
        ClassLoader springCl = null;
        Object parseFactory = null;
        for (Object ctx : candidates) {
            Object bf = SpringReflection.getBeanFactory(ctx);
            if (bf != null) {
                parseFactory = bf;
                try { springCl = (ClassLoader) bf.getClass().getMethod("getBeanClassLoader").invoke(bf); }
                catch (ReflectiveOperationException failure) {
                    StatusReporter.warn("Spring XML: application bean classloader unavailable");
                    return;
                }
                break;
            }
        }
        if (springCl == null) {
            StatusReporter.warn("Spring XML: no candidate context exposed a bean factory");
            return;
        }

        // Sandbox parse. If this fails, we haven't touched any live context.
        org.w3c.dom.Document resolved = null;
        if (platformContext instanceof HybrisPlatformContext) {
            var check = XmlReferenceClasses.inspect(xmlPath, springCl, parseFactory);
            if (holdReferences(xmlPath, check.missing())) return;
            resolved = check.resolvedDocument();
        }
        Object tempFactory = SpringReflection.newTempBeanFactory(springCl);
        if (tempFactory == null) {
            StatusReporter.warn("Spring XML: DefaultListableBeanFactory not on classpath, skip");
            return;
        }
        if (!SpringReflection.loadXml(tempFactory, xmlPath.toFile(), springCl, null, null, missing -> awaitClass(xmlPath, missing), resolved)) {
            // Parse error is already reported by SpringReflection.loadXml.
            return;
        }

        String[] newNames = SpringReflection.getBeanDefinitionNames(tempFactory);

        // In Hybris-style deployments the same XML can be loaded into
        // multiple ApplicationContexts (platform tenant + storefront web
        // context + backoffice web context). Each has its OWN instance of
        // every bean defined in the XML. Updating just one context leaves
        // the others stale, so we apply to every context that owns any of
        // the XML's beans.
        List<Object> owningContexts = pickOwningContexts(candidates, newNames);
        if (owningContexts.isEmpty()) {
            // No running context loaded this file or holds any of its beans. Adding its beans to
            // some context would differ from a restart, which loads the file only where the
            // application's configuration names it (or not at all).
            String reason = NOT_LOADED + ". It applies live once a loaded Spring XML file imports it; a restart "
                    + "loads it only where the application's configuration names it (an import, a wildcard import or a context property)";
            StatusReporter.warn("Spring XML " + xmlPath.getFileName() + ": " + reason);
            RestartLedger.note(xmlPath.getFileName().toString(), reason, xmlPath.toAbsolutePath().toString());
            return;
        }

        List<OwnerChange> changes = new ArrayList<>();
        for (int i = 0; i < owningContexts.size(); i++) {
            Object appContext = owningContexts.get(i);
            Object liveFactory = SpringReflection.getBeanFactory(appContext);
            if (liveFactory == null) continue;
            String ctxLabel = owningContexts.size() == 1 ? ""
                    : " [context " + (i + 1) + "/" + owningContexts.size() + "]";
            changes.add(new OwnerChange(tempFactory, appContext, liveFactory, ctxLabel, false, null));
        }
        applyToOwners(xmlPath, changes, owningContexts, candidates);
    }

    private enum Action { PROPERTY, ADD_BEAN, CONVERTER, INHERITED }
    private record Success(Action action, String message) { }

    static final class OwnerChange {
        final Object temporary, context, factory;
        final String label;
        final boolean observed;
        final ClassLoader tenantLoader;
        final BeanDefinitionDiff diff = new BeanDefinitionDiff();
        final java.util.Set<Object> changedMappings = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        java.util.Map<String, SapXmlEventListeners.Admission> listeners = java.util.Map.of();
        Path sapListenerXml;
        int applied;
        final List<Success> successes = new ArrayList<>();
        SapHotFolderMappings.Prepared hotFolder;
        SpringIntegrationEndpoints.Outcome endpoints = SpringIntegrationEndpoints.Outcome.NONE;
        boolean securityHandled;
        OwnerChange(Object temporary, Object context, Object factory, String label,
                    boolean observed, ClassLoader tenantLoader) {
            this.temporary = temporary; this.context = context; this.factory = factory;
            this.label = label; this.observed = observed; this.tenantLoader = tenantLoader;
        }
        void success(Action action, String message) {
            if (label.isEmpty()) StatusReporter.success(message);
            else successes.add(new Success(action, message));
        }
        void flushSuccesses(String context) {
            for (Success receipt : successes) StatusReporter.success(receipt.message() + context);
            successes.clear();
        }
        boolean receiptsCoverAppliedChanges() {
            return applied == successes.size() && !securityHandled && endpoints.swapped() == 0
                    && diff.heldRemovals.isEmpty() && diff.aliases.isEmpty()
                    && diff.selections.isEmpty() && diff.lazyPolicies.isEmpty()
                    && diff.removals.isEmpty() && diff.definitionEdits.isEmpty()
                    && diff.directiveEdits.isEmpty() && diff.recreated.isEmpty();
        }
        void activate() { if (tenantLoader != null) PlatformTenant.ensureActive(tenantLoader); }
    }

    private void applyToOwners(Path xmlPath, List<OwnerChange> changes, List<Object> owners, List<Object> candidates) {
        var methods = new XmlAliasPublication.RemovalMethods();
        try {
            applyChanges(xmlPath, changes, owners, candidates, methods);
        } finally {
            methods.clear();
            // Keep receipts from owners that completed if another owner threw before its summary.
            for (OwnerChange change : changes) change.flushSuccesses(change.label);
        }
    }

    private void applyChanges(Path xmlPath, List<OwnerChange> changes, List<Object> owners, List<Object> candidates,
                              XmlAliasPublication.RemovalMethods methods) {
        // Integration endpoints are swapped first, before the raw baseline is captured,
        // so the generic classifier compares against the swapped definitions and sees
        // only what is left.
        for (var change : changes) {
            change.activate();
            change.endpoints = SpringIntegrationEndpoints.apply(change.context, change.factory, change.temporary,
                    xmlPath, change.label);
            change.applied += change.endpoints.swapped();
            change.diff.unsafe.addAll(change.endpoints.failures());
        }
        PropertySave save = new PropertySave(xmlPath, owners);
        for(var change:changes) {
            change.activate();
            var security=SpringSecurityXmlChains.apply(change.context,change.factory,change.temporary,xmlPath);
            change.securityHandled=security.handled();change.applied+=security.applied();
            if(security.failure()!=null)change.diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange("security:http",security.failure()));
        }
        // Capture every participating raw definition before any owner's setters run.
        for (var change : changes) if(!change.securityHandled) save.capture(change.factory, change.temporary);
        for (var change : changes) {
            change.activate();
            if (change.observed) com.onurkat.reclazz.platform.SapProcessDefinitions.reconcile(xmlPath, change.context,
                    new java.util.HashSet<>(java.util.Arrays.asList(SpringReflection.getBeanDefinitionNames(change.temporary))));
            if(change.securityHandled)continue;
            if (change.observed) {
                try {
                    if (platformContext.getPlatformId() == PlatformContext.Platform.HYBRIS) {
                        change.sapListenerXml = xmlPath;
                        change.listeners = SapXmlEventListeners.inspect(change.context, change.factory, change.temporary, xmlPath);
                    }
                } catch (RuntimeException unavailable) {
                    // An unavailable optional platform identity denies only the SAP allowance.
                    // Ordinary XML classification must still run for generic adapters.
                }
            }
            XmlSafetyClassifier.classify(change.factory, change.temporary, xmlPath, change.diff, save.rawProperties, change.listeners);
            XmlAliasDiagnostics.classify(change.context, change.factory, change.temporary, xmlPath, change.diff,
                    change.endpoints.derivedAliases());
        }
        SapXmlEventListeners.preflightReplacements(changes, owners.size());
        XmlClassConsumers.preflight(changes, owners, candidates);
        XmlSelectionPolicy.apply(changes, owners.size(), candidates, beanLifecycle);
        if (changes.stream().anyMatch(owner -> !owner.diff.lazyPolicies.isEmpty()))
            XmlLazyPolicy.apply(changes, owners.size(), gatherCandidateContexts());
        var definitionOwners=changes.stream().map(change->new XmlDefinitionTransaction.Owner(change.context,change.factory,change.temporary,change.diff,change.observed)).toList();
        var converterOwners = changes.stream().filter(owner -> !owner.securityHandled)
                .map(owner -> new SapConverterLists.Owner(owner.factory, owner.temporary, owner.diff, owner::activate, message -> owner.success(Action.CONVERTER, message))).toList();
        var converterCounts = SapConverterLists.apply(converterOwners, converterOwners.size() == owners.size());
        for (var owner : changes) owner.applied += converterCounts.getOrDefault(owner.factory, 0);
        var definitionCounts=XmlDefinitionTransaction.apply(definitionOwners,gatherCandidateContexts());
        for(var change:changes)change.applied+=definitionCounts.getOrDefault(change.factory,0);
        boolean hybris;
        try { hybris = platformContext.getPlatformId() == PlatformContext.Platform.HYBRIS; }
        catch (RuntimeException unavailable) { hybris = false; }
        for (var owner : changes) {
            var selected = owner.diff.propertyChanges.stream()
                    .filter(edit -> SapHotFolderMappings.candidate(owner.factory, edit)).toList();
            if (selected.isEmpty()) continue;
            try {
                owner.hotFolder = SapHotFolderMappings.prepare(owner.context, owner.factory, selected,
                        hybris && owner.observed);
            } catch (Exception failure) {
                owner.diff.propertyChanges.removeAll(selected);
                for (var edit : selected) owner.diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(edit.beanName,
                        "hot-folder mapping requires restart: " + SpringReflection.rootCause(failure)));
            }
        }
        boolean mappingMutation = changes.stream().anyMatch(owner -> owner.diff.propertyChanges.stream().anyMatch(change ->
                SapFieldSetRefresher.isMapping(SpringReflection.getExistingSingleton(owner.factory, change.beanName))));
        if (mappingMutation) com.onurkat.reclazz.bootstrap.CacheDependencyLedger.beginMutation();
        try {
            save.publish(changes);
            try {
                for (var change : changes) {
                    change.activate();
                    addReferencedBeans(xmlPath, change, methods);
                    if (change.hotFolder != null) {
                        var edits = change.hotFolder.edits();
                        try {
                            for (var edit : edits) save.requirePublished(change.factory, edit.change());
                            change.hotFolder.apply();
                            for (var edit : edits) {
                                save.succeeded(change.factory, edit.change());
                                change.applied++;
                            }
                        } catch (Exception failure) {
                            for (var edit : edits) change.diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(edit.change().beanName,
                                    "hot-folder native refresh failed: " + SpringReflection.rootCause(failure)));
                        }
                        // Metadata participation was captured by publish; the generic
                        // setter path must not repeat this owner-local transaction.
                        change.diff.propertyChanges.removeAll(edits.stream().map(SapHotFolderMappings.Edit::change).toList());
                    }
                    change.applied += applyProperties(change, save);
                    // After the parent's definition is published: the beans extending it take the value.
                    if (!change.diff.inheritedUpdates.isEmpty())
                        change.applied += XmlInheritedUpdates.apply(inheritedToApply(change), beanLifecycle, change.diff, message -> change.success(Action.INHERITED, message));
                }
            } finally {
                save.settle(changes);
            }
            // OCC rebuilds from raw definitions, which must already contain every accepted edit.
            for (var change : changes) {
                change.activate();
                refreshMappings(change.context, change.changedMappings, change.diff);
            }
        } finally {
            if (mappingMutation) com.onurkat.reclazz.bootstrap.CacheDependencyLedger.endMutation();
        }
        // New consumers may create changed lazy beans: publish their metadata first.
        for (var change : changes) {
            change.activate();
            for (BeanDefinitionDiff.NewBean add : parentsFirst(change.diff.added)) {
                addBean(xmlPath, change, add, methods);
            }
            for (SapPopulatorDirectives.Edit directive : change.diff.directiveEdits) {
                try {
                    SapPopulatorDirectives.apply(change.factory, directive);
                    change.applied++;
                    StatusReporter.info("SAP populator directive " + directive.beanName() + change.label
                            + " applied: target populator list updated");
                } catch (Exception e) {
                    change.diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(directive.beanName(),
                            "SAP populator directive edit could not be applied, previous list kept: "
                                    + SpringReflection.rootCause(e)));
                }
            }
        }
        if (changes.stream().anyMatch(change -> !change.diff.removals.isEmpty()))
            XmlBeanRemoval.apply(changes, owners.size(), gatherCandidateContexts(), beanLifecycle);
        var heldRemovals = new java.util.LinkedHashMap<String, Class<?>>();
        for (var change : changes) heldRemovals.putAll(change.diff.heldRemovals);
        for (var held : heldRemovals.entrySet()) {
            if (held.getValue().getName().equals(retryingClass)) {
                for (var change : changes) change.diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(held.getKey(),
                        "bean removed from XML; still injected into " + held.getValue().getSimpleName() + ", restart required"));
                continue;
            }
            awaitClass(xmlPath, held.getValue().getName());
            var hold = pendingClasses.get(xmlPath);
            hold.setter = true;
            hold.properties.add("the removal of '" + held.getKey() + "'");
            StatusReporter.info("Spring XML " + xmlPath.getFileName() + ": removing '" + held.getKey() + "' waits for "
                    + held.getValue().getSimpleName() + " to be compiled");
        }
        if (changes.stream().anyMatch(change -> !change.diff.aliases.isEmpty()))
            XmlAliasPublication.apply(xmlPath, changes, owners.size(), gatherCandidateContexts(), beanLifecycle);
        reportOwners(xmlPath, changes, owners.size());
        if (changes.size() == owners.size() && changes.stream().allMatch(change -> change.diff.unsafe.isEmpty())) {
            // Every owner now matches this file, so what earlier saves of it left for a restart is applied.
            // Only notes about what the file now declares: its beans and aliases, which every owner
            // just matched. Notes from steps after publication (an OCC cache refresh) stay.
            var declared = new java.util.HashSet<String>();
            for (var change : changes) {
                for (String name : SpringReflection.getBeanDefinitionNames(change.temporary)) {
                    declared.add("bean " + name + ":");
                    declared.add("bean " + name + ".");
                }
                var aliases = com.onurkat.reclazz.platform.SpringXmlAliases.snapshot(change.temporary, xmlPath);
                if (aliases != null) for (String alias : aliases.keySet()) declared.add("bean alias '" + alias + "':");
            }
            int resolved = RestartLedger.resolveWhere(xmlPath.toAbsolutePath().toString(),
                    reason -> reason.startsWith(NOT_LOADED) || reason.startsWith("not applied: references ")
                            || declared.stream().anyMatch(reason::startsWith) || removedSince(reason, changes));
            if (resolved > 0) StatusReporter.info("Spring XML " + xmlPath.getFileName() + ": " + resolved
                    + " earlier restart " + (resolved == 1 ? "note no longer applies" : "notes no longer apply"));
            for (var change : changes) adoptImports(xmlPath, change);
        }
    }

    /**
     * A refused removal of a bean that no owner defines any more: a later save of the file (the
     * retry once a Java change of the same save was compiled) removed it.
     */
    static boolean removedSince(String reason, List<OwnerChange> changes) {
        String marker = ": bean removed from XML;";
        int end = reason.indexOf(marker);
        if (!reason.startsWith("bean ") || end < 0) return false;
        String name = reason.substring("bean ".length(), end);
        for (var change : changes)
            if (SpringReflection.containsBeanDefinition(change.factory, name)) return false;
        return true;
    }

    /**
     * Files the saved file imports that its context did not read at startup: their beans were
     * just applied, so they now belong to the context and their own saves apply live. Only after
     * a save that applied completely, or the context would not match those files.
     */
    private void adoptImports(Path xmlPath, OwnerChange change) {
        try {
            Path saved = com.onurkat.reclazz.platform.SpringXmlResources.canonical(xmlPath);
            var imported = new java.util.LinkedHashSet<Path>();
            for (String name : SpringReflection.getBeanDefinitionNames(change.temporary)) {
                Object definition = SpringReflection.getBeanDefinition(change.temporary, name);
                Object resource = definition.getClass().getMethod("getResource").invoke(definition);
                if (resource == null) continue;
                java.net.URL url = (java.net.URL) resource.getClass().getMethod("getURL").invoke(resource);
                if (!"file".equals(url.getProtocol()) || !url.getPath().endsWith(".xml")) continue;
                Path path = Path.of(url.toURI());
                if (!com.onurkat.reclazz.platform.SpringXmlResources.canonical(path).equals(saved)) imported.add(path);
            }
            for (Path path : imported) {
                if (com.onurkat.reclazz.platform.SpringXmlResources.owners(path, List.of(change.context)).contains(change.context)) continue;
                ClassLoader loader = (ClassLoader) change.factory.getClass().getMethod("getBeanClassLoader").invoke(change.factory);
                Object parsed = SpringReflection.newTempBeanFactory(loader);
                Object environment = change.context.getClass().getMethod("getEnvironment").invoke(change.context);
                if (parsed == null || !SpringReflection.loadXml(parsed, path.toFile(), loader, environment,
                        SpringXmlResources.documentReader(xmlPath, change.context))) continue;
                // Aliases of a newly imported file are not applied with the save, so such a file
                // would not match the context; it stays unadopted.
                var aliases = com.onurkat.reclazz.platform.SpringXmlAliases.snapshot(parsed, path);
                if (aliases == null || !aliases.isEmpty()) continue;
                for (Object owner : List.of(change.factory, change.context))
                    if (com.onurkat.reclazz.platform.SpringXmlResources.adoptImport(owner, xmlPath, path)) {
                        com.onurkat.reclazz.platform.SpringXmlAliases.adopt(owner, path, aliases);
                        StatusReporter.info("Spring XML " + path.getFileName() + change.label + " is now loaded through "
                                + xmlPath.getFileName() + "; its saves apply live");
                        RestartLedger.resolveWhere(path.toAbsolutePath().toString(), reason -> reason.startsWith(NOT_LOADED));
                    }
            }
        } catch (Exception | LinkageError unavailable) {
            StatusReporter.warn("Spring XML: new imports of " + xmlPath.getFileName() + " stay unwatched: " + SpringReflection.rootCause(unavailable));
        }
    }

    private void addBean(Path xmlPath, OwnerChange change, BeanDefinitionDiff.NewBean add,
                         XmlAliasPublication.RemovalMethods methods) {
        try {
            var listener = change.listeners.get(add.beanName);
            if (listener != null && listener.definition() == add.newBeanDefinition)
                SapXmlEventListeners.create(add.beanName, listener, beanLifecycle);
            else applyNewBean(change, add, methods);
            if (change.observed) com.onurkat.reclazz.platform.SapProcessDefinitions.registered(xmlPath, change.context, add.beanName);
            change.applied++;
        } catch (Exception e) {
            SpringReflection.reportMissingClass(e, missing -> awaitClass(xmlPath, missing));
            change.diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(add.beanName,
                    "bean add failed: " + SpringReflection.rootCause(e)));
        }
    }

    /**
     * Registers beans of this save that an edited property, list, map or recreated definition
     * refers to, and the new beans those refer to, before the edits resolve them. A bean is added
     * after the new beans it refers to.
     */
    private void addReferencedBeans(Path xmlPath, OwnerChange owner, XmlAliasPublication.RemovalMethods methods) {
        for (var add : owner.diff.added) owner.diff.addedNames.add(add.beanName);
        if (owner.diff.added.isEmpty()) return;
        var references = new java.util.LinkedHashSet<String>();
        for (var edit : owner.diff.propertyChanges) scanReferences(owner.factory, edit.newRawValue, references);
        for (var replacement : owner.diff.recreated)
            for (Object value : definitionValues(replacement.candidate())) scanReferences(owner.factory, value, references);
        java.util.Map<String, BeanDefinitionDiff.NewBean> added = new java.util.LinkedHashMap<>();
        for (var add : owner.diff.added) added.put(add.beanName, add);
        java.util.Map<String, java.util.Set<String>> needs = new java.util.LinkedHashMap<>();
        java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>(references);
        while (!queue.isEmpty()) {
            String name = queue.poll();
            var add = added.get(name);
            if (add == null || needs.containsKey(name)) continue;
            var own = new java.util.LinkedHashSet<String>();
            for (Object value : definitionValues(add.newBeanDefinition)) scanReferences(owner.factory, value, own);
            String parent = SpringReflection.getParentName(add.newBeanDefinition);
            if (parent != null) own.add(parent);
            own.retainAll(added.keySet());
            own.remove(name);
            needs.put(name, own);
            queue.addAll(own);
        }
        java.util.Set<String> done = new java.util.HashSet<>();
        for (boolean progress = true; progress && done.size() < needs.size();) {
            progress = false;
            for (var entry : needs.entrySet()) {
                if (done.contains(entry.getKey()) || !done.containsAll(entry.getValue())) continue;
                addBean(xmlPath, owner, added.get(entry.getKey()), methods);
                owner.diff.added.remove(added.get(entry.getKey()));
                done.add(entry.getKey());
                progress = true;
            }
        }
        // A cycle among new beans: each is added in turn, and one that cannot be created yet is reported.
        for (String name : needs.keySet()) {
            if (done.contains(name)) continue;
            addBean(xmlPath, owner, added.get(name), methods);
            owner.diff.added.remove(added.get(name));
        }
    }

    /**
     * Inherited updates whose parent edit applied. A child this same save edits or creates again
     * in the same factory gets what its own new definition says: its own value, or a merge of
     * the published parent.
     */
    private static List<XmlInheritedUpdates.Update> inheritedToApply(OwnerChange change) {
        var failedParents = new java.util.HashSet<String>();
        for (var unsafe : change.diff.unsafe) failedParents.add(unsafe.beanName);
        var touched = new java.util.HashSet<String>();
        for (var edit : change.diff.propertyChanges) touched.add(edit.beanName + "." + edit.propertyName);
        for (var replacement : change.diff.recreated) touched.add(replacement.name());
        List<XmlInheritedUpdates.Update> out = new ArrayList<>();
        for (var update : change.diff.inheritedUpdates) {
            if (failedParents.stream().anyMatch(name -> name.equals(update.parent()) || name.startsWith(update.parent() + "."))) {
                change.diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(update.child() + "." + update.property(),
                        "inherited from " + update.parent() + ", whose edit did not apply; restart required"));
                continue;
            }
            if (update.factory() == change.factory && (touched.contains(update.child())
                    || touched.contains(update.child() + "." + update.property()))) continue;
            out.add(update);
        }
        return out;
    }

    /** New beans in file order, except that a bean extending another new one with parent= comes after it. */
    static List<BeanDefinitionDiff.NewBean> parentsFirst(List<BeanDefinitionDiff.NewBean> added) {
        java.util.Map<String, BeanDefinitionDiff.NewBean> byName = new java.util.LinkedHashMap<>();
        for (var add : added) byName.put(add.beanName, add);
        List<BeanDefinitionDiff.NewBean> out = new ArrayList<>();
        java.util.Set<String> placed = new java.util.HashSet<>();
        for (var add : added) place(add, byName, placed, out, 0);
        return out;
    }

    private static void place(BeanDefinitionDiff.NewBean add, java.util.Map<String, BeanDefinitionDiff.NewBean> byName,
                              java.util.Set<String> placed, List<BeanDefinitionDiff.NewBean> out, int depth) {
        if (placed.contains(add.beanName) || depth > 32) return;
        String parent = SpringReflection.getParentName(add.newBeanDefinition);
        if (parent != null && byName.containsKey(parent) && !parent.equals(add.beanName))
            place(byName.get(parent), byName, placed, out, depth + 1);
        if (placed.add(add.beanName)) out.add(add);
    }

    /** The first name up a definition's parent chain that this save adds, or null. */
    private static String parentAddedBy(Object factory, Object definition, java.util.Set<String> added) {
        Object current = definition;
        for (int depth = 0; current != null && depth < 32; depth++) {
            String parent = SpringReflection.getParentName(current);
            if (parent == null) return null;
            if (added.contains(parent)) return parent;
            current = SpringReflection.getBeanDefinition(factory, parent);
        }
        return null;
    }

    private static void scanReferences(Object factory, Object raw, java.util.Set<String> into) {
        if (raw == null) return;
        try {
            collectReferences(factory, raw, into, java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()), 0, new int[]{4096});
        } catch (Exception unavailable) {
            // The normal property binder reports the unresolved reference.
        }
    }

    /** Property values and constructor arguments of a definition, unresolved. */
    static List<Object> definitionValues(Object definition) {
        List<Object> values = new ArrayList<>();
        if (definition == null) return values;
        for (Object pv : SpringReflection.getPropertyValueArray(SpringReflection.getPropertyValues(definition)))
            values.add(SpringReflection.getPropertyValue(pv));
        try {
            Object arguments = definition.getClass().getMethod("getConstructorArgumentValues").invoke(definition);
            if (arguments != null) {
                var indexed = (java.util.Map<?, ?>) arguments.getClass().getMethod("getIndexedArgumentValues").invoke(arguments);
                var generic = (java.util.List<?>) arguments.getClass().getMethod("getGenericArgumentValues").invoke(arguments);
                List<Object> holders = new ArrayList<>(indexed.values());
                holders.addAll(generic);
                for (Object holder : holders) values.add(holder.getClass().getMethod("getValue").invoke(holder));
            }
        } catch (ReflectiveOperationException | RuntimeException unreadable) {
            // Constructor arguments that cannot be read are resolved by Spring itself.
        }
        return values;
    }

    /** Owner-local resolution and lifecycle after shared raw metadata publication. */
    private int applyProperties(OwnerChange owner, PropertySave save) {
        Object appContext = owner.context;
        Object liveFactory = owner.factory;
        BeanDefinitionDiff diff = owner.diff;
        var changedMappings = owner.changedMappings;
        int applied = 0;
        // A parent this save adds was not there when the recreation was checked against the
        // parent chain; a restart would merge the bean over it.
        for (var it = diff.recreated.iterator(); it.hasNext();) {
            var replacement = it.next();
            String parent = parentAddedBy(liveFactory, replacement.candidate(), diff.addedNames);
            if (parent == null) continue;
            it.remove();
            diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(replacement.name(),
                    "its parent '" + parent + "' is added in the same save; restart required"));
        }
        try {
            applied += XmlBeanRecreator.apply(appContext, liveFactory, diff.recreated, beanLifecycle);
        } catch (Exception failure) {
            // A constructor or setter the new definition needs may come with a Java change of the
            // same save that is not compiled yet: the recreation was rolled back, and the file is
            // applied again when that class is reloaded.
            // Only a creation that failed and was rolled back cleanly; a refusal or a failed
            // restoration is reported. While one of the classes is still on its way the file waits
            // for it, also when another one already arrived.
            var waiting = new java.util.LinkedHashMap<String, Class<?>>();
            if (failure instanceof XmlBeanRecreator.RolledBack) for (var replacement : diff.recreated) {
                Object instance = SpringReflection.getExistingSingleton(liveFactory, replacement.name());
                Class<?> pending = instance == null ? null : com.onurkat.reclazz.util.RecentJavaSaves.pendingInChain(instance.getClass());
                if (pending != null && !pending.getName().equals(retryingClass)) waiting.put(replacement.name(), pending);
            }
            if (!waiting.isEmpty()) {
                waiting.values().forEach(type -> awaitClass(save.xmlPath, type.getName()));
                var hold = pendingClasses.get(save.xmlPath);
                hold.setter = true;
                for (var entry : waiting.entrySet()) {
                    hold.properties.add(entry.getKey() + " (its new definition)");
                    StatusReporter.info("Spring XML " + save.xmlPath.getFileName() + ": " + entry.getKey()
                            + " waits for " + entry.getValue().getSimpleName() + " to be compiled");
                }
            } else {
                for (var replacement : diff.recreated) {
                    diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(replacement.name(),
                            "bean recreation failed: " + com.onurkat.reclazz.ui.Failures.describe(failure)));
                    // The constructor or setter it needs may come with a later Java save: the file is
                    // tried again when that class is reloaded, and the note goes once it applies.
                    Object instance = SpringReflection.getExistingSingleton(liveFactory, replacement.name());
                    if (failure instanceof XmlBeanRecreator.RolledBack && instance != null && !instance.getClass().getName().equals(retryingClass))
                        laterRetries.computeIfAbsent(instance.getClass().getName(), unused -> new java.util.LinkedHashSet<>()).add(save.xmlPath);
                }
            }
        }
        // Pair the lifecycle once per bean, not once per property. Native registries
        // must release the old registration before either the ref or type changes.
        java.util.Map<String, List<BeanDefinitionDiff.PropertyChange>> byBean = new java.util.LinkedHashMap<>();
        for (var change : diff.propertyChanges)
            byBean.computeIfAbsent(change.beanName, ignored -> new ArrayList<>()).add(change);
        java.util.Map<String, java.util.Set<String>> dependencies = new java.util.LinkedHashMap<>();
        java.util.Set<String> failed = new java.util.LinkedHashSet<>();
        for (var entry : byBean.entrySet()) {
            var refs = new java.util.LinkedHashSet<String>();
            dependencies.put(entry.getKey(), refs);
            try {
                for (var change : entry.getValue()) collectReferences(liveFactory, change.newRawValue, refs,
                        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()), 0, new int[]{4096});
                refs.retainAll(byBean.keySet());
            } catch (Exception failure) {
                failed.add(entry.getKey());
                diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(entry.getKey(),
                        "property dependency inspection failed: " + SpringReflection.rootCause(failure)));
            }
        }
        for (String name : dependencyOrder(dependencies)) {
            if (failed.contains(name)) continue;
            String prerequisite = dependencies.get(name).stream().filter(failed::contains).findFirst().orElse(null);
            if (prerequisite != null) {
                failed.add(name);
                diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(name,
                        "deferred: depends on " + prerequisite + ", which failed"));
                continue;
            }
            Object previous = SpringReflection.getExistingSingleton(liveFactory, name);
            var pending = beanLifecycle.before(appContext, name, previous);
            boolean successful = true;
            try {
                for (var change : byBean.get(name)) {
                    try {
                        applyPropertyChange(owner, change, save);
                        Object singleton = SpringReflection.getExistingSingleton(liveFactory, change.beanName);
                        if (SapFieldSetRefresher.isMapping(singleton)) changedMappings.add(singleton);
                        applied++;
                    } catch (Exception e) {
                        // Without a Java save behind it the property is reported now, and the file is
                        // tried again if that class is reloaded later with the setter.
                        if (e instanceof XmlNativePropertyBinding.MissingReferenceSetter missing && !missing.expected
                                && !missing.owner.getName().equals(retryingClass))
                            laterRetries.computeIfAbsent(missing.owner.getName(), unused -> new java.util.LinkedHashSet<>()).add(save.xmlPath);
                        if (e instanceof XmlNativePropertyBinding.MissingReferenceSetter missing && missing.expected
                                && awaitClass(save.xmlPath, missing.owner.getName())) {
                            pendingClasses.get(save.xmlPath).setter = true;
                            pendingClasses.get(save.xmlPath).properties.add(change.beanName + "." + change.propertyName);
                            // The setter is most likely in a Java change of the same save; the file is
                            // applied again when that class is reloaded.
                            StatusReporter.info("Spring XML " + save.xmlPath.getFileName() + ": " + change.beanName + "."
                                    + change.propertyName + " waits for " + missing.owner.getSimpleName() + " to be compiled");
                            continue;
                        }
                        successful = false;
                        diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(
                                change.beanName + "." + change.propertyName,
                                "property apply failed: " + SpringReflection.rootCause(e)));
                    }
                }
            } finally {
                if (!successful) failed.add(name);
                pending.complete(SpringReflection.getExistingSingleton(liveFactory, name), successful);
            }
        }
        return applied;
    }

    /** Inspect only declared raw refs/containers, never an application getter or bean. */
    private static void collectReferences(Object factory, Object raw, java.util.Set<String> refs,
                                          java.util.Set<Object> seen, int depth, int[] remaining) throws Exception {
        if (raw == null || !seen.add(raw)) return;
        if (depth > 32 || --remaining[0] < 0) throw new IllegalArgumentException("property dependency inspection bound exceeded");
        if (raw.getClass().getName().equals("org.springframework.beans.factory.config.RuntimeBeanReference")) {
            if ((Boolean) raw.getClass().getMethod("isToParent").invoke(raw)) return;
            String name = (String) raw.getClass().getMethod("getBeanName").invoke(raw);
            refs.add((String) factory.getClass().getMethod("canonicalName", String.class).invoke(factory, name));
        } else if (raw instanceof java.util.Map<?, ?> map) {
            for (var entry : map.entrySet()) {
                collectReferences(factory, entry.getKey(), refs, seen, depth + 1, remaining);
                collectReferences(factory, entry.getValue(), refs, seen, depth + 1, remaining);
            }
        } else if (raw instanceof java.util.Collection<?> items) {
            for (Object item : items) collectReferences(factory, item, refs, seen, depth + 1, remaining);
        }
    }

    private static List<String> dependencyOrder(java.util.Map<String, java.util.Set<String>> dependencies) {
        var remaining = new java.util.LinkedHashSet<>(dependencies.keySet());
        List<String> ordered = new ArrayList<>();
        while (!remaining.isEmpty()) {
            String ready = remaining.stream().filter(name -> java.util.Collections.disjoint(dependencies.get(name), remaining))
                    .findFirst().orElse(null);
            if (ready != null) { ordered.add(ready); remaining.remove(ready); continue; }
            // Every remaining node has a prerequisite: following them reaches
            // a cycle. Find its strongly connected members, retaining XML order.
            String seed = remaining.iterator().next();
            var path = new java.util.HashSet<String>();
            while (path.add(seed)) seed = dependencies.get(seed).stream().filter(remaining::contains).findFirst().orElseThrow();
            var reachable = reachable(seed, dependencies, remaining);
            List<String> cycle = new ArrayList<>();
            for (String name : remaining)
                if (reachable.contains(name) && reachable(name, dependencies, remaining).contains(seed)) cycle.add(name);
            String reason = "edited beans reference each other; restart to be sure: " + String.join(", ", cycle);
            StatusReporter.warn(reason);
            RestartLedger.note(String.join(", ", cycle), reason);
            ordered.addAll(cycle); remaining.removeAll(cycle);
        }
        return ordered;
    }

    private static java.util.Set<String> reachable(String start, java.util.Map<String, java.util.Set<String>> graph,
                                                  java.util.Set<String> remaining) {
        var visited = new java.util.HashSet<String>();
        var pending = new java.util.ArrayDeque<String>(); pending.add(start);
        while (!pending.isEmpty()) {
            String name = pending.removeFirst();
            if (remaining.contains(name) && visited.add(name)) pending.addAll(graph.get(name));
        }
        return visited;
    }

    private void refreshMappings(Object appContext, java.util.Set<Object> changedMappings, BeanDefinitionDiff diff) {
        for (String failure : SapFieldSetRefresher.refresh(appContext, changedMappings))
            diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange("OCC field mappings", failure));
    }

    private record Refusal(String bean, String reason) { }

    private static List<Refusal> refusals(BeanDefinitionDiff diff) {
        return diff.unsafe.stream().map(issue -> new Refusal(issue.beanName, issue.reason)).toList();
    }

    private static <T> Map<T, Long> frequencies(List<T> entries) {
        return entries.stream().collect(java.util.stream.Collectors.groupingBy(
                java.util.function.Function.identity(), java.util.stream.Collectors.counting()));
    }

    private static void reportOwners(Path xmlPath, List<OwnerChange> changes, int ownerCount) {
        if (changes.isEmpty()) return;
        OwnerChange first = changes.get(0);
        var expectedSuccesses = frequencies(first.successes);
        var expectedRefusals = frequencies(refusals(first.diff));
        boolean common = ownerCount > 1 && changes.size() == ownerCount && changes.stream().allMatch(owner ->
                owner.receiptsCoverAppliedChanges() && frequencies(owner.successes).equals(expectedSuccesses)
                        && owner.diff.hasChanges() == first.diff.hasChanges()
                        && frequencies(refusals(owner.diff)).equals(expectedRefusals));
        for (OwnerChange owner : changes) {
            String label = common ? " [all " + ownerCount + " contexts]" : owner.label;
            boolean showReceipt = !common || owner == first;
            if (showReceipt) {
                owner.flushSuccesses(label);
                if (!owner.diff.hasChanges() && owner.applied == 0) {
                    StatusReporter.info("Spring XML " + xmlPath.getFileName() + label
                            + ", parsed OK, no live-applicable changes detected");
                } else reportSummary(xmlPath, owner.applied, owner.diff, label);
            } else {
                owner.successes.clear();
            }
            for (var issue : owner.diff.unsafe) {
                RestartLedger.note(xmlPath.getFileName().toString(), "bean " + issue.beanName + ": " + issue.reason,
                        xmlPath.toAbsolutePath().toString());
                if (showReceipt) {
                    StatusReporter.warn("Restart required for" + label + ": " + issue.beanName
                            + " (" + issue.reason + ")");
                }
            }
        }
    }

    private static void reportSummary(Path xmlPath, int applied, BeanDefinitionDiff diff, String ctxLabel) {
        String fileName = xmlPath.getFileName().toString();
        StringBuilder summary = new StringBuilder()
                .append("Spring XML ").append(fileName).append(ctxLabel).append(" reloaded: ")
                .append(applied).append(" change").append(applied == 1 ? "" : "s").append(" applied");
        if (!diff.unsafe.isEmpty()) {
            summary.append(", ").append(diff.unsafe.size()).append(" require restart");
        }
        StatusReporter.info(summary.toString());

    }

    // ─── Property mutation ────────────────────────────────────────────────────

    private void applyPropertyChange(OwnerChange owner, BeanDefinitionDiff.PropertyChange change, PropertySave save)
            throws Exception {
        Object liveFactory = owner.factory;
        save.requirePublished(liveFactory, change);
        Object singleton = SpringReflection.getExistingSingleton(liveFactory, change.beanName);
        if (singleton == null) {
            // Publication already invalidated every owner's merged cache.
            // Do not create an otherwise unused lazy singleton.
            save.succeeded(liveFactory, change);
            return;
        }

        XmlNativePropertyBinding.Binding binding = XmlNativePropertyBinding.prepare(
                liveFactory, singleton, change.propertyName, change.newRawValue);
        Object resolved = SpringReflection.resolveValue(
                liveFactory, change.beanName, change.newBeanDefinition,
                change.propertyName, change.newRawValue);
        binding.setter().invoke(singleton, binding.convert(resolved));
        // Settle restores failed raw edits; application setter side effects
        // and native instances created during resolution are not rolled back.
        save.succeeded(liveFactory, change);
        owner.success(Action.PROPERTY, "Spring property updated: "
                + change.beanName + "." + change.propertyName);
    }

    private final class PropertySave {
        final java.util.Map<Object, Object[]> rawProperties = new java.util.IdentityHashMap<>();
        final java.util.Map<Object, java.util.Set<Object>> definitionOwners = new java.util.IdentityHashMap<>();
        final java.util.Map<Object, java.util.Map<Object, java.util.Set<String>>> definitionNames = new java.util.IdentityHashMap<>();
        final java.util.Map<Object, java.util.Map<Object, java.util.Set<String>>> earlyNames = new java.util.IdentityHashMap<>();
        final java.util.Map<Object, java.util.Map<String, Mirror>> mirrors = new java.util.IdentityHashMap<>();
        final List<Object> factories = new ArrayList<>();
        final Path xmlPath;

        PropertySave(Path xmlPath, List<Object> owners) {
            this.xmlPath = xmlPath;
            for (Object owner : owners) {
                Object factory = SpringReflection.getBeanFactory(owner);
                if (factory != null) factories.add(factory);
            }
        }
        void capture(Object factory, Object temporary) {
            for (String name : SpringReflection.getBeanDefinitionNames(temporary)) {
                Object definition = SpringReflection.getBeanDefinition(factory, name);
                if (definition == null) continue;
                rawProperties.computeIfAbsent(definition, ignored -> SpringReflection.getPropertyValueArray(
                        SpringReflection.getPropertyValues(definition)));
                var users = definitionOwners.computeIfAbsent(definition, ignored ->
                        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));
                // Include owners whose parse failed: their shared metadata must not be advanced.
                for (Object candidate : factories) {
                    if (SpringReflection.getBeanDefinition(candidate, name) != definition) continue;
                    users.add(candidate);
                    definitionNames.computeIfAbsent(definition, ignored -> new java.util.IdentityHashMap<>())
                            .computeIfAbsent(candidate, ignored -> new java.util.LinkedHashSet<>()).add(name);
                }
            }
        }
        void publish(List<OwnerChange> changes) {
            // Gather participants before publishing any value. Shared metadata
            // cannot advance past a missing/unsafe/parse-failed owner.
            for (var owner : changes) for (var change : owner.diff.propertyChanges) {
                Object definition = SpringReflection.getBeanDefinition(owner.factory, change.beanName);
                var mirror = mirrors.computeIfAbsent(definition, ignored -> new java.util.LinkedHashMap<>())
                        .computeIfAbsent(change.propertyName, ignored -> new Mirror(definition, change));
                mirror.plannedOwners.add(owner.factory);
            }
            for (var entry : mirrors.entrySet()) for (Mirror mirror : entry.getValue().values()) {
                try {
                    var users = definitionOwners.get(entry.getKey());
                    if (users == null || !mirror.plannedOwners.containsAll(users))
                        throw new IllegalStateException("shared definition has an owner without an applicable property change");
                    for (Object previous : rawProperties.get(entry.getKey())) {
                        if (!mirror.change.propertyName.equals(SpringReflection.getPropertyName(previous))) continue;
                        mirror.previousPresent = true;
                        mirror.previousRaw = SpringReflection.getPropertyValue(previous);
                    }
                    setRaw(mirror, true);
                    mirror.published = true;
                    var early = earlyNames.computeIfAbsent(entry.getKey(), ignored -> new java.util.IdentityHashMap<>());
                    for (var owner : definitionNames.get(entry.getKey()).entrySet()) for (String name : owner.getValue()) {
                        if (SpringReflection.getExistingSingleton(owner.getKey(), name) != null) continue;
                        early.computeIfAbsent(owner.getKey(), ignored -> new java.util.LinkedHashSet<>()).add(name);
                        invalidate(owner.getKey(), name);
                    }
                } catch (Exception failure) {
                    mirror.failure = SpringReflection.rootCause(failure);
                    if (mirror.published) {
                        try { restore(mirror); }
                        catch (Exception rollback) { mirror.failure += "; raw rollback failed: " + SpringReflection.rootCause(rollback); }
                    }
                }
            }
        }
        void requirePublished(Object factory, BeanDefinitionDiff.PropertyChange change) {
            Object definition = SpringReflection.getBeanDefinition(factory, change.beanName);
            Mirror mirror = mirrors.get(definition).get(change.propertyName);
            if (mirror.failure != null) throw new IllegalStateException("property metadata publication failed: " + mirror.failure);
        }
        void succeeded(Object factory, BeanDefinitionDiff.PropertyChange change) {
            Object definition = SpringReflection.getBeanDefinition(factory, change.beanName);
            if (definition == null) return;
            // Preserve initialized merged metadata, as ordinary property edits
            // always have. Absent lazy owners were invalidated before resolution.
            mirrors.get(definition).get(change.propertyName).appliedOwners.add(factory);
        }
        void settle(List<OwnerChange> changes) {
            for (var entry : mirrors.entrySet()) for (Mirror mirror : entry.getValue().values()) {
                var users = definitionOwners.get(entry.getKey());
                if (!mirror.published || (users != null && mirror.appliedOwners.containsAll(users))) continue;
                try { restore(mirror); }
                catch (Exception failure) {
                    for (var owner : changes) if (users != null && users.contains(owner.factory))
                        owner.diff.unsafe.add(new BeanDefinitionDiff.UnsafeChange(mirror.change.beanName,
                                "raw property rollback failed: " + SpringReflection.rootCause(failure)));
                }
            }
        }
        void restore(Mirror mirror) throws Exception {
            setRaw(mirror, false);
            var early = earlyNames.get(mirror.definition);
            if (early != null) for (var owner : early.entrySet())
                for (String name : owner.getValue()) invalidate(owner.getKey(), name);
            mirror.published = false;
        }
        void invalidate(Object factory, String name) throws Exception {
            Method clear = Reflect.findMethod(factory.getClass(), "clearMergedBeanDefinition", String.class);
            if (clear == null) throw new IllegalStateException("merged-definition cache invalidation unavailable");
            clear.invoke(factory, name);
        }
        void setRaw(Mirror mirror, boolean requested) throws Exception {
            Object values = SpringReflection.getPropertyValues(mirror.definition);
            if (values == null) throw new IllegalStateException("mutable property metadata unavailable");
            if (requested || mirror.previousPresent)
                values.getClass().getMethod("add", String.class, Object.class)
                        .invoke(values, mirror.change.propertyName, requested ? mirror.change.newRawValue : mirror.previousRaw);
            else values.getClass().getMethod("removePropertyValue", String.class).invoke(values, mirror.change.propertyName);
        }
    }
    private static final class Mirror {
        final Object definition;
        final BeanDefinitionDiff.PropertyChange change;
        final java.util.Set<Object> plannedOwners = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        final java.util.Set<Object> appliedOwners = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        Object previousRaw;
        boolean previousPresent, published;
        String failure;
        Mirror(Object definition, BeanDefinitionDiff.PropertyChange change) {
            this.definition = definition; this.change = change;
        }
    }

    // ─── New bean registration ────────────────────────────────────────────────

    private void applyNewBean(OwnerChange owner, BeanDefinitionDiff.NewBean add,
                              XmlAliasPublication.RemovalMethods methods) throws Exception {
        Object appContext = owner.context;
        Object liveFactory = owner.factory;
        SpringReflection.registerBeanDefinition(liveFactory, add.beanName, add.newBeanDefinition);
        // A template: nothing is created from it; the beans that extend it are created from both.
        if (SpringReflection.isAbstract(add.newBeanDefinition)) {
            StatusReporter.success("Spring bean template added: " + add.beanName);
            return;
        }
        Runnable directive = null;
        var pending = beanLifecycle.before(appContext, add.beanName, null);
        Object created = null;
        try (var addition = SapDirectiveHistory.adding(liveFactory, add.beanName)) {
            // A new SAP Commerce list merge directive must be indexed before it is created.
            if (SapListMergeDirectives.isNew(liveFactory, add.beanName))
                directive = SapListMergeDirectives.prepareNew(liveFactory, add.beanName);
            created = SpringReflection.getBean(appContext, add.beanName);
            if (directive != null) SapListMergeDirectives.applyNew(liveFactory, add.beanName, created);
        } catch (Exception e) {
            // Rollback: the directive index entry, any partial singleton + the BD itself.
            if (directive != null) directive.run();
            created = null;
            SpringReflection.destroySingleton(liveFactory, add.beanName);
            SpringReflection.removeBeanDefinition(liveFactory, add.beanName);
            throw e;
        } finally {
            pending.complete(created, created != null);
        }
        owner.success(Action.ADD_BEAN, "Spring bean added: " + add.beanName);
        // Only a created singleton that takes this type by injection holds what it got before
        // the bean existed; with none, the context already matches a restart.
        // A new SAP Commerce OCC field-set mapping: the default helper collected the mappings
        // when it started, so its level table is rebuilt the way a restart builds it.
        // Only helpers whose table was rebuilt are skipped; a mapping that is not a registered
        // singleton (a prototype) rebuilds none, so its note stays.
        java.util.function.Predicate<Object> refreshed = holder -> false;
        if (SapFieldSetRefresher.isMapping(created)) {
            Set<Object> updated = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            List<String> failures = SapFieldSetRefresher.refresh(appContext, Set.of(created), updated);
            if (failures.isEmpty()) refreshed = updated::contains;
            else failures.forEach(StatusReporter::warn);
        }
        String receiver = XmlAddedBeanConsumers.receiver(liveFactory, add.beanName, created,
                refreshed.or(pending::refreshed), methods, false);
        // SAP Commerce applies a new ModifyPopulatorList when it is created: at the end of the
        // list. After a restart it runs in definition order among the others on that list.
        if (receiver == null) receiver = SapPopulatorDirectives.sharedNewModify(liveFactory, add.beanName, created);
        if (receiver == null) return;
        StatusReporter.warn("Note: '" + add.beanName + "' was added, but " + receiver
                + "; beans injected before it keep what they got until the server is restarted.");
        RestartLedger.note(add.beanName, "was added, and " + receiver + ", so beans injected before it "
                + "are still holding what they were injected with");
    }

    // ─── Reflection helpers for setter lookup + primitive coercion ────────────

    /**
     * Collect every live ApplicationContext we can see, union of the
     * platform-specific lookup (e.g. Hybris Registry / master tenant) and
     * the intercept transformer's holder. On Hybris, multiple contexts
     * exist side by side (platform tenant, web contexts for each storefront,
     * backoffice, …) and only one of them actually owns any given XML file.
     */
    private List<Object> gatherCandidateContexts() {
        List<Object> result = new ArrayList<>();

        // Intercept-transformer holder first, captures every Spring
        // context that completes refresh() in this JVM, regardless of
        // Hybris tenant state.
        for (Object ctx : ApplicationContextHolder.getAllContexts()) {
            if (!result.contains(ctx)) result.add(ctx);
        }

        // Platform-specific: on Hybris this is Registry.getMasterTenant().getApplicationContext()
        Object platformCtx = platformContext.getApplicationContext();
        if (platformCtx != null && !result.contains(platformCtx)) {
            result.add(platformCtx);
        }
        return result;
    }

    /**
     * Walk the candidate contexts and return every one whose bean factory
     * already knows at least one of the XML's bean names, each of them is
     * a real "owner" of the XML and needs its own property mutations /
     * bean additions applied.
     */
    private List<Object> pickOwningContexts(List<Object> candidates, String[] beanNames) {
        List<Object> result = new ArrayList<>();
        for (Object ctx : candidates) {
            Object factory = SpringReflection.getBeanFactory(ctx);
            if (factory == null) continue;
            for (String name : beanNames) {
                // annotation-config and component-scan register Spring's own
                // processors under these names in every context that uses them.
                if (name.startsWith("org.springframework.")) continue;
                if (SpringReflection.containsBeanDefinition(factory, name)) {
                    result.add(ctx);
                    break;
                }
            }
        }
        return result;
    }

    static Object coerce(Object value, Class<?> target) {
        if (value == null) return null;
        if (target.isInstance(value)) return value;
        String s = value.toString();
        if (target == String.class) return s;
        if (target == int.class || target == Integer.class) return Integer.valueOf(s);
        if (target == long.class || target == Long.class) return Long.valueOf(s);
        if (target == boolean.class || target == Boolean.class) return Boolean.valueOf(s);
        if (target == double.class || target == Double.class) return Double.valueOf(s);
        if (target == float.class || target == Float.class) return Float.valueOf(s);
        if (target == short.class || target == Short.class) return Short.valueOf(s);
        if (target == byte.class || target == Byte.class) return Byte.valueOf(s);
        // Fall through, setter.invoke will throw IllegalArgumentException
        // with the actual type mismatch if this doesn't work.
        return value;
    }
}
