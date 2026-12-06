package com.local.tgphotosync

internal fun checkParallelQueueTrace() {
    val queue = MediaQueueTraceIndex()
    queue.add("a1", "A", MediaQueueTrace("first", "waiting"))
    check(queue.targetHeads(emptyMap(), 0).isEmpty())
    queue.add("b1", "B", MediaQueueTrace("second", "waiting"))
    queue.add("a2", "A", MediaQueueTrace("third", "waiting"))
    val active = mapOf("a1" to MediaQueueTrace("first", "connecting", mayWaitForConnection = true),
        "b1" to MediaQueueTrace("second", "awaiting receipt"))
    val heads = queue.targetHeads(active, 4_000)
    check(heads.keys.toList() == listOf("A", "B"))
    check(heads.getValue("A").description(null, 3_000).contains("限流"))
    check(heads.getValue("B").description(null, 3_000) == "second · awaiting receipt")
    check(heads.getValue("A").description("network unavailable", 5_000).contains("network unavailable"))
    check(queue.head(active, 0)?.name == "first")
    queue.remove("a1")
    queue.blockTarget("A", "channel rejected")
    queue.setReason("b1", "receipt unknown")
    check(queue.head(emptyMap(), 0)?.stage == "receipt unknown")
    val after = queue.targetHeads(emptyMap(), 0)
    check(after.getValue("A").description(null, 0) == "third · channel rejected")
    check(after.getValue("B").description(null, 0) == "second · receipt unknown")
    queue.remove("b1")
    check(queue.targetHeads(emptyMap(), 0).isEmpty() && queue.head(emptyMap(), 0)?.name == "third")
}
