/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.plugin.hybris

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.onurkat.reclazz.plugin.agent.AgentJarLocator
import com.onurkat.reclazz.plugin.settings.ReclazzSettings
import com.onurkat.reclazz.serversetup.AgentSetup
import java.nio.file.Files
import java.nio.file.Path

/**
 * Puts the Reclazz agent into a SAP Commerce server's startup options.
 *
 * ## Why properties and not wrapper.conf
 *
 * Hybris servers start through the Tanuki wrapper, so the agent has to
 * reach `tomcat/conf/wrapper.conf`. Writing there directly is the obvious
 * move and it is wrong: that file is GENERATED. Its whole
 * `wrapper.java.additional.N` block comes from properties, and any ant
 * run that regenerates the config (`ant clean all`, `ant server`, ...)
 * rewrites it from the template. An agent line added by hand survives
 * until the developer's next clean build, then vanishes with no error and
 * no log line, hot-reload simply stops working and nothing says why.
 *
 * The platform documents the supported seam in its own
 * project.properties:
 *
 *     # Java runtime options for the hybris Server in normal operation
 *     # Note that these settings are appended to the tomcat.generaloptions
 *     tomcat.javaoptions=
 *     tomcat.debugjavaoptions=
 *
 * Both are folded into the generated wrapper configs, `javaoptions` into
 * wrapper.conf, `debugjavaoptions` into wrapper-debug.conf, which is what
 * `hybrisserver.sh debug` reads. Writing there means the agent is put
 * back by the very regeneration that used to remove it.
 *
 * ## Where it writes
 *
 * Into the last properties layer Hybris reads (see
 * [HybrisPropertyFiles]), as its own `95-local.properties` when an
 * optional config directory exists. Existing values are read from the
 * layers below and preserved: `tomcat.debugjavaoptions` normally carries
 * the JDWP flags, and dropping those would break debugging.
 */
object HybrisAgentInstaller {

    private val log = Logger.getInstance(HybrisAgentInstaller::class.java)

    init {
        AgentSetup.warnings = java.util.function.Consumer { log.warn(it) }
    }

    private const val JAVA_OPTIONS = AgentSetup.JAVA_OPTIONS
    private const val DEBUG_JAVA_OPTIONS = AgentSetup.DEBUG_JAVA_OPTIONS

    /** See [AgentSetup.UNSAFE_ACCESS_FLAG]: gated on the platform JDK's real version, never guessed. */
    internal const val UNSAFE_ACCESS_FLAG = AgentSetup.UNSAFE_ACCESS_FLAG

    /** How the plugin finishes a conflict message: both ways out are in Settings or the file. */
    private const val REMEDY = "Remove the manual Java agent option, or choose Let Reclazz Manage It under " +
        "Settings → Tools → Reclazz; no files were changed."

    sealed class Result {
        data class Success(val message: String) : Result()
        data class Error(val message: String) : Result()
    }

    private fun AgentSetup.Result.toResult(): Result = if (ok()) Result.Success(message()) else Result.Error(message())

    private fun configDir(project: Project): Path? =
        HybrisProjectDetector.findHybrisHome(project)?.resolve("config")
            ?.takeIf { Files.isDirectory(it) }

    private fun platformHome(project: Project): Path? =
        HybrisProjectDetector.findHybrisHome(project)
            ?.resolve("bin")?.resolve("platform")
            ?.takeIf { Files.isDirectory(it) }

    /** The properties file Reclazz writes into, when the project has one. */
    fun targetFile(project: Project): Path? =
        configDir(project)?.let { HybrisPropertyFiles.targetFile(it) }

    fun isInstalled(project: Project): Boolean =
        configDir(project)?.let { AgentSetup.isInstalled(it, HybrisPropertyFiles.optOverride) } ?: false

    /**
     * Where a Reclazz `-javaagent` written by hand (or by another tool) sits, as `file:line`, or null. Such a line
     * starts the Java agent without the managed block, so Settings says "added by hand" instead of "missing".
     */
    fun manualAgentLocation(project: Project): String? {
        val configDir = configDir(project) ?: return null
        val platformHome = platformHome(project) ?: return null
        // Settings calls this while drawing; an unreadable layer must not take the page down.
        return try {
            AgentSetup.manualAgentOptions(platformHome, configDir, null, HybrisPropertyFiles.optOverride).firstOrNull()?.location()
        } catch (e: Exception) {
            log.warn("Could not read the SAP Commerce properties: ${e.message}")
            null
        }
    }

    /** Why Let Reclazz Manage It would refuse the hand-written line, or null when it can move it. */
    fun takeOverBlocker(project: Project): String? {
        val configDir = configDir(project) ?: return null
        val platformHome = platformHome(project) ?: return null
        return try {
            val manual = AgentSetup.manualAgentOptions(platformHome, configDir, null, HybrisPropertyFiles.optOverride)
            AgentSetup.cannotTakeOver(platformHome, configDir, HybrisPropertyFiles.optOverride, manual)
                ?: AgentSetup.laterLayerOverride(configDir, HybrisPropertyFiles.optOverride)
        } catch (e: Exception) {
            e.message
        }
    }

