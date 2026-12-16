package com.onurkat.reclazz.inttest.tests

internal fun listenerDeliveryContracts(case: (String, () -> Unit) -> Unit) {
    val id = "cc08cc81-c853-4994-8b6f-fd4f0e482375"
    fun row(control: Int, vararg roles: String) = batchJson.createObjectNode().apply {
        put("control", control)
        put("controlBody", "event-v1")
        val calls = putArray("calls")
        for (role in roles) calls.addObject().put("role", role).put("id", id)
    }
    case("removed listener leaves only the unchanged control") {
        check(verifyListenerDelivery(row(1), null) == null)
    }
    case("a single replacement returns its instance identity") {
        check(verifyListenerDelivery(row(1, "B"), "B") == id)
    }
    fun rejects(title: String, expected: String?, control: Int, vararg roles: String) = case(title) {
        check(runCatching { verifyListenerDelivery(row(control, *roles), expected) }.isFailure)
    }
    rejects("reject stale receiver after removal", null, 1, "A")
    rejects("reject both implementations after replacement", "B", 1, "A", "B")
    rejects("reject lost replacement", "B", 1)
    rejects("reject original instead of replacement", "B", 1, "A")
    rejects("reject duplicate listener after identical save", "A", 1, "A", "A")
    rejects("reject missing control", "A", 0, "A")
    rejects("reject duplicate control", null, 2)
}
