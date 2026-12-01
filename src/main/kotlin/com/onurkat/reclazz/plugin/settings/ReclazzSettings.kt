/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.plugin.settings

import com.intellij.openapi.components.*
import com.intellij.openapi.project.Project
import com.intellij.util.xmlb.XmlSerializerUtil

@Service(Service.Level.PROJECT)
@State(
    name = "ReclazzSettings",
    storages = [Storage("reclazz.xml")]
)
class ReclazzSettings : PersistentStateComponent<ReclazzSettings.State> {

    data class State(
        /**
         * Off until the user says yes. Reclazz puts a `-javaagent` into the
         * JVM that runs their code; defaulting that on meant a freshly
         * installed plugin silently modified every Java run configuration.
         * The welcome dialog asks once and flips this.
         */
        var enabled: Boolean = false,
        var injectIntoTests: Boolean = false,
        var autoCompile: Boolean = false,
        var autoImpex: Boolean = false,
        var autoSolrReindex: Boolean = false,
        /** Native F4-equivalent Backoffice config reset on save; the agent's default is on. */
        var backofficeConfigReset: Boolean = true,
        var autoUpdateRunningSystem: Boolean = false,
        var impexAllowRemove: Boolean = false,
        /**
         * The live options (see [LIVE_DEFAULTS]) the user chose in Settings, separated by semicolons. Only those, and
         * values saved away from their default by an earlier version, are sent to a running Java agent. An option the
         * user never touched keeps what the agent was started with, such as autoUpdateRunningSystem=true written into
         * local.properties: connecting IntelliJ used to switch it back to the default without a word.
         */
        var explicitLiveOptions: String = "",
        var reloadBoundary: String = "immediate",
        var structuralReload: Boolean = true,
        /**
         * Null until the user chooses. Unset means on for IDE launches of ordinary projects and off for SAP Commerce
         * projects, which stay opt-in until a live SAP Commerce boot with it on is recorded (owner decision 2026-11-22).
         * See [effectiveResetStatics].
         */
        var resetStatics: Boolean? = null,
        var excludeClasses: String = "",
        var watchExtensions: String = "",
        var excludePatterns: String = "",
        /** Older IDE versions always supplied 500. Retained to read their project files. */
        var debounceMs: Long? = null,
        var fixedDebounceMs: Long? = null,
        var startupDelaySeconds: Int = 30,
        var verbose: Boolean = false,
        var jpaRefresh: Boolean = false,
        var autoDetectJdk: Boolean = true,
        var portFilePath: String = "",
        var agentDir: String = "",
        var agentPort: Int = 0,
        /**
         * Whether the (single, non-modal) sponsorship line in Settings has
         * been dismissed. Reclazz never nags: this is the only place it is
         * mentioned in the UI, and dismissing it is permanent.
         */
        var supportLineDismissed: Boolean = false,
        /** Setup wizard: optional steps the user skipped (";"-separated step ids). */
        var setupSkips: String = "",
        var dismissedSetupGeneration: Long? = null,
        var completedSetupGeneration: Long? = null
    )

    private var state = State()

    override fun getState(): State = state

    override fun loadState(state: State) {
        val restored = state.copy(
            fixedDebounceMs = state.fixedDebounceMs ?: state.debounceMs?.takeUnless { it == 500L },
            debounceMs = null
        )
        XmlSerializerUtil.copyBean(restored, this.state)
    }

    companion object {
        fun getInstance(project: Project): ReclazzSettings =
            project.getService(ReclazzSettings::class.java)

        /** The agent's own default for each option the IDE can change on a running agent. */
        val LIVE_DEFAULTS = linkedMapOf("autoCompile" to false, "autoImpex" to false, "impexAllowRemove" to false,
            "autoUpdateRunningSystem" to false, "autoSolrReindex" to false, "backofficeConfigReset" to true)

        fun liveValues(state: State): Map<String, Boolean> = linkedMapOf("autoCompile" to state.autoCompile,
            "autoImpex" to state.autoImpex, "impexAllowRemove" to state.impexAllowRemove,
            "autoUpdateRunningSystem" to state.autoUpdateRunningSystem, "autoSolrReindex" to state.autoSolrReindex,
            "backofficeConfigReset" to state.backofficeConfigReset)

        /** What a connection sends: options the user chose, or saved away from the default; never an untouched default. */
        fun liveOptionsToSend(state: State): Map<String, Boolean> {
            val chosen = state.explicitLiveOptions.split(';').map(String::trim).filter(String::isNotEmpty).toSet()
            return liveValues(state).filter { (key, value) -> key in chosen || value != LIVE_DEFAULTS[key] }
        }

        /**
         * What Settings shows for each live option: the user's choice, or for an untouched option the value the
         * connected agent runs with ([effective]), so the box matches what actually happens.
         */
        fun shownLiveValues(state: State, effective: Map<String, Boolean>): Map<String, Boolean> {
            val sent = liveOptionsToSend(state).keys
            return liveValues(state) + effective.filterKeys { it in LIVE_DEFAULTS && it !in sent }
        }

        /**
         * Records the live options the form moved away from what it showed ([shown]) as the user's choices, on top of
         * earlier ones. An option left as shown keeps its saved value, so a connected agent's value is not copied in.
         */
        fun withLiveChoices(before: State, after: State, shown: Map<String, Boolean> = liveValues(before)): State {
            val chosen = before.explicitLiveOptions.split(';').map(String::trim).filter(String::isNotEmpty).toMutableSet()
            liveValues(after).forEach { (key, value) -> if (shown[key] != value) chosen += key }
            fun pick(key: String, mine: Boolean, saved: Boolean) = if (key in chosen) mine else saved
            return after.copy(
                autoCompile = pick("autoCompile", after.autoCompile, before.autoCompile),
                autoImpex = pick("autoImpex", after.autoImpex, before.autoImpex),
                impexAllowRemove = pick("impexAllowRemove", after.impexAllowRemove, before.impexAllowRemove),
                autoUpdateRunningSystem = pick("autoUpdateRunningSystem", after.autoUpdateRunningSystem, before.autoUpdateRunningSystem),
                autoSolrReindex = pick("autoSolrReindex", after.autoSolrReindex, before.autoSolrReindex),
                backofficeConfigReset = pick("backofficeConfigReset", after.backofficeConfigReset, before.backofficeConfigReset),
                explicitLiveOptions = LIVE_DEFAULTS.keys.filter { it in chosen }.joinToString(";"))
        }

        /** The value Reclazz uses: the user's choice, else on outside SAP Commerce projects. */
        fun effectiveResetStatics(state: State, sapCommerce: Boolean): Boolean = state.resetStatics ?: !sapCommerce
    }
}
