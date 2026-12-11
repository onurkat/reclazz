/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.watcher;

import com.onurkat.reclazz.config.AgentConfig;
import com.onurkat.reclazz.platform.ApplicationContextHolder;
import com.onurkat.reclazz.platform.SpringXmlResources;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.FileSystemResource;

import static org.junit.jupiter.api.Assertions.*;

class OwnedXmlBurstTest {
    @TempDir Path directory;

    private FileWatcher.PendingEvent edit(String file, String root) {
        return new FileWatcher.PendingEvent(1000, directory.resolve(file), ChangeEvent.Type.MODIFIED, "app", root);
    }

    @Test void onlyAMixedEditWithALiveXmlOwnerGetsTheJavaWindow() throws Exception {
        var config = AgentConfig.parse("autoCompile=true");
        var java = edit("Example.java", "src");
        var xml = edit("ordinary-beans-context.xml", "resources");
        var pair = List.of(java, xml);
        Files.writeString(xml.path(), "<beans xmlns='http://www.springframework.org/schema/beans'/>");
        try (var context = new GenericApplicationContext()) {
            var reader = new XmlBeanDefinitionReader(context);
            reader.setValidating(false);
            var file = new FileSystemResource(xml.path());
            reader.loadBeanDefinitions(file);
            SpringXmlResources.record(reader, file);
            context.refresh();
            ApplicationContextHolder.register(context);

            assertEquals(30, FileWatcher.quietWindow(config, pair));
            assertEquals(30, FileWatcher.quietWindow(config, List.of(xml, java)));
            assertEquals(500, FileWatcher.quietWindow(config, List.of(xml)));
            assertEquals(500, FileWatcher.quietWindow(config, List.of(java, edit("unowned-spring.xml", "resources"))));
            assertEquals(500, FileWatcher.quietWindow(config, List.of(xml, java, edit("import.impex", "resources"))));
            assertEquals(500, FileWatcher.quietWindow(config, List.of(xml, java, edit("module-items.xml", "resources"))));
            assertEquals(500, FileWatcher.quietWindow(config, List.of(xml, edit("Example.java", "resources"))));
            var deleted = new FileWatcher.PendingEvent(1000,xml.path(),ChangeEvent.Type.DELETED,"app","resources");
            assertEquals(500, FileWatcher.quietWindow(config, List.of(java, deleted)));
            assertEquals(700, FileWatcher.quietWindow(AgentConfig.parse("autoCompile=true,debounceMs=700"), pair));
            assertEquals(500, FileWatcher.quietWindow(AgentConfig.parse("autoCompile=false"), pair));
        } finally {
            ApplicationContextHolder.dropClosed();
        }
        assertEquals(500, FileWatcher.quietWindow(config, pair));
    }
}
