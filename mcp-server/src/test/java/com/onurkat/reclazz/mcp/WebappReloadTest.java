/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WebappReloadTest {
    static void reply(PrintWriter out, String token, String json) {
        JsonObject event = new JsonObject();
        event.addProperty("level", "INFO");
        event.addProperty("message", "WEBAPP_RESULT " + token + " " + json);
        out.println(event);
    }

    static String token(String command) {
        return command.substring(command.lastIndexOf("request=") + 8);
    }

    @Test void reloadSendsTheNamedPathAndReturnsOnlyTheCorrelatedAnswer() throws Exception {
        String[] seen = new String[1];
        try (var agent = new BuildSafetyTest.FakeAgent((in, out) -> {
            String command = in.readLine();
            seen[0] = command;
            reply(out, "stale", "{\"status\":\"failed\"}");
            reply(out, token(command), "{\"status\":\"ok\",\"path\":\"/store\",\"state\":\"STARTED\",\"millis\":1800,\"cleared\":1,\"sessionsEnded\":true,\"detail\":\"Reloaded /store\"}");
        }); var session = BuildSession.open(agent.opts())) {
            JsonObject result = session.webapp("/store");
            assertEquals("ok", result.get("status").getAsString());
            assertEquals(1, result.get("cleared").getAsInt());
            assertTrue(seen[0].startsWith("WEBAPP reload /store request="), seen[0]);
            agent.verify();
        }
    }

    @Test void withoutAPathItLists() throws Exception {
        String[] seen = new String[1];
        try (var agent = new BuildSafetyTest.FakeAgent((in, out) -> {
            String command = in.readLine();
            seen[0] = command;
            reply(out, token(command), "{\"status\":\"ok\",\"contexts\":[{\"path\":\"/store\",\"state\":\"STARTED\",\"reloadable\":true}]}");
        }); var session = BuildSession.open(agent.opts())) {
            assertEquals(1, session.webapp(null).getAsJsonArray("contexts").size());
            assertTrue(seen[0].startsWith("WEBAPP list request="), seen[0]);
            agent.verify();
        }
    }

    @Test void aMalformedOrMissingAnswerIsNeverASuccess() throws Exception {
        for (String json : List.of("not json", "{}", "{\"status\":{}}", "missing")) {
            try (var agent = new BuildSafetyTest.FakeAgent((in, out) -> {
                String command = in.readLine();
                if (!json.equals("missing")) reply(out, token(command), json);
            }); var session = BuildSession.open(withTimeout(agent.opts()))) {
                assertThrows(IOException.class, () -> session.webapp(null), json);
            }
        }
    }

    private static java.util.Map<String, String> withTimeout(java.util.Map<String, String> opts) {
        opts.put("timeoutMs", "300");
        return opts;
    }

    @Test void invalidPathsFailBeforeOpeningAConnection() {
        for (String path : List.of("\"store\"", "\"/a b\"", "\"/x;WEBAPP list\"", "\"//\"", "{}")) {
            var request = JsonParser.parseString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"reclazz_webapp_reload\",\"arguments\":{\"path\":" + path + "}}}").getAsJsonObject();
            assertEquals(-32602, new McpServer().handle(request).getAsJsonObject("error").get("code").getAsInt(), path);
        }
    }
}
