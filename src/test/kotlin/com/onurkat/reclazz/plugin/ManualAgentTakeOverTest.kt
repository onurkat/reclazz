/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.plugin

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.onurkat.reclazz.plugin.hybris.HybrisAgentInstaller
import com.onurkat.reclazz.plugin.hybris.HybrisPropertyFiles
import com.onurkat.reclazz.plugin.settings.ReclazzConfigurable
import com.onurkat.reclazz.plugin.settings.ReclazzSettings
import com.onurkat.reclazz.plugin.support.SyntheticProject
import java.awt.Component
import java.awt.Container
import java.io.File
import java.nio.file.Files
import javax.swing.JButton
import javax.swing.JLabel
import kotlin.test.assertEquals as expectEquals
import kotlin.test.assertFalse as expectFalse
import kotlin.test.assertTrue as expectTrue

/**
 * A Java agent written into the properties by hand: Settings names it instead of calling it missing, and Let Reclazz
 * Manage It moves it into the managed block, keeping the other options on the line.
 */
class ManualAgentTakeOverTest : BasePlatformTestCase() {
    private val manualLine = "tomcat.javaoptions=-Xmx2g -javaagent:/Users/dev/.reclazz/agent/reclazz-agent.jar=autoCompile=true\n"

    fun testSettingsNamesTheManualLineAndTheButtonMovesItAfterConfirmation() {
        SyntheticProject(project, sap = true).use { layout ->
            ReclazzSettings.getInstance(project).loadState(ReclazzSettings.State(supportLineDismissed = true))
            val local = layout.home.resolve("config/local.properties")
            Files.writeString(local, manualLine)
            expectEquals("$local:1", HybrisAgentInstaller.manualAgentLocation(layout.project))

            var asked: String? = null
            var confirm = false
            val configurable = ReclazzConfigurable(layout.project) { error("Install Java Agent must not run") }
            configurable.startSetupCheck = { _, _ -> }
            configurable.confirmTakeOver = { asked = it; confirm }
            configurable.takeOverAgent = { project ->
                HybrisAgentInstaller.takeOver(project) { HybrisAgentInstaller.install(project) { File("/synthetic/reclazz-agent.jar") } }
            }
            try {
                val controls = descendants(configurable.createComponent())
                expectTrue(controls.filterIsInstance<JLabel>().any { it.text == "Java agent added by hand in local.properties" },
                    controls.filterIsInstance<JLabel>().joinToString { it.text.orEmpty() })
                expectFalse(controls.filterIsInstance<JLabel>().any { it.text.orEmpty().contains("missing from server") })
                val button = controls.filterIsInstance<JButton>().single { it.text == "Let Reclazz Manage It" }

                button.doClick()
                expectEquals("$local:1", asked)
                expectEquals(manualLine, Files.readString(local), "cancel changes nothing")

                confirm = true
                button.doClick()
                expectTrue(HybrisAgentInstaller.isInstalled(layout.project))
                expectEquals(null, HybrisAgentInstaller.manualAgentLocation(layout.project))
                val platform = layout.home.resolve("bin/platform")
                val config = layout.home.resolve("config")
                val effective = HybrisPropertyFiles.effectiveValue(platform, config, "tomcat.javaoptions", excludeManagedBlock = false)
                // The installer writes forward slashes (a backslash is an escape in a properties file).
                val jarPath = com.onurkat.reclazz.serversetup.AgentSetup.propertiesPath(File("/synthetic/reclazz-agent.jar").toPath())
                expectTrue(effective.startsWith("-Xmx2g -javaagent:$jarPath"), effective)
                expectEquals(manualLine, Files.readString(local.resolveSibling("local.properties.reclazz-bak")))
            } finally { configurable.disposeUIResources() }
        }
    }

    fun testAFailedInstallPutsTheManualLineBack() {
        SyntheticProject(project, sap = true).use { layout ->
            val local = layout.home.resolve("config/local.properties")
            Files.writeString(local, manualLine)
            val result = HybrisAgentInstaller.takeOver(layout.project) { HybrisAgentInstaller.Result.Error("Synthetic failure.") }
            expectTrue(result is HybrisAgentInstaller.Result.Error, result.toString())
            expectTrue((result as HybrisAgentInstaller.Result.Error).message.endsWith("The line written by hand was put back."))
            expectEquals(manualLine, Files.readString(local))
        }
    }

    fun testInstallJavaAgentStillRefusesAManualLineAndNamesTheWayOut() {
        SyntheticProject(project, sap = true).use { layout ->
            Files.writeString(layout.home.resolve("config/local.properties"), manualLine)
            val result = HybrisAgentInstaller.install(layout.project) { File("/synthetic/reclazz-agent.jar") }
            expectTrue(result is HybrisAgentInstaller.Result.Error, result.toString())
            expectTrue((result as HybrisAgentInstaller.Result.Error).message.contains("Let Reclazz Manage It"), result.message)
        }
    }

    fun testAManualLineBesideTheManagedBlockOffersTheTakeOverInsteadOfReinstall() {
        SyntheticProject(project, sap = true).use { layout ->
            ReclazzSettings.getInstance(project).loadState(ReclazzSettings.State(supportLineDismissed = true))
            val installed = HybrisAgentInstaller.install(layout.project) { File("/synthetic/reclazz-agent.jar") }
            expectTrue(installed is HybrisAgentInstaller.Result.Success, installed.toString())
            val local = layout.home.resolve("config/local.properties")
            Files.writeString(local, manualLine + Files.readString(local))
            val configurable = ReclazzConfigurable(layout.project) { error("Reinstall must not be offered") }
            configurable.startSetupCheck = { _, _ -> }
            configurable.confirmTakeOver = { true }
            configurable.takeOverAgent = { project ->
                HybrisAgentInstaller.takeOver(project) { HybrisAgentInstaller.install(project) { File("/synthetic/reclazz-agent.jar") } }
            }
            try {
                val controls = descendants(configurable.createComponent())
                expectTrue(controls.filterIsInstance<JLabel>().any { it.text == "Java agent installed, and added by hand again in local.properties" })
                expectFalse(controls.filterIsInstance<JButton>().any { it.text == "Reinstall" })
                controls.filterIsInstance<JButton>().single { it.text == "Let Reclazz Manage It" }.doClick()
                expectEquals(null, HybrisAgentInstaller.manualAgentLocation(layout.project))
                expectTrue(HybrisAgentInstaller.isInstalled(layout.project))
            } finally { configurable.disposeUIResources() }
        }
    }

    private fun descendants(component: Component): List<Component> = listOf(component) +
        (component as? Container)?.components.orEmpty().flatMap { descendants(it) }
}
