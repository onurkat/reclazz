package com.onurkat.reclazz.inttest.tests

import com.fasterxml.jackson.databind.JsonNode
import com.onurkat.reclazz.inttest.http.HttpVerifier
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

class TaskRunnerLiveTest(
    private val extension: Path,
    private val console: Path,
    private val http: HttpVerifier,
    private val headers: Map<String, String>
) {
    private val route = "/reclazztest/v2/test/batch/task-study"

    fun run() {
        val owner = "com.onurkat.reclazztest.batch.TaskChoiceProbe"
        val relative = "src/${owner.replace('.', '/')}.java"
        val file = extension.resolve(relative)
        val original = requireNotNull(javaClass.getResourceAsStream("/templates/batch/$relative")).use { it.readBytes() }
        check(Files.readAllBytes(file).contentEquals(original))
        val edited = replaceOnce(original.toString(Charsets.UTF_8), "\"version-A\"", "\"version-B\"").toByteArray()
        check(http.get("$route/read").statusCode == 403)
        val run = json(http.post("$route/begin", headers = headers)).required("run").asText()
        val scope = mapOf("run" to run)
        val recorded = mutableSetOf<String>()
        var boot: Long? = null

        fun schedule(mode: String): JsonNode {
            val task = json(http.post("$route/schedule", scope + ("mode" to mode), headers = headers))
            for (key in listOf("task", "marker")) {
                val pk = task.required(key).asText()
                check(pk.isNotEmpty() && recorded.add(pk)) { "Duplicate or missing $key" }
            }
            val condition = task.required("condition").asText()
            if (mode == "held") {
                check(condition.isNotEmpty() && recorded.add(condition))
                check(task.required("present").asBoolean() && task.required("conditionPresent").asBoolean())
                check(task.required("value").asText() == "pending")
            } else check(condition.isEmpty())
            val jvm = task.required("jvmStart").asLong()
            if (boot == null) boot = jvm
            check(jvm > 0 && jvm == boot)
            return task
        }

        fun finish(task: JsonNode, expected: String, timeoutMs: Long = 60_000) {
            val query = scope + ("id" to task.required("id").asText())
            if (task.required("condition").asText().isNotEmpty()) {
                val before = json(http.get("$route/read", query, headers = headers))
                check(before == task) { "Task or condition changed before release" }
                json(http.post("$route/release", query, headers = headers))
            }
            val result = json(http.poll(timeoutMs, "worker completion", {
                http.get("$route/read", query, it, headers)
            }) { response ->
                response.statusCode == 200 && json(response).let {
                    !it.required("present").asBoolean() && it.required("value").asText() != "pending"
                }
            })
            for (key in listOf("id", "task", "marker", "condition", "jvmStart")) check(result.required(key) == task.required(key))
            val value = result.required("value").asText()
            check(value == task.required("task").asText() + "/" + expected) { "Expected $expected, received $value" }
        }

        fun newTaskUsesSavedRunnerBody(expected: String) = finish(schedule("new"), expected)
        fun heldTaskUsesSavedRunnerBodyAfterRelease(held: JsonNode, expected: String) = finish(held, expected)
        withRestore({
            newTaskUsesSavedRunnerBody("version-A")
            val beforeSave = schedule("held")
            var beforeUndo: JsonNode? = null
            withRestore({
                saveAndAwaitProbeReload(console, file, edited, owner)
                heldTaskUsesSavedRunnerBodyAfterRelease(beforeSave, "version-B")
                newTaskUsesSavedRunnerBody("version-B")
                finish(schedule("control"), "stable")
                beforeUndo = schedule("held")
            }) {
                saveAndAwaitProbeReload(console, file, original, owner)
                beforeUndo?.let { heldTaskUsesSavedRunnerBodyAfterRelease(it, "version-A") }
                newTaskUsesSavedRunnerBody("version-A")
                finish(schedule("control"), "stable")
            }
            check(Files.readAllBytes(file).contentEquals(original))
            heldAndNewTasksUseEditedRetryDelay(scope, ::schedule, ::finish)
        }) {
            val cleaned = http.poll(150_000, "owned retry tasks finish before cleanup", {
                http.post("$route/cleanup", scope, it, headers)
            }) { it.statusCode != 409 }
            val count = json(cleaned).required("verifiedRemoved").asInt()
            check(count == recorded.size) { "Expected cleanup of ${recorded.size} PKs, got $count" }
            println("Verified cleanup of $count recorded task, condition and marker PKs")
        }
        println("PASS newTaskUsesSavedRunnerBody and heldTaskUsesSavedRunnerBodyAfterRelease")
    }

    private fun heldAndNewTasksUseEditedRetryDelay(
        scope: Map<String, String>,
        schedule: (String) -> JsonNode,
        finish: (JsonNode, String, Long) -> Unit
    ) {
        val owner = "com.onurkat.reclazztest.batch.TaskRetryDelayProbe"
        val relative = "src/${owner.replace('.', '/')}.java"
        val file = extension.resolve(relative)
        val original = requireNotNull(javaClass.getResourceAsStream("/templates/batch/$relative")).use { it.readBytes() }
        check(Files.readAllBytes(file).contentEquals(original))
        val edited = replaceOnce(original.toString(Charsets.UTF_8), "20_000L", "45_000L").toByteArray()

        fun query(task: JsonNode) = scope + ("id" to task.required("id").asText())

        fun retry(task: JsonNode, number: Int, expectedMs: Long): JsonNode {
            val prefix = task.required("task").asText() + "/attempt/${number - 1}/"
            val sample = json(http.poll(95_000, "native retry $number", {
                http.get("$route/read", query(task), it, headers)
            }) { response ->
                response.statusCode == 200 && json(response).let {
                    it.path("present").asBoolean() && it.path("retry").asInt(-1) == number &&
                            it.path("due").isIntegralNumber && it.path("value").asText().startsWith(prefix)
                }
            })
            requireSameTask(task, sample)
            val started = sample.required("value").asText().removePrefix(prefix).toLong()
            check(retryDelayMillis(started, sample.required("observedAt").asLong(), sample.required("due").asLong()) == expectedMs) {
                "Unexpected persisted delay for native retry $number"
            }
            return sample
        }

        fun observe(bytes: ByteArray, before: Long, after: Long) {
            val held = schedule("retry-delay")
            val first = retry(held, 1, before)
            saveAndAwaitProbeReload(console, file, bytes, owner)
            val pending = json(http.get("$route/read", query(held), headers = headers))
            requireSamePendingRetry(first, pending)
            val fresh = schedule("retry-delay")
            retry(fresh, 1, after)
            retry(held, 2, after)
            finish(schedule("control"), "stable", 60_000)
            finish(held, "done/2", 140_000)
            finish(fresh, "done/2", 140_000)
        }

        withRestore({
            observe(edited, 20_000, 45_000)
            observe(original, 45_000, 20_000)
        }) { saveAndAwaitProbeReload(console, file, original, owner) }
        check(Files.readAllBytes(file).contentEquals(original))
        println("PASS heldAndNewTasksUseEditedRetryDelay")
    }
}

