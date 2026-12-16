package com.onurkat.reclazz.inttest.tests

import com.onurkat.reclazz.inttest.http.HttpResult

internal fun processDecisionContracts(case: (String, () -> Unit) -> Unit) {
    fun row(node: String, state: String = "RUNNING", result: String = "") =
        batchJson.createObjectNode().put("pk", "11").put("nonce", "fixture").put("code", "reclazz-decision-fixture")
            .put("definition", "reclazz-process-decision").put("version", "1").put("jvmStart", 1L)
            .put("state", state).put("result", result).also { it.putArray("actions").add(node) }
    fun rejects(name: String, action: () -> Unit) = case(name) { check(runCatching(action).isFailure) }
    case("decisionAcceptsNativeNokWaitAndDeclaredFailedEnd") {
        val selected = row("nokReached")
        requireProcessIdentity(row("held"), selected)
        requireDecisionNode(selected, "nokReached")
        requireProcessTerminal(row("", "FAILED"), "nokReached")
    }
    rejects("decisionRejectsHeldOnOldBranch") { requireDecisionNode(row("okReached"), "nokReached") }
    rejects("decisionRejectsFreshOnWrongUndoBranch") { requireDecisionNode(row("nokReached"), "okReached") }
    rejects("decisionRejectsFailureBeforeSelection") { requireDecisionNode(row("nokReached", "FAILED"), "nokReached") }
    rejects("decisionRejectsErrorEnd") { requireProcessTerminal(row("", "ERROR"), "nokReached") }
    rejects("decisionRejectsChangedProcess") { requireProcessIdentity(row("held"), row("okReached").put("pk", "12")) }
    rejects("decisionRejectsJvmChange") { requireProcessIdentity(row("held"), row("okReached").put("jvmStart", 2L)) }
    rejects("decisionRejectsChangedControl") { requireProcessTerminal(row("", "SUCCEEDED", "changed"), null) }
    rejects("decisionRejectsCleanupResidue") { requireOwnedCleanup(HttpResult(200, """{"ownedRemaining":1}""")) }
}
