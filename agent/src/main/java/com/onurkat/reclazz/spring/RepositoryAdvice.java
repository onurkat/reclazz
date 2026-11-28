/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring;

import static com.onurkat.reclazz.spring.SpringDataInterfaceCandidate.required;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Admit the native JPA proxy recipe only when its application advice can be accounted for. */
final class RepositoryAdvice {
    private RepositoryAdvice() { }
    private static final Set<String> PROCESSORS = Set.of(
            "org.springframework.aop.aspectj.annotation.AnnotationAwareAspectJAutoProxyCreator",
            "org.springframework.aop.framework.autoproxy.InfrastructureAdvisorAutoProxyCreator",
            "org.springframework.beans.factory.annotation.AutowiredAnnotationBeanPostProcessor",
            "org.springframework.boot.autoconfigure.jdbc.HikariJdbcConnectionDetailsBeanPostProcessor",
            "org.springframework.boot.context.properties.ConfigurationPropertiesBindingPostProcessor",
            "org.springframework.boot.web.server.ErrorPageRegistrarBeanPostProcessor",
            "org.springframework.boot.web.server.WebServerFactoryCustomizerBeanPostProcessor",
            "org.springframework.boot.web.servlet.context.WebApplicationContextServletContextAwareProcessor",
            "org.springframework.context.annotation.CommonAnnotationBeanPostProcessor",
            "org.springframework.context.annotation.ConfigurationClassPostProcessor$ImportAwareBeanPostProcessor",
            "org.springframework.context.support.ApplicationContextAwareProcessor",
            "org.springframework.context.support.ApplicationListenerDetector",
            "org.springframework.context.support.PostProcessorRegistrationDelegate$BeanPostProcessorChecker",
            "org.springframework.dao.annotation.PersistenceExceptionTranslationPostProcessor",
            "org.springframework.data.web.config.ProjectingArgumentResolverRegistrar$ProjectingArgumentResolverBeanPostProcessor",
            "org.springframework.orm.jpa.support.PersistenceAnnotationBeanPostProcessor");
    private static final Set<String> INTERCEPTORS = Set.of(
            "org.springframework.aop.interceptor.ExposeInvocationInterceptor",
            "org.springframework.dao.support.PersistenceExceptionTranslationInterceptor",
            "org.springframework.data.jpa.repository.support.CrudMethodMetadataPostProcessor$CrudMethodMetadataPopulatingMethodInterceptor",
            "org.springframework.data.projection.DefaultMethodInvokingMethodInterceptor",
            "org.springframework.data.repository.core.support.QueryExecutorMethodInterceptor",
            "org.springframework.data.repository.core.support.RepositoryFactorySupport$ImplementationMethodExecutionInterceptor",
            "org.springframework.transaction.interceptor.TransactionInterceptor");

    static void verifyFactory(Object factory, String name, Class<?> contract) throws Exception {
        Object source = required(factory, "getSingleton", String.class).invoke(factory, name);
        if (source == null || !source.getClass().getName().equals("org.springframework.data.jpa.repository.support.JpaRepositoryFactoryBean"))
            throw new IllegalArgumentException("Unsupported repository factory: " + name);
        // A parent may supply additional auto-proxy advisors not in this factory's local type enumeration.
        if (required(factory, "getParentBeanFactory").invoke(factory) != null)
            throw new IllegalArgumentException("Repository parent advice cannot be established: " + name);
        for (Object processor : (List<?>) required(factory, "getBeanPostProcessors").invoke(factory))
            if (!PROCESSORS.contains(processor.getClass().getName()))
                throw new IllegalArgumentException("Unsupported repository postprocessor: " + processor.getClass().getName());
        ClassLoader loader = contract.getClassLoader();
        Class<?> advisor = Class.forName("org.springframework.aop.Advisor", false, loader);
        String[] advisors = (String[]) required(factory,"getBeanNamesForType",Class.class,boolean.class,boolean.class)
                .invoke(factory,advisor,true,false);
        for (String registered : advisors) {
            Object bean = required(factory,"getSingleton",String.class).invoke(factory,registered);
            if (!registered.equals("org.springframework.transaction.config.internalTransactionAdvisor")
                    || bean == null || !bean.getClass().getName().equals(
                       "org.springframework.transaction.interceptor.BeanFactoryTransactionAttributeSourceAdvisor"))
                throw new IllegalArgumentException("Additional repository advisor: " + registered);
        }
        Class<?> aspect;
        try { aspect = Class.forName("org.aspectj.lang.annotation.Aspect",false,loader); }
        catch (ClassNotFoundException absent) { return; }
        var find = required(factory,"findAnnotationOnBean",String.class,Class.class,boolean.class);
        for (String bean : (String[])required(factory,"getBeanDefinitionNames").invoke(factory))
            if (find.invoke(factory,bean,aspect,false) != null)
                throw new IllegalArgumentException("Application aspect can affect a repository method: " + bean);
    }

    static List<String> chain(Object repository, ClassLoader loader) throws Exception {
        Class<?> advised = Class.forName("org.springframework.aop.framework.Advised",false,loader);
        if (!advised.isInstance(repository) || !java.lang.reflect.Proxy.isProxyClass(repository.getClass()))
            throw new IllegalArgumentException("Repository is not an inspectable JDK proxy");
        List<String> result = new ArrayList<>();
        for (Object advisor : (Object[])advised.getMethod("getAdvisors").invoke(repository)) {
            String kind = advisor.getClass().getName();
            Object advice = required(advisor,"getAdvice").invoke(advisor);
            String interceptor = advice.getClass().getName();
            if (!INTERCEPTORS.contains(interceptor) || !(kind.equals("org.springframework.aop.support.DefaultPointcutAdvisor")
                    || kind.equals("org.springframework.aop.interceptor.ExposeInvocationInterceptor$1")
                    || kind.equals("org.springframework.dao.annotation.PersistenceExceptionTranslationAdvisor")))
                throw new IllegalArgumentException("Unsupported repository advice: " + kind + " / " + interceptor);
            result.add(kind + "/" + interceptor);
        }
        return List.copyOf(result);
    }
}