private fun requireSameTask(expected: JsonNode, actual: JsonNode) {
    for (key in listOf("id", "task", "marker", "condition", "jvmStart")) {
        check(expected.required(key) == actual.required(key)) { "Task identity changed at $key" }
    }
}

internal fun requireSamePendingRetry(before: JsonNode, after: JsonNode) {
    requireSameTask(before, after)
    check(after.required("present").asBoolean() && after.required("retry") == before.required("retry"))
    check(after.required("due") == before.required("due")) { "Save changed the persisted deadline" }
    check(after.required("observedAt").asLong() < before.required("due").asLong()) {
        "The held retry was already due when the save finished"
    }
}

internal fun retryDelayMillis(started: Long, observed: Long, due: Long): Long {
    check(started > 0 && started <= observed && observed < due) { "Late or inconsistent retry observation" }
    // SAP's LINEAR retry computes its date between runner entry and the first committed row read.
    return listOf(20_000L, 45_000L).singleOrNull { delay ->
        due - started >= delay * 9 / 10 - 1 && due - observed <= delay * 11 / 10
    } ?: error("Persisted retry deadline does not distinguish a unique delay")
}


fun main() {
    fun required(name: String) = requireNotNull(System.getenv(name)) { "Missing $name" }
    val base = required("RECLAZZ_TEST_BASE_URL")
    val uri = URI(base)
    require(uri.scheme == "https" && uri.host in setOf("localhost", "127.0.0.1") && uri.userInfo == null)
    val token = required("RECLAZZ_TASK_FIXTURE_TOKEN")
    require(token.matches(Regex("[a-f0-9]{64}")))
    TaskRunnerLiveTest(Path.of(required("RECLAZZ_TEST_EXT_PATH")), Path.of(required("RECLAZZ_TEST_HYBRIS_HOME"), "log/tomcat"),
        HttpVerifier(base, 10_000), mapOf("X-Task-Fixture" to token)).run()
}
