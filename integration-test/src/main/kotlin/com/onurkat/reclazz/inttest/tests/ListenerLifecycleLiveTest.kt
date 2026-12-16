package com.onurkat.reclazz.inttest.tests

import com.fasterxml.jackson.databind.JsonNode
import com.onurkat.reclazz.inttest.http.HttpVerifier
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

internal fun verifyListenerDelivery(row: JsonNode, role: String?): String? {
    check(row.required("control").isIntegralNumber && row["control"].intValue() == 1)
    check(row.required("controlBody").textValue() == "event-v1")
    val calls = row.required("calls")
    check(calls.isArray && calls.size() == if (role == null) 0 else 1) { "Unexpected listener deliveries: $calls" }
    if (role == null) return null
    check(calls[0].required("role").textValue() == role)
    val id = calls[0].required("id").textValue()
    check(UUID.fromString(id).toString() == id)
    return id
}

fun listenerRegistrationFollowsXmlLifecycle() {
    fun env(key: String) = requireNotNull(System.getenv(key)) { "Missing $key" }
    val base = URI(env("RECLAZZ_TEST_BASE_URL"))
    require(base.scheme == "https" && base.host in setOf("localhost", "127.0.0.1") && base.userInfo == null)
    val http = HttpVerifier(base.toString(), 15_000)
    val route = "/reclazztest/v2/test/batch"
    val relative = "resources/reclazztest-spring.xml"
    val file = Path.of(env("RECLAZZ_TEST_EXT_PATH")).resolve(relative)
    val original = requireNotNull(object {}.javaClass.getResourceAsStream("/templates/batch/$relative")).use { it.readBytes() }
    check(Files.readAllBytes(file).contentEquals(original))
    val source = original.decodeToString()
    val target = source.lines().single { "id=\"reclazzLifecycleListener\"" in it } + "\n"
    val changed = replaceOnce(source, "value=\"scalar-1\"", "value=\"scalar-2\"")
    var lastWritten = source
    fun save(text: String) {
        check(Files.readString(file) == lastWritten) { "Fixture changed outside this scenario" }
        Files.writeString(file, text)
        lastWritten = text
    }

    var boot: Long? = null
    var owner: Int? = null
    fun publish(role: String?, scalar: String): String? {
        val nonce = "life-" + UUID.randomUUID().toString().replace("-", "")
        val params = mapOf("nonce" to nonce)
        fun read() = json(http.get("$route/listener-study/read", params))
        fun awaitDefinition(): JsonNode {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            while (true) {
                val row = read()
                val bean = if (role == null) "" else "LifecycleListener$role"
                if (row.required("bean").textValue() == bean && row.required("value").textValue() == scalar
                    && row.required("definition").booleanValue() == (role != null)) return row
                check(System.nanoTime() < deadline) { "Runtime listener state did not become $bean / $scalar" }
                Thread.sleep(250)
            }
        }
        val before = awaitDefinition()
        check(before.required("multicaster").asText() == "de.hybris.platform.servicelayer.event.impl.HybrisApplicationEventMulticaster")
        val jvm = before.required("jvm").longValue()
        val context = before.required("owner").intValue()
        check(jvm > 0 && (boot == null || boot == jvm) && (owner == null || owner == context))
        boot = jvm
        owner = context
        check(before.required("calls").isEmpty && before.required("control").intValue() == 0)
        check(http.post("$route/listener-study/begin", params).statusCode == 200)
        var id: String? = null
        withRestore({
            val receipt = json(http.post("$route/native/event", params))
            check(receipt.required("calls").intValue() == 1 && receipt.required("version").textValue() == "event-v1")
            val row = read()
            id = verifyListenerDelivery(row, role)
            Thread.sleep(1000)
            check(read() == row) { "Delayed listener delivery" }
        }) {
            withRestore({ check(http.post("$route/listener-study/clear", params).statusCode == 200) }) {
                val result = json(http.post("$route/native/event-cleanup", params))
                check(result.required("calls").intValue() == 0)
            }
            val cleared = read()
            check(cleared.required("calls").isEmpty && cleared.required("control").intValue() == 0)
        }
        return id
    }

    val first = requireNotNull(publish("A", "scalar-1"))
    withRestore({
        save(source)
        Thread.sleep(3000)
        check(publish("A", "scalar-1") == first)
        save(changed)
        check(publish("A", "scalar-2") == first)
        save(replaceOnce(changed, target, ""))
        publish(null, "scalar-2")
        save(changed)
        val next = requireNotNull(publish("A", "scalar-2"))
        check(next != first)
        save(replaceOnce(changed, target, target.replace("LifecycleListenerA", "LifecycleListenerB")))
        val replacement = requireNotNull(publish("B", "scalar-2"))
        check(replacement != first && replacement != next)
    }) {
        save(source)
        publish("A", "scalar-1")
        check(Files.readAllBytes(file).contentEquals(original))
    }
}

fun main() {
    listenerRegistrationFollowsXmlLifecycle()
    println("PASS listenerRegistrationFollowsXmlLifecycle")
}
