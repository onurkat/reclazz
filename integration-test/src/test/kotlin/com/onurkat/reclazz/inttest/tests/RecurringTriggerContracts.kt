package com.onurkat.reclazz.inttest.tests

import com.onurkat.reclazz.inttest.http.HttpResult

internal fun recurringTriggerContracts(case: (String, () -> Unit) -> Unit) {
    fun fire() = batchJson.createObjectNode().put("n", 2).put("entry", "body-B").put("exit", "body-B")
        .put("start", 161000L).put("finish", 161010L).put("thread", "worker")
    fun accepts(row: com.fasterxml.jackson.databind.JsonNode) = checkRecurringFire(row, 2, "body-B", 130000L, 136000L)
    fun rejects(name: String, run: () -> Unit) = case(name) { check(runCatching(run).isFailure) }
    case("recurringAcceptsOneCompletedFireInItsSlot") { accepts(fire()) }
    rejects("recurringRejectsSkippedSlot") { accepts(fire().put("start", 191000L).put("finish", 191010L)) }
    rejects("recurringRejectsDuplicateOrdinal") { accepts(fire().put("n", 1)) }
    rejects("recurringRejectsChangedInFlightFinish") { accepts(fire().put("exit", "body-A")) }
    rejects("recurringRejectsStaleNextStart") { accepts(fire().put("entry", "body-A")) }
    rejects("recurringRejectsOverlappingInvocations") { checkRecurringFire(fire(), 2, "body-B", 130000L, 161005L) }
    rejects("recurringRejectsStuckRunning") {
        val row = batchJson.createObjectNode().put("status","RUNNING").put("result","SUCCESS")
        row.putArray("fires").add(fire())
        checkRecurringStatus(row, 1)
    }
    rejects("recurringRejectsChangedControl") {
        checkRecurringControl(batchJson.createObjectNode().put("version","body-B").put("calls",1).put("status","FINISHED").put("result","SUCCESS"))
    }
    rejects("recurringRejectsCleanupResidue") { requireOwnedCleanup(HttpResult(200, """{"ownedRemaining":1}""")) }
}
