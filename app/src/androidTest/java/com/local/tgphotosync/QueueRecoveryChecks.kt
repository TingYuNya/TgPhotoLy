package com.local.tgphotosync

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import java.io.File
import java.util.UUID

/** 在临时数据库中测试旧版升级、可重试记录和跨频道回执。 */
internal fun checkQueueRecovery(context: Context) {
    val cameraRetry = checkNotNull(SyncService.ChangingFile.next(null, "MEDIA-CHANGED", 100))
    check(cameraRetry.retryAt == 2_100L)
    val secondRetry = checkNotNull(SyncService.ChangingFile.next(cameraRetry, "MEDIA-EMPTY", 2_100))
    val lastRetry = checkNotNull(SyncService.ChangingFile.next(secondRetry, "MEDIA-CHANGED", 8_100))
    check(secondRetry.retryAt == 8_100L && lastRetry.retryAt == 26_100L)
    check(SyncService.ChangingFile.next(lastRetry, "MEDIA-CHANGED", lastRetry.retryAt) == null)
    check(SyncService.ChangingFile.next(null, "SEND-UNKNOWN", 100) == null)
    check(SyncService.ChangingFile.next(null, "MEDIA-READ", 100)?.retryAt == 2_100L)
    val directory = File(context.cacheDir, "queue-check-${UUID.randomUUID()}")
    check(directory.mkdir())
    val isolated = object : ContextWrapper(context) {
        override fun getDatabasePath(name: String) = File(directory, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
            handler: DatabaseErrorHandler?) =
            SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY, handler)
    }
    try {
        SQLiteDatabase.openOrCreateDatabase(isolated.getDatabasePath("tg_sync.db"), null).use { old ->
            old.execSQL("CREATE TABLE media_records(media_id TEXT PRIMARY KEY, file_name TEXT, status TEXT, detail TEXT, updated_at INTEGER, log_scope TEXT)")
            old.execSQL("CREATE TABLE sync_log(log_id INTEGER PRIMARY KEY, media_id TEXT, file_name TEXT, status TEXT, detail TEXT, updated_at INTEGER, log_scope TEXT)")
            old.execSQL("""CREATE TABLE pending_delivery(id INTEGER PRIMARY KEY AUTOINCREMENT,
                media_id TEXT NOT NULL UNIQUE, file_name TEXT NOT NULL, channel_key TEXT NOT NULL UNIQUE,
                send_date TEXT NOT NULL, divider INTEGER NOT NULL CHECK(divider IN (0,1)), updated_at INTEGER NOT NULL,
                log_scope TEXT NOT NULL DEFAULT 'legacy', diagnostic TEXT)""")
            old.execSQL("""CREATE TABLE pending_archive_members(delivery_id INTEGER NOT NULL,
                media_id TEXT NOT NULL UNIQUE, file_name TEXT NOT NULL)""")
            val records = listOf(
                Triple("missing-old", "skip", "未配置 2022 年转发目标"),
                Triple("missing", "skip", "[TARGET-MISSING] 未配置 2025 年转发目标"),
                Triple("oversize", "skip", "[MEDIA-SIZE] 超过 49.5 MiB"),
                Triple("camera", "fail", "[MEDIA-CHANGED] 正在保存"),
                Triple("empty", "fail", "[MEDIA-EMPTY] 内容暂不可用"),
                Triple("auth", "fail", "[TG-401] 令牌无效"),
                Triple("auth404", "fail", "[TG-404] 令牌无效"),
                Triple("permission", "fail", "[TG-403] 没有权限"),
                Triple("sent", "ok", "")
            )
            for ((id, status, detail) in records) old.execSQL(
                "INSERT INTO media_records(media_id, status, detail, log_scope) VALUES(?, ?, ?, 'history')", arrayOf(id, status, detail)
            )
            old.execSQL("""INSERT INTO pending_delivery(id,media_id,file_name,channel_key,send_date,divider,updated_at)
                VALUES(1,'old-media','fixture.jpg','old-key','2024-01-02',0,1704153600000)""")
            old.version = 8
        }
        SyncDbHelper(isolated).use { helper ->
            check(helper.getDoneRecords().keys == setOf("permission", "sent"))
            check(helper.getUnroutedMedia() == setOf("missing-old", "missing"))
            check(helper.getRetryScopes().keys == setOf("camera", "empty", "auth", "auth404", "oversize"))
            val oldHold = helper.getPendingDeliveryHolds().single()
            check(helper.getPendingDeliveries(LogMediaScope.LEGACY).single().mediaId == "old-media")
            check(!oldHold.numericTarget)
            val newKey = "new-key"
            fun holds(record: SyncDbHelper.HeldMedia) =
                SyncService.DeliveryHolds(listOf(record), setOf(newKey), hasAliases = false)
            check(!holds(oldHold).blocks("new-media", newKey))
            check(holds(oldHold).blocks(oldHold.mediaId, newKey))
            val known = holds(helper.getPendingDeliveryHolds(setOf(oldHold.channelKey, newKey)).single())
            check(!known.blocks("new-media", newKey))
            check(known.blocks(oldHold.mediaId, newKey))
            check(!known.blocks("another-media", oldHold.channelKey))
            val numericHold = helper.getPendingDeliveryHolds().single()
            check(numericHold.numericTarget)
            val independent = holds(numericHold)
            check(!independent.blocks("new-media", newKey) && independent.count == 0)
            independent.hold("new-uncertain", newKey)
            check(!independent.blocks("later-media", newKey) && independent.blocks("new-uncertain", newKey))
            check(independent.count == 1)
        }
        val clip = MediaItem("vid_8@test!epoch", Uri.parse("content://media/test/video/media/8"), "clip.mp4",
            0L, 100L, false, generationModified = 9L)
        val scope = LogMediaScope.REALTIME
        SyncDbHelper(isolated).use { helper ->
            check(helper.markRecord(clip.id, clip.name, "fail", "[MEDIA-EMPTY] 等待视频写完", scope, clip))
            repeat(3) { check(helper.requeueChangedFiles(listOf(clip)) == setOf(clip.id)) }
            check(clip.id !in helper.getRetryScopes())
        }
        SyncDbHelper(isolated).use { helper ->
            check(helper.requeueChangedFiles(listOf(clip.copy(generationModified = null))) == setOf(clip.id))
            val sameSecond = clip.copy(generationModified = 10L)
            check(helper.requeueChangedFiles(listOf(sameSecond)).isEmpty())
            check(helper.getRetryScopes()[clip.id] == scope)
            check(!helper.markRecord(clip.id, clip.name, "fail", "[MEDIA-CHANGED] 等待视频写完", scope, sameSecond))
            check(helper.getSyncLog(scope, "fail").count { it.mediaId == clip.id } == 1)
            val larger = sameSecond.copy(size = 16L)
            check(helper.requeueChangedFiles(listOf(larger)).isEmpty())
            check(!helper.markRecord(clip.id, clip.name, "fail", "[MEDIA-CHANGED] 等待视频写完", scope, larger))
            val later = larger.copy(modified = 101L)
            check(helper.requeueChangedFiles(listOf(later)).isEmpty())
            check(!helper.markRecord(clip.id, clip.name, "fail", "[MEDIA-CHANGED] 等待视频写完", scope, later))
            check(helper.requestRetry(scope, clip.id) == 1)
            helper.markRecord(clip.id, clip.name, "ok", scope = scope)
            helper.requeueChangedFiles(listOf(later.copy(size = 999L)))
            check(helper.getDoneRecords()[clip.id] == "ok" && clip.id !in helper.getRetryScopes())

            val uncertain = clip.copy(id = "old-media")
            helper.markRecord(uncertain.id, uncertain.name, "fail", "[MEDIA-CHANGED] 等待视频写完", scope, uncertain)
            helper.requeueChangedFiles(listOf(uncertain.copy(size = 100L)))
            check(uncertain.id !in helper.getRetryScopes())
            check(helper.getPendingDeliveryHolds().single().mediaId == uncertain.id)
            val read = clip.copy(id = "read", size = 10)
            helper.markRecord(read.id, read.name, "fail", "[MEDIA-READ] 无法打开媒体。", scope)
            val future = System.currentTimeMillis() + 65_000L
            check(helper.retryLocalReads(listOf(read)) == 0)
            check(helper.retryLocalReads(listOf(read, clip, uncertain), future) == 1)
            check(read.id in helper.getRetryScopes() && uncertain.id !in helper.getRetryScopes())
            check(helper.getDoneRecords()[clip.id] == "ok")
        }
        checkDividerRejectionUpgrade(isolated)
        val v17 = RecoveryTestContext(context)
        try { checkV17QueueUpgrade(v17) } finally { v17.cleanUp() }
    } finally {
        directory.deleteRecursively()
    }
}

