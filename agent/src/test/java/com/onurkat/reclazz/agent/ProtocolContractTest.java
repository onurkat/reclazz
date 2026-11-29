/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.agent;

import com.onurkat.reclazz.e2e.harness.StatusTestClient;

import com.onurkat.reclazz.AgentSources;
import com.onurkat.reclazz.ui.StatusReporter;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * docs/protocol.md is what a client other than the plugin is written
 * against, so it has to say what the code does: the fields the JSON lines
 * carry, the levels they use, and the commands the socket answers.
 */
class ProtocolContractTest {
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path statusDirectory;

    @Test void doctorWatcherStateIncludesStalled() throws Exception {
        assertTrue(doc().contains("`watcherState` is starting, watching, stalled, stopped or unavailable."));
    }

    private static String doc() throws IOException {
        Path root = AgentSources.root().getParent().getParent().getParent().getParent();
        return Files.readString(root.resolve("docs/protocol.md"));
    }

    private static Set<String> tableColumn(String doc, String heading) {
        // First-column entries, in backticks, of the table under the heading.
        int start = doc.indexOf(heading);
        assertTrue(start >= 0, "docs/protocol.md has no section " + heading);
        int end = doc.indexOf("\n## ", start + 1);
        String section = doc.substring(start, end < 0 ? doc.length() : end);
        Set<String> names = new TreeSet<>();
        Matcher m = Pattern.compile("^\\| `([^`]+)` \\|", Pattern.MULTILINE).matcher(section);
        while (m.find()) names.add(m.group(1));
        return names;
    }

    @Test
    void theFieldsTheServerEmitsAreTheDocumentedOnes() throws IOException {
        Set<String> documented = tableColumn(doc(), "## The stream");
        Set<String> emitted = new TreeSet<>();
        String server = Files.readString(AgentSources.root().resolve("com/onurkat/reclazz/agent/StatusServer.java"));
        Matcher m = Pattern.compile("\\\\\"([a-z]+)\\\\\":").matcher(server);
        while (m.find()) emitted.add(m.group(1));
        assertEquals(documented, emitted, "docs/protocol.md and StatusServer disagree about the JSON fields");
    }

    @Test
    void everyLevelTheReporterUsesIsDocumented() throws IOException {
        String doc = doc();
        List<String> seen = new CopyOnWriteArrayList<>();
        StatusReporter.StatusListener listener = (level, message) -> seen.add(level);
        StatusReporter.addListener(listener);
        try {
            StatusReporter.info("i");
            StatusReporter.success("s");
            StatusReporter.warn("w");
            StatusReporter.error("e");
            StatusReporter.reload("demo.A", 1);
            StatusReporter.structuralReload("demo.B", 1, "v1");
            StatusReporter.compile("A.java", 1);
        } finally {
            StatusReporter.removeListener(listener);
        }
        for (String level : new TreeSet<>(seen)) {
            assertTrue(doc.contains("`" + level + "`"), level + " is emitted and not documented");
        }
        for (String level : List.of("CONNECTED", "HEARTBEAT")) {
            assertTrue(doc.contains("`" + level + "`"), level + " is emitted by the server and not documented");
        }
    }

    @Test
    void theCommandsAreTheDocumentedOnes() throws IOException {
        Set<String> documented = new TreeSet<>();
        for (String entry : tableColumn(doc(), "## Commands")) documented.add(entry.split(" ")[0]);
        Set<String> served = new TreeSet<>();
        String server = Files.readString(AgentSources.root().resolve("com/onurkat/reclazz/agent/StatusServer.java"));
        Matcher m = Pattern.compile("private static final String ([A-Z]+) = \"([A-Z]+)\";").matcher(server);
        while (m.find()) served.add(m.group(2));
        assertEquals(documented, served, "docs/protocol.md and StatusServer disagree about the commands");
    }
    @Test
    void namedBuildReceiptsMatchTheDocumentedContract() throws IOException {
        String doc = doc();
        assertTrue(doc.contains("[owner=<token>]"));
        assertTrue(doc.contains("BUILD_ACK <token> <state> owner=<owner>"));
        assertTrue(doc.contains("BUILD_REJECTED <token> <state> owner=<owner>"));
        StatusServer server = new StatusServer(0, null);
        server.setOwnedBuildListener((owner, state) -> "alice".equals(owner));
        var replies = new java.util.ArrayList<String>();
        server.handleCommand("BUILD started request=r1 owner=alice", replies::add);
        server.handleCommand("BUILD started request=r2 owner=bob", replies::add);
        assertTrue(replies.get(0).contains("BUILD_ACK r1 started owner=alice"));
        assertTrue(replies.get(1).contains("BUILD_REJECTED r2 started owner=bob"));
    }
    @Test void doctorContractDocumentsTheBoundedEvidence() throws IOException {
        String text=doc();
        for(String part:List.of("DOCTOR <token>","DOCTOR_RESULT <token>","watchSampleTruncated","workingDirectory","buildOwnershipSupported","reloadConfirmed"))
            assertTrue(text.contains(part),part);
    }

