/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.plugin.reload

import com.onurkat.reclazz.plugin.settings.ReclazzSettings
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Connecting IntelliJ must not undo an option the Java agent was started with. A SAP Commerce server started with
 * autoUpdateRunningSystem=true in local.properties lost it the moment the IDE connected, because the project's
 * untouched default (false) was sent as a live change. Only options the user chose are sent now.
 */
class LiveOptionChoicesTest {
    @Test fun anUntouchedProjectSendsNothing() {
        assertEquals(emptyMap<String, Boolean>(), ReclazzSettings.liveOptionsToSend(ReclazzSettings.State()))
    }

    @Test fun aValueSavedAwayFromItsDefaultIsStillSent() {
        // Saved by an earlier version, where only a choice in Settings could move it off the default.
        val state = ReclazzSettings.State(autoImpex = true, backofficeConfigReset = false)
        assertEquals(mapOf("autoImpex" to true, "backofficeConfigReset" to false), ReclazzSettings.liveOptionsToSend(state))
    }

    @Test fun turningAnOptionOffInSettingsIsSentAsAChoice() {
        val before = ReclazzSettings.State(autoUpdateRunningSystem = true)
        val after = ReclazzSettings.withLiveChoices(before, before.copy(autoUpdateRunningSystem = false))
        assertEquals("autoUpdateRunningSystem", after.explicitLiveOptions)
        assertEquals(mapOf("autoUpdateRunningSystem" to false), ReclazzSettings.liveOptionsToSend(after))
    }

    @Test fun applyingUnrelatedSettingsRecordsNoLiveChoice() {
        val before = ReclazzSettings.State()
        val after = ReclazzSettings.withLiveChoices(before, before.copy(verbose = true))
        assertEquals("", after.explicitLiveOptions)
        assertTrue(ReclazzSettings.liveOptionsToSend(after).isEmpty())
    }

    @Test fun earlierChoicesAreKept() {
        val first = ReclazzSettings.withLiveChoices(ReclazzSettings.State(), ReclazzSettings.State(autoImpex = true))
        val second = ReclazzSettings.withLiveChoices(first, first.copy(autoImpex = false, autoSolrReindex = true))
        assertEquals("autoImpex;autoSolrReindex", second.explicitLiveOptions)
        assertEquals(mapOf("autoImpex" to false, "autoSolrReindex" to true), ReclazzSettings.liveOptionsToSend(second))
    }

    @Test fun settingsShowsTheAgentsValueForAnUntouchedOption() {
        val shown = ReclazzSettings.shownLiveValues(ReclazzSettings.State(), mapOf("autoUpdateRunningSystem" to true))
        assertEquals(true, shown["autoUpdateRunningSystem"])
        assertEquals(false, shown["autoImpex"])
    }

    @Test fun turningOffWhatTheAgentWasStartedWithTakesOneApply() {
        val before = ReclazzSettings.State()
        val shown = ReclazzSettings.shownLiveValues(before, mapOf("autoUpdateRunningSystem" to true))
        val after = ReclazzSettings.withLiveChoices(before, before.copy(autoUpdateRunningSystem = false), shown)
        assertEquals(mapOf("autoUpdateRunningSystem" to false), ReclazzSettings.liveOptionsToSend(after))
    }

    @Test fun leavingAnOptionAsShownDoesNotCopyTheAgentsValueIntoTheProject() {
        val before = ReclazzSettings.State()
        val shown = ReclazzSettings.shownLiveValues(before, mapOf("autoUpdateRunningSystem" to true))
        val after = ReclazzSettings.withLiveChoices(before, before.copy(autoUpdateRunningSystem = true, verbose = true), shown)
        assertFalse(after.autoUpdateRunningSystem)
        assertEquals("", after.explicitLiveOptions)
        assertTrue(after.verbose)
    }

    @Test fun anAgentStartedWithSchemaUpdateKeepsItWhenAnUntouchedProjectConnects() {
        val sent = mutableListOf<String>()
        val sync = LiveSettingsSync({ LiveSettingsSync.Desired(ReclazzSettings.liveOptionsToSend(ReclazzSettings.State()), "") },
            { _, command -> sent += command; true }, {}, { _, _ -> })
        sync.connected(1)
        val id = sent.last().split(' ')[2]
        val effective = LiveSettingsSync.KEYS.associateWith { it == "backofficeConfigReset" || it == "autoUpdateRunningSystem" }
        sync.receive(1, "CONFIG $id OK rev=3 " + effective.entries.joinToString(" ") { "${it.key}=${it.value}" } +
            " live=${LiveSettingsSync.KEYS.joinToString(",")} watchExtensions.sha256=${LiveSettingsSync.extensionHash("")} watchExtensions.count=1")
        assertTrue(sent.none { it.startsWith("CONFIG SET ") }, sent.toString())
    }
}