/** 26.12.6 中 channel_key 有表级 UNIQUE；真实 SQLite 升级必须保留旧核对按钮引用的行号。 */
private fun checkV17QueueUpgrade(context: Context) {
    val scope = LogMediaScope.HISTORY
    val target = "-1000012345500"
    val channel = telegramChannelKey(target)
    val older = "2026-11-26"
    val newer = "2026-12-07"
    val earlierId = SyncDbHelper(context).use { helper ->
        val sql = helper.writableDatabase
        sql.execSQL("DROP TRIGGER IF EXISTS pending_archive_member_not_already_held")
        sql.execSQL("DROP TABLE pending_delivery")
        sql.execSQL("""CREATE TABLE pending_delivery (
            id INTEGER PRIMARY KEY AUTOINCREMENT, media_id TEXT NOT NULL, file_name TEXT NOT NULL,
            channel_key TEXT NOT NULL UNIQUE, send_date TEXT NOT NULL, divider INTEGER NOT NULL CHECK(divider IN (0,1)),
            updated_at INTEGER NOT NULL, log_scope TEXT NOT NULL DEFAULT 'legacy' CHECK(log_scope IN ('legacy','history','realtime')),
            diagnostic TEXT, numeric_target INTEGER NOT NULL DEFAULT 0, target_scoped INTEGER NOT NULL DEFAULT 0 CHECK(target_scoped IN (0,1)))""")
        val id = helper.beginPendingDelivery("v17-unknown", "old.mp4", channel, older, false, scope,
            numericTarget = true, mediaRevision = "saved-version-17")
        helper.savePendingDiagnostic(id, "[SEND-UNKNOWN] HTTP 200")
        val deletedId = helper.beginPendingDelivery("v17-cleaned", "cleaned.jpg", "other-key", older, false, scope)
        check(helper.resolvePendingDelivery(deletedId, false))
        sql.version = 17
        id
    }
    SyncDbHelper(context).use { helper ->
        val carried = helper.getPendingDeliveries(scope).single()
        check(carried.id == earlierId && carried.diagnostic == "[SEND-UNKNOWN] HTTP 200")
        val divider = helper.beginPendingDelivery("current", "photo.jpg", channel, newer, true, scope, numericTarget = true)
        check(divider > earlierId + 1 && helper.resolvePendingDelivery(divider, true))
        val newMedia = helper.beginPendingDelivery("current", "photo.jpg", channel, newer, false, scope, numericTarget = true)
        check(helper.resolvePendingDelivery(newMedia, true, officialReceiptMs = 456L))
        check(helper.getChannelState(target) == SyncDbHelper.ChannelState(newer, newer))
        check("v17-unknown" !in helper.getDoneRecords())
        check(helper.resolvePendingDelivery(earlierId, true, scope))
        check(!helper.resolvePendingDelivery(earlierId, false, scope))
        check(helper.getChannelState(target) == SyncDbHelper.ChannelState(newer, newer))
        check(helper.getPendingDeliveries(scope).isEmpty() && helper.getDoneRecords()["v17-unknown"] == "ok")
    }
}