    @Test void buildAdmissionDocumentsAutomaticActionsAndAlreadyAdmittedWork() throws IOException {
        String text = doc().replaceAll("\\s+", " ");
        for (String part : List.of(
                "A BUILD hold blocks admission of class files and of automatic actions",
                "source compilation and resource or platform callbacks",
                "actions are coalesced by key",
                "admitted in order after the owner's BUILD ok, unless a manual pause is still active",
                "Work admitted before the hold may finish; nothing is atomic or rolled back",
                "held class-file count, automatic action count and start time"))
            assertTrue(text.contains(part), part);
        assertFalse(text.contains("BUILD holds retain their existing class-file scope"));
    }

    @Test void reloadControlRequiresValidCorrelationAndDocumentsItsReceipt() throws IOException {
        assertTrue(doc().contains("RELOAD <action> request=<token>"));
        assertTrue(doc().contains("RELOAD_STATE <token> <action>"));
        var server = new StatusServer(0, null);
        var replies = new java.util.ArrayList<String>();
        var calls = new java.util.ArrayList<String>();
        server.handleCommand("RELOAD pause request=a", replies::add);
        assertTrue(replies.isEmpty());
        server.setReloadControl(action -> { calls.add(action); return "paused=true pendingClasses=2 pendingActions=0 buildHold=named"; });
        for (String invalid : List.of("RELOAD pause", "RELOAD stop request=a", "RELOAD pause request=a extra",
                "RELOAD pause request=bad!", "RELOAD pause owner=a", "RELOAD resume request="))
            server.handleCommand(invalid, replies::add);
        assertTrue(calls.isEmpty());
        for (String action : List.of("pause", "resume", "status")) {
            server.handleCommand("RELOAD " + action + " request=a", replies::add);
            assertTrue(replies.get(replies.size()-1).contains("RELOAD_STATE a " + action + " paused=true"));
        }
        assertEquals(List.of("pause", "resume", "status"), calls);
    }

    @Test void webappCommandAnswersOnlyTheRequesterOnceAndIgnoresMalformedLines() throws Exception {
        for (String required : List.of("WEBAPP list request=<token>", "WEBAPP reload <path> request=<token>",
                "WEBAPP_RESULT <token>", "sessionsEnded", "`refused`", "`busy`", "`unknown`"))
            assertTrue(doc().contains(required), required);
        var server = new StatusServer(0, null);
        var replies = new java.util.concurrent.CopyOnWriteArrayList<String>();
        server.handleCommand("WEBAPP list request=a", replies::add);
        assertEquals(1, replies.size());
        assertTrue(replies.get(0).contains("WEBAPP_RESULT a ") && replies.get(0).contains("unavailable"), replies.get(0));
        var calls = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var release = new java.util.concurrent.CountDownLatch(1);
        server.setWebapps(() -> "{}", path -> {
            calls.add(path);
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return "{\"status\":\"ok\"}";
        });
        replies.clear();
        for (String invalid : List.of("WEBAPP reload /store", "WEBAPP reload store request=a", "WEBAPP reload /a b request=a",
                "WEBAPP restart /store request=a", "WEBAPP reload /store request=bad!", "WEBAPP list", "WEBAPP list extra request=a"))
            server.handleCommand(invalid, replies::add);
        assertTrue(calls.isEmpty());
        assertTrue(replies.isEmpty(), replies.toString());
        server.handleCommand("WEBAPP reload /store request=r1", replies::add);
        assertTrue(replies.isEmpty(), "the answer comes when the reload is over, and the reader is not held");
        release.countDown();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (replies.isEmpty() && System.nanoTime() < until) Thread.sleep(10);
        assertEquals(List.of("/store"), calls);
        assertEquals(1, replies.size());
        assertTrue(replies.get(0).contains("WEBAPP_RESULT r1 {\\\"status\\\":\\\"ok\\\"}"), replies.get(0));
    }

