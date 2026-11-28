/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.platform.ApplicationContextHolder;
import com.onurkat.reclazz.ui.RestartLedger;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.FactoryBean;
import static org.junit.jupiter.api.Assertions.*;

class XmlSingletonFactoryEditTest {
    @TempDir Path temp;

    public static class Product {
        String value;
        int closes;
        public void setValue(String value) { this.value=value; }
        public void close() { closes++; }
    }
    public static class Recipe implements FactoryBean<Product> {
        String value;
        Product borrowed;
        Product made;
        public void setValue(String value) { this.value=value; }
        public void setBorrowed(Product borrowed) { this.borrowed=borrowed; }
        public Class<?> getObjectType() { return Product.class; }
        public Product getObject() {
            if ("fail".equals(value)) throw new IllegalArgumentException("candidate refused");
            if (borrowed!=null) return borrowed;
            made=new Product();
            made.value=value;
            return made;
        }
    }
    public static class Owned extends Recipe implements DisposableBean {
        public void destroy() { if (made!=null) made.close(); }
    }
    public static class SecondRecipe extends Recipe {}
    public static class NonSingleton extends Recipe {
        public boolean isSingleton() { return false; }
    }
    public static class Holder {
        Product product;
        public void setProduct(Product product) { this.product=product; }
    }
    public static class SharedFactory extends Recipe {
        static final Product shared = new Product();
        @Override public Product getObject() { return shared; }
    }
    public static class FactoryHolder {
        Recipe factory;
        public void setFactory(Recipe factory) { this.factory=factory; }
    }
    public static class Cold extends Recipe {
        static int started;
        public Cold() { started++; }
    }
    @AfterEach void clear() { ApplicationContextHolder.clear(); RestartLedger.clear(); }
    private static String ref(String name,String to) {
        return "<bean id='"+name+"' class='"+Holder.class.getName()+"'><property name='product' ref='"+to+"'/></bean>";
    }
    private static String beans(Class<?> type,String value) {
        return "<bean id='factory' class='"+type.getName()+"'><property name='value' value='"+value+"'/></bean>"
                +ref("consumer","factory")+"<bean id='cold' class='"+Cold.class.getName()+"' lazy-init='true'/>";
    }
    @Test void propertyAndFactoryClassChangesRepairRetainedAndCurrentConsumersLikeColdStart() throws Exception {
        Cold.started=0;
        try (var s=new XmlDefinitionTestScope(temp.resolve("recipe.xml"),beans(Recipe.class,"first"))) {
            assertFalse(s.context.getBeanFactory().containsSingleton("cold"));
            int baselineColdConstructions=Cold.started;
            Holder retained=s.context.getBean("consumer",Holder.class);
            Product first=retained.product;
            s.reload(beans(Recipe.class,"second"));
            assertFalse(s.warned(),s.events.toString());
            assertNotSame(first,retained.product);
            assertSame(s.context.getBean("factory"),retained.product);
            assertEquals("second",retained.product.value);
            assertEquals(0,first.closes);
            Holder middle=s.context.getBean("consumer",Holder.class);
            s.reload(beans(SecondRecipe.class,"third"));
            assertFalse(s.warned(),s.events.toString());
            assertInstanceOf(SecondRecipe.class,s.context.getBean("&factory"));
            assertSame(s.context.getBean("factory"),retained.product);
            assertSame(retained.product,middle.product);
            assertSame(retained.product,s.context.getBean("consumer",Holder.class).product);
            assertEquals(baselineColdConstructions,Cold.started);
            assertFalse(s.context.getBeanFactory().containsSingleton("cold"));
            try (var cold=new XmlDefinitionTestScope(temp.resolve("cold.xml"),beans(SecondRecipe.class,"third"))) {
                assertEquals(cold.context.getBean("consumer",Holder.class).product.value,retained.product.value);
            }

        }
    }
    @Test void nativeFactoryDestructionRunsOnceAndNeverClosesBorrowedProducts() throws Exception {
        try(var s=new XmlDefinitionTestScope(temp.resolve("owned.xml"),beans(Owned.class,"one"))) {
            Product old=s.context.getBean("factory",Product.class);
            s.reload(beans(Owned.class,"two"));
            assertFalse(s.warned(),s.events.toString());
            assertEquals(1,old.closes);
            assertEquals(0,s.context.getBean("consumer",Holder.class).product.closes);
        }
    }
    @Test void sharedProductPreservesDirectAndFactoryReferences() throws Exception {
        String shared="<bean id='a' class='"+Product.class.getName()+"'/>";
        String recipe="<bean id='factory' class='"+Recipe.class.getName()+"'><property name='borrowed' ref='a'/><property name='value' value='one'/></bean>";
        String xml=shared+recipe+ref("direct","a")+ref("consumer","factory");
        try(var s=new XmlDefinitionTestScope(temp.resolve("shared.xml"),xml)) {
            Object factory=s.context.getBean("&factory");
            Product a=s.context.getBean("a",Product.class);
            s.reload(xml.replace("value='one'","value='two'"));
            assertTrue(s.warned(),s.events.toString());
            assertSame(factory,s.context.getBean("&factory"));
            assertSame(a,s.context.getBean("direct",Holder.class).product);
            assertSame(a,s.context.getBean("consumer",Holder.class).product);
            assertEquals(0,a.closes);
        }
    }
    @Test void siblingFactoryCachedProductAlsoOwnsTheIdentity() throws Exception {
        String xml=beans(SharedFactory.class,"one")
                +"<bean id='sibling' class='"+SharedFactory.class.getName()+"'/>";
        try (var s=new XmlDefinitionTestScope(temp.resolve("sibling.xml"),xml)) {
            Object old=s.context.getBean("&factory");
            assertSame(s.context.getBean("sibling"),s.context.getBean("factory"));
            s.reload(xml.replace("value='one'","value='two'"));
            assertTrue(s.events.stream().anyMatch(e->e.contains("another singleton owner")),s.events.toString());
            assertSame(old,s.context.getBean("&factory"));
            assertSame(s.context.getBean("sibling"),s.context.getBean("consumer",Holder.class).product);
        }
    }
    @Test void dereferenceAndUnattributedDirectHoldersRequireRestartBeforeMutation() throws Exception {
        String xml=beans(Recipe.class,"one")
                +"<bean id='rawHolder' class='"+FactoryHolder.class.getName()+"'><property name='factory' ref='&amp;factory'/></bean>";
        try (var s=new XmlDefinitionTestScope(temp.resolve("raw.xml"),xml)) {
            Object old=s.context.getBean("&factory");
            s.reload(xml.replace("value='one'","value='two'"));
            assertTrue(s.warned(),s.events.toString());
            assertSame(old,s.context.getBean("rawHolder",FactoryHolder.class).factory);
            assertSame(old,s.context.getBean("&factory"));
        }
        try (var s=new XmlDefinitionTestScope(temp.resolve("external.xml"),beans(Recipe.class,"one"))) {
            Holder unproven=new Holder();
            unproven.product=s.context.getBean("factory",Product.class);
            s.context.getBeanFactory().registerSingleton("manualHolder",unproven);
            Object old=s.context.getBean("&factory");
            s.reload(beans(Recipe.class,"two"));
            assertTrue(s.warned(),s.events.toString());
            assertSame(old,s.context.getBean("&factory"));
            assertSame(unproven.product,s.context.getBean("factory"));
        }
    }
    @Test void nonSingletonProductIsHeldAndFailedSingletonCandidateReportsRestoration() throws Exception {
        try(var s=new XmlDefinitionTestScope(temp.resolve("multi.xml"),beans(NonSingleton.class,"one"))) {
            Object factory=s.context.getBean("&factory");
            s.reload(beans(NonSingleton.class,"two"));
            assertTrue(s.warned(),s.events.toString());
            assertSame(factory,s.context.getBean("&factory"));
        }
        try(var s=new XmlDefinitionTestScope(temp.resolve("fail.xml"),beans(Recipe.class,"one"))) {
            Holder old=s.context.getBean("consumer",Holder.class);
            s.reload(beans(Recipe.class,"fail"));
            assertTrue(s.events.stream().anyMatch(e->e.contains("restored")),s.events.toString());
            assertEquals("one",old.product.value);
            assertSame(s.context.getBean("factory"),old.product);
            s.reload(beans(Recipe.class,"retry"));
            assertFalse(s.warned(),s.events.toString());
            assertEquals("retry",old.product.value);
        }
    }
}
