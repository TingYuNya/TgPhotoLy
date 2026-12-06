package com.local.tgphotosync

internal const val MAX_SYNC_CHANNELS = 6

internal fun <T> planChannelLanes(ordered: List<T>, target: (T) -> String?): List<List<T>> {
    if (ordered.isEmpty()) return emptyList()
    // 同一频道可能同时填写数字 ID 和一个或多个公开别名。
    // 含别名时统一串行，避免对同一频道开两条通道并打乱分割线。
    if (ordered.any { target(it)?.startsWith("@") == true }) return listOf(ordered)
    return ordered.groupBy(target).values.toList()
}