    @Test void scanCompletionGrammarAndMeaningAreDocumented() throws Exception {
        String text=doc();
        for(String required:List.of("SCAN [request=<token>]", "SCAN_RESULT <token> <json>",
                "scanCompletionSupported", "enqueued", "Coalesced", "not completed compilation/reload"))
            assertTrue(text.contains(required),required);
        var server=new StatusServer(0,null);var replies=new java.util.ArrayList<String>();
        server.handleCommand("SCAN request=unavailable",replies::add);
        assertEquals(1,replies.size());assertTrue(replies.get(0).contains("SCAN_RESULT unavailable"));
        assertTrue(replies.get(0).contains("unavailable"));assertFalse(replies.get(0).contains("enqueued"));
    }

    @Test void configCommandRepliesWhenControllerUnavailable() {
        var server=new StatusServer(0,null);var replies=new java.util.ArrayList<String>();
        server.handleCommand("CONFIG GET live1",replies::add);
        assertEquals(1,replies.size(),"valid CONFIG request must get a correlated reply");
        assertTrue(replies.get(0).contains("CONFIG live1 ERROR unavailable"));
    }

    @Test void pendingConfigKeepsItsTerminalConflictCorrelation()throws Exception {
        var config=com.onurkat.reclazz.config.AgentConfig.parse(null);var admitted=new java.util.concurrent.CountDownLatch(1);var finish=new java.util.concurrent.CompletableFuture<Void>();var publish=new java.util.concurrent.atomic.AtomicReference<Runnable>();
        try(var controller=new LiveConfigController(config,true,(key,target,commit)->{publish.set(commit);admitted.countDown();return finish;},20)){
            var first=java.util.concurrent.CompletableFuture.supplyAsync(()->controller.reply("CONFIG SET first base=0 autoCompile=true",20));assertTrue(admitted.await(2,java.util.concurrent.TimeUnit.SECONDS));
            var server=new StatusServer(0,null);server.setLiveConfig(controller);var replies=new java.util.concurrent.CopyOnWriteArrayList<String>();server.handleCommand("CONFIG SET second base=0 autoImpex=true",replies::add);
            assertEquals(1,replies.size());assertTrue(replies.get(0).contains("CONFIG second PENDING rev=0"));assertTrue(first.get(2,java.util.concurrent.TimeUnit.SECONDS).contains("PENDING"));
            publish.get().run();finish.complete(null);long end=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(2);while(replies.size()<2&&System.nanoTime()<end)Thread.sleep(10);
            assertEquals(2,replies.size());assertTrue(replies.get(1).contains("CONFIG second CONFLICT rev=1"));assertFalse(config.isAutoImpex());assertTrue(config.isAutoCompile());
        }
    }

    @Test void configGrammarAndPendingResultsAreDocumented()throws Exception {
        String text=doc();for(String part:List.of("CONFIG GET <id>","CONFIG SET <id> base=<rev>","live=<keys>","watchExtensions.sha256","same request id","PENDING","requester-only"))assertTrue(text.contains(part),part);
    }

    @Test void namedScopeEvidenceAndLimitsAreDocumented()throws Exception {
        String text=doc();for(String part:List.of("watchExtensions=a;b","loadedUninstrumented","unwatchable","unknown_extension","4096 for CONFIG","3500 characters","capture-only retransform","codegen fence"))assertTrue(text.contains(part),part);
    }
    @Test void configSocketAcceptsBoundedNamedListsOver512Characters()throws Exception {
        var config=com.onurkat.reclazz.config.AgentConfig.parse("watchExtensions=a");
        var names=new java.util.TreeSet<String>();for(int i=0;i<80;i++)names.add("syntheticExtension"+i);names.add("a");
        try(var controller=new LiveConfigController(config,names,(key,target,publish)->{publish.accept(target);return java.util.concurrent.CompletableFuture.completedFuture(null);})){
            var port=statusDirectory.resolve("port");var server=new StatusServer(0,port);server.setLiveConfig(controller);server.start();
            try(var socket=StatusTestClient.connect(port)){
                socket.setSoTimeout(3000);var reader=new java.io.BufferedReader(StatusServer.readerFor(socket.getInputStream()));assertTrue(reader.readLine().contains("CONNECTED"));
                String command="CONFIG SET named base=0 watchExtensions="+String.join(";",names);assertTrue(command.length()>512&&command.length()<4096);
                socket.getOutputStream().write((command+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));socket.getOutputStream().flush();
                assertTrue(reader.readLine().contains("CONFIG named OK rev=1"));assertEquals(names,config.getWatchExtensions());
            }finally{server.stop();java.nio.file.Files.deleteIfExists(port);}
        }
    }

}
