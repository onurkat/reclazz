/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.plugin

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.onurkat.reclazz.plugin.agent.McpLauncherStaging
import com.onurkat.reclazz.plugin.settings.*
import com.onurkat.reclazz.plugin.support.SyntheticProject
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals as eq
import kotlin.test.assertTrue as yes
import kotlin.test.assertFalse as no

class ConnectAiAssistantPanelTest : BasePlatformTestCase() {
    private fun fixture(editors:Boolean=true,copy:(String)->Unit={},action:(ConnectAiAssistantPanel,Path,Path)->Unit) {
        SyntheticProject(project,false).use { f ->
            val home=Files.createTempDirectory("mcp-ui-home-")
            val staged=McpLauncherStaging.Staged(home.resolve(".reclazz/mcp/1.0-build"),"1.0")
            lateinit var panel:ConnectAiAssistantPanel
            McpPanelTestUi.edt {
                panel=ConnectAiAssistantPanel(f.project,home,{staged},
                    { if(editors)JsonPsiMcpEditor(project) else null },{ if(editors)TomlPsiMcpEditor(project) else null },copy,{staged})
            }
            McpPanelTestUi.await(panel)
            try { action(panel,f.home,home) } finally { McpPanelTestUi.edt { panel.close() };home.toFile().deleteRecursively() }
        }
    }
    fun testRenderedLabelsUsePlainPunctuation()=fixture { panel,_,_ ->
        McpPanelTestUi.act(panel) { panel.previewButton.doClick() }
        val labels = mutableListOf<String>()
        fun collect(component: java.awt.Component) {
            if (component is javax.swing.JComponent) {
                (component.border as? javax.swing.border.TitledBorder)?.title?.let { labels.add(it) }
            }
            if (component is java.awt.Container) component.components.forEach(::collect)
        }
        McpPanelTestUi.edt {
            collect(panel)
            labels.add(panel.status.text)
            for (item in McpClient.values()) {
                val cell = panel.client.renderer.getListCellRendererComponent(javax.swing.JList<McpClient>(), item, 0, false, false)
                labels.add((cell as javax.swing.JLabel).text)
            }
        }
        yes(labels.any { it.startsWith("Existing config") })
        yes(labels.any { it.contains("preview only") })
        yes(labels.all { '\u2013' !in it && '\u2014' !in it }, labels.toString())
    }
    fun testPreviewDoesNotWriteAndConnectRequiresExplicitClick()=fixture { panel,dir,_ ->
        no(panel.connectButton.isEnabled)
        val config=dir.resolve(".mcp.json");no(Files.exists(config))
        McpPanelTestUi.act(panel) { panel.previewButton.doClick() };yes(panel.connectButton.isEnabled,panel.status.text);no(Files.exists(config))
        McpPanelTestUi.act(panel) { panel.connectButton.doClick() };yes(Files.exists(config));no(panel.connectButton.isEnabled)
        yes(panel.status.text.contains("Saved"),panel.status.text)
        val old=Files.readString(config)
        McpPanelTestUi.act(panel) { panel.previewButton.doClick() };McpPanelTestUi.act(panel) { panel.connectButton.doClick() }
        Files.list(dir).use { files -> yes(files.anyMatch { it.fileName.toString().startsWith(".mcp.json.reclazz-backup-") && Files.readString(it)==old }) }
    }
    fun testDisconnectPreviewsThenRemovesOnlyTheReclazzEntry()=fixture { panel,dir,_ ->
        val config=dir.resolve(".mcp.json")
        McpPanelTestUi.act(panel) { panel.disconnectButton.doClick() };no(Files.exists(config))
        yes(panel.status.text.contains("no Reclazz entry"),panel.status.text);eq("Disconnect",panel.disconnectButton.text)
        Files.writeString(config,"{\"mcpServers\":{\"other\":{\"command\":\"x\"}}}")
        McpPanelTestUi.act(panel) { panel.previewButton.doClick() };McpPanelTestUi.act(panel) { panel.connectButton.doClick() }
        val connected=Files.readString(config);yes(connected.contains("\"reclazz\""))
        McpPanelTestUi.act(panel) { panel.disconnectButton.doClick() }
        eq("Remove entry",panel.disconnectButton.text);eq(connected,Files.readString(config),"Preview must not write")
        McpPanelTestUi.act(panel) { panel.disconnectButton.doClick() }
        eq("Disconnect",panel.disconnectButton.text);yes(panel.status.text.contains("Removed Reclazz"),panel.status.text)
        eq("{\"mcpServers\":{\"other\":{\"command\":\"x\"}\n}}",Files.readString(config))
        Files.list(dir).use { files -> yes(files.anyMatch { it.fileName.toString().startsWith(".mcp.json.reclazz-backup-") && Files.readString(it)==connected }) }
        McpPanelTestUi.act(panel) { panel.previewButton.doClick() };McpPanelTestUi.act(panel) { panel.connectButton.doClick() }
        McpPanelTestUi.act(panel) { panel.disconnectButton.doClick() };eq("Remove entry",panel.disconnectButton.text);Files.writeString(config,"{}")
        McpPanelTestUi.act(panel) { panel.disconnectButton.doClick() }
        yes(panel.status.text.contains("changed since preview"),panel.status.text);eq("{}",Files.readString(config))
    }
    fun testLongPreviewDoesNotExpandDialogWidth()=fixture { panel,_,_ ->
        val width=panel.preferredSize.width
        repeat(2) { McpPanelTestUi.act(panel) { panel.previewButton.doClick() };McpPanelTestUi.act(panel) { panel.connectButton.doClick() } }
        eq(width,panel.preferredSize.width)
        fun areas(c:java.awt.Component):List<javax.swing.JTextArea> = (if(c is javax.swing.JTextArea)listOf(c) else emptyList())+
            (if(c is java.awt.Container)c.components.flatMap { areas(it) } else emptyList())
        yes(areas(panel).all { it.lineWrap })
    }
    fun testLongStatusDoesNotExpandDialogWidth()=fixture { panel,_,_ ->
        McpPanelTestUi.edt {
            val width=panel.preferredSize.width
            val minimumWidth=panel.minimumSize.width
            val message="Backup: /"+"a".repeat(400)
            panel.status.text=message
            yes(panel.status.preferredSize.width<=width,"Unbroken status must fit the dialog width")
            eq(minimumWidth,panel.minimumSize.width,"Status must not increase the dialog minimum width")
            eq(width,panel.preferredSize.width)
            eq(message,panel.status.text,"Full status must remain available")
            eq(message,panel.status.toolTipText)
            yes(panel.status.lineWrap);yes(panel.status.wrapStyleWord)
            no(panel.status.isEditable);no(panel.status.isFocusable);no(panel.status.isOpaque)
            eq("Status",panel.status.accessibleContext.accessibleName)
        }
    }
    fun testMissingOptionalEditorsRemainCopyOnly() {
        var clipboard=""
        fixture(false,{clipboard=it}) { panel,dir,_ ->
            McpPanelTestUi.act(panel) { panel.previewButton.doClick() };no(panel.connectButton.isEnabled);yes(panel.status.text.contains("JSON support is unavailable"),panel.status.text)
            McpPanelTestUi.act(panel) { panel.copyButton.doClick() };eq("",clipboard)
            McpPanelTestUi.act(panel) { panel.copyButton.doClick() };yes(clipboard.startsWith("claude mcp add --scope project"));no(Files.exists(dir.resolve(".mcp.json")))
            McpPanelTestUi.act(panel) { panel.client.selectedItem=McpClient.CODEX;panel.copyButton.doClick() }
            McpPanelTestUi.act(panel) { panel.copyButton.doClick() };yes(clipboard.startsWith("[mcp_servers.reclazz]"));no(clipboard.contains("codex mcp add"))
            McpPanelTestUi.act(panel) { panel.previewButton.doClick() };no(panel.connectButton.isEnabled);yes(panel.status.text.contains("TOML support is unavailable"),panel.status.text)
        }
    }
    fun testChangingScopeInvalidatesPreviewAndGlobalRequiresChoice()=fixture { panel,_,home ->
        McpPanelTestUi.act(panel) { panel.client.selectedItem=McpClient.CODEX }
        no(panel.global.isSelected);McpPanelTestUi.act(panel) { panel.previewButton.doClick() };yes(panel.connectButton.isEnabled,panel.status.text)
        McpPanelTestUi.act(panel) { panel.global.doClick() };no(panel.connectButton.isEnabled)
        McpPanelTestUi.act(panel) { panel.previewButton.doClick() };yes(panel.status.text.contains("Global (all projects)"),panel.status.text)
        no(Files.exists(home.resolve(".codex/config.toml")))
    }
}
