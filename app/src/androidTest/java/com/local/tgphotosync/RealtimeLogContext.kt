package com.local.tgphotosync

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** Test-only snapshot of the scheduler and durable receipt state. */
internal object RealtimeLogContext {
    private data class HeldTargets(
        val count: Int?, val source: String, val sample: ReceiptHold? = null, val readFailed: Boolean = false
    )
    fun read(context: Context): String {
        val state = SyncService.snapshot
        val live = RealtimeSyncSettings.load(context)
        val token = ForwardingRoutes.botToken(context)
        val issues = mutableListOf<String>()
        val fullAccess = MainActivity.hasFullMediaAccess(context)
        val sources = RealtimePhotoSources.load(context)
        val rules = runCatching { SyncRulesStore.load(context) }.getOrNull()
        if (!state.running || state.mode == SyncMode.HISTORY_ONLY) issues += "LIVE-NOT-RUNNING"
        if (!fullAccess) issues += "MEDIA-PERMISSION"
        if (!live.enabled) issues += "LIVE-DISABLED"
        if (sources.isEmpty()) issues += "SOURCE-NONE"
        if (rules == null) issues += "RULES-READ"
        if (!SyncContinuity.noticeRequirementMet(context)) issues += "NOTIFICATION-REQUIRED"
        val targetConfig = if (runCatching { SyncConfig.validateToken(token) }.isFailure) {
            issues += "BOT-CONFIG"
            null
        } else if (ForwardingRoutes.credentialRejection(context, token) != null) {
            issues += "BOT-REJECTED"
            null
        } else {
            runCatching { RealtimeSyncSettings.activeConfig(context, restoring = state.running) }.getOrElse {
                issues += "TARGET-CONFIG"
                null
            }
        }
        val held = readHolds(context, state, live, targetConfig)
        if ((held.count ?: 0) > 0) issues += "TARGET-RECEIPT-PENDING"
        if (held.readFailed) issues += "TARGET-RECEIPT-READ"
        if (state.running && state.rejectedTargets > 0) issues += "TARGET-REJECTED"
        if (state.running && state.filtered > 0) issues += "ITEMS-FILTERED"
        state.connectionWait?.let { detail ->
            issues += TelegramNetworkIssue.entries.firstOrNull { detail.contains("[${it.code}]") }?.code ?: "NET-WAIT"
        }
        return JSONObject().apply {
            put("event", "realtime_snapshot")
            put("at", Instant.now().toString())
            put("app", context.packageManager.getPackageInfo(context.packageName, 0).versionName)
            put("android_api", Build.VERSION.SDK_INT)
            put("service", if (state.running) state.mode?.storedValue ?: "running" else "stopped")
            put("media_access", if (fullAccess) "full" else if (MainActivity.hasPartialMediaAccess(context)) "selected" else "none")
            put("enabled_sources", JSONArray(PhotoOrigin.entries.filter { it in sources }.map { it.key }))
            put("rule_photos_default", rules?.includePhotos ?: JSONObject.NULL)
            put("rule_videos_default", rules?.includeVideos ?: JSONObject.NULL)
            put("rule_year_overrides", rules?.let { JSONObject(it.yearMedia.mapKeys { entry -> entry.key.toString() }) } ?: JSONObject.NULL)
            put("route_mode", TelegramRouteSettings(context).read().mode.name)
            put("held_targets", held.count ?: JSONObject.NULL)
            put("held_targets_source", held.source)
            put("held_receipt", held.sample?.json() ?: JSONObject.NULL)
            put("rejected_targets", if (state.running) state.rejectedTargets else JSONObject.NULL)
            put("issues", JSONArray(issues))
        }.toString()
    }

