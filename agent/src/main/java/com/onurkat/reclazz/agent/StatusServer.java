/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.agent;

import com.onurkat.reclazz.ui.RestartLedger;

import com.onurkat.reclazz.ui.StatusReporter;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import com.onurkat.reclazz.ui.Failures;
import com.onurkat.reclazz.ui.Plural;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import com.onurkat.reclazz.util.Supervised;

/**
 * TCP server that broadcasts agent events as JSON lines to connected clients.
 * The IntelliJ plugin connects to this server to receive real-time status updates.
 * Binds to loopback only (127.0.0.1) for security.
 *
 * Protocol: one JSON object per line, terminated by newline.
 *
 * Clients may send one line back: {@code DIAGNOSE <class name>},
 * {@code PENDING}, {@code HEALTH} or {@code SCAN}. The first three read state the agent
 * already broadcasts and return text; SCAN asks the watcher to look at its directories
 * now rather than on the JDK's next poll. None of them adds reach into the process, and the socket is loopback-only
 * as before. Anything else is ignored rather than answered, so a stray
 * connection cannot make the agent talk.
 */
public class StatusServer implements StatusReporter.StatusListener {

    private static final int MAX_CLIENTS = 5;
    private static final int PROTOCOL_VERSION = 2;
    private static final int ACCEPT_TIMEOUT_MS = 2000;
    private static final int HEARTBEAT_INTERVAL_SECONDS = 10;

    private final int requestedPort;
    private final Path portFile;
    private final byte[] credential = new byte[32];
    private PrivatePortFile publication;
    private final java.util.Set<Socket> pending = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicBoolean authNotice = new java.util.concurrent.atomic.AtomicBoolean();
    private static volatile String listenerState = "not started";
    static String listenerState() { return listenerState; }
    private ServerSocket serverSocket;
    private final List<ClientConnection> clients = new CopyOnWriteArrayList<>();
    private volatile boolean running = false;
    private ScheduledExecutorService heartbeatExecutor;

    /** Answers DIAGNOSE, when the agent has one to give. */
    private volatile java.util.function.Function<String, List<String>> diagnoser;

    /** Answers HEALTH. Falls back to what SessionReport knows on its own. */
    private volatile java.util.function.Supplier<List<String>> health;

    /** Acts on SCAN: the watcher looks now instead of waiting for the JDK. */
    private volatile Runnable scanner;
    private volatile java.util.function.IntSupplier scanCompleter;
    private volatile java.util.function.Consumer<String> build;
    private volatile java.util.function.BiPredicate<String, String> ownedBuild;
    private static final String CONFIG = "CONFIG";
    private volatile LiveConfigController liveConfig;
    void setLiveConfig(LiveConfigController controller) { liveConfig = controller; }
    private static final String RELOAD = "RELOAD";
    private volatile java.util.function.Function<String, String> reloadControl;

    void setReloadControl(java.util.function.Function<String, String> control) { reloadControl = control; }

    private static final String WEBAPP = "WEBAPP";
    private volatile java.util.function.Supplier<String> webappList;
    private volatile java.util.function.Function<String, String> webappReload;

    /** Listing and reloading one web application; each answer is JSON for WEBAPP_RESULT. */
    void setWebapps(java.util.function.Supplier<String> list, java.util.function.Function<String, String> reload) {
        webappList = list;
        webappReload = reload;
    }

    private static void webappReply(java.util.function.Consumer<String> reply, String token, String json) {
        reply.accept(String.format("{\"level\":\"INFO\",\"message\":\"%s\",\"timestamp\":\"%s\"}",
                escapeJson("WEBAPP_RESULT " + token + " " + json), Instant.now().toString()));
    }

    private static final String BUILD = "BUILD";
    private static final String VERIFY = "VERIFY";
    private static final String DOCTOR = "DOCTOR";
    private volatile com.onurkat.reclazz.watcher.FileWatcher doctorWatcher;
    private volatile java.util.function.Supplier<String> buildHold;
    private String lastWatcherState="starting";

