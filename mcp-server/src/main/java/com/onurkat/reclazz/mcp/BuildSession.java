/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.mcp;

import com.onurkat.reclazz.protocol.StatusEndpoint;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** A receipt barrier on one connection; never reconnect to a different agent mid-build. */
final class BuildSession implements AutoCloseable {
    private static final com.google.gson.Gson STRICT_JSON = new com.google.gson.GsonBuilder()
            .setStrictness(com.google.gson.Strictness.STRICT).create();
    private final Socket socket;
    private final BufferedReader in;
    private final int timeoutMs;
    private final String owner;
    private RequestCancellation cancellation;

    private BuildSession(Socket socket, int timeoutMs, String owner) throws IOException {
        this.socket = socket;
        this.timeoutMs = timeoutMs;
        this.owner = owner;
        this.in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
    }

    static BuildSession open(Map<String, String> opts) throws IOException {
        return open(opts, null, 0);
    }

    static BuildSession open(Map<String, String> opts, RequestCancellation cancellation, long until) throws IOException {
        String owner = opts.getOrDefault("owner", UUID.randomUUID().toString());
        if (!validOwner(owner)) throw new IOException("owner must be 1-64 ASCII letters, digits, _ or -");
        AgentSocket.Result address = new AgentSocket.Result();
        StatusEndpoint endpoint = AgentSocket.resolveEndpoint(opts, address);
        if (address.reason != null) throw new IOException(address.reason);
        int timeout = 5000;
        if (opts.containsKey("timeoutMs")) {
            try { timeout = Integer.parseInt(opts.get("timeoutMs")); }
            catch (NumberFormatException e) { throw new IOException("Invalid timeoutMs", e); }
        }
        if (timeout < 1 || timeout > 60000) throw new IOException("timeoutMs must be between 1 and 60000");
        Socket socket = new Socket();
        try {
            if (cancellation != null) cancellation.attach(socket);
            socket.connect(new InetSocketAddress("127.0.0.1", address.port), until == 0 ? timeout : remainingMillis(until));
            endpoint.authenticate(socket.getOutputStream());
            BuildSession session = new BuildSession(socket, timeout, owner);
            session.cancellation = cancellation;
            JsonObject hello;
            try {
                hello = session.read(until == 0 ? session.deadline() : until);
                var level = hello.get("level"); var agent = hello.get("agent"); var version = hello.get("version");
                if (level == null || !level.isJsonPrimitive() || !level.getAsJsonPrimitive().isString() || !"CONNECTED".equals(level.getAsString())
                        || agent == null || !agent.isJsonPrimitive() || !agent.getAsJsonPrimitive().isString() || agent.getAsString().isBlank()
                        || version == null || !version.isJsonPrimitive() || !version.getAsJsonPrimitive().isNumber() || !Integer.toString(endpoint.protocol()).equals(version.getAsString()))
                    throw new IOException("No valid Java agent handshake");
            } catch (IOException | RuntimeException invalid) {
                throw new IOException("Invalid Java agent handshake", invalid);
            }
            McpTarget.verifyProject(opts, socket, session.in, until == 0 ? session.deadline() : until);
            return session;
        } catch (IOException | RuntimeException e) {
            socket.close();
            if (cancellation != null) cancellation.detach(socket);
            throw new IOException("Cannot open build session: " + (e instanceof java.net.ConnectException ? "cannot reach the Java agent on 127.0.0.1:" + address.port : e.getMessage()), e);
        }
    }

    static boolean validOwner(String owner) {
        return owner != null && owner.matches("[A-Za-z0-9_-]{1,64}");
    }

    static boolean validState(String state) {
        return state != null && Set.of("started", "ok", "failed").contains(state);
    }