private fun checkDividerRejectionUpgrade(context: Context) {
    val realtime = LogMediaScope.REALTIME
    val history = LogMediaScope.HISTORY
    val rejection = "[TG-403] 分割线发送失败（HTTP 403，Telegram 403）：机器人没有向目标发送消息的权限（2025 年）"
    val missing = "[TG-400] 分割线发送失败（HTTP 400，Telegram 400）：找不到频道（2025 年）"
    SyncDbHelper(context).use { db ->
        db.markRecord("divider-permission", "one", "fail", rejection, realtime)
        db.markRecord("divider-target", "two", "fail", missing, history)
        db.markRecord("document-rejected", "three", "fail", rejection.replace("分割线发送失败", "媒体上传失败"), realtime)
        db.markRecord("divider-format", "four", "fail", "[TG-400] 分割线发送失败（HTTP 400，Telegram 400）：无法解析文字格式", history)
        db.markRecord("already-sent", "five", "ok", scope = realtime)
        db.beginPendingDelivery("uncertain-divider", "six", "fixture-target", "2025-10-21", true, realtime)
        db.writableDatabase.version = 13
    }
    SyncDbHelper(context).use { db ->
        val retried = db.getRetryScopes()
        check(retried["divider-permission"] == realtime && retried["divider-target"] == history)
        val done = db.getDoneRecords()
        check(done["document-rejected"] == "fail" && done["divider-format"] == "fail" && done["already-sent"] == "ok")
        check(db.getPendingDeliveries(realtime).any { it.mediaId == "uncertain-divider" && it.divider })
        check(db.getSyncLog(realtime, "fail").any { it.mediaId == "divider-permission" && it.detail == rejection })
    }
}
