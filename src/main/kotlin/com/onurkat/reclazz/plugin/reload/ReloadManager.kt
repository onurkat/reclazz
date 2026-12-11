/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.plugin.reload

import com.onurkat.reclazz.protocol.StatusEndpoint
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.onurkat.reclazz.plugin.settings.ReclazzSettings
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@Service(Service.Level.PROJECT)
class ReloadManager(private val project: Project) : Disposable {

    private val log = Logger.getInstance(ReloadManager::class.java)

    @Volatile
    private var statusClient: AgentStatusClient? = null
    private val eventListeners = CopyOnWriteArrayList<(AgentEvent) -> Unit>()
    @Volatile
    private var reconnectScheduler: ScheduledExecutorService? = null
    private val connecting = AtomicBoolean(false)

    @Volatile var lastReload: AgentEvent? = null
        private set

    private val _reloadCount = AtomicInteger(0)
    val reloadCount: Int get() = _reloadCount.get()

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    var lastError: String? = null
        private set

    /**
     * The agent's manual pause, as it last reported it; null until it has
     * answered, and again after a disconnect. The pause lives in the agent,
     * so a reconnect asks rather than assumes.
     */
    data class PauseState(val paused: Boolean, val pendingClasses: Int, val pendingActions: Int) {
        val waiting: Int get() = pendingClasses + pendingActions
    }

    @Volatile
    var pauseState: PauseState? = null
        private set

