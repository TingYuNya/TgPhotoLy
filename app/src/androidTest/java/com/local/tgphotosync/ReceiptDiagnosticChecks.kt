package com.local.tgphotosync

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteException
import android.os.Bundle
import org.json.JSONObject
import java.io.File

/** 仅使用隔离数据库。若生成报告需要查询相册，测试立即失败。 */
internal fun checkReceiptDiagnostics(context: Context, output: Bundle) {
    val offline = object : ContextWrapper(context) {
        override fun getApplicationContext(): Context = this
        override fun getContentResolver(): ContentResolver = error("本地回执诊断不应读取相册或其他内容提供方")
    }
    val real = LogMediaScope.REALTIME
    val history = LogMediaScope.HISTORY
    val legacy = LogMediaScope.LEGACY
    check(ReceiptDiagnosticReport.read(offline).scopes.isEmpty())
    val zeroId = ReceiptDiagnosticReport.reason("[SEND-SCHEDULED] private-context（HTTP 200）")
    check("SEND-SCHEDULED" in zeroId && "HTTP 200" in zeroId && "private-context" !in zeroId)
    check(ReceiptDiagnostics.pendingScopes(offline).isEmpty())
    checkStoppedRealtimeReceiptHolds(offline, output)
    SyncDbHelper(context).use { db ->
        fun begin(label: String, scope: LogMediaScope, divider: Boolean = false) =
            db.beginPendingDelivery("private-id-$label", "private-name-$label", "private-channel-$label",
                "2026-01-01", divider, scope, numericTarget = true)

        val timedOut = begin("a", real)
        val interrupted = begin("b", real)
        val rejected = begin("c", history, divider = true)
        val migrated = begin("d", legacy)
        db.savePendingDiagnostic(timedOut,
            "[SEND-UNKNOWN] [NET-TIMEOUT] Telegram 请求超时，未能确认 Telegram 是否收到。")
        db.savePendingDiagnostic(rejected,
            "[SEND-UNKNOWN] Telegram 服务或网关异常（HTTP 502），未能确认是否收到。")
        db.savePendingDiagnostic(migrated, "untrusted-field @private-user /private-path private-secret")
        val scopes = listOf(real, history, legacy)
        fun pending() = scopes.flatMap { db.getPendingDeliveries(it) }
        val before = pending()
        val report = ReceiptDiagnosticReport.read(offline)
        check(report.scopes == scopes)
        check(ReceiptDiagnostics.pendingScopes(offline) == scopes)
        for (label in listOf("实时 2 条", "历史 1 条", "旧版 1 条", "媒体文件", "日期分隔线",
            "媒体阶段不适用", "SEND-UNKNOWN", "NET-TIMEOUT", "HTTP 502", "未保存具体原因")) {
            check(label in report.text) { "报告缺少分类或记录数：$label" }
        }
        check("private-" !in report.text && "untrusted-field" !in report.text)
        check(pending() == before && db.getDoneRecords().isEmpty())
        output.putString("pending_scope_redaction", "PASS")

        // 明确收到分隔线只推进日期。明确未收到的一项只解除该项，其他回执必须保留。
        check(!db.resolvePendingDelivery(rejected, true, real))
        check(db.resolvePendingDelivery(rejected, true, history))
        check(db.resolvePendingDelivery(timedOut, false, real))
        check(pending().map { it.id }.toSet() == setOf(interrupted, migrated))
        check(db.getDoneRecords().isEmpty())
        check(ReceiptDiagnosticReport.read(offline).scopes == listOf(real, legacy))
        check(db.resolvePendingDelivery(interrupted, true, real))
        check(db.getDoneRecords()["private-id-b"] == "ok")
        check(db.resolvePendingDelivery(migrated, false, legacy))
        check(ReceiptDiagnosticReport.read(offline).scopes.isEmpty())
        check(ReceiptDiagnostics.pendingScopes(offline).isEmpty())
        output.putString("manual_scope_resolution", "PASS")

        val t = System.currentTimeMillis() - 5 * 3_600_000L
        fun trace(id: String, added: Long?, found: Long, readable: Long?, request: Long?, receipt: Long?) {
            db.writableDatabase.execSQL("""INSERT INTO media_trace
                (media_id,log_scope,name,image,added_ms,discovered_ms,locked,readable_ms,request_ms,receipt_ms)
                VALUES(?, 'realtime', ?, 1, ?, ?, 0, ?, ?, ?)""",
                arrayOf("private-id-$id", "private-name-$id", added, found, readable, request, receipt))
            if (receipt != null) db.markRecord("private-id-$id", "private-name-$id", "ok", scope = real)
        }
        val requestAt = t + 3_000
        trace("delayed", t, t + 1_000, t + 2_000, requestAt, requestAt + 3 * 3_600_000L)
        trace("clock", t, t + 50_000, t + 49_000, t + 51_000, t + 53_000)
        trace("reading", t + 60_000, t + 62_000, null, null, null)
        trace("queued", null, t + 64_000, t + 65_000, null, null)
        val reading = db.mediaTrace("private-id-reading", real)
        val queued = db.mediaTrace("private-id-queued", real)
        val traces = ReceiptDiagnosticReport.read(offline)
        for (label in listOf("系统入库（估算） 未记录", "应用发现", "开始请求 未记录", "官方回执 未记录",
            "发现→可读 时钟顺序异常", "可读→开始请求 未记录", "开始请求→官方回执 3小时0分0秒")) {
            check(label in traces.text) { "实时轨迹未区分：$label" }
        }
        check("private-" !in traces.text && traces.scopes.isEmpty())
        check(reading != null && reading.readableMs == null && db.mediaTrace("private-id-reading", real) == reading)
        check(queued != null && queued.requestMs == null && db.mediaTrace("private-id-queued", real) == queued)
        output.putString("trace_latency_and_missing_stages", "PASS")

        // 已收到明确拒绝的失败记录独立于待核对账本。报告只允许展示受控分类。
        db.markRecord("private-fail-id-a", "private-file-a", "fail",
            "[TG-403] private-server-body（HTTP 403，Telegram 403） @private-user", real)
        db.markRecord("private-fail-id-b", "private-file-b", "fail",
            "[MEDIA-READ] private-path private-secret", history)
        db.markRecord("private-fail-id-c", "private-file-c", "fail",
            "[UNRECOGNIZED-DIAGNOSTIC] private-raw-exception", legacy)
        val originalFailures = scopes.associateWith { db.getFailureRecords(it) }
        val failures = ReceiptDiagnosticReport.read(offline)
        for (label in listOf("最近失败记录", "[TG-403]", "[MEDIA-READ]", "未记录可识别的错误码")) {
            check(label in failures.text) { "失败报告未展示受控分类：$label" }
        }
        check("private-" !in failures.text && "UNRECOGNIZED-DIAGNOSTIC" !in failures.text)
        check(failures.scopes.isEmpty() && pending().isEmpty())
        check(originalFailures == scopes.associateWith { db.getFailureRecords(it) })
        output.putString("confirmed_failure_redaction", "PASS")
    }
}

