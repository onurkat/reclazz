package com.onurkat.reclazz.inttest.tests

import com.fasterxml.jackson.databind.JsonNode
import com.onurkat.reclazz.inttest.http.HttpVerifier
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal fun verifyCartServiceResult(
    result: JsonNode, pair: Map<String, String>, run: String, expected: String, baseline: JsonNode?
) {
    val start = result.required("start")
    check(start.isIntegralNumber && start.asLong() > 0)
    check(pair.getValue("target") != pair.getValue("control"))
    for ((role, pk) in pair) {
        val row = result.required(role)
        check(row.required("pk").asText() == pk && pk.matches(Regex("[0-9]+")))
        check(row.required("code").asText() == "reclazz-cart-$run-$role")
        for (key in listOf("owner", "currency")) {
            check(row.required(key).isTextual && row.required(key).textValue().isNotBlank())
        }
        check(row.required("entries").isIntegralNumber && row.required("entries").asInt() == 0)
        check(row.required("service").isIntegralNumber)
        val warnings = row.required("warnings")
        check(warnings.isArray && warnings.map { it.textValue() } == if (role == "target") listOf(expected) else emptyList())
        check(row.required("afterCalculated") == batchJson.nodeFactory.booleanNode(true))
        check(row.required("beforeCalculated") == batchJson.nodeFactory.booleanNode(baseline != null))
        if (baseline != null) {
            check(start == baseline.required("start"))
            for (key in listOf("owner", "currency", "service")) check(row[key] == baseline.required(role).required(key))
        }
    }
}

fun savedCartValidationRuleChangesNextServiceResult() {
    fun env(name: String) = requireNotNull(System.getenv(name)) { "Missing $name" }
    val base = URI(env("RECLAZZ_TEST_BASE_URL"))
    require(base.scheme == "https" && base.host in setOf("localhost", "127.0.0.1") && base.userInfo == null)
    val run = env("RECLAZZ_CART_STUDY_RUN")
    val token = env("RECLAZZ_CART_STUDY_TOKEN")
    require(run.matches(Regex("[a-f0-9]{32}")) && token.matches(Regex("[a-f0-9]{64}")))
    val http = HttpVerifier(base.toString(), 30_000)
    val route = "/reclazztest/v2/test/batch/cart-validation"
    fun post(op: String, params: Map<String, String> = emptyMap()) =
        json(http.post("$route/$op", params, headers = mapOf("X-Cart-Study" to token)))
    val relative = "src/com/onurkat/reclazztest/batch/CartValidationProbe.java"
    val source = Path.of(env("RECLAZZ_TEST_EXT_PATH")).resolve(relative)
    val console = Path.of(env("RECLAZZ_TEST_HYBRIS_HOME"), "log/tomcat")
    val owner = "com.onurkat.reclazztest.batch.CartValidationProbe"
    val original = requireNotNull(object {}.javaClass.getResourceAsStream("/templates/batch/$relative")).use { it.readBytes() }
    check(Files.readAllBytes(source).contentEquals(original))
    val edited = replaceOnce(original.decodeToString(), "\"empty-basket-A\"", "\"empty-basket-B\"").encodeToByteArray()
    check(http.post("$route/preflight").statusCode == 403)
    check(post("preflight").required("legacyMode") == batchJson.nodeFactory.booleanNode(true)) {
        "The batch fixture requires promotions.legacy.mode=true on the running SAP Commerce server"
    }
    val created = post("begin")
    val pair = listOf("target", "control").associateWith { created.required(it).asText() }
    withRestore({
        val baseline = post("validate", pair)
        verifyCartServiceResult(baseline, pair, run, "empty-basket-A", null)
        withRestore({
            saveAndAwaitProbeReload(console, source, edited, owner)
            verifyCartServiceResult(post("validate", pair), pair, run, "empty-basket-B", baseline)
        }) { saveAndAwaitProbeReload(console, source, original, owner) }
        verifyCartServiceResult(post("validate", pair), pair, run, "empty-basket-A", baseline)
    }) { check(post("cleanup", pair).required("removed").asInt() == 2) }
    println("PASS savedCartValidationRuleChangesNextServiceResult")
}

fun main() = savedCartValidationRuleChangesNextServiceResult()
