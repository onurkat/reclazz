/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e;

import com.onurkat.reclazz.e2e.harness.WatchedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.File;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import static org.junit.jupiter.api.Assertions.*;

class AddedServiceOperationReloadTest {
    @TempDir Path tmp;

    @Test void addedOperationsUseRealTransactionsAndCachesThroughOldCglibReference() throws Exception { exercise(true, false); }
    @Test void firstOperationsOnPlainSingletonUseRealTransactionsAndCaches() throws Exception { exercise(false, false); }

    @Test void serviceRecreationSupportsBothOldAndNewBeanReferences() throws Exception { exercise(true, true); }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void addedAbstractOperationCommitsAndRollsBackThroughTheWatchedInterfaceCaller(boolean cglib) throws Exception {
        String api = "package app; public interface Api { int original(); }";
        String next = api.replace("int original();", "int original(); String write(int id, boolean fail) throws Exception;");
        String h2 = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(path -> Path.of(path).getFileName().toString().startsWith("h2-")).findFirst().orElseThrow();
        String cp = WatchedApp.springClasspath() + File.pathSeparator + h2;
        String originalStore = store(0, cglib, false).replace("class Store {", "class Store implements Api {");
        String nextStore = store(1, cglib, false).replace("class Store {", "class Store implements Api {");
        String nextProbe = probe(true).replace("store.write(", "((Api)store).write(");
        var client = HttpClient.newHttpClient();
        java.util.List<String> reloaded;
        try (var app = WatchedApp.in(tmp.resolve("reload")).classpath(cp)
                .agentArgs("startupDelaySec=1,debounceMs=100,verbose=true")
                .with("App", APP).with("Api", api).with("Config", CONFIG).with("Probe", probe(false))
                .with("Store", originalStore).start()) {
            app.awaitOrFail("PORT=", "application did not start");
            app.awaitWatcherReady();
            int port = Integer.parseInt(app.latest("PORT=").substring(5));
            assertEquals("ready", get(client, port, "ready"));
            app.rewriteAll(Map.of("Api", next, "Store", nextStore, "Probe", nextProbe));
            awaitReload(app, "Probe", 1);
            reloaded = operationResults(client, port);
            assertEquals(java.util.List.of("1:true", "checked failure", "1", "2", "true"), reloaded);
        }
        try (var cold = WatchedApp.in(tmp.resolve("cold")).classpath(cp)
                .with("App", APP).with("Api", next).with("Store", nextStore)
                .with("Config", CONFIG).with("Probe", nextProbe).start()) {
            cold.awaitOrFail("PORT=", "fresh application did not start");
            assertEquals(reloaded, operationResults(client, Integer.parseInt(cold.latest("PORT=").substring(5))));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void addedAbstractOperationUsesTheExistingJdkProxy(boolean callerLoaded) throws Exception {
        String api = "package app; public interface Api { int original(); int rows(); }";
        String nextApi = api.replace("int rows();", "int rows(); String write(int id,boolean fail) throws Exception; String cached(String key);");
        String originalStore = store(0, true, false).replace("class Store {", "class Store implements Api {");
        String nextStore = store(1, true, false).replace("class Store {", "class Store implements Api {")
                .replace("rollbackFor=Exception.class", "rollbackFor=Exception.class,propagation=org.springframework.transaction.annotation.Propagation.REQUIRES_NEW");
        String originalAnnotation = "@Transactional public int original()";
        String withCache = "@org.springframework.cache.annotation.Cacheable(cacheNames=\"values\") " + originalAnnotation;
        originalStore = originalStore.replace(originalAnnotation, withCache);
        nextStore = nextStore.replace(originalAnnotation, withCache);
        String oldCaller = probe(false).replace("call(Store store", "call(Api store");
        String nextCaller = oldCaller.replace("return \"ready\";", """
                    if (path.equals("commit")) return store.write(1, false);
                    if (path.equals("rollback")) {
                        try { store.write(2, true); return "missing exception"; }
                        catch (Exception expected) { return expected.getMessage(); }
                    }
                    if (path.equals("cached")) return store.cached("same");
                    if (path.equals("rows")) return "" + store.rows();
                    return "ready";
                    """);
        String appSource = APP.replace("new org.springframework.context.annotation.AnnotationConfigApplicationContext(Config.class);",
                "new org.springframework.context.annotation.AnnotationConfigApplicationContext(); XmlAdvisor.register(context, \"within(app.XmlAdvisor)\"); context.register(Config.class); context.refresh();")
                .replace("Store old = context.getBean(Store.class);", """
                    Api old = context.getBean(Api.class);
                    if (!java.lang.reflect.Proxy.isProxyClass(old.getClass())) throw new AssertionError("expected JDK proxy");
                    """).replace("getBean(Store.class)", "getBean(Api.class)");
        String config = CONFIG.replace("proxyTargetClass=true", "proxyTargetClass=false");
        String h2 = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(path -> Path.of(path).getFileName().toString().startsWith("h2-")).findFirst().orElseThrow();
        String cp = WatchedApp.springClasspath() + File.pathSeparator + h2 + File.pathSeparator + aspectClasspath();
        var client = HttpClient.newHttpClient();
        java.util.List<String> expected;
        try (var cold = WatchedApp.in(tmp.resolve("cold")).classpath(cp)
                .with("XmlAdvisor", XML_ADVISOR).with("App", appSource).with("Config", config).with("Api", nextApi)
                .with("Probe", nextCaller).with("Store", nextStore).start()) {
            cold.awaitOrFail("PORT=", "fresh application did not start");
            expected = operationResults(client, Integer.parseInt(cold.latest("PORT=").substring(5)));
            assertEquals(java.util.List.of("1:true", "checked failure", "1", "2", "true"), expected);
            int port = Integer.parseInt(cold.latest("PORT=").substring(5));
            assertEquals("1:1", get(client, port, "cached"));
            assertEquals("1:1", get(client, port, "cached"));
        }
        try (var warm = WatchedApp.in(tmp.resolve("warm")).classpath(cp)
                .agentArgs("startupDelaySec=1,debounceMs=100,verbose=true")
                .with("XmlAdvisor", XML_ADVISOR).with("App", appSource).with("Config", config).with("Api", api)
                .with("Probe", oldCaller).with("Store", originalStore).start()) {
            warm.awaitOrFail("PORT=", "application did not start");
            warm.awaitWatcherReady();
            int port = Integer.parseInt(warm.latest("PORT=").substring(5));
            if (callerLoaded) assertEquals("ready", get(client, port, "ready"));
            warm.rewriteAll(Map.of("Api", nextApi, "Store", nextStore, "Probe", nextCaller));
            awaitReload(warm, callerLoaded ? "Probe" : "Store", 1);
            assertEquals(expected, operationResults(client, port));
            assertEquals("1:1", get(client, port, "cached"));
            assertEquals("1:1", get(client, port, "cached"));
            if (callerLoaded) {
                warm.rewriteAll(Map.of("Store", nextStore.replace("rollbackFor=Exception.class", "rollbackFor=RuntimeException.class")));
                warm.awaitOrFail("Existing JDK proxy operation metadata changed", "changed transaction rules must hold the save");
                assertEquals("1", get(client, port, "rows"));
                assertEquals("1:1", get(client, port, "cached"));
            }
        }
    }

    private static java.util.List<String> operationResults(HttpClient client, int port) throws Exception {
        return java.util.List.of(get(client, port, "commit"), get(client, port, "rollback"),
                get(client, port, "rows"), get(client, port, "begins"), get(client, port, "identity"));
    }

    private static String aspectClasspath() {
        return Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(path -> Path.of(path).getFileName().toString().startsWith("aspectjweaver-")).findFirst().orElseThrow();
    }

    private static final String XML_ADVISOR = """
            package app;
            public class XmlAdvisor {
                public static class Observer { public void observe() { } }
                public static void register(org.springframework.context.annotation.AnnotationConfigApplicationContext ctx, String expression) {
                    String xml = "<beans xmlns='http://www.springframework.org/schema/beans' xmlns:aop='http://www.springframework.org/schema/aop' "
                            + "xmlns:xsi='http://www.w3.org/2001/XMLSchema-instance' "
                            + "xsi:schemaLocation='http://www.springframework.org/schema/beans https://www.springframework.org/schema/beans/spring-beans.xsd http://www.springframework.org/schema/aop https://www.springframework.org/schema/aop/spring-aop.xsd'>"
                            + "<bean id='xmlPointcut' class='org.springframework.aop.aspectj.AspectJExpressionPointcut'>"
                            + "<property name='expression' value='" + expression + "'/></bean>"
                            + "<bean id='xmlAdvice' class='org.springframework.aop.interceptor.DebugInterceptor'/>"
                            + "<bean id='xmlAdvisor' class='org.springframework.aop.support.DefaultBeanFactoryPointcutAdvisor'>"
                            + "<property name='pointcut' ref='xmlPointcut'/><property name='adviceBeanName' value='xmlAdvice'/></bean></beans>";
                    if (expression.equals("within(app.XmlAdvisor)")) {
                        xml = xml.replace("</beans>", "<bean id='observer' class='app.XmlAdvisor$Observer'/>"
                                + "<aop:config><aop:aspect ref='observer'><aop:before method='observe' pointcut='within(app.XmlAdvisor)'/>"
                                + "</aop:aspect></aop:config></beans>");
                    }
                    new org.springframework.beans.factory.xml.XmlBeanDefinitionReader(ctx)
                            .loadBeanDefinitions(new org.springframework.core.io.ByteArrayResource(xml.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                }
            }
            """;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "'opaque-jdk','opaque interface proxy'",
            "'custom-jdk','additional proxy advisor'",
            "'dynamic-jdk','dynamic or custom target source'",
            "'missing-jdk-advice','missing proxy transaction advisor'",
            "'custom','additional proxy advisor'",
            "'dynamic','dynamic or custom target source'",
            "'opaque','unknown proxy target'",
            "'outside','unwatched caller external.Outside'",
            "'candidate','additional candidate advisor'",
            "'xml-jdk-matching','additional candidate advisor'",
            "'xml-jdk-bean','additional candidate advisor'",
            "'xml-jdk-runtime','additional candidate advisor'",
            "'shape','other interface shape changes'",
            "'missing','save the managed implementation'"
    })
    void unsupportedAbstractOperationPreservesTheWholeSave(String mode, String reason) throws Exception {
        String api = "package app; public interface Api { int original(); }";
        String nextApi = api.replace("int original();", "int original(); int added();");
        String impl = "package app; public class Impl implements Api { public int original(){return 1;} }";
        String nextImpl = impl.replace("return 1;", "return 2;").replace("int original()", "int added(){return 3;} public int original()");
        String caller = "package app; public class Caller { public static int read(Api a){return a.original();} }";
        String cp = WatchedApp.springClasspath();
        if (mode.startsWith("xml-jdk")) cp += File.pathSeparator + aspectClasspath();
        if (mode.equals("outside")) {
            Path build = java.nio.file.Files.createDirectories(tmp.resolve("external-build"));
            Path outside = java.nio.file.Files.createDirectories(tmp.resolve("external-cp/external"));
            var apiSource = java.nio.file.Files.writeString(build.resolve("Api.java"), nextApi);
            var source = java.nio.file.Files.writeString(build.resolve("Outside.java"),
                    "package external; public class Outside { public int read(app.Api a){return a.added();} }");
            assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null,null,null,
                    "-d", build.toString(), apiSource.toString(), source.toString()));
            java.nio.file.Files.copy(build.resolve("external/Outside.class"), outside.resolve("Outside.class"));
            cp += File.pathSeparator + outside.getParent();
        }
        String fixture = """
                package app;
                public class App {
                    public static void main(String[] args) throws Exception {
                        String mode=System.getProperty("mode");
                        if(mode.equals("outside")) Class.forName("external.Outside");
                        var ctx=new org.springframework.context.annotation.AnnotationConfigApplicationContext();
                        if (mode.startsWith("xml-jdk")) {
                            String expression = switch (mode) {
                                case "xml-jdk-matching" -> "execution(* app.Impl.added(..))";
                                case "xml-jdk-bean" -> "bean(otherService)";
                                default -> "args(java.io.Serializable)";
                            };
                            XmlAdvisor.register(ctx, expression);
                        }
                        ctx.refresh();
                        var impl=new Impl();
                        var factory=new org.springframework.aop.framework.ProxyFactory(impl);
                        factory.setProxyTargetClass(!mode.contains("jdk"));
                        if(mode.startsWith("custom")) factory.addAdvice((org.aopalliance.intercept.MethodInterceptor)i->i.proceed());
                        if(mode.startsWith("dynamic")) factory.setTargetSource(new org.springframework.aop.target.HotSwappableTargetSource(impl));
                        if(mode.equals("opaque")) factory.setTargetSource(new org.springframework.aop.target.SingletonTargetSource(new Impl(){}));
                        Api bean=mode.equals("outside")||mode.equals("missing")?impl:(Api)factory.getProxy();
                        if(mode.equals("opaque-jdk")) bean = (Api)java.lang.reflect.Proxy.newProxyInstance(
                                Api.class.getClassLoader(),new Class<?>[]{Api.class},(proxy,method,values)->method.invoke(impl,values));
                        if(mode.equals("candidate")) ctx.getBeanFactory().registerSingleton("applicationAdvisor",
                                new org.springframework.aop.support.DefaultPointcutAdvisor((org.aopalliance.intercept.MethodInterceptor) i -> i.proceed()));
                        ctx.getBeanFactory().registerSingleton("service",bean);
                        System.out.println("C2_READY="+Caller.read(bean));
                        while(!java.nio.file.Files.exists(java.nio.file.Path.of(System.getProperty("observe"))))Thread.sleep(15);
                        System.out.println("C2_HELD="+Caller.read(bean)+"/"+impl.original());
                        Thread.sleep(90000);
                    }
                }
                """;
        var observe=tmp.resolve("observe");
        try (var app=WatchedApp.in(tmp).classpath(cp).agentArgs("startupDelaySec=1,debounceMs=100")
                .jvmArgs("-Dmode="+mode,"-Dobserve="+observe).with("XmlAdvisor", XML_ADVISOR).with("App",fixture).with("Api",api)
                .with("Impl",impl).with("Caller",caller).start()) {
            app.awaitOrFail("C2_READY=1","managed receiver fixture did not start");
            app.awaitWatcherReady();
            var incoming = new java.util.LinkedHashMap<String,String>();
            incoming.put("Api",mode.equals("shape") ? nextApi.replace("int added();", "int added(); int FIELD=1;") : nextApi);
            if (!mode.equals("missing")) incoming.put("Impl", mode.equals("missing-jdk-advice")
                    ? nextImpl.replace("public int added()", "@org.springframework.transaction.annotation.Transactional public int added()") : nextImpl);
            incoming.put("Caller",caller.replace("return a.original()", "return a.added()"));
            app.rewriteAll(incoming);
            app.awaitOrFail(reason,"missing named restart for "+mode);
            java.nio.file.Files.createFile(observe);
            app.awaitOrFail("C2_HELD=1/1","held save changed the caller or implementation");
        }
    }

    private void exercise(boolean proxied, boolean component) throws Exception {
        String h2 = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(p -> Path.of(p).getFileName().toString().startsWith("h2-"))
                .collect(Collectors.joining(File.pathSeparator));
        assertFalse(h2.isEmpty());
        try (var app = WatchedApp.in(tmp).classpath(WatchedApp.springClasspath() + File.pathSeparator + h2)
                .agentArgs("startupDelaySec=1,debounceMs=100,verbose=true")
                .with("App", APP).with("Config", CONFIG).with("Store", store(0, proxied, component))
                .with("Probe", probe(false)).start()) {
            app.awaitOrFail("PORT=", "application did not start");
            app.awaitWatcherReady();
            int port = Integer.parseInt(app.latest("PORT=").substring(5));
            var client = HttpClient.newHttpClient();
            assertEquals("ready", get(client, port, "ready"));
            app.rewriteAll(Map.of("Store", store(1, proxied, component), "Probe", probe(true)));
            awaitReload(app, "Store", 1); awaitReload(app, "Probe", 1);
            assertEquals("1:true", get(client, port, "commit"), app.tail());
            assertEquals("checked failure", get(client, port, "rollback"), app.tail());
            assertEquals("1", get(client, port, "rows"), app.tail());
            assertEquals("1:1", get(client, port, "cached"), app.tail());
            assertEquals("1:1", get(client, port, "cached"), app.tail());
            assertEquals("put", get(client, port, "put"), app.tail());
            assertEquals("put", get(client, port, "cached"), app.tail());
            assertEquals("evicted", get(client, port, "evict"), app.tail());
            assertEquals("1:2", get(client, port, "cached"), app.tail());
            assertEquals("false", get(client, port, "self"), "self invocation must bypass transaction interception");
            assertEquals("true", get(client, port, "identity"));
            app.rewrite("Store", store(2, proxied, component));
            awaitReload(app, "Store", 2);
            assertEquals("2:3", get(client, port, "cached"), app.tail());
            assertEquals("2:3", get(client, port, "cached"), app.tail());
            assertEquals("true", get(client, port, "identity"));
            assertEquals("true", get(client, port, "new-active"), app.tail());
            assertEquals("" + !component, get(client, port, "registered"));
            app.rewrite("Store", store(3, proxied, component));
            awaitReload(app, "Store", 3);
            var removed = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/cached"))
                    .timeout(java.time.Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(500, removed.statusCode());
            assertTrue(removed.body().contains("operation method was removed"), removed.body());
            app.rewrite("Store", store(4, proxied, component));
            awaitReload(app, "Store", 4);
            assertEquals("4:4", get(client, port, "cached"), app.tail());
            assertEquals("4:4", get(client, port, "cached"), app.tail());
            assertEquals("true", get(client, port, "new-active"));
            assertEquals("true", get(client, port, "identity"));
            assertFalse(app.output().stream().anyMatch(s -> s.contains("@Transactional is found by scanning")
                    || s.contains("@Cacheable is found by scanning")), app.tail());
            System.out.println("[added-operations] " + (proxied ? "CGLIB" : "plain")
                    + " component=" + component + " commit=1 rollback-row=0 cache=hit/put/evict self=false state=preserved saves=4");
        }
    }

    private static void awaitReload(WatchedApp app, String name, int count) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        while (reloads(app, name) < count && System.nanoTime() < until) Thread.sleep(25);
        assertEquals(count, reloads(app, name), app.tail());
    }
    private static long reloads(WatchedApp app, String name) {
        return app.output().stream().filter(s -> s.contains("Reloaded app." + name + " ") || s.contains("Reloaded app." + name + ":")
                || s.contains("Structural reload: app." + name + " ")).count();
    }
    private static String get(HttpClient client, int port, String path) throws Exception {
        var response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/" + path))
                .timeout(java.time.Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body()); return response.body();
    }
    private static String store(int version, boolean proxied, boolean component) {
        return """
                package app;
                import org.springframework.transaction.annotation.Transactional;
                import org.springframework.cache.annotation.*;
                %s
                public class Store {
                    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
                    private int calls;
                    public Store(org.springframework.jdbc.core.JdbcTemplate jdbc) { this.jdbc = jdbc; }
                    %s public int original() { return 7; }
                    public String self() { return %s; }
                    public int rows() { return jdbc.queryForObject("select count(*) from entries", Integer.class); }
                    %s
                }
                """.formatted(component ? "@org.springframework.stereotype.Service" : "", proxied ? "@Transactional" : "", version == 0 ? "\"initial\"" : "\"\" + active()",
                version == 0 ? "" : """
                    @Transactional(rollbackFor=Exception.class)
                    public String write(int id, boolean fail) throws Exception {
                        jdbc.update("insert into entries values (?)", id);
                        if (fail) throw new Exception("checked failure");
                        return id + ":" + org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive();
                    }
                    @Transactional public boolean active() {
                        return org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive();
                    }
                    %s
                    @CachePut(cacheNames="values", key="'%d:' + #p0")
                    public String put(String key) { return "put"; }
                    @CacheEvict(cacheNames="values", key="'%d:' + #p0")
                    public void evict(String key) { }
                    """.formatted(version == 3 ? "" : "@Cacheable(cacheNames=\"values\", key=\"'" + version
                            + ":' + #p0\") public String cached(String key) { return \"" + version + ":\" + ++calls; }", version, version));
    }
    private static String probe(boolean added) {
        return """
                package app;
                public class Probe {
                    public static String call(Store store, String path) throws Exception {
                        %s
                    }
                }
                """.formatted(added ? """
                    return switch(path) {
                        case "commit" -> store.write(1, false);
                        case "rollback" -> { try { store.write(2, true); yield "missing exception"; }
                            catch(Exception expected) { yield expected.getMessage(); } }
                        case "rows" -> "" + store.rows();
                        case "cached" -> store.cached("a");
                        case "put" -> store.put("a");
                        case "evict" -> { store.evict("a"); yield "evicted"; }
                        case "self" -> store.self();
                        case "active" -> "" + store.active();
                        default -> "ready";
                    };
                    """ : "return \"ready\";");
    }
    private static final String CONFIG = """
            package app;
            @org.springframework.context.annotation.Configuration(proxyBeanMethods=false)
            @org.springframework.transaction.annotation.EnableTransactionManagement(proxyTargetClass=true)
            @org.springframework.cache.annotation.EnableCaching(proxyTargetClass=true)
            public class Config {
                static final java.util.concurrent.atomic.AtomicInteger begins = new java.util.concurrent.atomic.AtomicInteger();
                @org.springframework.context.annotation.Bean public org.h2.jdbcx.JdbcDataSource dataSource() {
                    var ds = new org.h2.jdbcx.JdbcDataSource(); ds.setURL("jdbc:h2:mem:operations;DB_CLOSE_DELAY=-1"); return ds;
                }
                @org.springframework.context.annotation.Bean public org.springframework.jdbc.core.JdbcTemplate jdbc(javax.sql.DataSource ds) {
                    return new org.springframework.jdbc.core.JdbcTemplate(ds);
                }
                @org.springframework.context.annotation.Bean public org.springframework.transaction.PlatformTransactionManager transactionManager(javax.sql.DataSource ds) {
                    return new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds) {
                        @Override protected void doBegin(Object transaction, org.springframework.transaction.TransactionDefinition definition) {
                            super.doBegin(transaction, definition);
                            begins.incrementAndGet();
                        }
                    };
                }
                @org.springframework.context.annotation.Bean public org.springframework.cache.CacheManager cacheManager() {
                    return new org.springframework.cache.concurrent.ConcurrentMapCacheManager("values");
                }
                @org.springframework.context.annotation.Bean public Store store(org.springframework.jdbc.core.JdbcTemplate jdbc) { return new Store(jdbc); }
            }
            """;
    private static final String APP = """
            package app;
            public class App {
                public static void main(String[] args) throws Exception {
                    var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext(Config.class);
                    context.getBean(org.springframework.jdbc.core.JdbcTemplate.class).execute("create table entries (id int)");
                    Store old = context.getBean(Store.class);
                    Object target = old instanceof org.springframework.aop.framework.Advised
                        ? ((org.springframework.aop.framework.Advised) old).getTargetSource().getTarget() : old;
                    var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
                    server.createContext("/", exchange -> {
                        String result; int status = 200;
                        try {
                            String path = exchange.getRequestURI().getPath().substring(1);
                            if (path.equals("identity")) result = "" + ((old instanceof org.springframework.aop.framework.Advised
                                    ? ((org.springframework.aop.framework.Advised) old).getTargetSource().getTarget() : old) == target);
                            else if (path.equals("begins")) result = "" + Config.begins.get();
                            else if (path.equals("registered")) result = "" + (old == context.getBean(Store.class));
                            else if (path.equals("new-active")) result = Probe.call(context.getBean(Store.class), "active");
                            else result = Probe.call(old, path);
                        } catch(Throwable failure) { failure.printStackTrace(); result = failure.toString(); status = 500; }
                        byte[] bytes = result.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(status, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
                    });
                    server.start(); System.out.println("PORT=" + server.getAddress().getPort()); Thread.sleep(120000);
                }
            }
            """;
}
