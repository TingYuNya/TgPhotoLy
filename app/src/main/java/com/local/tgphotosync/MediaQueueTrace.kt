package com.local.tgphotosync

internal data class MediaQueueTrace(
    val name: String, val stage: String, val mayWaitForConnection: Boolean = false, val rateUntil: Long = 0
) {
    fun description(network: String?, elapsedMs: Long): String {
        val reason = when {
            mayWaitForConnection && network != null -> network
            mayWaitForConnection && rateUntil > elapsedMs -> "全局请求限流，等待允许重试"
            else -> stage
        }
        return "${name.replace('\n', ' ').replace('\r', ' ')} · ${reason.lineSequence().joinToString(" ")}"
    }
}

/** Built by the scheduler in gallery order. Status callbacks inspect one entry per destination. */
internal class MediaQueueTraceIndex(capacity: Int = 0) {
    private data class Entry(val target: String?, val initial: MediaQueueTrace)
    private val ordered = LinkedHashMap<String, Entry>(capacity)
    private val byTarget = LinkedHashMap<String, LinkedHashSet<String>>()
    private val blockedTargets = HashMap<String, String>()
    val ids: Set<String> get() = ordered.keys

    fun add(id: String, target: String?, trace: MediaQueueTrace) {
        ordered[id] = Entry(target, trace)
        if (target != null) byTarget.getOrPut(target) { LinkedHashSet() }.add(id)
    }

    fun remove(id: String) {
        val target = ordered.remove(id)?.target ?: return
        val members = byTarget[target] ?: return
        members.remove(id)
        if (members.isEmpty()) byTarget.remove(target)
    }

    fun setReason(id: String, reason: String) {
        ordered[id]?.let { ordered[id] = it.copy(initial = it.initial.copy(stage = reason)) }
    }

    fun blockTarget(target: String, reason: String) { blockedTargets[target] = reason }

    private fun current(id: String, active: Map<String, MediaQueueTrace>, rateUntil: Long): MediaQueueTrace {
        val entry = ordered.getValue(id)
        val trace = active[id] ?: blockedTargets[entry.target]?.let { entry.initial.copy(stage = it) } ?: entry.initial
        return trace.copy(rateUntil = rateUntil)
    }

    fun head(active: Map<String, MediaQueueTrace>, rateUntil: Long): MediaQueueTrace? =
        ordered.keys.firstOrNull()?.let { current(it, active, rateUntil) }

    fun targetHeads(active: Map<String, MediaQueueTrace>, rateUntil: Long): Map<String, MediaQueueTrace> {
        if (byTarget.size < 2) return emptyMap()
        return byTarget.mapValues { (_, ids) -> current(ids.first(), active, rateUntil) }
    }
}
