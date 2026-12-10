/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.plugin.ui

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory
import com.onurkat.reclazz.plugin.notifications.ReloadNotifications
import com.onurkat.reclazz.plugin.settings.ReclazzSettings

class ReloadToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        com.onurkat.reclazz.plugin.setup.SetupWizard.addTab(project, toolWindow)
        val logPanel = ReloadLogPanel(project)
        val content = ContentFactory.getInstance().createContent(logPanel.component, "Reload Log", false)
        Disposer.register(content, logPanel)
        toolWindow.contentManager.addContent(content)
        // Already set up: open on the log; the Setup tab stays first for anyone still setting up.
        if (ReclazzSettings.getInstance(project).state.enabled && !com.onurkat.reclazz.plugin.setup.SetupWizard.isOpen(project))
            toolWindow.contentManager.setSelectedContent(content)

        // Add export log action to the tool window title bar
        toolWindow.setTitleActions(listOf(
            com.intellij.openapi.actionSystem.ActionManager.getInstance().getAction("Reclazz.PauseReload"),
            object : AnAction("Export Log") {
                override fun actionPerformed(e: AnActionEvent) {
                    val descriptor = logExportDescriptor()
                    val dialog = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
                    val result = dialog.save("reclazz-reload-log.txt") ?: return
                    try {
                        result.file.writeText(logPanel.exportLog())
                        ReloadNotifications.info(project, "Reclazz", "Log exported to ${result.file.name}")
                    } catch (ex: Exception) {
                        ReloadNotifications.error(project, "Reclazz", "Failed to export log: ${ex.message}")
                    }
                }
            }
        ))
    }

    override fun shouldBeAvailable(project: Project): Boolean {
        return ReclazzSettings.getInstance(project).state.enabled || com.onurkat.reclazz.plugin.setup.SetupWizard.isOpen(project)
    }
}

/** 251 introduced the single-extension overload. 233 and 241 only have the varargs form. */
internal fun logExportDescriptor(type: Class<out FileSaverDescriptor> = FileSaverDescriptor::class.java): FileSaverDescriptor {
    val string = String::class.java
    val title = "Export Reclazz Log"
    val description = "Save reload log to file"
    val single = try {
        type.getConstructor(string, string, string)
    } catch (_: NoSuchMethodException) {
        return type.getConstructor(string, string, Array<String>::class.java)
            .newInstance(title, description, arrayOf("txt"))
    }
    return single.newInstance(title, description, "txt")
}
