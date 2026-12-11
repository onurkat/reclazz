/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.plugin.agent

import com.intellij.execution.JavaTestConfigurationBase
import com.intellij.execution.RunConfigurationExtension
import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.JavaParameters
import com.intellij.execution.configurations.RunConfigurationBase
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.openapi.diagnostic.Logger
import com.onurkat.reclazz.plugin.notifications.ReloadNotifications
import com.onurkat.reclazz.plugin.hybris.HybrisAgentInstaller
import com.onurkat.reclazz.plugin.hybris.JdkDetector
import com.onurkat.reclazz.plugin.settings.ReclazzSettings
import java.io.File

class AgentInjector internal constructor(private val locateAgentJar: () -> File?) : RunConfigurationExtension() {

    constructor() : this(AgentJarLocator::findAgentJar)

    private val log = Logger.getInstance(AgentInjector::class.java)

    /**
     * Projects already told the jar is missing. Once each: a developer who
     * runs their application five times has one broken installation, not five
     * of them.
     */
    private val missingJarReported = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private val unsupportedJdksReported = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    override fun isApplicableFor(configuration: RunConfigurationBase<*>): Boolean {
        val settings = ReclazzSettings.getInstance(configuration.project).state
        return settings.enabled && (settings.injectIntoTests || configuration !is JavaTestConfigurationBase)
    }

    override fun <T : RunConfigurationBase<*>> updateJavaParameters(
        configuration: T,
        params: JavaParameters,
        runnerSettings: RunnerSettings?
    ) {
        if (!isApplicableFor(configuration)) return
        val project = configuration.project
        val settings = ReclazzSettings.getInstance(project).state

        val runtimeJdk = params.jdk?.let(JdkDetector::featureVersionOf)
        if (runtimeJdk != null && runtimeJdk < 17) {
            if (unsupportedJdksReported.add("${project.locationHash}:$runtimeJdk")) {
                ReloadNotifications.warn(project, "Reclazz requires Java 17 or later",
                    "${configuration.name} uses Java $runtimeJdk. Choose Java 17 or later in its run configuration to enable hot reload.")
            }
            return
        }

        // Find bundled agent JAR from plugin install directory.
        //
        // Not finding it used to return here and say nothing, which left the
        // developer with an application that started normally, a Reclazz tool
        // window saying "Waiting for agent connection..." for as long as they
        // cared to wait, and the only evidence in idea.log. The jar goes
        // missing for ordinary reasons: a partial update, a plugin directory
        // an antivirus quarantined, an installation copied between machines.
        // Reclazz's whole argument is that it says what did not happen, and
        // this was the one place it did not.
        val bundled = locateAgentJar()
        if (bundled == null) {
            if (missingJarReported.add(project.locationHash)) {
                ReloadNotifications.warn(
                    project, "Reclazz could not find its Java agent",
                    "The Java agent jar is not where this plugin was installed, so " +
                    "${configuration.name} is running without it and nothing will hot-reload. " +
                    "Reinstalling Reclazz puts the jar back. The path it looked at is in " +
                    "idea.log, under AgentJarLocator."
                )
            }
            return
        }

        val agentJar = try {
            com.onurkat.reclazz.launchpath.AgentJarPath.forLaunch(bundled.toPath(), settings.agentDir).toFile()
        } catch (e: java.io.IOException) {
            throw ExecutionException(e.message, e)
        }

        // Detect JDK capabilities
        val jdkInfo = if (settings.autoDetectJdk) params.jdk?.let { JdkDetector.detect(it) } else null

        // Build agent args
        val agentArgs = AgentJarLocator.buildAgentArgs(project, settings)

        // JavaParameters already contains launcher-decoded tokens, not a shell command.
        val expected = "-javaagent:${agentJar.absolutePath}=$agentArgs"
        val configured = params.vmParametersList.list.filter { isReclazzAgent(it, agentJar) }
        if (configured.isNotEmpty() && (configured.size != 1 || configured.single() != expected)) {
            throw ExecutionException(
                "Conflicting Reclazz -javaagent arguments. Keep one argument with the same bundled jar " +
                "path and options as the IDE settings, or remove the manual Reclazz VM option. " +
                "To manage attachment manually, disable Reclazz in Settings > Tools > Reclazz."
            )
        }
        if (configured.isEmpty()) params.vmParametersList.add(expected)

        // Add JDK-specific flags
        if (jdkInfo != null) {
            for (arg in jdkInfo.recommendedJvmArgs) {
                if (!params.vmParametersList.parameters.contains(arg)) {
                    params.vmParametersList.add(arg)
                }
            }
        }

        // From JDK 24 the JVM warns about the sun.misc.Unsafe access an enum
        // append needs, and JDK 26 refuses it by default; this flag restores
        // it. It is gated on the JVM this configuration actually starts
        // (params.jdk, which may be an alternate JRE rather than the project
        // SDK), because launchers before JDK 23 fail outright on the option:
        // measured on SapMachine 21, "Unrecognized option ... Could not
        // create the Java Virtual Machine". No resolvable JDK means no flag.
        if (runtimeJdk != null && runtimeJdk >= 24) {
            val flag = HybrisAgentInstaller.UNSAFE_ACCESS_FLAG
            if (!params.vmParametersList.parameters.contains(flag)) {
                params.vmParametersList.add(flag)
            }
        }

        log.info("Reclazz agent ${if (configured.isEmpty()) "injected" else "reused"}: ${agentJar.absolutePath}")
        if (jdkInfo != null) {
            log.info("JDK detected: ${jdkInfo.displayName}, ${jdkInfo.capabilityDescription}")
        }
    }

    private fun isReclazzAgent(argument: String, expectedJar: File): Boolean {
        if (!argument.startsWith("-javaagent:")) return false
        val path = argument.removePrefix("-javaagent:").substringBefore('=')
        val name = path.replace('\\', '/').substringAfterLast('/')
        return path == expectedJar.absolutePath ||
            Regex("""reclazz-agent(?:-[0-9][^/\\]*)?\.jar""").matches(name)
    }
}
