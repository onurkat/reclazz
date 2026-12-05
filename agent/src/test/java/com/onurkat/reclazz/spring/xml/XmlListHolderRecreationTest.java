/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.ui.RestartLedger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A bean whose class changes while a created holder keeps it in a list. Only SAP Commerce's
 * converter keeps its instance (ListDirectiveSdkProbe covers it with the real classes); any
 * other holder is recreated or keeps the restart as before.
 */
class XmlListHolderRecreationTest {
    @TempDir Path tmp;
    final XmlAliasDiagnosticsTest save = new XmlAliasDiagnosticsTest();
    @BeforeEach void setup() { save.tmp = tmp; save.reset(); }
    @AfterEach void cleanup() { save.close(); }

    public interface Step { }
    public static class FirstStep implements Step { }
    public static class SecondStep implements Step { }
    public static class Converter {
        private List<Step> steps = new ArrayList<>();
        public List<Step> getSteps() { return steps; }
        public void setSteps(List<Step> steps) { this.steps = steps; }
    }
    /** Builds something from its list when it starts, so keeping it would differ from a restart. */
    public static class IndexingConverter extends Converter implements org.springframework.beans.factory.InitializingBean {
        int indexed;
        @Override public void afterPropertiesSet() { indexed = getSteps().size(); }
    }
    public static class DirectHolder extends Converter {
        private Step favourite;
        public void setFavourite(Step favourite) { this.favourite = favourite; }
    }

    static String xml(Class<?> step, Class<?> converter, String extra) {
        return "<bean id='step' class='" + step.getName() + "'/>"
                + "<bean id='converter' class='" + converter.getName() + "'><property name='steps'><list><ref bean='step'/></list></property>"
                + extra + "</bean>";
    }

    @Test void aHolderThatIsNotAnSapCommerceConverterIsRecreatedAsBefore() throws Exception {
        Path file = save.write("steps-spring.xml", xml(FirstStep.class, Converter.class, ""));
        var context = save.context(file);
        Converter converter = context.getBean("converter", Converter.class);
        save.write("steps-spring.xml", xml(SecondStep.class, Converter.class, ""));
        save.reload(file, context);
        Step step = context.getBean("step", Step.class);
        assertInstanceOf(SecondStep.class, step, save.events.toString());
        Converter current = context.getBean("converter", Converter.class);
        assertNotSame(converter, current, "only SAP Commerce's converter keeps its instance");
        assertEquals(List.of(step), current.getSteps());
        assertTrue(List.of(context.getBeanFactory().getDependentBeans("step")).contains("converter"));
    }

    @Test void aConverterThatReadsItsListWhenItStartsIsNotKept() throws Exception {
        Path file = save.write("steps-spring.xml", xml(FirstStep.class, IndexingConverter.class, ""));
        var context = save.context(file);
        Object converter = context.getBean("converter");
        save.write("steps-spring.xml", xml(SecondStep.class, IndexingConverter.class, ""));
        save.reload(file, context);
        assertSame(converter, context.getBean("converter"));
        assertInstanceOf(FirstStep.class, context.getBean("step"), "refused as before");
        assertTrue(RestartLedger.digest().stream().anyMatch(line -> line.contains("step")), RestartLedger.digest().toString());
    }

    @Test void aHolderThatAlsoHoldsTheStepInAFieldIsRecreatedAsBefore() throws Exception {
        Path file = save.write("steps-spring.xml", xml(FirstStep.class, DirectHolder.class, "<property name='favourite' ref='step'/>"));
        var context = save.context(file);
        Object holder = context.getBean("converter");
        save.write("steps-spring.xml", xml(SecondStep.class, DirectHolder.class, "<property name='favourite' ref='step'/>"));
        save.reload(file, context);
        assertInstanceOf(SecondStep.class, context.getBean("step"), save.events.toString());
        assertNotSame(holder, context.getBean("converter"), "a field reference is not a list element");
    }
}