    void signal(String state) throws IOException {
        if (!validState(state)) throw new IOException("state must be started, ok or failed");
        String token = UUID.randomUUID().toString();
        socket.getOutputStream().write(("BUILD " + state + " request=" + token + " owner=" + owner + "\n")
                .getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        long deadline = deadline();
        try {
            while (true) {
                JsonObject event = read(deadline);
                if (!"INFO".equals(text(event, "level"))) continue;
                String suffix = token + " " + state + " owner=" + owner;
                if (("BUILD_ACK " + suffix).equals(text(event, "message"))) return;
                if (("BUILD_REJECTED " + suffix).equals(text(event, "message"))) {
                    throw new IOException("Build ownership rejected; another hold is active or this owner has not started");
                }
            }
        } catch (IOException | RuntimeException e) {
            throw new IOException("BUILD " + state + " was not acknowledged; do not assume build/reload success", e);
        }
    }

    static boolean validReloadAction(String action) {
        return action != null && Set.of("pause", "resume", "status").contains(action);
    }

    JsonObject reloadControl(String action) throws IOException {
        if (!validReloadAction(action)) throw new IOException("action must be pause, resume or status");
        String token = UUID.randomUUID().toString();
        socket.getOutputStream().write(("RELOAD " + action + " request=" + token + "\n").getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        String prefix = "RELOAD_STATE " + token + " " + action + " ";
        long until = deadline();
        try {
            while (true) {
                JsonObject event = read(until);
                if (!"INFO".equals(text(event, "level"))) continue;
                String message = text(event, "message");
                if (!message.startsWith(prefix)) continue;
                var match = java.util.regex.Pattern.compile(
                        "paused=(true|false) pendingClasses=([0-9]+) pendingActions=([0-9]+) buildHold=(none|named|legacy)")
                        .matcher(message.substring(prefix.length()));
                if (!match.matches()) throw new IOException("Malformed reload control state");
                boolean paused = Boolean.parseBoolean(match.group(1));
                if (action.equals("pause") && !paused || action.equals("resume") && paused)
                    throw new IOException("Reload state contradicts requested action");
                JsonObject result = ToolContracts.operation("acknowledged",
                        "Admission state at acknowledgement; already admitted work may finish. Resume never releases BUILD holds. Reload completion is not confirmed.");
                result.addProperty("action", action);
                result.addProperty("paused", paused);
                result.addProperty("pendingClasses", Integer.parseInt(match.group(2)));
                result.addProperty("pendingActions", Integer.parseInt(match.group(3)));
                result.addProperty("buildHold", match.group(4));
                return result;
            }
        } catch (IOException | RuntimeException e) {
            throw new IOException("Reload control not confirmed; state may have changed. Query status before retrying.", e);
        }
    }

    static boolean validWebappPath(String path) {
        return path == null || path.matches("/|(/[A-Za-z0-9._~-]{1,64}){1,4}");
    }

    /** The agent waits up to 120 s for the container; the answer may need a little longer to arrive. */
    static final long WEBAPP_RELOAD_WAIT_MS = 130_000;

    /** Lists web applications (path null) or reloads one; the agent's answer, unchanged. */
    JsonObject webapp(String path) throws IOException {
        if (!validWebappPath(path)) throw new IOException("path must be / or a context path such as /yacceleratorstorefront");
        String token = UUID.randomUUID().toString();
        String command = path == null ? "WEBAPP list request=" + token : "WEBAPP reload " + path + " request=" + token;
        socket.getOutputStream().write((command + "\n").getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        String prefix = "WEBAPP_RESULT " + token + " ";
        long until = path == null ? deadline() : System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WEBAPP_RELOAD_WAIT_MS);
        try {
            while (true) {
                JsonObject event = read(until);
                if (!"INFO".equals(text(event, "level"))) continue;
                String message = text(event, "message");
                if (!message.startsWith(prefix)) continue;
                JsonObject result = STRICT_JSON.fromJson(message.substring(prefix.length()), JsonObject.class);
                if (result == null || !result.has("status") || !result.get("status").isJsonPrimitive())
                    throw new IOException("Malformed web application result");
                return result;
            }
        } catch (IOException | RuntimeException e) {
            throw new IOException(path == null ? "Web application list not received"
                    : "Reload of " + path + " not confirmed; it may still finish. Ask for the list before retrying.", e);
        }
    }

    JsonObject scan() throws IOException {
        JsonObject evidence = doctor();
        if (!"observed".equals(text(evidence, "status"))
                || !evidence.has("scanCompletionSupported") || !evidence.get("scanCompletionSupported").getAsBoolean()
                || text(evidence, "sessionId").isBlank())
            throw new IOException("The Java agent does not advertise SCAN completion support; use a matching version");
        String session = text(evidence, "sessionId");
        String token = UUID.randomUUID().toString();
        socket.getOutputStream().write(("SCAN request=" + token + "\n").getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        String prefix = "SCAN_RESULT " + token + " ";
        long until = deadline();
        try {
            while (true) {
                JsonObject event = read(until);
                String message = text(event, "message");
                if (!"INFO".equals(text(event, "level")) || !message.startsWith(prefix)) continue;
                JsonObject result = STRICT_JSON.fromJson(message.substring(prefix.length()), JsonObject.class);
                for (String field : Set.of("requestId", "sessionId", "status", "detail")) {
                    var value = result.get(field);
                    if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
                        throw new IOException("Malformed SCAN result " + field);
                }
                if (!token.equals(text(result, "requestId")) || !session.equals(text(result, "sessionId")))
                    throw new IOException("SCAN result request/session mismatch");
                var confirmed = result.get("reloadConfirmed");
                if (confirmed == null || !confirmed.isJsonPrimitive() || !confirmed.getAsJsonPrimitive().isBoolean()
                        || confirmed.getAsBoolean()) throw new IOException("SCAN cannot confirm reload");
                if (!"queued".equals(text(result, "status"))) throw new IOException("Scan completion unavailable: " + text(result, "detail"));
                var count = result.get("enqueued");
                if (count == null || !count.isJsonPrimitive() || !count.getAsJsonPrimitive().isNumber()
                        || !count.getAsString().matches("[0-9]{1,9}")) throw new IOException("Invalid SCAN event count");
                return result;
            }
        } catch (IOException | RuntimeException failure) {
            throw new IOException("SCAN completion not confirmed; reload outcome remains separate", failure);
        }
    }

    JsonObject doctor() throws IOException {
        String token = UUID.randomUUID().toString();
        socket.getOutputStream().write(("DOCTOR " + token + "\n").getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        String prefix = "DOCTOR_RESULT " + token + " ";
        long until = deadline();
        try {
            while (true) {
                JsonObject event = read(until);
                if (!"INFO".equals(text(event, "level"))) continue;
                String message = text(event, "message");
                if (!message.startsWith(prefix)) continue;
                return DoctorResult.parse(message.substring(prefix.length()), token);
            }
        } catch (IOException | RuntimeException e) {
            throw new IOException("Doctor evidence unavailable: no valid correlated response; check the endpoint and matching Java agent version", e);
        }
    }

    static boolean validVerification(String name, String hash) {
        return validClassName(name) && hash != null && hash.matches("[0-9a-f]{64}");
    }

    static boolean validClassName(String name) {
        return name != null && name.length() <= 256
                && name.codePoints().noneMatch(Character::isIdentifierIgnorable)
                && name.matches("[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*(\\.[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*)*");
    }

    JsonObject verify(String name, String hash) throws IOException {
        return verify(name, hash, deadline());
    }

    JsonObject verify(String name, String hash, long until) throws IOException {
        remainingMillis(until);
        if (!validVerification(name, hash)) throw new IOException("Expected className and lower-case SHA-256");
        String token = UUID.randomUUID().toString();
        socket.getOutputStream().write(("VERIFY " + token + " " + name + " " + hash + "\n")
                .getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        String prefix = "VERIFY_RESULT " + token + " ";

        try {
            while (true) {
                JsonObject event = read(until);
                String message = text(event, "message");
                if (!"INFO".equals(text(event, "level")) || !message.startsWith(prefix)) continue;
                return verificationResult(message.substring(prefix.length()), token, name, hash);
            }
        } catch (IOException | RuntimeException e) {
            throw new IOException("Reload not verified: no valid correlated receipt", e);
        }
    }

    static JsonObject verificationResult(String json, String token, String name, String hash) throws IOException {
        JsonObject result = JsonParser.parseString(json).getAsJsonObject();
        for (String field : Set.of("requestId", "sessionId", "className", "expectedSha256",
                "observedSha256", "status", "source", "detail", "completedAt")) {
            if (!result.has(field) || !result.get(field).isJsonPrimitive()
                    || !result.getAsJsonPrimitive(field).isString()) throw new IOException("Invalid VERIFY field: " + field);
        }
        String status = text(result, "status");
        if (!token.equals(text(result, "requestId")) || !name.equals(text(result, "className"))
                || !hash.equals(text(result, "expectedSha256")) || text(result, "sessionId").isBlank()
                || !Set.of("applied", "failed", "unverified", "running", "mismatch", "not_observed").contains(status)) {
            throw new IOException("Uncorrelated VERIFY result");
        }
        if (status.equals("applied") && (!hash.equals(text(result, "observedSha256"))
                || text(result, "completedAt").isBlank())) throw new IOException("Incomplete applied receipt");
        return result;
    }

    private static int remainingMillis(long until) throws IOException {
        long remaining = until - System.nanoTime();
        if (remaining <= 0) throw new IOException("Verification deadline exceeded");
        return (int) Math.max(1, Math.min(60000, TimeUnit.NANOSECONDS.toMillis(remaining)));
    }

    private long deadline() { return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs); }

    private JsonObject read(long deadline) throws IOException { return read(socket, in, deadline); }

    static JsonObject read(Socket socket, BufferedReader in, long deadline) throws IOException {
        StringBuilder line = new StringBuilder();
        while (line.length() < 16384) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new IOException("Java agent acknowledgement timed out");
            socket.setSoTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
            int c = in.read();
            if (c < 0) throw new IOException("Java agent disconnected");
            if (c == '\n') {
                try {
                    JsonObject result = STRICT_JSON.fromJson(line.toString(), JsonObject.class);
                    if (result == null) throw new IOException("Invalid Java agent response");
                    return result;
                }
                catch (RuntimeException e) { throw new IOException("Invalid Java agent response", e); }
            }
            line.append((char) c);
        }
        throw new IOException("Java agent response exceeds size limit");
    }

    private static String text(JsonObject object, String key) {
        return object.has(key) ? object.get(key).getAsString() : "";
    }

    @Override public void close() throws IOException {
        try { socket.close(); }
        finally { if (cancellation != null) cancellation.detach(socket); }
    }
}
