/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.plugin.notifications

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.wm.IdeFrame
import com.intellij.openapi.project.Project
import com.onurkat.reclazz.plugin.hybris.HybrisAgentInstaller
import com.onurkat.reclazz.plugin.reload.ReloadManager
import com.onurkat.reclazz.plugin.hybris.JdkInfo
import com.onurkat.reclazz.plugin.hybris.JdkVendor
import com.onurkat.reclazz.plugin.settings.ReclazzSettings
import com.onurkat.reclazz.plugin.ui.WelcomeDialog

object ReloadNotifications {

    private const val GROUP_ID = "Reclazz"
    private const val WELCOME_GROUP_ID = "Reclazz Welcome"

    /**
     * Say it in the Reclazz tool window rather than in a balloon.
     *
     * Reserved for context: true when the project opens, useful when you go
     * looking, not worth interrupting for. A balloon for this is a thing the
     * user has to deal with; a log line is a thing they can find.
     */
    private fun toolWindow(project: Project, content: String) {
        ReloadManager.getInstance(project).postLocalMessage("INFO", content)
    }

    fun info(project: Project, title: String, content: String) {
        notify(project, title, content, NotificationType.INFORMATION)
    }

    /**
     * Report a config change with a way to go and look at it.
     *
     * Reclazz edits a file the user did not open, in a directory they may
     * never have visited. "Show file" is the difference between a tool
     * that configured something and a tool that did something to your
     * project you cannot inspect.
     */
    fun installed(project: Project, content: String, file: java.nio.file.Path) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(GROUP_ID)
            .createNotification("Reclazz", content, NotificationType.INFORMATION)
            .addAction(NotificationAction.createSimple("Show file") {
                showInstalledFile(project, file)
            })
            .notify(project)
    }

    internal fun showInstalledFile(project: Project, file: java.nio.file.Path) {
        com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)
            ?.let { com.intellij.openapi.fileEditor.OpenFileDescriptor(project, it).navigate(true) }
    }

    fun warn(project: Project, title: String, content: String) {
        notify(project, title, content, NotificationType.WARNING)
    }

    fun error(project: Project, title: String, content: String) {
        notify(project, title, content, NotificationType.ERROR)
    }

    fun notifyJdkDetection(project: Project, jdkInfo: JdkInfo) {
        val message = "Detected ${jdkInfo.displayName}, ${jdkInfo.capabilityDescription}"
        when {
            jdkInfo.vendor == JdkVendor.GRAALVM -> {
                warn(project, "Reclazz", "$message. GraalVM has known limitations with class redefinition.")
            }
            jdkInfo.capabilityLevel == JdkInfo.CapabilityLevel.COMPANION_MODE -> {
                toolWindow(project, "$message. New members reachable from hot-compiled code; " +
                    "plain reflection on the original class (Class.getMethod) needs a restart to see them. " +
                    "SAP Commerce ModelService, Jackson, Gson (fields) and Spring bean-property readers see them through " +
                    "Reclazz adapters when the Java agent started with the JVM.")
            }
            else -> {
                toolWindow(project, message)
            }
        }
    }

    /**
     * Offer to switch Reclazz on for a project where it is currently off.
     *
     * Reclazz is enabled per project, while the welcome dialog is shown
     * once per installation, so the second project a user opens would
     * otherwise sit there doing nothing, with no hint why. This carries
     * the action itself rather than pointing at Settings, and the caller
     * shows it once per project per IDE session so it stays an offer
     * instead of a reminder.
     */
    fun offerToEnable(project: Project, isHybris: Boolean) {
        // The title carries the state and the body says what to do with it.
        // It was the other way round, title "Reclazz" and body "Reclazz is off
        // for this project", which the IDE renders in the status bar as its
        // title and body joined: "Reclazz: Reclazz is off for this project."
        val content = if (isHybris) {
            "SAP Commerce project detected. The setup takes you through it step by step."
        } else {
            "The setup takes you through it step by step."
        }
        NotificationGroupManager.getInstance()
            .getNotificationGroup(GROUP_ID)
            .createNotification("Reclazz is off for this project", content,
                NotificationType.INFORMATION)
            .addAction(NotificationAction.createSimpleExpiring("Set Up Reclazz") {
                com.onurkat.reclazz.plugin.setup.SetupWizard.open(project)
            })
            .notify(project)
    }

    /**
     * The staged agent was replaced with the one from this plugin version.
     *
     * Worth interrupting for: a SAP Commerce server reads that jar at startup,
     * so until it restarts it keeps running the old agent while the IDE shows
     * the new version. Saying nothing is how someone ends up reporting a bug
     * that was fixed two releases ago.
     *
     * The staged copy is shared by every project on the machine and refreshed
     * by whichever one opens first, often not the SAP project. Seen in a
     * sandbox IDE: a plain Java project told to restart "your SAP Commerce
     * server". So the text names the copy rather than assuming this project.
     */
    fun agentJarRefreshed(project: Project, version: String) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(WELCOME_GROUP_ID)
            .createNotification(
                "Reclazz Java agent updated to $version",
                "The Java agent copy SAP Commerce servers load from ~/.reclazz/agent was updated. "
                        + "A server started before this keeps the previous Java agent until it restarts.",
                NotificationType.INFORMATION
            )
            .notify(project)
    }

    /**
     * First run after installation. This is a notification rather than a
     * dialog on purpose: the startup activity must not block the event
     * thread, and Marketplace review fails a plugin that does. The full
     * introduction is one click away for anyone who wants it.
     *
     * Sticky, because an introduction that fades out after a few seconds
     * is an introduction most people never read.
     */
    /**
     * [alreadyEnabled] exists because the title used to be a flat assertion
     * that Reclazz was switched off. It is shown once per installation, not
     * once per project, so anyone who had already turned it on somewhere met a
     * balloon telling them the opposite of what their own IDE was doing, with
     * a button offering to enable what was already enabled.
     */
    fun welcome(project: Project, isHybris: Boolean, alreadyEnabled: Boolean = false) {
        val next = if (isHybris) {
            "SAP Commerce project detected. Setup installs the Reclazz Java agent and runs " +
            "ant server; it applies after your next server restart."
        } else {
            "Setup turns Reclazz on and can connect your AI assistant."
        }
        NotificationGroupManager.getInstance()
            .getNotificationGroup(WELCOME_GROUP_ID)
            .createNotification(
                if (alreadyEnabled) "Reclazz is installed, and on for this project"
                else "Reclazz is installed, and switched off",
                if (alreadyEnabled)
                    "Hot-reload without restarting. Build after an edit and the running " +
                    "JVM has it. The Reclazz tool window shows what was reloaded."
                else
                    "Hot-reload without restarting. Reclazz ships off because it puts a " +
                    "Java agent into the JVM that runs your code, so it asks first. " + next,
                NotificationType.INFORMATION
            )
            .addAction(NotificationAction.createSimpleExpiring("Set Up Reclazz") {
                com.onurkat.reclazz.plugin.setup.SetupWizard.open(project)
            })
            .addAction(NotificationAction.createSimpleExpiring("What it does") {
                WelcomeDialog.showOnDemand(project)
            })
            .notify(project)
    }

    /**
     * Tell the user their own JVM options changed after Reclazz copied
     * them, so Reclazz's file is now overriding a value they have since
     * edited. Silence here would mean their change never reaches the
     * server and nothing says why.
     */
    fun notifyOptionsDrifted(project: Project, properties: List<String>) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(GROUP_ID)
            .createNotification(
                "Reclazz",
                "You changed ${properties.joinToString(" and ")}, but Reclazz's copy still " +
                "has the previous value and takes precedence. Re-sync to keep your change " +
                "and the Java agent.",
                NotificationType.WARNING
            )
            .addAction(NotificationAction.createSimpleExpiring("Re-sync") {
                when (val result = HybrisAgentInstaller.install(project)) {
                    is HybrisAgentInstaller.Result.Success ->
                        HybrisAgentInstaller.targetFile(project)?.let {
                            installed(project, result.message, it)
                        } ?: info(project, "Reclazz", result.message)
                    is HybrisAgentInstaller.Result.Error -> warn(project, "Reclazz", result.message)
                }
            })
            .addAction(NotificationAction.createSimpleExpiring("Remove Reclazz's override") {
                when (val result = HybrisAgentInstaller.uninstall(project)) {
                    is HybrisAgentInstaller.Result.Success -> info(project, "Reclazz", result.message)
                    is HybrisAgentInstaller.Result.Error -> warn(project, "Reclazz", result.message)
                }
            })
            .notify(project)
    }

    /**
     * The configured agent jar is gone, so the next server start will fail
     * outright rather than merely losing hot-reload. Say so plainly while
     * the developer is still in the IDE, and offer the one-click repair.
     */
    fun notifyAgentJarMissing(project: Project, missing: java.nio.file.Path) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(GROUP_ID)
            .createNotification(
                "Reclazz",
                "Your SAP Commerce server is configured to load a Java agent that no longer " +
                "exists ($missing). The server will refuse to start until this is fixed.",
                NotificationType.ERROR
            )
            .addAction(NotificationAction.createSimpleExpiring("Repair install") {
                when (val result = HybrisAgentInstaller.install(project)) {
                    is HybrisAgentInstaller.Result.Success ->
                        HybrisAgentInstaller.targetFile(project)?.let {
                            installed(project, result.message, it)
                        } ?: info(project, "Reclazz", result.message)
                    is HybrisAgentInstaller.Result.Error -> warn(project, "Reclazz", result.message)
                }
            })
            .addAction(NotificationAction.createSimpleExpiring("Remove Reclazz from startup") {
                when (val result = HybrisAgentInstaller.uninstall(project)) {
                    is HybrisAgentInstaller.Result.Success -> info(project, "Reclazz", result.message)
                    is HybrisAgentInstaller.Result.Error -> warn(project, "Reclazz", result.message)
                }
            })
            .notify(project)
    }

    private fun notify(project: Project, title: String, content: String, type: NotificationType) {
        whenApplicationIsActive(project) {
            NotificationGroupManager.getInstance()
                .getNotificationGroup(GROUP_ID)
                .createNotification(title, content, type)
                .notify(project)
        }
    }

    /**
     * Post only while the IDE is the active application.
     *
     * The platform starts a balloon's fade-out timer from
     * `frameActivateBalloonListener`: immediately when the application is
     * already active, otherwise on the next activation event. A balloon shown
     * during startup can land in the gap between those two, when the frame is
     * coming up but `isActive()` is still false and no further activation
     * event follows. Its timer never starts, so it never fades, and because
     * the balloon is still live its entry cannot be removed from the event
     * log either. Users reported exactly that: a notification they could not
     * delete, gone after a restart, which is what an intermittent race looks
     * like from the outside.
     *
     * Waiting for the application to be active puts the platform on the
     * branch that starts the timer straight away, every time.
     */
    private fun whenApplicationIsActive(project: Project, post: () -> Unit) {
        val app = ApplicationManager.getApplication()
        if (app.isActive) {
            post()
            return
        }

        val connection = app.messageBus.connect(project)
        connection.subscribe(ApplicationActivationListener.TOPIC, object : ApplicationActivationListener {
            override fun applicationActivated(ideFrame: IdeFrame) {
                connection.disconnect()
                if (!project.isDisposed) post()
            }
        })
    }
}
