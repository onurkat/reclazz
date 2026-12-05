/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import com.onurkat.reclazz.platform.SpringXmlResources;
import java.nio.file.Path;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A save that adds {@code <import resource="..."/>} to a loaded file brings in the imported
 * file's beans; the imported file then belongs to the context, so its own later saves apply.
 */
class XmlNewImportTest {
    @TempDir Path tmp;
    final XmlAliasDiagnosticsTest save = new XmlAliasDiagnosticsTest();
    @BeforeEach void setup() { save.tmp = tmp; save.reset(); }
    @AfterEach void cleanup() { save.close(); }

    public static class Value {
        private String text;
        public String getText() { return text; }
        public void setText(String text) { this.text = text; }
    }

    static String bean(String name, String text) {
        return "<bean id='" + name + "' class='" + Value.class.getName() + "'><property name='text' value='" + text + "'/></bean>";
    }

    @Test void anImportedFileAddedBySaveIsLiveAndItsLaterSavesApply() throws Exception {
        Path main = save.write("main-spring.xml", bean("existing", "a"));
        Path imported = save.write("extra-spring.xml", bean("importedValue", "v1"));
        var warm = save.context(main);
        assertFalse(SpringXmlResources.isLoaded(imported));

        save.write("main-spring.xml", bean("existing", "a") + "<import resource='extra-spring.xml'/>");
        save.reload(main, warm);
        assertEquals("v1", warm.getBean("importedValue", Value.class).getText(), save.events.toString());
        assertTrue(SpringXmlResources.isLoaded(imported), "the imported file now belongs to the context");

        save.write("extra-spring.xml", bean("importedValue", "v2"));
        save.reload(imported, warm);
        assertEquals("v2", warm.getBean("importedValue", Value.class).getText(), save.events.toString());
        assertTrue(save.events.stream().noneMatch(e -> e.contains("Restart required")), save.events.toString());
    }

    @Test void anImportWhoseSaveNeedsARestartIsNotAdopted() throws Exception {
        Path main = save.write("main-spring.xml", bean("existing", "a"));
        Path imported = save.write("extra-spring.xml", "<bean id='proto' class='" + Value.class.getName() + "' scope='prototype'/>");
        var warm = save.context(main);
        save.write("main-spring.xml", bean("existing", "a") + "<import resource='extra-spring.xml'/>");
        save.reload(main, warm);
        assertTrue(save.events.stream().anyMatch(e -> e.contains("Restart required")), save.events.toString());
        assertFalse(SpringXmlResources.isLoaded(imported), "a partly applied import is not adopted");
    }

    @Test void aCompleteSaveClearsTheFilesEarlierRestartNotes() throws Exception {
        Path main = save.write("main-spring.xml", bean("existing", "a"));
        var warm = save.context(main);
        save.write("main-spring.xml", bean("existing", "a").replace("<bean id='existing'", "<bean id='existing' scope='prototype'"));
        save.reload(main, warm);
        assertTrue(com.onurkat.reclazz.ui.RestartLedger.digest().stream().anyMatch(v -> v.contains("existing")),
                com.onurkat.reclazz.ui.RestartLedger.digest().toString());
        save.write("main-spring.xml", bean("existing", "b"));
        save.reloadKeepingLedger(main, warm);
        assertEquals("b", warm.getBean("existing", Value.class).getText());
        assertTrue(com.onurkat.reclazz.ui.RestartLedger.digest().stream().noneMatch(v -> v.contains("main-spring.xml")),
                com.onurkat.reclazz.ui.RestartLedger.digest().toString());
    }

    @Test void anImportedFileWithAliasesIsNotAdopted() throws Exception {
        Path main = save.write("main-spring.xml", bean("existing", "a"));
        Path imported = save.write("extra-spring.xml", bean("importedValue", "v1") + "<alias name='importedValue' alias='shortName'/>");
        var warm = save.context(main);
        save.write("main-spring.xml", bean("existing", "a") + "<import resource='extra-spring.xml'/>");
        save.reload(main, warm);
        assertFalse(SpringXmlResources.isLoaded(imported), "its aliases were not applied, so the file does not match the context");
    }
    @Test void aSaveOfAFileWithAComponentScanParsesOnlyXmlFiles() throws Exception {
        String scan = "<context:component-scan xmlns:context='http://www.springframework.org/schema/context' "
                + "base-package='com.onurkat.reclazz.spring.xml.scanprobe'/>";
        Path main = save.write("main-spring.xml", scan + bean("existing", "a"));
        var warm = save.context(main);
        assertNotNull(warm.getBean(com.onurkat.reclazz.spring.xml.scanprobe.ScannedProbe.class));
        save.write("main-spring.xml", scan + bean("existing", "b"));
        save.reload(main, warm);
        assertEquals("b", warm.getBean("existing", Value.class).getText(), save.events.toString());
        assertTrue(save.events.stream().noneMatch(e -> e.contains("Failed to parse")), save.events.toString());
    }
    @Test void aFileNoContextLoadedIsNotAddedToSomeContext() throws Exception {
        Path main = save.write("main-spring.xml", bean("existing", "a"));
        var warm = save.context(main);
        Path stray = save.write("stray-spring.xml", bean("strayValue", "s"));
        var platform = (com.onurkat.reclazz.platform.PlatformContext) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{com.onurkat.reclazz.platform.PlatformContext.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getApplicationContext" -> warm;
                    case "getPlatformId" -> com.onurkat.reclazz.platform.PlatformContext.Platform.GENERIC;
                    default -> null;
                });
        com.onurkat.reclazz.ui.RestartLedger.clear();
        new SpringXmlReloader(platform).reload(stray);
        assertFalse(warm.containsBeanDefinition("strayValue"), "a restart would not load it into this context either");
        assertTrue(com.onurkat.reclazz.ui.RestartLedger.digest().stream().anyMatch(v -> v.contains("stray-spring.xml") && v.contains("imports it")),
                com.onurkat.reclazz.ui.RestartLedger.digest().toString());

        // Imported from the loaded file, it applies, and the note is gone.
        save.write("main-spring.xml", bean("existing", "a") + "<import resource='stray-spring.xml'/>");
        save.reloadKeepingLedger(main, warm);
        assertEquals("s", warm.getBean("strayValue", Value.class).getText(), save.events.toString());
        assertTrue(com.onurkat.reclazz.ui.RestartLedger.digest().stream().noneMatch(v -> v.contains("stray-spring.xml")),
                "the note goes once the file is imported: " + com.onurkat.reclazz.ui.RestartLedger.digest());
        save.write("stray-spring.xml", bean("strayValue", "t"));
        save.reloadKeepingLedger(stray, warm);
        assertEquals("t", warm.getBean("strayValue", Value.class).getText(), save.events.toString());
        assertTrue(com.onurkat.reclazz.ui.RestartLedger.digest().stream().noneMatch(v -> v.contains("stray-spring.xml")),
                com.onurkat.reclazz.ui.RestartLedger.digest().toString());
    }
}