private fun checkStoppedRealtimeReceiptHolds(context: Context, output: Bundle) {
    check(SyncService.awaitStoppedForRules(0))
    check(SyncService.snapshot.pendingReviewTargets == 0)
    val bot = "17:" + "test-only"
    val live = RealtimeTarget(-100000000081, RealtimeTargetKind.CHANNEL, "synthetic-live", null)
    val history = RealtimeTarget(-100000000082, RealtimeTargetKind.CHANNEL, "synthetic-history", null)
    check(ForwardingRoutes.saveBotToken(context, bot, history = false))
    check(ForwardingRoutes.saveBotToken(context, bot, history = true))
    check(ForwardingRoutes.save(context, ForwardingOptions(ForwardingMode.BY_YEAR, mapOf("2025" to history), null), bot))
    check(RealtimeSyncSettings.setTarget(context, live.chatId.toString(), bot))

    fun report(expected: Int, source: String = "receipt_ledger"): JSONObject {
        val snapshot = JSONObject(RealtimeLogContext.read(context))
        check(snapshot.getString("service") == "stopped")
        check(snapshot.getString("held_targets_source") == source)
        check(snapshot.getInt("held_targets") == expected) { "停止后待核对目标数应为 $expected，实际 $snapshot" }
        check(snapshot.getJSONArray("issues").toString().contains("TARGET-RECEIPT-PENDING") == (expected > 0))
        if (expected == 0) check(snapshot.has("held_receipt") && snapshot.isNull("held_receipt"))
        return snapshot
    }

    SyncDbHelper(context).use { db ->
        val historic = LogMediaScope.HISTORY
        val realtime = LogMediaScope.REALTIME
        val legacy = LogMediaScope.LEGACY
        fun begin(id: String, target: String, scope: LogMediaScope, numeric: Boolean = false) =
            db.beginPendingDelivery(id, "test-file", telegramChannelKey(target), "2026-01-01", false, scope, numeric)

        report(0)
        val unrelated = begin("other-history", history.chatId.toString(), historic)
        db.savePendingDiagnostic(unrelated, "[SEND-SCHEDULED] unrelated-private-data（HTTP 200）")
        report(0)
        val shared = begin("archive:test", live.chatId.toString(), historic)
        for (member in 1..2) {
            db.writableDatabase.execSQL("INSERT INTO pending_archive_members VALUES (?, ?, ?)",
                arrayOf(shared, "member-$member", "test-file"))
        }
        val liveTargets = setOf(live.chatId.toString())
        val knownKeys = setOf(telegramChannelKey(live.chatId.toString()), telegramChannelKey(history.chatId.toString()))
        check(db.receiptHolds(liveTargets, knownKeys, running = true).sample == null)
        check(db.receiptHolds(setOf("@legacy_target"), knownKeys, running = true).sample?.issue?.code == "SEND-SCHEDULED")
        val old = report(1).getJSONObject("held_receipt")
        check(old.getString("scope") == "history" && old.getString("stage") == "archive_checkpoint")
        check(!old.has("error_code"))
        db.savePendingDiagnostic(shared, "[SEND-UNKNOWN] [NET-TIMEOUT] private-payload（HTTP 502）")
        check(db.receiptHolds(liveTargets, knownKeys, running = true).sample?.issue?.code == "SEND-UNKNOWN")
        val summary = report(1).getJSONObject("held_receipt")
        check(summary.getString("scope") == "history" && summary.getString("stage") == "archive_checkpoint")
        check(summary.getString("error_code") == "SEND-UNKNOWN" && summary.getString("network_code") == "NET-TIMEOUT")
        check(summary.getInt("http_status") == 502 && summary.getLong("event_at_ms") > 0)
        check(summary.length() == 6 && "private" !in summary.toString() && "test-file" !in summary.toString())
        val alias = begin("unknown-alias", "@synthetic_alias", legacy)
        val oldRealtime = begin("old-realtime", "-100000000083", realtime, numeric = true)
        report(3)
        check(db.resolvePendingDelivery(shared, false, historic))
        check(db.resolvePendingDelivery(alias, false, legacy))
        check(db.receiptHolds(liveTargets, knownKeys, running = true).sample == null)
        report(1)
        check(RealtimeSyncSettings.setTarget(context, null))
        report(1, "receipt_ledger_realtime_scope")
        check(db.resolvePendingDelivery(oldRealtime, false, realtime))
        report(0, "receipt_ledger_realtime_scope")
        check(db.getPendingDeliveries(historic).single().id == unrelated)

        check(RealtimeSyncSettings.useHistory(context))
        val reused = report(1).getJSONObject("held_receipt")
        check(reused.getString("error_code") == "SEND-SCHEDULED" && reused.getInt("http_status") == 200)
        check(db.resolvePendingDelivery(unrelated, false, historic))
        report(0)
    }
    output.putString("stopped_realtime_receipt_holds", "PASS")

    val brokenDatabase = object : ContextWrapper(context) {
        override fun getDatabasePath(name: String): File = throw SQLiteException("模拟本地数据库不可读")
    }
    val unavailable = JSONObject(RealtimeLogContext.read(brokenDatabase))
    check(unavailable.has("held_targets") && unavailable.isNull("held_targets"))
    check(unavailable.has("held_receipt") && unavailable.isNull("held_receipt"))
    check(unavailable.getString("held_targets_source") == "read_failed")
    check("TARGET-RECEIPT-READ" in unavailable.getJSONArray("issues").toString())
    check("TARGET-RECEIPT-PENDING" !in unavailable.getJSONArray("issues").toString())
    output.putString("realtime_receipt_hold_read_failure", "PASS")
}