    private val connectionGeneration = java.util.concurrent.atomic.AtomicLong(0)
    @Volatile var liveSettingsStatus: String = "No running Java agent connected; saved settings will be sent on reconnect."
        private set
    private val liveSettingsTimer = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "Reclazz-LiveSettings").apply { isDaemon = true }
    }
    private val liveSettingsSync = LiveSettingsSync(
        desired = {
            val state = ReclazzSettings.getInstance(project).state.copy()
            LiveSettingsSync.Desired(ReclazzSettings.liveOptionsToSend(state), state.watchExtensions)
        },
        send = { generation, command -> generation == connectionGeneration.get() && (statusClient?.send(command) ?: false) },
        report = { message -> if (message != liveSettingsStatus) { liveSettingsStatus = message; notifyListeners(AgentEvent("LIVE_SETTINGS", message, "")) } },
        defer = { delay, action -> if (!liveSettingsTimer.isShutdown) liveSettingsTimer.schedule({ action() }, delay, TimeUnit.MILLISECONDS) }
    )
    fun applyLiveSettings() { liveSettingsSync.apply() }
    fun liveEffectiveOptions(): Map<String, Boolean> = liveSettingsSync.effectiveOptions()

    private val reloadRequests = AtomicInteger(0)
    @Volatile
    private var pausePoller: ScheduledExecutorService? = null

    fun addEventListener(listener: (AgentEvent) -> Unit) {
        eventListeners.add(listener)
    }

    fun removeEventListener(listener: (AgentEvent) -> Unit) {
        eventListeners.remove(listener)
    }

    /**
     * Connect to a running agent.
     *
     * [onResult] is how a user-triggered reconnect learns what happened. The
     * work is asynchronous and used to end silently when there was no port
     * file, so the action that started it could only ever say it was trying.
     * Someone whose server was not running got "Reconnecting to agent..." and
     * then nothing, for as long as they cared to wait.
     *
     * Startup passes nothing and stays quiet, which is right: finding no agent
     * when a project opens is the ordinary case, not news.
     */
    @JvmOverloads
    fun connectToAgent(onResult: ((ConnectResult) -> Unit)? = null) {
        if (!connecting.compareAndSet(false, true)) {
            onResult?.invoke(ConnectResult.ALREADY_IN_PROGRESS)
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val port = readPortFile()
                if (port == null) {
                    connecting.set(false)
                    onResult?.invoke(ConnectResult.NO_AGENT_FOUND)
                    return@executeOnPooledThread
                }
                // Disconnect on pooled thread, stopReconnect() may block up to 2s
                disconnectFromAgent()
                val generation = connectionGeneration.incrementAndGet()
                statusClient = AgentStatusClient(
                    endpointProvider = { readPortFile(checkPortOpen = false) },
                    onEvent = { event -> if (generation == connectionGeneration.get() && !project.isDisposed) handleEvent(event) },
                    onDisconnect = disconnected@{
                        if (!connectionGeneration.compareAndSet(generation, generation + 1)) return@disconnected
                        liveSettingsSync.disconnected(generation)
                        isConnected = false
                        pauseState = null
                        stopPausePoll()
                        notifyListeners(AgentEvent("DISCONNECTED", "Java agent disconnected", ""))
                        scheduleReconnect()
                    }
                )
                statusClient?.connect()
                onResult?.invoke(ConnectResult.CONNECTED)
            } catch (e: Exception) {
                log.warn("Failed to connect to agent: ${e.message}")
                onResult?.invoke(ConnectResult.FAILED)
            } finally {
                connecting.set(false)
            }
        }
    }

    /** What a reconnect actually did, so the caller can say so. */
    enum class ConnectResult { CONNECTED, NO_AGENT_FOUND, FAILED, ALREADY_IN_PROGRESS }

    fun disconnectFromAgent() {
        liveSettingsSync.disconnected(connectionGeneration.getAndIncrement())
        stopReconnect()
        stopPausePoll()
        pauseState = null
        statusClient?.disconnectVoluntarily()
        statusClient = null
        isConnected = false
    }

    private fun scheduleReconnect() {
        stopReconnect()
        reconnectScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "Reclazz-Reconnect").apply { isDaemon = true }
        }
        reconnectScheduler?.scheduleWithFixedDelay({
            if (isConnected) return@scheduleWithFixedDelay
            val port = readPortFile()
            if (port != null) {
                log.info("Agent port file found, reconnecting...")
                connectToAgent()
            }
        }, 5, 5, TimeUnit.SECONDS)
    }

    private fun stopReconnect() {
        reconnectScheduler?.let { scheduler ->
            scheduler.shutdownNow()
            try {
                scheduler.awaitTermination(2, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        reconnectScheduler = null
    }

    private fun handleEvent(event: AgentEvent) {
        if (event.level == "INFO" && liveSettingsSync.receive(connectionGeneration.get(), event.message)) return
        if (event.level == "INFO" && event.message.startsWith("RELOAD_STATE ")) {
            handleReloadState(event)
            return
        }
        if (event.level == "INFO" && event.message.startsWith("WEBAPP_RESULT ")) {
            handleWebappResult(event)
            return
        }
        when (event.level) {
            "CONNECTED" -> {
                isConnected = true
                lastError = null
                log.info("Connected to Reclazz agent ${event.agentVersion.ifEmpty { "(version not reported)" }}")
                reportVersionMismatchOnce(event.agentVersion)
                // The pause outlives this connection, so learn it now.
                sendReloadControl("status")
                liveSettingsSync.connected(connectionGeneration.get())
            }
            "RELOAD", "STRUCTURAL_RELOAD" -> {
                // Both light (method-body) and heavy (structural / companion
                // class) reloads bump the same counter, the user just wants
                // to see "something reloaded".
                lastReload = event
                _reloadCount.incrementAndGet()
                lastError = null
            }
            "ERROR" -> {
                lastError = event.message
            }
        }
        notifyListeners(event)
    }

    /**
     * Said in the tool window rather than as a balloon, and once per session:
     * it is context for everything else that appears there, not an event.
     */
    private fun reportVersionMismatchOnce(agentVersion: String) {
        if (versionMismatchReported) return
        val pluginVersion = com.onurkat.reclazz.plugin.PluginPresence.runningDescriptor(
            com.onurkat.reclazz.plugin.agent.AgentJarLocator.RECLAZZ_PLUGIN_ID.idString)
            ?.version ?: return
        val said = AgentVersionMatch.describe(pluginVersion, agentVersion) ?: return
        versionMismatchReported = true
        postLocalMessage("WARN", said)
    }

    @Volatile
    private var versionMismatchReported = false

    /**
     * Write a line into the Reclazz tool window without an agent behind it.
     *
     * Some of what Reclazz has to say is context rather than an event: which
     * JDK you are on and what that means for structural reload does not need
     * to interrupt anything, and it belongs where you are already looking
     * when you care. It used to arrive as a balloon, which had to be
     * dismissed and, for a while, could not be.
     */
    fun postLocalMessage(level: String, message: String) {
        if (level == "LIVE_SETTINGS") liveSettingsStatus = message
        notifyListeners(AgentEvent(level, message, ""))
    }

    /**
     * Ask the running agent why a class did not reload. The answer arrives as
     * ordinary log lines, in the tool window, alongside the reloads it is
     * being compared against.
     *
     * @return false when no agent is connected to ask
     */
    fun diagnose(className: String): Boolean {
        return statusClient?.send("DIAGNOSE $className") ?: false
    }

    /**
     * Pause or resume automatic reload in the running agent. Changes made
     * while paused are kept, and resume applies them. The answer arrives as
     * a [PauseState] and a PAUSE line in the tool window.
     *
     * @return false when no agent is connected to ask
     */
    fun setReloadPaused(paused: Boolean): Boolean = sendReloadControl(if (paused) "pause" else "resume")

    /**
     * Reload one web application of the server instead of restarting it, as
     * the agent suggests for a change only that application's startup reads.
     * The answer arrives as one line in the tool window.
     *
     * @return false when no agent is connected or the path is not a context path
     */
    fun reloadWebapp(path: String): Boolean {
        if (!WEBAPP_PATH.matches(path)) return false
        val token = "ide-${reloadRequests.incrementAndGet()}"
        webappRequests[token] = path
        val sent = statusClient?.send("WEBAPP reload $path request=$token") ?: false
        if (sent) postLocalMessage("INFO", "Reloading only the web application $path...") else webappRequests.remove(token)
        return sent
    }

    /** Which path each request named: some answers (an agent that cannot do it) carry none. */
    private val webappRequests = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** `WEBAPP_RESULT <token> <json>`, a reply to this client only. */
    private fun handleWebappResult(event: AgentEvent) {
        val parts = event.message.split(' ', limit = 3)
        val requested = parts.getOrNull(1)?.let { webappRequests.remove(it) }
        val json = parts.getOrNull(2) ?: return
        val result = try {
            com.google.gson.JsonParser.parseString(json).asJsonObject
        } catch (_: RuntimeException) {
            return
        }
        fun text(key: String) = result.get(key)?.takeIf { it.isJsonPrimitive }?.asString
        fun number(key: String) = text(key)?.toLongOrNull() ?: 0L
        val path = text("path") ?: requested ?: return
        val detail = text("detail") ?: "no detail"
        when (text("status")) {
            "ok" -> {
                val seconds = number("millis") / 100 / 10.0
                val cleared = number("cleared").toInt()
                postLocalMessage("OK", "Reloaded only $path in $seconds s; its sessions ended." +
                    if (cleared > 0) " It applied ${com.onurkat.reclazz.plugin.ui.plural(cleared, "change")} that waited on a restart." else "")
            }
            null -> return
            "busy" -> postLocalMessage("WARN", "$path was not reloaded: another web application reload is still running. Try again when it finishes.")
            "unknown" -> postLocalMessage("WARN", "$path is still reloading; check the server log before trying again. $detail")
            else -> postLocalMessage("WARN", "Reload of $path ${text("status")}: $detail")
        }
    }

    private fun sendReloadControl(action: String): Boolean =
        statusClient?.send("RELOAD $action request=ide-${reloadRequests.incrementAndGet()}") ?: false

    /**
     * `RELOAD_STATE <token> <action> paused=<b> pendingClasses=<n> pendingActions=<n> buildHold=<h>`,
     * a reply to this client only. Older agents never send it.
     */
    private fun handleReloadState(event: AgentEvent) {
        val parts = event.message.split(' ')
        val action = parts.getOrNull(2) ?: return
        val fields = parts.drop(3).mapNotNull { part ->
            part.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] }
        }.toMap()
        val paused = fields["paused"]?.toBooleanStrictOrNull() ?: return
        val state = PauseState(paused,
            fields["pendingClasses"]?.toIntOrNull() ?: 0,
            fields["pendingActions"]?.toIntOrNull() ?: 0)
        pauseState = state
        if (paused) startPausePoll() else stopPausePoll()
        val message = when (action) {
            "pause" -> "Automatic reload paused. Saved changes wait until you resume."
            "resume" -> if (state.waiting > 0) "Automatic reload resumed. Applying ${com.onurkat.reclazz.plugin.ui.plural(state.waiting, "waiting change")}."
                        else "Automatic reload resumed."
            else -> ""
        }
        // Status answers only refresh what is shown; pause and resume are said.
        notifyListeners(AgentEvent(if (message.isEmpty()) "PAUSE_STATE" else "PAUSE", message, event.timestamp))
    }

    /** While paused, keep the waiting count current without a click. */
    private fun startPausePoll() {
        if (pausePoller != null) return
        pausePoller = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "Reclazz-PauseStatus").apply { isDaemon = true }
        }.also {
            it.scheduleWithFixedDelay({ sendReloadControl("status") }, 3, 3, TimeUnit.SECONDS)
        }
    }

    private fun stopPausePoll() {
        pausePoller?.shutdownNow()
        pausePoller = null
    }

    /** Hold class output until the compiler reports its result. */
    fun buildStarted(): Boolean = statusClient?.send("BUILD started") ?: false

    fun buildFinished(ok: Boolean): Boolean {
        val client = statusClient ?: return false
        val sent = client.send(if (ok) "BUILD ok" else "BUILD failed")
        client.send("SCAN")
        return sent
    }

    /**
     * Ask what a restart would still change. The answer arrives as log lines.
     *
     * @return false when no agent is connected to ask
     */
    fun pendingRestarts(): Boolean {
        return statusClient?.send("PENDING") ?: false
    }

    /**
     * Ask the running agent how the session is going. The answer arrives as
     * ordinary log lines in the tool window, the same way the other two do.
     */
    fun sessionReport(): Boolean {
        return statusClient?.send("HEALTH") ?: false
    }

    private fun notifyListeners(event: AgentEvent) {
        for (listener in eventListeners) {
            try {
                listener(event)
            } catch (e: Exception) {
                log.warn("Event listener error: ${e.message}")
            }
        }
    }

    // Note: there is an inherent TOCTOU between isPortOpen() and the actual connection.
    // If the port is reclaimed between check and connect, AgentStatusClient will retry.
    internal fun readPortFile(checkPortOpen: Boolean = true): StatusEndpoint? {
        val settings = ReclazzSettings.getInstance(project).state

        val fixed = settings.agentPort.takeIf { it in VALID_PORT_RANGE }

        // Priority 2: Custom port file path from settings
        // Priority 3: Default .idea/reclazz/agent.port (used when the plugin
        //             auto-injected the agent into a Run Configuration)
        // Priority 4: <hybris>/.reclazz/agent.port (Hybris-detected default
        //             written by the agent when the user added a bare
        //             -javaagent line to wrapper.conf with no args)
        // Priority 5: <project>/.reclazz/agent.port (non-Hybris fallback)
        val portFilePaths = mutableListOf<java.nio.file.Path>()
        val basePath = project.basePath
        if (settings.portFilePath.isNotBlank()) {
            val configured = Paths.get(settings.portFilePath)
            val resolved = if (configured.isAbsolute) configured else
                basePath?.let { Paths.get(it).resolve(configured) } ?: return null
            portFilePaths.add(resolved.normalize())
        }
        if (settings.portFilePath.isBlank() && basePath != null) {
            portFilePaths.add(Paths.get(basePath, ".idea", "reclazz", "agent.port"))
            // Also check the agent's own default discovery location.
            val hybrisHome = com.onurkat.reclazz.plugin.hybris.HybrisProjectDetector.findHybrisHome(project)
            if (hybrisHome != null) {
                portFilePaths.add(hybrisHome.resolve(".reclazz").resolve("agent.port"))
            }
            portFilePaths.add(Paths.get(basePath, ".reclazz", "agent.port"))
        }

        for (portFile in portFilePaths) {
            if (!Files.exists(portFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue
            val endpoint = try { StatusEndpoint.read(portFile) } catch (_: java.io.IOException) { return null }
            if (fixed != null && endpoint.port() != fixed) {
                if (settings.portFilePath.isNotBlank()) return null
                continue
            }
            return if (!checkPortOpen || isPortOpen(endpoint)) endpoint else null
        }
        if (fixed == null || settings.portFilePath.isNotBlank()) return null
        val endpoint = StatusEndpoint.legacy(fixed)
        return if (!checkPortOpen || isPortOpen(endpoint)) endpoint else null
    }

    private fun isPortOpen(endpoint: StatusEndpoint): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress("127.0.0.1", endpoint.port()), 1000)
                endpoint.authenticate(socket.getOutputStream())
                val input = socket.getInputStream()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                val banner = java.io.ByteArrayOutputStream()
                while (banner.size() < 4096) {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0) return false
                    socket.soTimeout = TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1).toInt()
                    val next = input.read()
                    if (next < 0) return false
                    if (next == 10) {
                        val fields = parseJsonObject(banner.toString(Charsets.UTF_8))
                        return fields["level"] == "CONNECTED" && fields["version"]?.toIntOrNull() == endpoint.protocol()
                    }
                    banner.write(next)
                }
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    override fun dispose() {
        disconnectFromAgent()
        liveSettingsTimer.shutdownNow()
    }

    companion object {
        val VALID_PORT_RANGE = 1..65535
        /** The agent's own rule for a context path: "/" or up to four segments. */
        val WEBAPP_PATH = Regex("/|(/[A-Za-z0-9._~-]{1,64}){1,4}")
        /** The suggestion the agent attaches to a restart note that one web application's startup applies. */
        val WEBAPP_SUGGESTION = Regex(""".*reclazz_webapp_reload (/[A-Za-z0-9._~/-]*)\.$""")

        fun getInstance(project: Project): ReloadManager =
            project.getService(ReloadManager::class.java)
    }
}