    private fun readHolds(
        context: Context, state: SyncSnapshot, live: RealtimeOptions, config: SyncConfig?
    ): HeldTargets {
        val scheduler = if (state.running) HeldTargets(state.pendingReviewTargets, "scheduler") else null
        if (scheduler?.count == 0) return scheduler
        // 暂停画面出现后，发送线程仍可能在清理预约。不等待线程，也不占用启动锁查询数据库。
        fun settled() = SyncService.snapshot === state && SyncService.awaitStoppedForRules(0)
        if (!state.running && !settled()) return HeldTargets(null, "service_transition")
        val held = try {
            val history = if (state.running && state.mode != SyncMode.REALTIME_ONLY) {
                runCatching { ForwardingRoutes.activeConfig(context) }.getOrNull()
            } else null
            val liveTargets = if (state.running && state.mode == SyncMode.HISTORY_ONLY) emptySet() else
                config?.let { live.dedicatedTarget(it)?.let(::setOf) ?: it.channels.values.toSet() }.orEmpty()
            val historyTargets = history?.let { it.channels.filterKeys { year -> it.unified || year != "default" }.values }
            val activeTargets = liveTargets + historyTargets.orEmpty()
            val numericKeys = buildSet {
                (config?.channels?.values.orEmpty() + history?.channels?.values.orEmpty()).filter { it.toLongOrNull() != null }
                    .forEach { add(telegramChannelKey(it)) }
                live.target?.takeIf { it.toLongOrNull() != null }?.let { add(telegramChannelKey(it)) }
                ForwardingRoutes.load(context)?.let { saved ->
                    saved.years.values.forEach { add(telegramChannelKey(it.chatId.toString())) }
                    saved.unified?.let { add(telegramChannelKey(it.chatId.toString())) }
                }
            }
            val receipts = SyncDbHelper(context).use { it.receiptHolds(activeTargets, numericKeys, state.running) }
            // 无有效方向时，只能确定直接属于实时任务的待核对记录。
            val source = if (activeTargets.isEmpty()) "receipt_ledger_realtime_scope" else "receipt_ledger"
            scheduler?.copy(sample = receipts.sample) ?: HeldTargets(receipts.count, source, receipts.sample)
        } catch (_: RuntimeException) {
            scheduler?.copy(readFailed = true) ?: HeldTargets(null, "read_failed", readFailed = true)
        }
        return if (state.running || settled()) held else HeldTargets(null, "service_transition")
    }

    private fun ReceiptHold.json() = JSONObject().apply {
        put("scope", scope.storedValue)
        put("stage", stage.value)
        put("event_at_ms", time.takeIf { it > 0 } ?: JSONObject.NULL)
        issue.code?.let { put("error_code", it) }
        issue.http?.let { put("http_status", it) }
        issue.network?.let { put("network_code", it) }
    }
}

internal data class ReceiptHold(val scope: LogMediaScope, val stage: UploadLogStage, val time: Long, val issue: UploadIssue)
internal data class ReceiptHolds(val count: Int, val sample: ReceiptHold?)

internal fun SyncDbHelper.receiptHolds(activeTargets: Set<String>, knownNumericKeys: Set<String>, running: Boolean): ReceiptHolds {
    val activeKeys = activeTargets.mapTo(HashSet(), ::telegramChannelKey)
    val activeAlias = activeTargets.any { it.startsWith('@') }
    return readableDatabase.rawQuery(
        """SELECT channel_key, numeric_target, log_scope, divider, media_id LIKE 'archive:%',
                  updated_at, substr(diagnostic, 1, 384) FROM pending_delivery ORDER BY id DESC""", null
    ).use { cursor ->
        // 一个目标可能留有多条独立的媒体回执。这里与运行中的目标数保持同一口径。
        val targetKeys = HashSet<String>()
        var sample: ReceiptHold? = null
        while (cursor.moveToNext()) {
            val key = cursor.getString(0)
            val scope = LogMediaScope.fromStored(cursor.getString(2))
            val unknownTarget = cursor.getInt(1) == 0 && key !in knownNumericKeys
            val matchesRoute = activeAlias || key in activeKeys || (activeKeys.isNotEmpty() && unknownTarget)
            if (!matchesRoute && (running || scope != LogMediaScope.REALTIME)) continue
            val issue = UploadIssue.fromLegacyDetail(cursor.getString(6))
            // 运行中无明确诊断的预约可能仍在等待正常回执。
            if (running && issue.code != "SEND-UNKNOWN" && issue.code != "SEND-SCHEDULED") continue
            targetKeys.add(key)
            if (sample == null || (sample.issue.code == null && issue.code != null)) {
                val stage = when {
                    cursor.getInt(3) != 0 -> UploadLogStage.DIVIDER
                    cursor.getInt(4) != 0 -> UploadLogStage.ARCHIVE
                    else -> UploadLogStage.CHECKPOINT
                }
                sample = ReceiptHold(scope, stage, cursor.getLong(5), issue)
            }
        }
        ReceiptHolds(targetKeys.size, sample)
    }
}
