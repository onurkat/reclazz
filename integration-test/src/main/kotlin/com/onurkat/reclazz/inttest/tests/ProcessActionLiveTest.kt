package com.onurkat.reclazz.inttest.tests

import com.fasterxml.jackson.databind.JsonNode
import com.onurkat.reclazz.inttest.client.AgentEventClient
import com.onurkat.reclazz.inttest.config.TestConfig
import com.onurkat.reclazz.inttest.http.HttpVerifier
import java.util.UUID

/** The native process engine, including a process held across the save, executes the action. */
class ProcessActionLiveTest(c:TestConfig,a:AgentEventClient,h:HttpVerifier, private val decisionOnly: Boolean = false):BatchLiveTest(
    if (decisionOnly) "savedDecisionRoutesHeldAndFreshProcesses" else "Process action body and in-flight process",c,a,h) {
    override fun scenario() {
        if (decisionOnly) return savedDecisionRoutesHeldAndFreshProcesses()
        val path="$endpoint/process-action"
        val owned=mutableListOf<String>()
        var graphVersion:String?=null
        fun scope(n:JsonNode,nonce:String,identity:JsonNode?=null) {
            check(n.path("nonce").asText()==nonce && n.path("code").asText()=="reclazz-action-$nonce" &&
                n.path("pk").isTextual && n.path("pk").asText().isNotBlank()) {"Wrong owned process: $n"}
            check(n.path("version").isTextual && n.path("version").asText().isNotBlank() && n.path("version").asText()!="null") {"Missing pinned version: $n"}
            if(graphVersion==null)graphVersion=n["version"].asText()
            check(n["version"].asText()==graphVersion) {"Process definition changed during body edit: $n"}
            if(identity!=null)check(n["pk"]==identity["pk"] && n["code"]==identity["code"] && n["version"]==identity["version"]) {"Held process identity changed: $n"}
        }
        fun held():Pair<String,JsonNode> {
            val nonce=UUID.randomUUID().toString();owned+=nonce
            val start=json(post("$path/start",mapOf("nonce" to nonce)));scope(start,nonce)
            val n=pollJson("$path/read",mapOf("nonce" to nonce)) {
                scope(it,nonce,start)
                check(it.path("result").asText().isEmpty()) {"Action ran before release: $it"}
                it.path("state").asText()=="RUNNING" && it.path("actions").isArray && it["actions"].size()==1 && it["actions"][0].asText()=="held"
            }
            return nonce to n
        }
        fun finish(run:Pair<String,JsonNode>,expected:String,label:String) {
            val (nonce,identity)=run
            val release=json(post("$path/release",mapOf("nonce" to nonce)))
            check(release.path("nonce").asText()==nonce && release.path("released").isBoolean && release["released"].asBoolean())
            val proof=pollJson("$path/read",mapOf("nonce" to nonce)) {
                it.path("state").asText() in setOf("SUCCEEDED","FAILED","ERROR")
            }
            scope(proof,nonce,identity)
            check(proof.path("state").asText()=="SUCCEEDED") {"Native action failed: $proof"}
            check(proof.path("result").asText()==expected) {"Stale persisted action result: expected $expected: $proof"}
            println("PROCESS_ACTION_PHASE $label expected=$expected proof=$proof")
        }
        withRestore({
            finish(held(),"action-v1","baseline")
            val a=held()
            println("PROCESS_ACTION_HELD before-edit proof=${a.second}")
            val relative="src/com/onurkat/reclazztest/batch/ProbeProcessAction.java"
            javaEdit(relative,replaceOnce(original(relative).toString(Charsets.UTF_8),"action-v1","action-v2"),
                {finish(held(),"action-v1","restored-C")}) {
                val current=json(get("$path/read",mapOf("nonce" to a.first)));scope(current,a.first,a.second)
                check(current.path("state").asText()=="RUNNING" && current.path("result").asText().isEmpty() &&
                    current.path("actions").isArray && current["actions"].size()==1 && current["actions"][0].asText()=="held") {"A did not remain waiting across edit: $current"}
                println("PROCESS_ACTION_HELD after-edit proof=$current")
                finish(a,"action-v2","held-A")
                finish(held(),"action-v2","fresh-B")
            }
        }) {
            restoreAll(*owned.map {nonce -> {
                val clean=post("$path/cleanup",mapOf("nonce" to nonce));requireOwnedCleanup(clean)
                check(json(clean).path("nonce").asText()==nonce)
                println("PROCESS_ACTION_CLEANUP ${clean.body}")
            }}.toTypedArray())
        }
        println("PROCESS_ACTION_OUTCOME PERSISTED_ACTION_ROUND_TRIP")
    }

    private fun savedDecisionRoutesHeldAndFreshProcesses() {
        val owned = mutableListOf<Pair<String, String>>()
        val seenPks = mutableSetOf<String>()
        val versions = mutableMapOf<String, String>()
        var jvm: Long? = null
        fun hold(kind: String): JsonNode {
            val nonce = UUID.randomUUID().toString().replace("-", "")
            val path = "$endpoint/process-$kind"
            owned += kind to nonce
            val params = mapOf("nonce" to nonce)
            val started = json(post("$path/start", params))
            val pk = started.required("pk").asText()
            val version = started.required("version").asText()
            val start = started.required("jvmStart").asLong()
            check(pk.matches(Regex("[0-9]+")) && seenPks.add(pk))
            check(start > 0 && (jvm == null || jvm == start))
            jvm = start
            check(version.isNotBlank() && version != "null" && versions.getOrPut(kind) { version } == version)
            check(started.required("nonce").asText() == nonce && started.required("code").asText() == "reclazz-$kind-$nonce")
            check(started.required("definition").asText() == "reclazz-process-$kind")
            val held = pollJson("$path/read", params) { it.path("state").asText() == "RUNNING" && it.path("actions").map { task -> task.asText() } == listOf("held") }
            requireProcessIdentity(started, held)
            check(held.required("result").asText().isEmpty())
            return held
        }
        fun finish(held: JsonNode, branch: String?) {
            val kind = if (branch == null) "action" else "decision"
            val path = "$endpoint/process-$kind"
            val nonce = held.required("nonce").asText()
            val params = mapOf("nonce" to nonce)
            val current = json(get("$path/read", params))
            requireProcessIdentity(held, current)
            requireDecisionNode(current, "held")
            fun signal(operation: String) {
                val ack = json(post("$path/$operation", params))
                check(ack.required("nonce").asText() == nonce && ack.required("released") == batchJson.nodeFactory.booleanNode(true))
            }
            signal("release")
            if (branch != null) {
                val reached = pollJson("$path/read", params) { row ->
                    row.path("state").asText() in terminalStates || row.path("actions").any { it.asText() in decisionNodes }
                }
                requireProcessIdentity(held, reached)
                requireDecisionNode(reached, branch)
                signal("finish")
            }
            val end = pollJson("$path/read", params) { it.path("state").asText() in terminalStates }
            requireProcessIdentity(held, end)
            requireProcessTerminal(end, branch)
        }

        val relative = "src/com/onurkat/reclazztest/batch/ProbeProcessDecision.java"
        val edited = replaceOnce(original(relative).decodeToString(), "return Transition.OK;", "return Transition.NOK;")
        fun pair(held: JsonNode, node: String) {
            finish(held, node)
            finish(hold("decision"), node)
            finish(hold("action"), null)
        }
        withRestore({
            finish(hold("decision"), "okReached")
            finish(hold("action"), null)
            val beforeSave = hold("decision")
            var beforeUndo: JsonNode? = null
            javaEdit(relative, edited, afterRestore = {
                beforeUndo?.let { pair(it, "okReached") }
            }) {
                pair(beforeSave, "nokReached")
                beforeUndo = hold("decision")
            }
        }) {
            restoreAll(*owned.map { (kind, nonce) -> {
                val clean = post("$endpoint/process-$kind/cleanup", mapOf("nonce" to nonce))
                requireOwnedCleanup(clean)
                check(json(clean).required("nonce").asText() == nonce)
            } }.toTypedArray())
        }
        check(owned.size == 8)
        println("PASS savedDecisionRoutesHeldAndFreshProcesses; verified cleanup for ${owned.size} processes")
    }
}

private val terminalStates = setOf("SUCCEEDED", "FAILED", "ERROR")
private val decisionNodes = setOf("okReached", "nokReached")

internal fun requireProcessIdentity(held: JsonNode, current: JsonNode) {
    for (key in listOf("pk", "code", "nonce", "definition", "version", "jvmStart")) {
        check(held.required(key) == current.required(key)) { "Process $key changed" }
    }
}

internal fun requireDecisionNode(current: JsonNode, expected: String) {
    val tasks = current.required("actions")
    check(current.required("state").asText() == "RUNNING" && tasks.isArray && tasks.size() == 1 && tasks[0].asText() == expected) {
        "Expected one native task $expected, found $tasks in ${current.path("state")}"
    }
}

internal fun requireProcessTerminal(current: JsonNode, branch: String?) {
    val expected = if (branch == "nokReached") "FAILED" else "SUCCEEDED"
    check(current.required("state").asText() == expected)
    check(current.required("result").asText() == if (branch == null) "action-v1" else "")
}
