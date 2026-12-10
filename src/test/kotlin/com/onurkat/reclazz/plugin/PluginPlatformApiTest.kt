/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.plugin

import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.onurkat.reclazz.plugin.notifications.ReloadNotifications
import com.onurkat.reclazz.plugin.ui.logExportDescriptor
import java.nio.file.Files

class PluginPlatformApiTest : BasePlatformTestCase() {
    class Legacy(title: String, description: String, vararg extensions: String) :
        FileSaverDescriptor(title, description, *extensions)

    class Modern : FileSaverDescriptor {
        constructor(title: String, description: String, extension: String) : super(title, description, extension)
        constructor(title: String, description: String, vararg extensions: String) : super(title, description, *extensions) {
            error("Used the legacy constructor when the single-extension overload was available")
        }
    }

    fun testExportDialogKeepsTxtFilterWithBothPublicSignatures() {
        for (descriptor in listOf(logExportDescriptor(Legacy::class.java), logExportDescriptor(Modern::class.java))) {
            assertEquals("Export Reclazz Log", descriptor.title)
            assertEquals("Save reload log to file", descriptor.description)
            assertEquals(listOf("txt"), descriptor.fileExtensions.toList())
        }
    }

    fun testShowInstalledFileOpensTheRequestedConfig() {
        val testRoot = Files.createDirectories(java.nio.file.Path.of("build", "test-configs").toAbsolutePath())
        val path = Files.createTempFile(testRoot, "reclazz-installed-", ".properties")
        val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
        val editors = FileEditorManager.getInstance(project)
        try {
            assertFalse(editors.isFileOpen(file))
            ReloadNotifications.showInstalledFile(project, path)
            assertTrue(editors.isFileOpen(file))
        } finally {
            editors.closeFile(file)
            Files.deleteIfExists(path)
        }
    }
}