    fun install(project: Project): Result = install(project) {
        val overrideDir = ReclazzSettings.getInstance(project).state.agentDir
        if (com.onurkat.reclazz.launchpath.AgentJarPath.requiresResolution(AgentJarLocator.stableAgentPath(), overrideDir))
            AgentJarLocator.serviceAgentPath(overrideDir).toFile()
        else AgentJarLocator.stableAgentJar()
    }

    /**
     * Move a Java agent written by hand into the managed block: remove the manual `-javaagent` token, keeping every
     * other option, then install. The files are backed up first, and a failed install puts the manual line back.
     */
    fun takeOver(project: Project): Result = takeOver(project) { install(project) }

    internal fun takeOver(project: Project, installStep: () -> Result): Result {
        val configDir = configDir(project) ?: return Result.Error("SAP Commerce config directory not found.")
        val platformHome = platformHome(project) ?: return Result.Error("bin/platform not found.")
        val manual = AgentSetup.manualAgentOptions(platformHome, configDir, null, HybrisPropertyFiles.optOverride)
        if (manual.isEmpty()) return installStep()
        AgentSetup.cannotTakeOver(platformHome, configDir, HybrisPropertyFiles.optOverride, manual)?.let { return Result.Error(it) }
        val originals = manual.map { it.file() }.distinct().associateWith { Files.readString(it) }
        val removed = AgentSetup.removeManualAgentOptions(platformHome, configDir, HybrisPropertyFiles.optOverride)
        if (!removed.ok()) return Result.Error(removed.message())
        return when (val installed = installStep()) {
            is Result.Success -> Result.Success("${removed.message()} ${installed.message}")
            is Result.Error -> {
                originals.forEach { (file, text) ->
                    try { writeAtomically(file, text) } catch (e: Exception) { log.warn("Could not restore $file: ${e.message}") }
                }
                Result.Error("${installed.message} The line written by hand was put back.")
            }
        }
    }

    /**
     * Exactly what [install] would write, without writing or staging anything: the target file and the two managed
     * property lines. Null when there is no SAP Commerce installation to write into.
     */
    fun preview(project: Project): String? {
        HybrisProjectDetector.findHybrisHome(project) ?: return null
        val configDir = configDir(project) ?: return null
        val platformHome = platformHome(project) ?: return null
        val settings = ReclazzSettings.getInstance(project).state
        val previewJar = try { AgentJarLocator.serviceAgentPath(settings.agentDir) }
        catch (e: java.io.IOException) { return e.message }
        var agentArg = agentArgument("${AgentSetup.propertiesPath(previewJar)}=" +
                AgentJarLocator.buildAgentArgs(project, settings, includeHybrisHome = false))
        val platformJdk = platformJdkFeature(platformHome)
        if (platformJdk != null && platformJdk >= 24) agentArg = "$agentArg $UNSAFE_ACCESS_FLAG"
        outsideAgentConflict(platformHome, configDir)?.let { return "Install would stop without changing anything: $it" }
        return AgentSetup.preview(platformHome, configDir, agentArg, HybrisPropertyFiles.optOverride)
    }

