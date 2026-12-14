package com.local.tgphotosync

import android.content.Context
import android.net.Uri

/** 使用隔离测试库，不查询本机相册或 Telegram。 */
internal fun checkGalleryLogDetails(context: Context) {
    check(context.getString(R.string.sync_notice_realtime_active) == "Syncing media in real time")
    val state = SyncSnapshot(running = true, mode = SyncMode.REALTIME_ONLY, detail = "等待新文件", backfillCount = 12)
    val message = context.galleryQueueMessage(LogMediaScope.REALTIME, state)
    check(message == state.detail + "\n" + context.getString(R.string.trace_backfill, 12))
    check(context.galleryQueueMessage(LogMediaScope.HISTORY, state) == null)
    check(context.galleryQueueMessage(LogMediaScope.REALTIME, state.copy(running = false)) == null)
    check(context.galleryQueueMessage(LogMediaScope.REALTIME, state.copy(backfillCount = 0)) == state.detail)
    val raw = "private-path @private-account private-error"
    val reasons = mapOf(
        "MEDIA-CORRUPT" to "损坏", "MEDIA-INCOMPLETE" to "不完整", "MEDIA-REINDEX" to "重新登记",
        "MEDIA-DUPLICATE" to "相同原件", "MEDIA-LATE" to "保持顺序", "SEND-LIMIT" to "机会已用完",
        "MEDIA-SIZE" to "49.5 MiB"
    )
    for ((code, hint) in reasons) {
        val reason = context.galleryLogReason("skip", "[$code] $raw")
        check("[$code]" in reason && hint in reason && "private" !in reason)
    }
    check("private" !in context.galleryLogReason("fail", "[OTHER-ERROR] $raw"))
    val pending = context.galleryLogReason("pending", "[SEND-UNKNOWN] [NET-TIMEOUT] $raw（HTTP 502）")
    check("超时" in pending && "HTTP 502" in pending && "private" !in pending)
    check(galleryLogName("private-path/photo.jpg") == "photo.jpg")
    check("private" !in checkNotNull(galleryLogName("private-folder\\@private_account.jpg")))
    check("@" !in checkNotNull(galleryLogName("file@user.jpg")))

    SyncDbHelper(context).use { db ->
        val live = LogMediaScope.REALTIME
        val id = "detail-synthetic"
        val item = MediaItem(id, Uri.EMPTY, "private-name", 10, 10, true, added = 5, origin = PhotoOrigin.CAMERA)
        db.recordTraceDiscovery(listOf(item), live, 10_000L)
        db.recordTraceDiscovery(listOf(item.copy(origin = PhotoOrigin.DOWNLOAD)), live, 12_000L)
        db.recordTraceStage(id, live, MediaTraceStage.READABLE, 14_000L)
        db.recordTraceStage(id, live, MediaTraceStage.REQUEST, 17_000L)
        val sql = db.writableDatabase
        sql.execSQL("UPDATE media_trace SET receipt_ms=30000 WHERE media_id=?", arrayOf(id))
        val missing = context.getString(R.string.trace_unknown)
        val noTrace = context.getString(R.string.trace_no_data)
        val receiptMissing = context.getString(R.string.trace_receipt, missing)
        check(noTrace in db.galleryTimeline(context, id, LogMediaScope.HISTORY, "ok", 32_000L))
        check(noTrace in db.galleryTimeline(context, id, live, "fail", 9_000L))
        val early = db.galleryTimeline(context, id, live, "fail", 16_000L)
        check("拍摄" in early && "下载" !in early && "private" !in early)
        check(context.getString(R.string.trace_readable, missing) !in early)
        check(context.getString(R.string.trace_request, missing) in early && receiptMissing in early)
        val later = db.galleryTimeline(context, id, live, "ok", 32_000L)
        check(receiptMissing !in later && context.getString(R.string.trace_receipt_hint) in later)

        sql.execSQL("""INSERT INTO live_send_queue
            (media_id,channel_key,discovered,attempts,skipped,first_request,second_request,last_issue)
            VALUES(?, 'private-a',10000,2,1,17000,21000,'NET-TIMEOUT'),
                  (?, 'private-b',10000,1,1,18000,NULL,'NET-BODY')""", arrayOf(id, id))
        fun skipped(key: String): String {
            val logId = sql.compileStatement("""INSERT INTO sync_log
                (media_id,file_name,status,detail,updated_at,log_scope,alert_target_key)
                VALUES(?,'private-name','skip','[SEND-LIMIT] private',24000,'realtime',?)""").use {
                it.bindString(1, id)
                it.bindString(2, key)
                it.executeInsert()
            }
            return db.galleryTimeline(context, id, live, "skip", 24_000L, logId, issue = UploadIssue.of("SEND-LIMIT"))
        }
        val first = skipped("private-a")
        check("首发尝试" in first && "补发尝试" in first && "NET-TIMEOUT" in first && "NET-BODY" !in first)
        check(receiptMissing in first && "private" !in first)
        val second = skipped("private-b")
        check("首发尝试" in second && "补发尝试" !in second && "NET-TIMEOUT" !in second)
        sql.execSQL("UPDATE media_trace SET origin=NULL WHERE media_id=?", arrayOf(id))
        val legacy = db.galleryTimeline(context, id, live, "ok", 32_000L)
        check(context.getString(R.string.trace_origin, missing) in legacy)
    }
}
