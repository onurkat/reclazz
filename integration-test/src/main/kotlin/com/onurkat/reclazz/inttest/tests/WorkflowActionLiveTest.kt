package com.onurkat.reclazz.inttest.tests

import com.fasterxml.jackson.databind.JsonNode
import java.io.RandomAccessFile
import com.onurkat.reclazz.inttest.http.HttpVerifier
import okhttp3.Credentials
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

class WorkflowActionLiveTest(
    private val extension: Path,
    private val console: Path,
    private val http: HttpVerifier,
    private val headers: Map<String, String>
) {
    private val route = "/reclazztest/v2/test/batch/workflow-study"
    private fun post(operation: String, id: String? = null): JsonNode {
        val parameters = if (id == null) emptyMap() else mapOf("id" to id)
        return json(http.post("$route/$operation", parameters, headers = headers))
    }

    private fun held(): JsonNode = post("start").also {
        check(it.required("gate").asBoolean() && !it.required("finished").asBoolean())
        check(it.required("choice").asText().isEmpty() && it.required("control").asText().isEmpty())
    }

    private fun finish(instance: JsonNode, expected: String, jvm: Long) {
        val id = instance.required("id").asText()
        val params = mapOf("id" to id)
        val before = json(http.get("$route/read", params, headers = headers))
        check(before == instance && before.required("jvmStart").asLong() == jvm)
        post("release", id)
        val response = http.poll(60_000, "finished workflow", {
            http.get("$route/read", params, it, headers)
        }) { it.statusCode == 200 && json(it).required("finished").asBoolean() }
        val final = json(response)
        check(final.required("id") == instance.required("id") && final.required("pk") == instance.required("pk"))
        check(final.required("jvmStart").asLong() == jvm && !final.required("gate").asBoolean())
        check(final.required("control").asText() == "stable" && final.required("choice").asText() == expected) {
            "Expected $expected and stable control, received $final"
        }
    }

    private fun newWorkflowUsesSavedDecision(expected: String, jvm: Long) = finish(held(), expected, jvm)
    private fun waitingWorkflowUsesSavedDecisionAfterRelease(instance: JsonNode, expected: String, jvm: Long) =
        finish(instance, expected, jvm)

    private fun save(file: Path, bytes: ByteArray) {
        val offsets = Files.newDirectoryStream(console, "console-*.log").use { logs ->
            logs.associateWith { Files.size(it) }.toMutableMap()
        }
        if (!writeChanged(file, bytes)) return
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60)
        while (System.nanoTime() < deadline) {
            Files.newDirectoryStream(console, "console-*.log").use { logs ->
                for (log in logs) RandomAccessFile(log.toFile(), "r").use { reader ->
                    val offset = offsets.getOrDefault(log, 0L)
                    check(reader.length() >= offset) { "Console truncated during workflow save" }
                    reader.seek(offset)
                    while (reader.filePointer < reader.length()) {
                        val line = reader.readLine() ?: break
                        val end = reader.filePointer
                        reader.seek(end - 1)
                        if (reader.read() != 10) break
                        offsets[log] = end
                        if ("[Reclazz]" in line && "[SWAP] Reloaded com.onurkat.reclazztest.batch.WorkflowChoiceProbe (" in line) return
                    }
                }
            }
            Thread.sleep(200)
        }
        error("Missing workflow action reload after source save")
    }

    fun run() {
        val relative = "src/com/onurkat/reclazztest/batch/WorkflowChoiceProbe.java"
        val file = extension.resolve(relative)
        val original = requireNotNull(javaClass.getResourceAsStream("/templates/batch/$relative")).use { it.readBytes() }
        check(Files.readAllBytes(file).contentEquals(original))
        val edited = replaceOnce(original.toString(Charsets.UTF_8), "\"choice-A\"", "\"choice-B\"").toByteArray()
        check(http.get("$route/read").statusCode == 401)
        val setup = post("setup")
        withRestore({
            check(setup.required("actions").asInt() == 5)
            val baseline = held()
            val jvm = baseline.required("jvmStart").asLong()
            finish(baseline, "choice-A", jvm)
            val beforeSave = held()
            var beforeUndo: JsonNode? = null
            withRestore({
                save(file, edited)
                waitingWorkflowUsesSavedDecisionAfterRelease(beforeSave, "choice-B", jvm)
                newWorkflowUsesSavedDecision("choice-B", jvm)
                beforeUndo = held()
            }) {
                save(file, original)
                beforeUndo?.let { waitingWorkflowUsesSavedDecisionAfterRelease(it, "choice-A", jvm) }
                newWorkflowUsesSavedDecision("choice-A", jvm)
            }
            check(Files.readAllBytes(file).contentEquals(original))
        }) {
            val removed = post("cleanup").required("verifiedRemoved").asInt()
            check(removed >= 10)
            println("Verified removal of $removed fixture objects")
        }
        println("PASS newWorkflowUsesSavedDecision and waitingWorkflowUsesSavedDecisionAfterRelease")
    }
}

fun main() {
    fun required(name: String) = requireNotNull(System.getenv(name)) { "Missing $name" }
    val baseUrl = required("RECLAZZ_TEST_BASE_URL")
    val uri = URI(baseUrl)
    require(uri.scheme == "https" && uri.host in setOf("localhost", "127.0.0.1") && uri.userInfo == null)
    val uid = requireNotNull(System.getenv("RECLAZZ_WORKFLOW_FIXTURE_UID"))
    val secret = Files.readString(Path.of(requireNotNull(System.getenv("RECLAZZ_WORKFLOW_PASSWORD_FILE"))))
    val headers = mapOf("Authorization" to Credentials.basic(uid, secret), "X-Workflow-Fixture" to "live-test")
    WorkflowActionLiveTest(Path.of(required("RECLAZZ_TEST_EXT_PATH")),
        Path.of(required("RECLAZZ_TEST_HYBRIS_HOME"), "log/tomcat"), HttpVerifier(baseUrl, 10_000), headers).run()
}