    internal fun install(project: Project, stageAgent: () -> java.io.File?): Result {
        val hybrisHome = HybrisProjectDetector.findHybrisHome(project)
            ?: return Result.Error("Hybris home not found. This action only works for SAP Commerce projects.")
        val configDir = configDir(project)
            ?: return Result.Error("config directory not found under $hybrisHome.")
        val platformHome = platformHome(project)
            ?: return Result.Error("bin/platform not found under $hybrisHome.")

        try { outsideAgentConflict(platformHome, configDir) } catch (e: Exception) { e.message ?: "Cannot read the properties." }
            ?.let { return Result.Error(it) }

        // The stable copy, not the bundled one: the path written here ends
        // up in properties the server starts from, and the IDE's plugin
        // directory is named after the IDE version. See stableAgentJar.
        val pluginAgentJar = try { stageAgent() } catch (e: java.io.IOException) { return Result.Error(e.message ?: "Cannot stage the Windows agent.") }
            ?: return Result.Error("Bundled Java agent jar not found. Reinstall the Reclazz plugin.")

        val settings = ReclazzSettings.getInstance(project).state
        var agentArg = agentArgument(
            // Forward slashes: in a properties file `\r` of `\reclazz-agent.jar` would become a carriage return.
            "${AgentSetup.propertiesPath(pluginAgentJar.toPath())}=" +
                    AgentJarLocator.buildAgentArgs(project, settings, includeHybrisHome = false)
        )

        // See UNSAFE_ACCESS_FLAG: written only when the platform's own JDK is
        // known to be 24 or newer, because older launchers refuse to start on it.
        val platformJdk = platformJdkFeature(platformHome)
        val flagAdded = platformJdk != null && platformJdk >= 24
        if (flagAdded) {
            agentArg = "$agentArg $UNSAFE_ACCESS_FLAG"
        }

        return try {
            val result = installConfiguration(platformHome, configDir, agentArg)
            if (result is Result.Error) return result
            // Legacy cleanup: ≤1.0.22 copied the agent jar into the project.
            try {
                Files.deleteIfExists(hybrisHome.resolve(".reclazz").resolve("agent.jar"))
            } catch (e: Exception) {
                log.warn("Could not remove legacy agent copy: ${e.message}")
            }
            AgentSetup.removeLegacyWrapperBlocks(platformHome)

            val target = HybrisPropertyFiles.targetFile(configDir)
            val ownFile = !HybrisPropertyFiles.writesIntoUserFile(configDir)
            // The next step is NOT just a restart. wrapper.conf is generated
            // from these properties at ant time, so a server started against
            // the existing wrapper.conf would not see the change and the user
            // would conclude the install did nothing.
            val nextStep = "Run `ant server` (or any build that regenerates the config), " +
                    "then restart your SAP Commerce server."
            val note = if (ownFile) {
                "Reclazz created ${target.fileName} in your optional config directory. $nextStep"
            } else {
                // Their file: the line contains a path that only exists on this
                // machine, so committing it breaks everyone else.
                "Reclazz added a block to ${target.fileName} (backed up as " +
                "${target.fileName}.reclazz-bak). It contains a path specific to this " +
                "machine, so keep it out of version control. $nextStep"
            }
            val flagNote = if (flagAdded) {
                " The server's JDK is $platformJdk, so $UNSAFE_ACCESS_FLAG was added too: " +
                "it silences the JVM's Unsafe deprecation warning and keeps enum constant " +
                "appends working on JDK 26, which refuses that access by default."
            } else ""
            Result.Success(note + flagNote)
        } catch (e: Exception) {
            Result.Error("Failed to install Reclazz: ${e.message}")
        }
    }

    fun uninstall(project: Project): Result {
        val configDir = configDir(project) ?: return Result.Error("SAP Commerce config directory not found.")
        return AgentSetup.uninstall(platformHome(project), configDir, HybrisPropertyFiles.optOverride).toResult()
    }

    /** See [AgentSetup.platformJdkFeature]. */
    internal fun platformJdkFeature(platformHome: Path): Int? = AgentSetup.platformJdkFeature(platformHome)

    internal fun jdkFeatureOf(jdkHome: Path): Int? = AgentSetup.jdkFeatureOf(jdkHome)

    internal fun verifyOnlyAgentAdded(platformHome: Path, configDir: Path, agentArg: String): String? =
        AgentSetup.verifyOnlyAgentAdded(platformHome, configDir, agentArg, HybrisPropertyFiles.optOverride)

    /** The same composition/write/verification transaction used by install and synthetic tests. */
    internal fun installConfiguration(
        platformHome: Path,
        configDir: Path,
        agentArg: String,
        verify: () -> String? = { verifyOnlyAgentAdded(platformHome, configDir, agentArg) }
    ): Result = AgentSetup.installConfiguration(platformHome, configDir, agentArg, HybrisPropertyFiles.optOverride, REMEDY) { verify() }.toResult()

    /** Refuse explicit agent tokens, not -D values or another agent's option values. */
    internal fun outsideAgentConflict(platformHome: Path, configDir: Path, expectedJar: String? = null): String? =
        AgentSetup.outsideAgentConflict(platformHome, configDir, expectedJar, HybrisPropertyFiles.optOverride, REMEDY)

    /** Quotes open at an option/value boundary, never in the middle of an unquoted path. */
    internal fun jvmOptions(value: String): List<String> = AgentSetup.jvmOptions(value)

    /**
     * The agent jar the installed configuration points at, when that file no longer exists. A `-javaagent` naming a
     * missing jar does not merely disable hot-reload: the JVM refuses to start, so this is worth catching while the
     * developer is still in the IDE.
     */
    fun missingAgentJar(project: Project): Path? = configDir(project)?.let { AgentSetup.missingAgentJar(it, HybrisPropertyFiles.optOverride) }

    /** Pull the jar path out of a `-javaagent:` option, bare or quoted (the macOS plugin path has a space). */
    internal fun parseAgentJarPath(value: String): String? = AgentSetup.parseAgentJarPath(value)

    /**
     * Whether the user's own options have moved on since Reclazz copied them, which means Reclazz's file is now
     * silently overriding a value the user has since changed. Empty when in sync or when Reclazz is not installed.
     */
    fun driftedProperties(project: Project): List<String> {
        val configDir = configDir(project) ?: return emptyList()
        val platformHome = platformHome(project) ?: return emptyList()
        return AgentSetup.driftedProperties(platformHome, configDir, HybrisPropertyFiles.optOverride)
    }

    /** See [AgentSetup.agentArgument]: quoted when the path has a space, as on macOS. */
    internal fun agentArgument(pathAndArgs: String): String = AgentSetup.agentArgument(pathAndArgs)

    internal fun removeMarkerBlock(content: String): String = AgentSetup.removeMarkerBlock(content)
}
