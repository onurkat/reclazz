package com.onurkat.reclazz.inttest.tests

import com.fasterxml.jackson.databind.JsonNode
import com.onurkat.reclazz.inttest.client.AgentEventClient
import com.onurkat.reclazz.inttest.config.TestConfig
import com.onurkat.reclazz.inttest.http.HttpVerifier
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

internal fun checkRecurringFire(row: JsonNode, ordinal: Int, body: String, firstDue: Long, previousFinish: Long) {
    check(row.required("n").asInt() == ordinal)
    check(row.required("entry").asText() == body && row.required("exit").asText() == body)
    val start = row.required("start").longValue()
    val finish = row.required("finish").longValue()
    val slot = firstDue + (ordinal - 1) * 30_000L
    check(start in slot until slot + 30_000 && start >= previousFinish && finish >= start)
    check(row.required("thread").asText().isNotBlank())
}

internal fun checkRecurringControl(row: JsonNode) {
    check(row.required("calls").asInt() == 1 && row.required("version").asText() == "job-v1")
    check(row.required("status").asText() == "FINISHED" && row.required("result").asText() == "SUCCESS")
}

internal fun checkRecurringStatus(row: JsonNode, count: Int) {
    check(row.required("fires").isArray && row.required("fires").size() == count)
    check(row.required("status").asText() == "FINISHED" && row.required("result").asText() == "SUCCESS")
}

class RecurringTriggerLiveTest(c: TestConfig, client: AgentEventClient, http: HttpVerifier) :
    BatchLiveTest("recurringTriggerUsesSavedBodyOnNextFire", c, client, http) {
    override fun scenario() {
        val secret = requireNotNull(System.getenv("RECLAZZ_RECURRING_FIXTURE_TOKEN"))
        require(secret.matches(Regex("[0-9a-f]{64}")))
        val base = java.net.URI(config.baseUrl)
        require(base.scheme == "https" && base.host in setOf("localhost", "127.0.0.1") && base.userInfo == null)
        val headers = mapOf("X-Recurring-Fixture" to secret)
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val params = mapOf("nonce" to nonce)
        val path = "$endpoint/trigger/recurring"
        val relative = "src/com/onurkat/reclazztest/batch/RecurringProbeJob.java"
        val file = Path.of(config.extPath, relative)
        val baseline = original(relative)
        check(Files.readAllBytes(file).contentEquals(baseline))
        val edited = replaceOnce(replaceOnce(baseline.decodeToString(), "start(\"body-A\")", "start(\"body-B\")"),
            "finish(\"body-A\")", "finish(\"body-B\")").encodeToByteArray()
        val console = Path.of(requireNotNull(System.getenv("RECLAZZ_TEST_HYBRIS_HOME")), "log/tomcat")
        fun save(bytes: ByteArray) = saveAndAwaitProbeReload(console, file, bytes, "com.onurkat.reclazztest.batch.RecurringProbeJob")
        fun command(operation: String, extra: Map<String, String> = emptyMap()) =
            httpVerifier.post("$path/$operation", params + extra, headers = headers)
        fun control() = checkRecurringControl(json(post("$endpoint/native/cronjob", mapOf("nonce" to UUID.randomUUID().toString()))))
        check(httpVerifier.post("$path/begin", params).statusCode == 403)
        withRestore({
            val admission = json(command("begin"))
            val first = admission.required("activation").longValue()
            check(admission.required("code").asText() == "reclazz-trigger-$nonce" && first % 30_000 == 0L)
            val tasks = admission.required("tasks")
            check(tasks.isArray && tasks.size() == 1 && tasks[0].required("due").longValue() >= first)
            check(admission.required("fires").isEmpty)
            check(tasks[0].required("trigger") == admission.required("trigger") && tasks[0].required("runner").asText() == "triggerTaskRunner")
            var previousFinish = 0L
            fun read(): JsonNode {
                val snapshot = json(httpVerifier.get("$path/read", params, headers = headers))
                for (key in listOf("code", "cron", "trigger", "jvm")) check(admission.required(key) == snapshot.required(key))
                check(snapshot.required("active").asBoolean() && snapshot.required("tasks").isArray)
                for (task in snapshot.required("tasks")) {
                    check(task.required("trigger") == admission.required("trigger") && task.required("runner").asText() == "triggerTaskRunner")
                }
                return snapshot
            }
            fun fire(ordinal: Int, body: String, change: ByteArray? = null) {
                if (change != null) check(command("hold", mapOf("ordinal" to ordinal.toString())).statusCode == 200)
                var crossed = false
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(70)
                while (System.nanoTime() < deadline) {
                    val snapshot = read()
                    val rows = snapshot.required("fires")
                    check(rows.isArray && rows.size() <= ordinal) { "Unexpected additional recurring invocation at $ordinal" }
                    if (rows.size() == ordinal) {
                        val row = rows[ordinal - 1]
                        if (change != null && !crossed && row.required("finish").asLong() == 0L && snapshot.required("status").asText() == "RUNNING") {
                            check(row.required("entry").asText() == body)
                            val entered = System.nanoTime()
                            save(change)
                            val remaining = 6000 - (System.nanoTime() - entered) / 1_000_000
                            if (remaining > 0) Thread.sleep(remaining)
                            val held = read()
                            check(held.required("fires").size() == ordinal && held.required("fires")[ordinal-1].required("finish").asLong() == 0L)
                            check(held.required("status").asText() == "RUNNING")
                            check(command("release").statusCode == 200)
                            crossed = true
                        }
                        if (row.required("finish").asLong() > 0 && snapshot.required("status").asText() == "FINISHED") {
                            checkRecurringStatus(snapshot, ordinal)
                            val next = first + ordinal * 30_000L
                            check(snapshot.required("activation").longValue() == next)
                            val linked = snapshot.required("tasks")
                            check(linked.size() == 1 && linked[0].required("due").longValue() >= next)
                            check(change == null || crossed)
                            checkRecurringFire(row, ordinal, body, first, previousFinish)
                            previousFinish = row.required("finish").asLong()
                            println("Recurring fire $ordinal version=$body lagMs=${row.required("start").asLong()-first-(ordinal-1)*30_000L}")
                            return
                        }
                    }
                    Thread.sleep(250)
                }
                error("Missing completed recurring invocation $ordinal")
            }
            control()
            fire(1, "body-A")
            fire(2, "body-A")
            fire(3, "body-A", edited)
            for (i in 4..6) fire(i, "body-B")
            control()
            fire(7, "body-B", baseline)
            for (i in 8..10) fire(i, "body-A")
            control()
        }) {
            restoreAll({
                val cleaned = httpVerifier.post("$endpoint/trigger/cleanup", params, headers = headers)
                requireOwnedCleanup(cleaned)
                check(json(cleaned).required("nonce").asText() == nonce)
            }, { save(baseline); check(Files.readAllBytes(file).contentEquals(baseline)) })
        }
        println("PASS recurringTriggerUsesSavedBodyOnNextFire")
    }
}
