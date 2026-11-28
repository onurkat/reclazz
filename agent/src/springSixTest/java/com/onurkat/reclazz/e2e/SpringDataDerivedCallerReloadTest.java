/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.e2e;

import com.onurkat.reclazz.e2e.harness.WatchedApp;
import java.io.File;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.io.TempDir;

class SpringDataDerivedCallerReloadTest {
    @TempDir Path temp;

    @Test void linkedCallerReadsTheNextNativeQueryOnTheOriginalBean() throws Exception {
        var application = fixture();
        String first = query("=");
        String second = query("<>");
        try (var app = application.start()) {
            app.awaitOrFail("rows=-1 original=true total=3", "original repository and caller");
            app.awaitWatcherReady();
            app.rewriteAll(Map.of("Items", repository(first), "Reader", reader("return items.selected(\"new\");")));
            app.awaitOrFail("rows=2 original=true total=3", "new native query on retained and registered proxy");
            app.rewrite("Items", repository(second));
            app.awaitOrFail("rows=1 original=true total=3", "already-linked caller saw the second query");
            app.rewriteAll(Map.of("Items", repository(second + "long countByAbsent(String value);"),
                    "Reader", reader("return items.countByAbsent(\"new\");")));
            app.awaitOrFail("countByAbsent", "named refusal for invalid property");
            app.rewriteAll(Map.of("Items", repository(first),
                    "Reader", reader("return 10 + items.selected(\"new\");")));
            app.awaitOrFail("rows=12 original=true total=3", "valid save recovered on the original registration");
        }
    }

    @ParameterizedTest
    @CsvSource({"processor,Unsupported repository postprocessor", "loader,interface ownership unavailable",
                "contexts,Multiple repository owners"})
    void unprovenOwnerOrPolicyKeepsTheOriginalCaller(String mode, String reason) throws Exception {
        try (var app = fixture().jvmArgs("-Dcase=" + mode).start()) {
            app.awaitOrFail("rows=-1 original=true total=3", "initial repository");
            app.awaitWatcherReady();
            app.rewriteAll(Map.of("Items", repository(query("=")), "Reader", reader("return items.selected(\"new\");")));
            app.awaitOrFail(reason, "unknown ownership or advice must hold the save");
            org.junit.jupiter.api.Assertions.assertFalse(app.awaits("rows=2 original=true", 1), app.tail());
        }
    }

    private WatchedApp.Builder fixture() {
        String dependencies = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(path -> path.endsWith(".jar") && !Path.of(path).getFileName().toString().startsWith("agent-"))
                .collect(Collectors.joining(File.pathSeparator));
        return WatchedApp.in(temp).classpath(dependencies)
                .with("App", APPLICATION).with("Entry", ENTITY).with("Items", repository(""))
                .with("Reader", reader("return -1;"));
    }

    private static String repository(String declarations) {
        return "package app; public interface Items extends org.springframework.data.jpa.repository.JpaRepository<Entry,Long> {"
                + declarations + "}";
    }

    private static String query(String condition) {
        return "@org.springframework.data.jpa.repository.Query(\"select count(e) from SampleEntry e where e.label "
                + condition + " ?1\") long selected(String label);";
    }

    private static String reader(String body) {
        return "package app; public class Reader { public static long read(Items items) {" + body + "} }";
    }

    private static final String ENTITY = """
            package app;
            @jakarta.persistence.Entity(name="SampleEntry")
            public class Entry {
                @jakarta.persistence.Id public long id;
                public String label;
            }
            """;
    private static final String APPLICATION = """
            package app;
            import jakarta.persistence.EntityManagerFactory;
            import org.springframework.context.annotation.*;
            import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
            import org.springframework.orm.jpa.*;
            import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
            import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
            import org.springframework.jdbc.datasource.DriverManagerDataSource;
            public class App {
                @Configuration(proxyBeanMethods=false)
                @EnableJpaRepositories(basePackageClasses=Items.class)
                public static class Config {
                    @Bean public LocalContainerEntityManagerFactoryBean entityManagerFactory() {
                        var factory=new LocalContainerEntityManagerFactoryBean();
                        factory.setDataSource(new DriverManagerDataSource("jdbc:h2:mem:derived;DB_CLOSE_DELAY=-1","sa",""));
                        factory.setManagedTypes(PersistenceManagedTypes.of(Entry.class.getName()));
                        factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
                        factory.setJpaPropertyMap(java.util.Map.of("hibernate.hbm2ddl.auto","create-drop"));
                        return factory;
                    }
                    @Bean public JpaTransactionManager transactionManager(EntityManagerFactory factory) {
                        return new JpaTransactionManager(factory);
                    }
                }
                static volatile Object retainedScope;
                static void setup(String mode, AnnotationConfigApplicationContext context, Items original) throws Exception {
                    if ("processor".equals(mode)) {
                        context.getBeanFactory().addBeanPostProcessor(new org.springframework.beans.factory.config.BeanPostProcessor(){});
                    }
                    if ("loader".equals(mode)) {
                        var urls=new java.util.ArrayList<java.net.URL>();
                        for(String path:System.getProperty("java.class.path").split(java.io.File.pathSeparator))
                            urls.add(java.nio.file.Path.of(path).toUri().toURL());
                        ClassLoader copy=new java.net.URLClassLoader(urls.toArray(java.net.URL[]::new),
                                ClassLoader.getPlatformClassLoader());
                        retainedScope=Class.forName("app.Items",false,copy);
                    }
                    if ("contexts".equals(mode)) {
                        var second=new AnnotationConfigApplicationContext();
                        second.getBeanFactory().registerSingleton("anotherRepository",original);
                        second.refresh();
                        retainedScope=second;
                    }
                }
                public static void main(String[] args) throws Exception {
                    try (var context=new AnnotationConfigApplicationContext(Config.class)) {
                        Items original=context.getBean(Items.class);
                        try(var em=context.getBean(EntityManagerFactory.class).createEntityManager()){
                            em.getTransaction().begin();
                            for(int i=1;i<=3;i++){var entry=new Entry();entry.id=i;entry.label=i==1?"old":"new";em.persist(entry);}
                            em.getTransaction().commit();
                        }
                        setup(System.getProperty("case",""),context,original);
                        String previous="";
                        while(true) {
                            String result;
                            try {
                                result="rows="+Reader.read(original)+" original="+(original==context.getBean(Items.class))
                                      +" total="+original.count();
                            } catch (Throwable failure) { result=failure.toString(); }
                            if (!result.equals(previous)) {System.out.println(result);previous=result;}
                            Thread.sleep(50);
                        }
                    }
                }
            }
            """;
}
