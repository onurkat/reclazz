package com.onurkat.reclazz.inttest.tests

import com.fasterxml.jackson.databind.node.ObjectNode

internal fun cartServiceOracleContracts(case: (String, () -> Unit) -> Unit) {
    val pair = mapOf("target" to "11", "control" to "12")
    val run = "fixture"
    fun observation(warning: String, calculated: Boolean): ObjectNode {
        val result = batchJson.createObjectNode().put("start", 42L)
        for ((role, pk) in pair) {
            val row = result.putObject(role).put("pk", pk).put("code", "reclazz-cart-$run-$role")
                .put("owner", "1").put("currency", "EUR").put("entries", 0).put("service", pk.toInt())
                .put("beforeCalculated", calculated).put("afterCalculated", true)
            val warnings = row.putArray("warnings")
            if (role == "target") warnings.add(warning)
        }
        return result
    }
    val baseline = observation("empty-basket-A", false)
    case("cartServiceAcceptsCalculatedBaselineAndSave") {
        verifyCartServiceResult(baseline, pair, run, "empty-basket-A", null)
        verifyCartServiceResult(observation("empty-basket-B", true), pair, run, "empty-basket-B", baseline)
    }
    fun rejects(name: String, mutate: (ObjectNode) -> Unit) = case(name) {
        val saved = observation("empty-basket-B", true)
        mutate(saved)
        check(runCatching { verifyCartServiceResult(saved, pair, run, "empty-basket-B", baseline) }.isFailure)
    }
    rejects("cartServiceRejectsStaleWarning") { it.withObject("/target").putArray("warnings").add("empty-basket-A") }
    rejects("cartServiceRejectsExtraWarning") { it.withObject("/target").putArray("warnings").add("empty-basket-B").add("other") }
    rejects("cartServiceRejectsChangedControl") { it.withObject("/control").putArray("warnings").add("unexpected") }
    rejects("cartServiceRejectsSubstitutedCart") { it.withObject("/target").put("pk", "12") }
    rejects("cartServiceRejectsJvmRestart") { it.put("start", 43L) }
    rejects("cartServiceRejectsMissingCalculation") { it.withObject("/control").put("afterCalculated", false) }
}
