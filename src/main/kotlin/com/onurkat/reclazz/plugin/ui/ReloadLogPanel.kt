/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.plugin.ui

import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.ui.ColorUtil
import java.awt.Color
import java.awt.Font
import com.intellij.openapi.util.Disposer
import com.onurkat.reclazz.plugin.reload.AgentEvent
import com.onurkat.reclazz.plugin.reload.ReloadManager
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import javax.swing.JComponent

class ReloadLogPanel(private val project: Project) : Disposable {

    private val consoleView: ConsoleView = TextConsoleBuilderFactory.getInstance()
        .createBuilder(project)
        .console

    private val reloadHistory = ArrayDeque<ReloadEntry>(500)
    private val maxHistorySize = 500

    val component: JComponent
        get() = consoleView.component

    private val eventListener: (AgentEvent) -> Unit = { event ->
        ApplicationManager.getApplication().invokeLater {
            appendEvent(event)
        }
    }

    init {
        val manager = ReloadManager.getInstance(project)
        manager.addEventListener(eventListener)
        Disposer.register(this, consoleView)

        if (manager.isConnected) {
            consoleView.print("[Reclazz] Java agent connected (" + plural(manager.reloadCount, "reload") + ")\n", ConsoleViewContentType.SYSTEM_OUTPUT)
        } else {
            consoleView.print("[Reclazz] Waiting for the Java agent to connect...\n", ConsoleViewContentType.SYSTEM_OUTPUT)
        }
    }

    private fun appendEvent(event: AgentEvent) {
        // A pause status refresh only updates the status bar.
        if (event.level == "PAUSE_STATE") return
        val contentType = contentType(event)

        val prefix = when (event.level) {
            "CONNECTED" -> "[CONNECTED] "
            "DISCONNECTED" -> "[DISCONNECTED] "
            "ERROR" -> "[ERROR] "
            "WARN" -> "[WARN] "
            "OK" -> "[OK] "
            "RELOAD" -> "[SWAP] "
            "STRUCTURAL_RELOAD" -> "[STRC] "
            "COMPILE" -> "[COMP] "
            else -> "[${event.level}] "
        }

        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        consoleView.print("[$timestamp] $prefix${event.message}\n", contentType)
        offerWebappReload(event)

        // Retain every displayed event, including context and warnings needed to explain a reload.
        synchronized(reloadHistory) {
            if (reloadHistory.size >= maxHistorySize) {
                reloadHistory.pollFirst()
            }
            reloadHistory.addLast(ReloadEntry(timestamp, event.level, event.message))
        }
    }

    /**
     * A restart note that only one web application's startup reads ends with
     * the agent's suggestion. Under it, a link does that reload: about two
     * seconds instead of a server restart.
     */
    private fun offerWebappReload(event: AgentEvent) {
        if (event.level != "INFO") return
        val path = ReloadManager.WEBAPP_SUGGESTION.matchEntire(event.message)?.groupValues?.get(1) ?: return
        if (!ReloadManager.WEBAPP_PATH.matches(path)) return
        consoleView.print("           ", ConsoleViewContentType.NORMAL_OUTPUT)
        consoleView.printHyperlink("Reload only $path now (its sessions end)") {
            if (!ReloadManager.getInstance(project).reloadWebapp(path))
                ReloadManager.getInstance(project).postLocalMessage("WARN", "Not connected to the Java agent; $path was not reloaded.")
        }
        consoleView.print("\n", ConsoleViewContentType.NORMAL_OUTPUT)
    }

    internal fun contentType(event: AgentEvent): ConsoleViewContentType = when {
        event.level == "ERROR" || event.level == "DISCONNECTED" -> ConsoleViewContentType.ERROR_OUTPUT
        event.level == "INFO" && SOLR_FAILED.matches(event.message) -> ConsoleViewContentType.ERROR_OUTPUT
        event.level == "WARN" -> WARNING_OUTPUT
        event.level == "INFO" && SOLR_UNVERIFIED.matches(event.message) -> WARNING_OUTPUT
        event.level == "CONNECTED" -> ConsoleViewContentType.SYSTEM_OUTPUT
        else -> ConsoleViewContentType.NORMAL_OUTPUT
    }

    companion object {
        // Presentation only: the agent intentionally reports these independent indexing outcomes as INFO.
        private val SOLR_FAILED = Regex("""SAP Solr [^\r\n]+: FAILED \([^\r\n]+\).*""")
        private val SOLR_UNVERIFIED = Regex("""SAP Solr [^\r\n]+: FINISHED_UNVERIFIED(?: .*|;.*)?""")
        // LOG_WARNING_OUTPUT can inherit normal foreground in bundled schemes. Supply a visible
        // console warning and bold weight; choose by console background, independently of UI theme.
        private val WARNING_OUTPUT = object : ConsoleViewContentType("Reclazz warning", TextAttributes()) {
            override fun getAttributes(): TextAttributes {
                val scheme = EditorColorsManager.getInstance().globalScheme
                val background = scheme.getColor(ConsoleViewContentType.CONSOLE_BACKGROUND_KEY) ?: scheme.defaultBackground
                val foreground = if (ColorUtil.isDark(background)) Color(0xE5C07B) else Color(0x8A5700)
                return TextAttributes(foreground, null, null, null, Font.BOLD)
            }
        }
    }

    /**
     * Export the reload log as plain text.
     */
    fun exportLog(): String {
        val entries = synchronized(reloadHistory) { reloadHistory.toList() }
        val sb = StringBuilder()
        sb.appendLine("Reclazz - Log Export")
        sb.appendLine("Project: ${project.name}")
        sb.appendLine("Exported: ${LocalDateTime.now()}")
        sb.appendLine("Retained events: ${entries.size} (latest $maxHistorySize; oldest first)")
        sb.appendLine("---")
        for (entry in entries) {
            sb.appendLine("[${entry.timestamp}] [${entry.level}] ${entry.message}")
        }
        return sb.toString()
    }

    override fun dispose() {
        ReloadManager.getInstance(project).removeEventListener(eventListener)
    }

    data class ReloadEntry(val timestamp: String, val level: String, val message: String)
}