    void setDoctorContext(com.onurkat.reclazz.watcher.FileWatcher watcher, java.util.function.Supplier<String> hold) {
        doctorWatcher = watcher;
        buildHold = hold;
        // Warm the read-only socket/report path while the agent jar is intact.
        DoctorReport.snapshot("warmup",verification,watcher,"none",false,false);
        if(health!=null)health.get();
        Failures.describe(new IllegalStateException("warmup"));
        RestartLedger.size();
        RestartLedger.class.getDeclaredClasses();
        RestartLedger.digest();
        StatusReporter.class.getDeclaredClasses();
        StatusServer.class.getDeclaredClasses();
    }
    private volatile ReloadVerification verification;

    void setVerification(ReloadVerification verification) { this.verification = verification; }

    public void setBuildListener(java.util.function.Consumer<String> build) { this.build = build; }

    public void setOwnedBuildListener(java.util.function.BiPredicate<String, String> build) { this.ownedBuild = build; }

    public StatusServer(int port, Path portFile) {
        this.requestedPort = port;
        this.portFile = portFile;
    }

    public void start() throws IOException {
        serverSocket = new ServerSocket(requestedPort, 5, InetAddress.getLoopbackAddress());
        serverSocket.setSoTimeout(ACCEPT_TIMEOUT_MS);
        int actualPort = serverSocket.getLocalPort();
        try {
            new SecureRandom().nextBytes(credential);
            publication = PrivatePortFile.publish(portFile, actualPort, HexFormat.of().formatHex(credential));
        } catch (IOException | RuntimeException failure) {
            serverSocket.close();
            listenerState = "disabled: private status port file unavailable";
            throw failure;
        }
        running = true;
        listenerState = "authenticated loopback listener";
        Thread acceptThread = new Thread(Supervised.forever(
                "The status server",
                "The IDE cannot connect to this agent until the application is restarted. "
                        + "Reloading itself is unaffected.",
                this::acceptClients), "Reclazz-StatusServer");
        acceptThread.setDaemon(true);
        acceptThread.start();

        // Start heartbeat timer
        heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "Reclazz-Heartbeat");
            t.setDaemon(true);
            return t;
        });
        // Wrapped, because scheduleAtFixedRate cancels every future execution
        // the first time its task throws, and says nothing about it. The IDE
        // then stops hearing from an agent that is perfectly well, decides it
        // has gone, and drops a connection it did not need to drop.
        heartbeatExecutor.scheduleAtFixedRate(
                Supervised.once("The heartbeat", this::sendHeartbeat),
                HEARTBEAT_INTERVAL_SECONDS, HEARTBEAT_INTERVAL_SECONDS, TimeUnit.SECONDS);

        heartbeatExecutor.scheduleAtFixedRate(
                Supervised.once("Watcher health",this::checkWatcherHealth),1,1,TimeUnit.SECONDS);
        StatusReporter.addListener(this);
        StatusReporter.info("Status server listening on 127.0.0.1:" + actualPort);
    }

    public void setDiagnoser(java.util.function.Function<String, List<String>> diagnoser) {
        this.diagnoser = diagnoser;
    }

    /**
     * Where the session report gets the numbers only the agent knows: how many
     * directories the watcher registered, and how many it could not.
     */
    public void setHealthReporter(java.util.function.Supplier<List<String>> health) {
        this.health = health;
    }

    /**
     * What SCAN does. The IDE sends it when a build has finished; the answer
     * is whatever reloads follow, as ordinary lines. It reads nothing the
     * client names and loads nothing: it moves a look the watcher was going
     * to take anyway to now.
     */
    public void setScanner(Runnable scanner) {
        this.scanner = scanner;
    }

    /** A counted scan/delivery barrier, separate from the legacy nudge. */
    public void setScanCompleter(java.util.function.IntSupplier scanCompleter) {
        this.scanCompleter = scanCompleter;
    }

    /**
     * Runs a client's command and sends the answer to every client, so the
     * report lands in the reload log the developer is already looking at.
     * Requested BUILD/SCAN receipts go only to the requesting connection.
     */
    void handleCommand(String line) {
        handleCommand(line, ignored -> { });
    }

    private static void configReply(java.util.function.Consumer<String> reply, String message) {
        reply.accept(String.format("{\"level\":\"INFO\",\"message\":\"%s\",\"timestamp\":\"%s\"}",
                escapeJson(message), Instant.now().toString()));
    }

    void handleCommand(String line, java.util.function.Consumer<String> reply) {
        if (line == null) return;
        String trimmed = line.strip();
        if (trimmed.length() > (trimmed.startsWith(CONFIG+" ")?MAX_CONFIG_COMMAND_LENGTH:MAX_COMMAND_LENGTH)) return;

        try {
            if (trimmed.startsWith(CONFIG + " ")) {
                String[] parts = trimmed.split("\\s+");
                if (parts.length < 3 || !parts[2].matches("[A-Za-z0-9_-]{1,64}")) return;
                var controller = liveConfig;
                String message = controller == null ? "CONFIG " + parts[2] + " ERROR unavailable Live settings are unavailable"
                        : controller.reply(trimmed, terminal -> configReply(reply, terminal));
                if (message != null) configReply(reply, message);
                return;
            }
            if (trimmed.startsWith(RELOAD + " ")) {
                String[] parts = trimmed.split("\\s+");
                var control = reloadControl;
                if (parts.length != 3 || control == null
                        || !List.of("pause", "resume", "status").contains(parts[1])
                        || !parts[2].matches("request=[A-Za-z0-9_-]{1,64}")) return;
                String message = "RELOAD_STATE " + parts[2].substring(8) + " " + parts[1] + " " + control.apply(parts[1]);
                reply.accept(String.format("{\"level\":\"INFO\",\"message\":\"%s\",\"timestamp\":\"%s\"}",
                        escapeJson(message), Instant.now().toString()));
                return;
            }
            if (trimmed.startsWith(WEBAPP + " ")) {
                String[] parts = trimmed.split("\\s+");
                String request = parts[parts.length - 1];
                if (!request.matches("request=[A-Za-z0-9_-]{1,64}")) return;
                String token = request.substring(8);
                String unavailable = com.onurkat.reclazz.platform.WebappContexts.unavailableJson();
                if (parts.length == 3 && parts[1].equals("list")) {
                    var list = webappList;
                    String json;
                    try { json = list == null ? unavailable : list.get(); }
                    catch (RuntimeException failure) { json = unavailable; }
                    webappReply(reply, token, json);
                } else if (parts.length == 4 && parts[1].equals("reload")
                        && com.onurkat.reclazz.platform.WebappContexts.validPath(parts[2])) {
                    var reload = webappReload;
                    if (reload == null) { webappReply(reply, token, unavailable); return; }
                    String path = parts[2];
                    // The container work can take a while; this connection keeps reading meanwhile.
                    Thread waiting = new Thread(() -> {
                        String json;
                        try { json = reload.apply(path); }
                        catch (RuntimeException | LinkageError failure) {
                            json = com.onurkat.reclazz.platform.WebappContexts.failedJson(path, Failures.describe(failure));
                        }
                        webappReply(reply, token, json);
                    }, "Reclazz-WebappRequest");
                    waiting.setDaemon(true);
                    waiting.start();
                }
                return;
            }
            if (trimmed.startsWith(DOCTOR + " ")) {
                String token = trimmed.substring(DOCTOR.length() + 1);
                if (!token.matches("[A-Za-z0-9_-]{1,64}")) return;
                String result;
                try {
                    var hold = buildHold;
                    result = DoctorReport.snapshot(token, verification, doctorWatcher,
                            hold == null ? "unavailable" : hold.get(), ownedBuild != null, scanner != null,
                            scanCompleter != null && verification != null,
                            liveConfig == null ? null : liveConfig.doctorOptions());
                } catch (RuntimeException unavailable) { result = DoctorReport.unavailable(token); }
                String message = "DOCTOR_RESULT " + token + " " + result;
                reply.accept(String.format("{\"level\":\"INFO\",\"message\":\"%s\",\"timestamp\":\"%s\"}",
                        escapeJson(message), Instant.now().toString()));
                return;
            }
            if (trimmed.startsWith(VERIFY + " ")) {
                String[] parts = trimmed.split("\\s+");
                ReloadVerification answering = verification;
                if (parts.length == 4 && answering != null
                        && ReloadVerification.validQuery(parts[1], parts[2], parts[3])) {
                    String message = "VERIFY_RESULT " + parts[1] + " " + answering.query(parts[1], parts[2], parts[3]);
                    reply.accept(String.format(
                            "{\"level\":\"INFO\",\"message\":\"%s\",\"timestamp\":\"%s\"}",
                            escapeJson(message), Instant.now().toString()));
                }
                return;
            }
            if (trimmed.regionMatches(true, 0, BUILD + " ", 0, BUILD.length() + 1)) {
                String[] parts = trimmed.substring(BUILD.length() + 1).strip().split("\\s+");
                if (parts.length > 3) return;
                String state = parts[0];
                String token = null;
                String owner = null;
                for (int i = 1; i < parts.length; i++) {
                    if (parts[i].matches("request=[A-Za-z0-9_-]{1,64}") && token == null) {
                        token = parts[i].substring("request=".length());
                    } else if (parts[i].matches("owner=[A-Za-z0-9_-]{1,64}") && owner == null) {
                        owner = parts[i].substring("owner=".length());
                    } else return;
                }
                if (owner != null && token == null) return;
                if (state.equalsIgnoreCase("started") || state.equalsIgnoreCase("ok") || state.equalsIgnoreCase("failed")) {
                    java.util.function.BiPredicate<String, String> guarded = ownedBuild;
                    java.util.function.Consumer<String> listener = build;
                    boolean accepted;
                    if (guarded != null) accepted = guarded.test(owner, state);
                    else if (owner == null && listener != null) { listener.accept(state); accepted = true; }
                    else return;
                    // Acknowledgement follows the hold update; ok confirms scheduling, not admission.
                    if (token != null) reply.accept(String.format(
                            "{\"level\":\"INFO\",\"message\":\"%s\",\"timestamp\":\"%s\"}",
                            (accepted ? "BUILD_ACK " : "BUILD_REJECTED ") + token + " "
                                    + state.toLowerCase(java.util.Locale.ROOT)
                                    + (owner == null ? "" : " owner=" + owner), Instant.now().toString()));
                }
                return;
            }
            if (trimmed.equalsIgnoreCase(PENDING)) {
                var control = reloadControl;
                if (control != null) StatusReporter.info("Automatic reload: " + control.apply("status"));
                for (String reportLine : RestartLedger.digest()) {
                    StatusReporter.info(reportLine);
                }
                return;
            }
            if (trimmed.startsWith(SCAN + " ")) {
                String[] parts = trimmed.split("\\s+");
                if (parts.length != 2 || !parts[1].matches("request=[A-Za-z0-9_-]{1,64}")) return;
                String token = parts[1].substring(8);
                var session = verification;
                String sessionId = session == null ? "" : session.sessionId();
                String status = "unavailable", detail = "Scan completion is unavailable";
                int count = -1;
                try {
                    var complete = scanCompleter;
                    if (running && complete != null && !sessionId.isBlank()) {
                        int delivered = complete.getAsInt();
                        if (delivered >= 0 && running && verification == session) {
                            status = "queued"; count = delivered;
                            detail = "Scan events delivered; reload completion is not confirmed";
                        }
                    }
                } catch (RuntimeException failure) {
                    detail = "Scan did not complete: " + failure.getClass().getSimpleName();
                }
                String result = DoctorReport.scanResult(token, sessionId, status, detail, count);
                String message = "SCAN_RESULT " + token + " " + result;
                reply.accept(String.format("{\"level\":\"INFO\",\"message\":\"%s\",\"timestamp\":\"%s\"}",
                        escapeJson(message), Instant.now().toString()));
                return;
            }
            if (trimmed.equalsIgnoreCase(SCAN)) {
                Runnable scanning = scanner;
                if (scanning != null) scanning.run();
                return;
            }
            if (trimmed.equalsIgnoreCase(HEALTH)) {
                // The third question, and the plainest: how is this going. The
                // other two answer why a class did not reload and what still
                // needs a restart, and neither of them tells a developer whose
                // saves feel slow what a save actually costs on their machine,
                // or tells one who thinks nothing is reloading whether the
                // watcher ever saw their directory.
                java.util.function.Supplier<List<String>> answering = health;
                for (String reportLine : answering == null
                        ? SessionReport.lines(-1, 0, RestartLedger.size())
                        : answering.get()) {
                    StatusReporter.info(reportLine);
                }
                return;
            }
            if (!trimmed.regionMatches(true, 0, DIAGNOSE, 0, DIAGNOSE.length())) return;

            java.util.function.Function<String, List<String>> answering = diagnoser;
            if (answering == null) return;

            for (String reportLine : answering.apply(trimmed.substring(DIAGNOSE.length()).strip())) {
                StatusReporter.info(reportLine);
            }
        } catch (Exception e) {
            StatusReporter.warn("Could not answer " + trimmed + ": " + Failures.describe(e));
        }
    }

    /** Number of currently connected status clients (diagnostics/tests). */
    public int getClientCount() {
        return clients.size();
    }

    /** Existing timer only admits work; framework mutations run on the reload queue. */
    public Runnable scheduleOperationRepair(Runnable admission, long delayMillis) {
        var executor=heartbeatExecutor;
        if(!running||executor==null||executor.isShutdown())throw new java.util.concurrent.RejectedExecutionException("status timer stopped");
        var future=executor.schedule(admission,delayMillis,java.util.concurrent.TimeUnit.MILLISECONDS);
        return ()->future.cancel(false);
    }

    public void stop() {
        java.util.List<ClientConnection> active;
        synchronized (clients) {
            running = false;
            active = java.util.List.copyOf(clients);
            clients.clear();
        }
        var controller = liveConfig; liveConfig = null;
        if (controller != null) controller.close();
        StatusReporter.removeListener(this);
        if (heartbeatExecutor != null) {
            heartbeatExecutor.shutdownNow();
        }
        for (ClientConnection client : active) client.close();
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {}
        }
        synchronized (clients) {
            for (Socket socket : pending) try { socket.close(); } catch (IOException ignored) { }
            pending.clear();
        }
        if (publication != null) {
            try { publication.removeIfCurrent(); } catch (IOException ignored) { }
        }
    }

    @Override
    public void onEvent(String level, String message) {
        String json;
        if ("STRUCTURAL_RELOAD".equals(level)) {
            json = String.format(
                    "{\"level\":\"%s\",\"message\":\"%s\",\"timestamp\":\"%s\",\"type\":\"structural\"}",
                    escapeJson(level),
                    escapeJson(message),
                    Instant.now().toString()
            );
        } else {
            json = String.format(
                    "{\"level\":\"%s\",\"message\":\"%s\",\"timestamp\":\"%s\"}",
                    escapeJson(level),
                    escapeJson(message),
                    Instant.now().toString()
            );
        }
        broadcast(json);
    }

    private void checkWatcherHealth() {
        var watcher=doctorWatcher;
        if(watcher==null)return;
        reportWatcherHealth(watcher.checkHealth());
    }

    void reportWatcherHealth(com.onurkat.reclazz.watcher.WatcherHealth snapshot) {
        if(snapshot.state().equals(lastWatcherState))return;
        String previous=lastWatcherState;lastWatcherState=snapshot.state();
        if(snapshot.unhealthy()) {
            if(snapshot.state().equals("stopped"))
                RestartLedger.note("The file watcher", "it stopped during this session ("+snapshot.cause()+")");
            StatusReporter.error(snapshot.line());
        }
        else if(snapshot.state().equals("watching") && (previous.equals("stalled") || previous.equals("stopped")))
            StatusReporter.info("file watcher resumed");
    }

    private void sendHeartbeat() {
        if (clients.isEmpty()) return;
        String json = String.format(
                "{\"level\":\"HEARTBEAT\",\"message\":\"\",\"timestamp\":\"%s\"}",
                Instant.now().toString()
        );
        broadcast(json);
    }

    private void acceptClients() {
        while (running) {
            try {
                Socket clientSocket = serverSocket.accept();

                synchronized (clients) {
                    if (!running || pending.size() >= MAX_CLIENTS) {
                        clientSocket.close();
                        continue;
                    }
                    pending.add(clientSocket);
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                Thread handshake = new Thread(() -> authenticate(clientSocket, deadline), "Reclazz-StatusAuth");
                handshake.setDaemon(true);
                handshake.start();

            } catch (SocketTimeoutException e) {
                // Expected, accept() timed out, loop back to check running flag
            } catch (IOException e) {
                if (running) {
                    StatusReporter.error("StatusServer accept error: " + Failures.describe(e));
                }
            } catch (Throwable t) {
                // Anything that is not a socket problem cost this one
                // connection, and the loop goes round again. It used to end the
                // thread while the ServerSocket stayed bound, so the port file
                // pointed at a port that was open and that nobody was accepting
                // on: the IDE's reconnect found something to connect to,
                // forever, and never got in.
                if (running) {
                    StatusReporter.warn("A status client could not be accepted: "
                            + Failures.describe(t)
                            + ". The status server is still listening.");
                }
            }
        }

        // Reached only when running went false, which is the shutdown hook.
        // Anything else that gets here has ended the one way into this agent.
        if (running) {
            Supervised.stoppedUnexpectedly("The status server",
                    "The IDE cannot connect to this agent until the application is restarted. "
                            + "Reloading itself is unaffected.");
        }
    }

    private void authenticate(Socket socket, long deadline) {
        boolean admitted = false;
        try {
            // Read exactly one fixed-size ASCII frame without buffering later commands.
            byte[] frame = new byte[5 + 64 + 1];
            var input = socket.getInputStream();
            int offset = 0;
            while (offset < frame.length) {
                long left = deadline - System.nanoTime();
                if (left <= 0) return;
                socket.setSoTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(left)));
                int n = input.read(frame, offset, frame.length - offset);
                if (n < 0) return;
                for (int i = offset; i < offset + n; i++)
                    if (frame[i] == '\n' && i != frame.length - 1) return;
                offset += n;
            }
            String line = new String(frame, java.nio.charset.StandardCharsets.US_ASCII);
            if (!line.matches("AUTH [0-9a-f]{64}\\n")
                    || !MessageDigest.isEqual(credential, HexFormat.of().parseHex(line, 5, 69))) return;
            socket.setSoTimeout(0);
            synchronized (clients) {
                clients.removeIf(client -> client.socket.isClosed());
                if (!running || clients.size() >= MAX_CLIENTS) return;
                ClientConnection conn = new ClientConnection(socket);
                String welcomeJson = String.format(
                        "{\"level\":\"CONNECTED\",\"message\":\"%s\",\"timestamp\":\"%s\","
                                + "\"version\":%d,\"agent\":\"%s\"}",
                        escapeJson("Agent status server connected"),
                        Instant.now().toString(),
                        PROTOCOL_VERSION,
                        escapeJson(AgentVersion.get())
                );
                conn.send(welcomeJson);
                clients.add(conn);
                conn.start();
                admitted = true;
            }
        } catch (IOException ignored) {
            // No protocol output to a client that did not authenticate.
        } finally {
            pending.remove(socket);
            if (!admitted) {
                try { socket.close(); } catch (IOException ignored) { }
                if (running && authNotice.compareAndSet(false, true))
                    StatusReporter.info("Status connection closed. Use a Reclazz tool supporting protocol 2 and its private port file.");
            }
        }
    }

    private void broadcast(String jsonLine) {
        List<ClientConnection> dead = new java.util.ArrayList<>();
        for (ClientConnection client : clients) {
            try {
                if (!client.send(jsonLine)) {
                    dead.add(client);
                }
            } catch (Throwable t) {
                dead.add(client);
            }
        }
        for (ClientConnection d : dead) {
            try {
                d.close();
            } catch (Throwable ignored) {
                // Closing a connection that is already gone is not news, and
                // this runs on the heartbeat's thread: a throw here used to
                // end the schedule for the rest of the session.
            }
        }
        clients.removeAll(dead);
    }

    private static final int MAX_MESSAGE_LENGTH = 4096;
    private static final int MAX_COMMAND_LENGTH = 512;
    private static final int MAX_CONFIG_COMMAND_LENGTH = 4096;
    private static final String DIAGNOSE = "DIAGNOSE";
    private static final String PENDING = "PENDING";
    private static final String HEALTH = "HEALTH";
    private static final String SCAN = "SCAN";

    /**
     * Package-private rather than private: what this returns is the line the
     * IDE parses, and a DIAGNOSE argument comes back inside it, so the
     * escaping is the thing that keeps a client from writing a status line of
     * its own choosing. StatusSocketSurfaceTest is what holds it to that.
     */
    /**
     * The encoding this socket speaks, on both ends and whatever the machine.
     *
     * <p>It carries the agent's own words to the IDE: class names, file paths,
     * the text of a failure. Both sides used to build their streams with no
     * charset, which means the default one, and the two are different JVMs.
     * The application's may be anything its start script chose, and SAP
     * Commerce installations do choose: with {@code -Dfile.encoding=ISO-8859-1}
     * on the server, "Reloaded com.acme.Siparis (Masaustu)" with its Turkish
     * letters intact left the agent as ISO-8859-1 and arrived in the IDE, whose
     * JVM is UTF-8, as "Sipari?" and "Masa\uFFFDst\uFFFD". Measured, not feared.
     *
     * <p>A protocol between two processes needs a stated encoding, so this is
     * it, in one place at each end.
     */
    static java.io.Writer writerFor(java.io.OutputStream out) {
        return new java.io.OutputStreamWriter(out, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** The same, for what a client sends. */
    static java.io.Reader readerFor(java.io.InputStream in) {
        return new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8);
    }

    static String escapeJson(String value) {
        if (value == null) return "";
        if (value.length() > MAX_MESSAGE_LENGTH) {
            value = value.substring(0, MAX_MESSAGE_LENGTH) + "...(truncated)";
        }
        StringBuilder sb = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    /**
     * One connected client. Writes happen on the client's OWN thread via a
     * bounded queue: a slow or hung reader must never stall the caller.
     *
     * Before this, {@code send} wrote and flushed synchronously on whatever
     * thread emitted the event, including the reload thread. A client that
     * stopped reading (suspended IDE, hung debugger) filled the TCP window
     * and blocked the entire hot-reload pipeline indefinitely.
     */
    private class ClientConnection {
        /**
         * Bounded on purpose: status events are advisory. A client that
         * cannot keep up drops events rather than growing the heap.
         */
        private static final int QUEUE_CAPACITY = 1000;

        final Socket socket;
        final PrintWriter writer;
        private final java.util.concurrent.BlockingQueue<String> outbox =
                new java.util.concurrent.ArrayBlockingQueue<>(QUEUE_CAPACITY);
        private final Thread writerThread;
        private volatile boolean alive = true;
        private final java.util.concurrent.atomic.AtomicLong dropped =
                new java.util.concurrent.atomic.AtomicLong();

        ClientConnection(Socket socket) throws IOException {
            this.socket = socket;
            this.writer = new PrintWriter(writerFor(socket.getOutputStream()), true);
            this.writerThread = new Thread(this::drainLoop, "Reclazz-StatusWriter");
            this.writerThread.setDaemon(true);
        }

        void start() {
            writerThread.start();

            Thread readerThread = new Thread(this::readLoop, "Reclazz-StatusReader");
            readerThread.setDaemon(true);
            readerThread.start();
        }

        /**
         * Clients speak only to ask a question. The loop ends when they close,
         * which is also how the connection is noticed as gone.
         */
        private void readLoop() {
            try (java.io.Reader reader = new java.io.BufferedReader(
                    readerFor(socket.getInputStream()))) {
                String line;
                while (alive && (line = readBoundedLine(reader)) != null) {
                    handleCommand(line, this::send);
                }
            } catch (Exception closed) {
                // A client that went away is not an error worth reporting.
            }
            // Reached on end of stream, on an over-long line, and on any
            // read failure alike: the client is gone or is not speaking the
            // protocol, and either way the connection is done.
            close();
        }

        /**
         * One line, or null when the client has closed or has sent more than
         * a command can be without ending it.
         *
         * <p>{@code BufferedReader.readLine} keeps reading until it sees a line
         * end, holding everything so far, and the size check in
         * {@link #handleCommand} runs only after that. A client that never
         * sends the newline could make this JVM, which is the developer's
         * application server, hold as many bytes as it cared to send. The
         * socket is loopback-only, so the client is a process on the same
         * machine, and that is still not a process this agent should let
         * fill the application's heap. Read a character at a time, stop one
         * past the cap, and let the caller drop the connection.
         */
        private String readBoundedLine(java.io.Reader reader) throws IOException {
            StringBuilder line = new StringBuilder(64);
            int c;
            while ((c = reader.read()) != -1) {
                if (c == '\n') return line.toString();
                if (c == '\r') continue;
                if (line.length() >= MAX_CONFIG_COMMAND_LENGTH) return null;
                if (line.length() >= MAX_COMMAND_LENGTH && !line.toString().stripLeading().startsWith(CONFIG+" ")) return null;
                line.append((char) c);
            }
            return line.length() == 0 ? null : line.toString();
        }

        private void drainLoop() {
            try {
                while (alive) {
                    String line = outbox.poll(1, TimeUnit.SECONDS);
                    if (line == null) continue;
                    writer.println(line);
                    writer.flush();
                    if (writer.checkError()) {
                        alive = false;
                        return;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                alive = false;
            }
        }

        /**
         * Enqueue without blocking.
         *
         * @return false when the connection is dead (the caller drops it);
         *         a full queue is NOT fatal, the event is dropped instead.
         */
        boolean send(String line) {
            if (!alive) return false;
            if (!outbox.offer(line)) {
                long n = dropped.incrementAndGet();
                if (n == 1 || n % 1000 == 0) {
                    StatusReporter.warn("Status client is not keeping up, dropped "
                            + Plural.of(n, "event")
                            + ". Reload is unaffected.");
                }
            }
            return true;
        }

        void close() {
            alive = false;
            writerThread.interrupt();
            try { socket.close(); } catch (Exception ignored) {}
            try { writer.close(); } catch (Exception ignored) {}
        }
    }
}
