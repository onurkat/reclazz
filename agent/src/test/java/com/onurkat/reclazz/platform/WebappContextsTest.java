/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.platform;

import com.onurkat.reclazz.ui.RestartLedger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class WebappContextsTest {

    /** Stand-in for a Tomcat StandardContext: the methods the agent calls, by name. */
    public static final class FakeContext {
        final String path;
        volatile String state;
        final String docBase;
        final FakeLoader loader = new FakeLoader();
        final List<Thread> reloadThreads = new ArrayList<>();
        final List<ClassLoader> reloadLoaders = new ArrayList<>();
        volatile String stateAfterReload = "STARTED";
        volatile CountDownLatch hold;
        volatile RuntimeException failure;
        volatile String inheritedSeen;

        FakeContext(String path, String state, String docBase) {
            this.path = path;
            this.state = state;
            this.docBase = docBase;
        }

        public String getPath() { return path; }
        public String getStateName() { return state; }
        public String getRealPath(String ignored) { return docBase; }
        public FakeLoader getLoader() { return loader; }

        public void reload() throws InterruptedException {
            synchronized (reloadThreads) {
                reloadThreads.add(Thread.currentThread());
                reloadLoaders.add(Thread.currentThread().getContextClassLoader());
            }
            inheritedSeen = INHERITED.get();
            CountDownLatch waitFor = hold;
            if (waitFor != null) waitFor.await(10, TimeUnit.SECONDS);
            if (failure != null) throw failure;
            state = stateAfterReload;
        }

        int reloads() {
            synchronized (reloadThreads) { return reloadThreads.size(); }
        }
    }

    public static final class FakeLoader {
        final DefiningLoader classLoader = new DefiningLoader();
        public ClassLoader getClassLoader() { return classLoader; }
    }

    static final class DefiningLoader extends ClassLoader {
        DefiningLoader() { super(WebappContextsTest.class.getClassLoader()); }
        Class<?> define(Class<?> like) throws java.io.IOException {
            String resource = like.getName().replace('.', '/') + ".class";
            byte[] b;
            try (var in = WebappContextsTest.class.getClassLoader().getResourceAsStream(resource)) { b = in.readAllBytes(); }
            return defineClass(like.getName(), b, 0, b.length);
        }
    }

    public static final class Shape { }

    /** Only getAllLoadedClasses is used by scope lookup. */
    static java.lang.instrument.Instrumentation loaded(Class<?>... classes) {
        return (java.lang.instrument.Instrumentation) java.lang.reflect.Proxy.newProxyInstance(
                WebappContextsTest.class.getClassLoader(), new Class<?>[]{java.lang.instrument.Instrumentation.class},
                (proxy, method, args) -> method.getName().equals("getAllLoadedClasses") ? classes : null);
    }

    static final InheritableThreadLocal<String> INHERITED = new InheritableThreadLocal<>();

    @AfterEach
    void restore() {
        WebappContexts.useSource(TomcatContextScanner::allContexts);
        INHERITED.remove();
    }

    private static void use(FakeContext... contexts) {
        WebappContexts.useSource(() -> List.of((Object[]) contexts));
    }

    @Test
    void refusalsNeverTouchTheContainer() {
        FakeContext store = new FakeContext("/store", "STARTED", "/x/mystore/web/webroot");
        FakeContext twin = new FakeContext("/store", "STARTED", "/y/mystore/web/webroot");
        FakeContext stopped = new FakeContext("/stopped", "STOPPED", "/x/stopped/web/webroot");
        FakeContext hacByPath = new FakeContext("/hac", "STARTED", "/x/other/web/webroot");
        FakeContext hacAtRoot = new FakeContext("", "STARTED", "/opt/hybris/bin/platform/ext/hac/web/webroot");
        FakeContext backoffice = new FakeContext("/bo", "STARTED", "/opt/hybris/bin/modules/backoffice/backoffice/web/webroot");
        use(store, twin, stopped, hacByPath, hacAtRoot, backoffice);

        assertEquals("refused", WebappContexts.reload("/store").status(), "deployed twice");
        assertEquals("refused", WebappContexts.reload("/stopped").status());
        assertEquals("refused", WebappContexts.reload("/hac").status());
        assertEquals("refused", WebappContexts.reload("/").status(), "HAC mounted at the root");
        assertEquals("refused", WebappContexts.reload("/bo").status());
        assertEquals("refused", WebappContexts.reload("/missing").status());
        for (String malformed : List.of("", "store", "/a b", "/../x", "/x;y", "//"))
            assertEquals("refused", WebappContexts.reload(malformed).status(), malformed);
        for (FakeContext c : List.of(store, twin, stopped, hacByPath, hacAtRoot, backoffice))
            assertEquals(0, c.reloads(), c.path);
    }

    @Test
    void reloadsOnAFreshThreadWithTheSystemLoaderAndNoInheritedState() throws Exception {
        FakeContext store = new FakeContext("/store", "STARTED", "/x/mystore/web/webroot");
        use(store);
        INHERITED.set("tenant of the calling thread");
        ClassLoader callerLoader = new ClassLoader(null) { };
        Thread.currentThread().setContextClassLoader(callerLoader);
        try {
            WebappContexts.Outcome outcome = WebappContexts.reload("/store");
            assertEquals("ok", outcome.status(), outcome.detail());
            assertTrue(outcome.json().contains("\"sessionsEnded\":true"));
        } finally {
            Thread.currentThread().setContextClassLoader(ClassLoader.getSystemClassLoader());
        }
        assertEquals(1, store.reloads());
        assertNotSame(Thread.currentThread(), store.reloadThreads.get(0));
        assertSame(ClassLoader.getSystemClassLoader(), store.reloadLoaders.get(0));
        assertNull(store.inheritedSeen, "thread locals of the requester must not reach the container");
    }

    @Test
    void aContainerThatReturnsWithTheContextDownIsAFailure() {
        FakeContext store = new FakeContext("/store", "STARTED", "/x/mystore/web/webroot");
        store.stateAfterReload = "STOPPED";
        use(store);
        WebappContexts.Outcome outcome = WebappContexts.reload("/store");
        assertEquals("failed", outcome.status());
        assertEquals("STOPPED", outcome.state());
        assertTrue(outcome.json().contains("\"sessionsEnded\":false"));
    }

    @Test
    void aSecondRequestWhileOneRunsIsBusyAndTheContainerIsCalledOnce() throws Exception {
        FakeContext store = new FakeContext("/store", "STARTED", "/x/mystore/web/webroot");
        store.hold = new CountDownLatch(1);
        use(store);
        AtomicReference<WebappContexts.Outcome> first = new AtomicReference<>();
        Thread caller = new Thread(() -> first.set(WebappContexts.reload("/store")));
        caller.start();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (store.reloads() == 0 && System.nanoTime() < until) Thread.onSpinWait();
        assertEquals("busy", WebappContexts.reload("/store").status());
        store.hold.countDown();
        caller.join(10_000);
        assertEquals("ok", first.get().status());
        assertEquals(1, store.reloads());
    }

    @Test
    void aSlowReloadAnswersUnknownAndStaysBusyUntilItEnds() throws Exception {
        FakeContext store = new FakeContext("/store", "STARTED", "/x/mystore/web/webroot");
        store.hold = new CountDownLatch(1);
        use(store);
        assertEquals("unknown", WebappContexts.reload("/store", 200).status());
        assertEquals("busy", WebappContexts.reload("/store", 200).status());
        store.hold.countDown();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        WebappContexts.Outcome after;
        do { after = WebappContexts.reload("/store", 5_000); } while ("busy".equals(after.status()) && System.nanoTime() < until);
        assertEquals("ok", after.status());
    }

    @Test
    void aThrowingContainerIsReportedAndReleasesTheNextRequest() {
        FakeContext store = new FakeContext("/store", "STARTED", "/x/mystore/web/webroot");
        store.failure = new IllegalStateException("listener refused the thread");
        use(store);
        WebappContexts.Outcome failed = WebappContexts.reload("/store");
        assertEquals("failed", failed.status());
        assertTrue(failed.detail().contains("listener refused the thread"), failed.detail());
        store.failure = null;
        assertEquals("ok", WebappContexts.reload("/store").status());
    }

    @Test
    void successRunsCleanupAndClearsOnlyThatApplicationsNotes() {
        FakeContext store = new FakeContext("/store", "STARTED", "/x/mystore/web/webroot");
        FakeContext other = new FakeContext("/other", "STARTED", "/x/other/web/webroot");
        use(store, other);
        String a = "demo.web.ScopeA" + System.nanoTime(), b = "demo.web.ScopeB" + System.nanoTime(), c = "demo.core.Unscoped" + System.nanoTime();
        RestartLedger.setScopeResolver(subject -> subject.equals(a) ? "/store" : subject.equals(b) ? "/other" : null);
        int[] cleaned = {0};
        WebappContexts.afterReload(() -> cleaned[0]++);
        try {
            RestartLedger.note(a, "superclass change not applied");
            RestartLedger.note(b, "superclass change not applied");
            RestartLedger.note(c, "superclass change not applied");
            String digest = String.join("\n", RestartLedger.digest());
            assertTrue(digest.contains("reclazz_webapp_reload /store"), digest);
            WebappContexts.Outcome outcome = WebappContexts.reload("/store");
            assertEquals("ok", outcome.status());
            assertEquals(1, outcome.cleared());
            assertTrue(cleaned[0] >= 1);
            assertTrue(RestartLedger.reasonsFor(a).isEmpty());
            assertFalse(RestartLedger.reasonsFor(b).isEmpty());
            assertFalse(RestartLedger.reasonsFor(c).isEmpty());
        } finally {
            RestartLedger.setScopeResolver(null);
            RestartLedger.resolve(b, "superclass change not applied");
            RestartLedger.resolve(c, "superclass change not applied");
        }
    }

    @Test
    void aDescriptorBelongsToTheApplicationWhoseDocBaseHoldsIt(@TempDir Path dir) throws Exception {
        Path root = Files.createDirectories(dir.resolve("mystore/web/webroot"));
        Path descriptor = Files.writeString(Files.createDirectories(root.resolve("WEB-INF")).resolve("web.xml"), "<web-app/>");
        Path elsewhere = Files.writeString(Files.createDirectories(dir.resolve("x/WEB-INF")).resolve("web.xml"), "<web-app/>");
        FakeContext store = new FakeContext("/store", "STARTED", root.toString());
        use(store);
        assertEquals("/store", WebappContexts.scopeOf(descriptor.toString(), null));
        assertNull(WebappContexts.scopeOf(elsewhere.toString(), null));
        store.state = "STOPPED";
        assertNull(WebappContexts.scopeOf(descriptor.toString(), null), "only a running application is offered");
    }

    @Test
    void aClassBelongsToAnApplicationOnlyWhenEveryLiveDefinitionIsInItsLoader() throws Exception {
        FakeContext store = new FakeContext("/store", "STARTED", "/x/mystore/web/webroot");
        FakeContext other = new FakeContext("/other", "STARTED", "/x/other/web/webroot");
        use(store, other);
        Class<?> inStore = store.loader.classLoader.define(Shape.class);
        Class<?> inOther = other.loader.classLoader.define(Shape.class);
        WebappContexts.forgetIndex();
        assertEquals("/store", WebappContexts.scopeOf(Shape.class.getName(), loaded(inStore)));
        WebappContexts.forgetIndex();
        assertNull(WebappContexts.scopeOf(Shape.class.getName(), loaded(inStore, inOther)), "two live owners: no single reload applies it");
        WebappContexts.forgetIndex();
        assertNull(WebappContexts.scopeOf(Shape.class.getName(), loaded(Shape.class)), "a class outside every web application loader");
        WebappContexts.forgetIndex();
        assertNull(WebappContexts.scopeOf("the Hibernate second-level cache", loaded(inStore)));
        WebappContexts.forgetIndex();
    }

    @Test
    void aReasonThatNeedsARebuildIsNotOfferedAndANewerNoteIsNotCleared() {
        FakeContext store = new FakeContext("/store", "STARTED", "/x/mystore/web/webroot");
        use(store);
        String a = "demo.web.Constants" + System.nanoTime(), b = "demo.web.Late" + System.nanoTime();
        RestartLedger.setScopeResolver(subject -> "/store");
        try {
            RestartLedger.note(a, "a changed constant that 2 other source files inlined and have not been rebuilt");
            assertFalse(String.join("\n", RestartLedger.digest()).contains("reclazz_webapp_reload"));
            java.time.Instant requested = java.time.Instant.now().minusSeconds(60);
            RestartLedger.note(b, "superclass change not applied");
            assertEquals(0, RestartLedger.resolveScope("/store", requested), "noted after the reload was requested");
            assertEquals(1, RestartLedger.resolveScope("/store"));
            assertFalse(RestartLedger.reasonsFor(a).isEmpty(), "the rebuild concern stays");
        } finally {
            RestartLedger.setScopeResolver(null);
            RestartLedger.resolve(a, "a changed constant that 2 other source files inlined and have not been rebuilt");
        }
    }

    @Test
    void aRepeatNoteWhileTheApplicationIsReloadingKeepsItsScope() {
        String subject = "/x/mystore/web/webroot/WEB-INF/web.xml" + System.nanoTime();
        String[] answer = {"/store"};
        RestartLedger.setScopeResolver(s -> answer[0]);
        try {
            RestartLedger.note(subject, "web.xml is read only when its web application starts");
            answer[0] = null; // the context is stopping: nothing running owns the file at this moment
            RestartLedger.note(subject, "web.xml is read only when its web application starts");
            assertEquals(1, RestartLedger.resolveScope("/store"));
        } finally {
            RestartLedger.setScopeResolver(null);
        }
    }

    @Test
    void aDescriptorSharedByTwoApplicationsHasNoSingleScope(@TempDir Path dir) throws Exception {
        Path root = Files.createDirectories(dir.resolve("shared/web/webroot"));
        Path descriptor = Files.writeString(Files.createDirectories(root.resolve("WEB-INF")).resolve("web.xml"), "<web-app/>");
        use(new FakeContext("/missing", "STARTED", dir.resolve("gone").toString()),
                new FakeContext("/a", "STARTED", root.toString()));
        assertEquals("/a", WebappContexts.scopeOf(descriptor.toString(), null), "an unreadable docBase does not hide the right one");
        use(new FakeContext("/a", "STARTED", root.toString()), new FakeContext("/b", "STARTED", root.toString()));
        assertNull(WebappContexts.scopeOf(descriptor.toString(), null));
    }

    @Test
    void webContextSpringXmlBelongsToItsApplicationButCoreXmlDoesNot(@TempDir Path dir) throws Exception {
        Path root = Files.createDirectories(dir.resolve("mystore/web/webroot"));
        Path mvc = Files.writeString(Files.createDirectories(root.resolve("WEB-INF/config")).resolve("spring-mvc-config.xml"), "<beans/>");
        Path jsp = Files.writeString(root.resolve("index.jsp"), "x");
        Path packaged = Files.writeString(Files.createDirectories(root.resolve("WEB-INF/classes")).resolve("a-spring.xml"), "<beans/>");
        Path core = Files.writeString(Files.createDirectories(dir.resolve("mystore/resources")).resolve("mystore-spring.xml"), "<beans/>");
        use(new FakeContext("/store", "STARTED", root.toString()));
        assertEquals("/store", WebappContexts.scopeOf(mvc.toString(), null));
        assertNull(WebappContexts.scopeOf(jsp.toString(), null), "a view is live already");
        assertNull(WebappContexts.scopeOf(packaged.toString(), null));
        assertNull(WebappContexts.scopeOf(core.toString(), null), "the core context is not reloaded with the storefront");
        assertNull(WebappContexts.scopeOf("spring-mvc-config.xml", null), "a bare file name places nothing");

        String reason = "bean demoAlias: owner set incomplete" + System.nanoTime();
        RestartLedger.setScopeResolver(subject -> WebappContexts.scopeOf(subject, null));
        try {
            RestartLedger.note("spring-mvc-config.xml", reason, mvc.toString());
            assertTrue(String.join("\n", RestartLedger.digest()).contains("reclazz_webapp_reload /store"));
            assertTrue(String.join("\n", RestartLedger.digest()).contains("spring-mvc-config.xml: " + reason), "the line still shows the file name");
            assertEquals(1, RestartLedger.resolveScope("/store"));
        } finally {
            RestartLedger.setScopeResolver(null);
        }
    }

    @Test
    void theSameConcernFromTwoApplicationsIsClearedByNeither() {
        String reason = "bean handlerMapping: implements InitializingBean" + System.nanoTime();
        String[] answer = {"/b2c"};
        RestartLedger.setScopeResolver(s -> answer[0]);
        try {
            RestartLedger.note("spring-mvc-config.xml", reason, "/x/b2c/WEB-INF/config/spring-mvc-config.xml");
            answer[0] = "/b2b";
            RestartLedger.note("spring-mvc-config.xml", reason, "/x/b2b/WEB-INF/config/spring-mvc-config.xml");
            assertEquals(0, RestartLedger.resolveScope("/b2b"));
            assertEquals(0, RestartLedger.resolveScope("/b2c"));
            assertFalse(String.join("\n", RestartLedger.digest()).contains("reclazz_webapp_reload"), "no single reload is offered");
        } finally {
            RestartLedger.setScopeResolver(null);
            RestartLedger.resolve("spring-mvc-config.xml", reason);
        }
    }

    @Test
    void onlyXmlUnderWebInfIsScopedByPath(@TempDir Path dir) throws Exception {
        Path root = Files.createDirectories(dir.resolve("mystore/web/webroot"));
        Path props = Files.writeString(Files.createDirectories(root.resolve("WEB-INF/config")).resolve("logging.properties"), "x=1");
        use(new FakeContext("/store", "STARTED", root.toString()));
        assertNull(WebappContexts.scopeOf(props.toString(), null), "a platform-wide setting is not applied by one reload");
    }

    @Test
    void listingMarksWhatCanBeReloaded() {
        use(new FakeContext("", "STARTED", "/p/ext/hac/web/webroot"),
                new FakeContext("/store", "STARTED", "/x/mystore/web/webroot"),
                new FakeContext("/old", "STOPPED", "/x/old/web/webroot"));
        String json = WebappContexts.listJson();
        assertTrue(json.contains("{\"path\":\"/\",\"state\":\"STARTED\",\"reloadable\":false}"), json);
        assertTrue(json.contains("{\"path\":\"/store\",\"state\":\"STARTED\",\"reloadable\":true}"), json);
        assertTrue(json.contains("{\"path\":\"/old\",\"state\":\"STOPPED\",\"reloadable\":false}"), json);
    }
}
