/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.plugin

import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.impl.EditorHyperlinkSupport
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.onurkat.reclazz.plugin.reload.AgentEvent
import com.onurkat.reclazz.plugin.reload.ReloadManager
import com.onurkat.reclazz.plugin.settings.ReclazzSettings
import com.onurkat.reclazz.plugin.support.ScriptedStatusServer
import com.onurkat.reclazz.plugin.ui.ReloadLogPanel
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals as expectEquals
import kotlin.test.assertFalse as expectFalse
import kotlin.test.assertTrue as expectTrue

class WebappReloadLinkTest : BasePlatformTestCase() {

    private val hint = "com.example.web.StoreShape: reloading only the web application /examplestorefront applies this " +
        "in a few seconds without a restart (its sessions end). Ask for it with reclazz_webapp_reload /examplestorefront."

    fun testTheLinkUnderTheSuggestionReloadsThatApplicationAndSaysHowItWent() {
        val folder = Files.createTempDirectory("reclazz-webapp-")
        val portFile = folder.resolve("agent.port")
        val settings = ReclazzSettings.getInstance(project)
        val original = settings.state.copy()
        val manager = ReloadManager.getInstance(project)
        val received = CopyOnWriteArrayList<AgentEvent>()
        val listener: (AgentEvent) -> Unit = { received.add(it) }
        manager.addEventListener(listener)
        val panel = ReloadLogPanel(project)
        Disposer.register(testRootDisposable, panel)
        panel.component
        try {
            ScriptedStatusServer(portFile).use { server ->
                expectFalse(manager.reloadWebapp("/examplestorefront"), "Nothing to ask without an agent")
                settings.state.agentPort = server.port
                manager.connectToAgent()
                waitFor { manager.isConnected }
                expectFalse(manager.reloadWebapp("examplestorefront"), "Not a context path")
                expectFalse(manager.reloadWebapp("/a b"), "Not a context path")

                manager.postLocalMessage("INFO", hint)
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                val console = consoleOf(panel)
                console.flushDeferredText()
                val label = "Reload only /examplestorefront now (its sessions end)"
                val at = console.text.indexOf(label)
                expectTrue(at >= 0, "The link is shown under the suggestion:\n" + console.text)
                val link = EditorHyperlinkSupport.get(console.editor!!).getHyperlinkAt(at + 1)
                expectTrue(link != null, "The label is a link")
                link!!.navigate(project)

                waitFor { received.any { it.level == "OK" } }
                expectEquals(listOf("/examplestorefront"), server.webappRequests.toList())
                expectEquals("Reloaded only /examplestorefront in 1.9 s; its sessions ended. It applied 1 change that waited on a restart.",
                    received.last { it.level == "OK" }.message)
                expectTrue(received.none { it.message.startsWith("WEBAPP_RESULT") }, "Raw replies stay internal")
                expectTrue(received.any { it.message == "Reloading only the web application /examplestorefront..." })
            }
        } finally {
            manager.removeEventListener(listener)
            manager.disconnectFromAgent()
            settings.loadState(original)
            Files.deleteIfExists(portFile)
            Files.deleteIfExists(folder)
        }
    }

    fun testAnAnswerWithoutAPathIsStillShownForTheRequestedOne() {
        val folder = Files.createTempDirectory("reclazz-webapp-")
        val portFile = folder.resolve("agent.port")
        val settings = ReclazzSettings.getInstance(project)
        val original = settings.state.copy()
        val manager = ReloadManager.getInstance(project)
        val received = CopyOnWriteArrayList<AgentEvent>()
        val listener: (AgentEvent) -> Unit = { received.add(it) }
        manager.addEventListener(listener)
        try {
            ScriptedStatusServer(portFile).use { server ->
                server.webappReply = { token, _ -> "WEBAPP_RESULT $token {\"status\":\"unavailable\",\"path\":null,\"state\":null,\"millis\":0,\"cleared\":0,\"sessionsEnded\":false,\"detail\":\"Web application reload is unavailable in this JVM\"}" }
                settings.state.agentPort = server.port
                manager.connectToAgent()
                waitFor { manager.isConnected }
                expectTrue(manager.reloadWebapp("/examplestorefront"))
                waitFor { received.any { it.level == "WARN" } }
                expectEquals("Reload of /examplestorefront unavailable: Web application reload is unavailable in this JVM",
                    received.last { it.level == "WARN" }.message)
            }
        } finally {
            manager.removeEventListener(listener)
            manager.disconnectFromAgent()
            settings.loadState(original)
            Files.deleteIfExists(portFile)
            Files.deleteIfExists(folder)
        }
    }

    fun testOtherInfoLinesGetNoLink() {
        val panel = ReloadLogPanel(project)
        Disposer.register(testRootDisposable, panel)
        panel.component
        val manager = ReloadManager.getInstance(project)
        manager.postLocalMessage("INFO", "Everything else you changed is already live.")
        manager.postLocalMessage("WARN", hint)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        val console = consoleOf(panel)
        console.flushDeferredText()
        expectFalse(console.text.contains("Reload only"), console.text)
    }

    private fun consoleOf(panel: ReloadLogPanel): ConsoleViewImpl {
        val field = ReloadLogPanel::class.java.getDeclaredField("consoleView")
        field.isAccessible = true
        return field.get(panel) as ConsoleViewImpl
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for the agent's answer" }
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(20)
        }
    }
}
