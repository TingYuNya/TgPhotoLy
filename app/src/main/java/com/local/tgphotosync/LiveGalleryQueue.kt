package com.local.tgphotosync

import android.content.ContentUris
import android.database.sqlite.SQLiteDatabase
import androidx.core.database.sqlite.transaction

internal data class LiveQueueSlot(
    val modified: Long, val rowId: Long, val discovered: Long, val attempts: Int, val skipped: Boolean,
    val originalModified: Long? = null
)

private data class PriorLiveRequest(val at: Long, val revision: String?)

internal const val LIVE_IMAGE_SETTLE_MS = 10_000L
internal class LiveQueueSkip(val issue: String, message: String) : Exception(message)

internal fun createLiveGalleryQueue(db: SQLiteDatabase) {
    db.execSQL("""CREATE TABLE IF NOT EXISTS live_send_queue (
        media_id TEXT NOT NULL, channel_key TEXT NOT NULL, modified INTEGER, row_id INTEGER,
        discovered INTEGER NOT NULL, attempts INTEGER NOT NULL DEFAULT 0 CHECK(attempts BETWEEN 0 AND 2),
        skipped INTEGER NOT NULL DEFAULT 0, first_request INTEGER, second_request INTEGER, last_issue TEXT, retired_revision TEXT,
        original_modified INTEGER, content_digest TEXT,
        CHECK(skipped=1 OR (modified IS NOT NULL AND row_id IS NOT NULL)),
        PRIMARY KEY(media_id,channel_key))""")
    db.execSQL("""CREATE INDEX IF NOT EXISTS live_send_position ON live_send_queue(channel_key,modified,row_id,media_id)
        WHERE attempts>0 AND modified IS NOT NULL""")
    createLiveRevisionIndex(db)
}

/** 数据库 22：只增列。记录哪些实时视频因压缩让路，供「发现过晚」判定豁免。 */
internal fun addLiveCompressDeferral(db: SQLiteDatabase) {
    val existing = db.rawQuery("PRAGMA table_info(live_send_queue)", null).use { columns ->
        val name = columns.getColumnIndexOrThrow("name")
        generateSequence { if (columns.moveToNext()) columns.getString(name) else null }.toSet()
    }
    if ("compress_deferred" !in existing) {
        db.execSQL("ALTER TABLE live_send_queue ADD COLUMN compress_deferred INTEGER NOT NULL DEFAULT 0")
    }
}

/** 仅在尚未发出任何请求时登记让路，已开始发送的项目保持原规则。 */
internal fun SyncDbHelper.markCompressDeferred(id: String, key: String): Boolean =
    writableDatabase.compileStatement("""UPDATE live_send_queue SET compress_deferred=1
        WHERE media_id=? AND channel_key=? AND attempts=0 AND skipped=0 AND compress_deferred=0""").use {
        it.bindString(1, id)
        it.bindString(2, key)
        it.executeUpdateDelete()
    } > 0

internal fun SyncDbHelper.isCompressDeferred(id: String, key: String): Boolean =
    readableDatabase.rawQuery("SELECT compress_deferred FROM live_send_queue WHERE media_id=? AND channel_key=?",
        arrayOf(id, key)).use { it.moveToFirst() && it.getInt(0) != 0 }

/** 同一视频是否仍有其他接收方未确认、未结束（可能还需要压缩版补发）。 */
internal fun SyncDbHelper.hasOtherLiveRecipients(id: String, key: String): Boolean =
    readableDatabase.rawQuery(
        """SELECT 1 FROM live_send_queue WHERE media_id=? AND channel_key<>?
            AND skipped=0 AND attempts<2
            AND COALESCE((
                SELECT t.confirmed_at IS NOT NULL FROM gallery_target_delivery t
                WHERE t.media_id=live_send_queue.media_id AND t.channel_key=live_send_queue.channel_key
            ), EXISTS(
                SELECT 1 FROM sync_log l
                WHERE l.media_id=live_send_queue.media_id AND l.log_scope='realtime'
                  AND l.status='ok' AND l.alert_target_key=live_send_queue.channel_key
            ))=0 LIMIT 1""".trimIndent(),
        arrayOf(id, key)
    ).use { it.moveToFirst() }

internal fun createLiveRevisionIndex(db: SQLiteDatabase) {
    db.execSQL("""CREATE INDEX IF NOT EXISTS live_revision_lookup ON live_send_queue(channel_key,content_digest)
        WHERE content_digest IS NOT NULL""")
}

/** rc2 kept changed originals in manual review. Preserve their diagnostic and original request evidence once. */
internal fun migrateChangedLiveCheckpoints(db: SQLiteDatabase) {
    val changed = """p.log_scope='realtime' AND p.divider=0 AND p.media_id NOT LIKE 'archive:%'
        AND p.diagnostic LIKE '[SEND-UNKNOWN] [MEDIA-CHANGED] %'"""
    db.transaction {
        val retiredIds = "SELECT p.id FROM pending_delivery p WHERE $changed"
        if (!db.rawQuery("$retiredIds LIMIT 1", null).use { it.moveToFirst() }) return@transaction
        // rc2 never stored the original ordering key. A terminal row without a known position cannot advance the lane.
        db.execSQL("""INSERT OR IGNORE INTO live_send_queue(media_id,channel_key,discovered,attempts,skipped,first_request)
            SELECT p.media_id,p.channel_key,COALESCE(t.discovered_ms,p.updated_at),1,1,p.updated_at
            FROM pending_delivery p LEFT JOIN media_trace t ON t.media_id=p.media_id AND t.log_scope='realtime'
            WHERE $changed""")
        // A restart can also find this marker between rc3's revision check and its terminal log.
        val sameTarget = "q.media_id=p.media_id AND q.channel_key=p.channel_key"
        db.execSQL("""UPDATE live_send_queue SET skipped=1,last_issue='MEDIA-CHANGED',retired_revision=COALESCE(retired_revision,(
            SELECT r.revision FROM pending_delivery p JOIN pending_gallery_revision r ON r.delivery_id=p.id
            WHERE p.media_id=live_send_queue.media_id AND p.channel_key=live_send_queue.channel_key))
            WHERE rowid IN (SELECT q.rowid FROM pending_delivery p JOIN live_send_queue q ON $sameTarget WHERE $changed)""")
        db.execSQL("""INSERT INTO sync_log(media_id,file_name,status,detail,updated_at,log_scope,alert_target_key)
            SELECT p.media_id,p.file_name,'skip',p.diagnostic || ' 已跳过。原请求 ' ||
                strftime('%Y-%m-%d %H:%M:%S',COALESCE(q.first_request,p.updated_at)/1000,'unixepoch','localtime') ||
                COALESCE(' 补发 ' || strftime('%Y-%m-%d %H:%M:%S',q.second_request/1000,'unixepoch','localtime'),''),
                ?,'realtime',p.channel_key
            FROM pending_delivery p JOIN live_send_queue q ON $sameTarget WHERE $changed""", arrayOf(System.currentTimeMillis()))
        db.execSQL("DELETE FROM pending_gallery_revision WHERE delivery_id IN ($retiredIds)")
        db.execSQL("DELETE FROM pending_delivery WHERE id IN ($retiredIds)")
    }
}

/** An unfinished row can receive its real save time after publishing. Never move an item back on a later write. */
internal fun SyncDbHelper.liveQueueSlots(entries: List<Pair<MediaItem, String>>, now: Long,
    confirmedNewDownload: (MediaItem) -> Boolean = { false }):
    Map<Pair<String, String>, LiveQueueSlot> {
    if (entries.isEmpty()) return emptyMap()
    val db = writableDatabase
    return db.transaction {
        val slots = hashMapOf<Pair<String, String>, LiveQueueSlot>()
        val lastTimes = mutableMapOf<String, Pair<Long, Long>>()
        fun lastAttempt(key: String) = lastTimes.getOrPut(key) {
            db.rawQuery("""SELECT modified,row_id FROM live_send_queue WHERE channel_key=? AND attempts>0
                AND modified IS NOT NULL ORDER BY modified DESC,row_id DESC,media_id DESC LIMIT 1""", arrayOf(key)).use {
                if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else -1L to -1L
            }
        }
        db.compileStatement("""INSERT INTO live_send_queue(media_id,channel_key,modified,row_id,discovered,attempts,first_request,retired_revision,original_modified)
            VALUES(?,?,?,?,?,?,?,?,?)""").use { insert ->
            for (batch in entries.chunked(400)) {
                val ids = batch.map { it.first.id }.distinct().toTypedArray()
                val params = ids.joinToString(",") { "?" }
                db.rawQuery("""SELECT media_id,channel_key,modified,row_id,discovered,attempts,skipped,original_modified
                    FROM live_send_queue WHERE media_id IN ($params)""", ids).use { c ->
                    while (c.moveToNext()) slots[c.getString(0) to c.getString(1)] =
                        LiveQueueSlot(c.getLong(2), c.getLong(3), c.getLong(4), c.getInt(5), c.getInt(6) != 0,
                            if (c.isNull(7)) null else c.getLong(7))
                }
                // 首次扫描可能只拿到入库时间，下一轮才有真实保存时间。只允许未发送的文件前移，
                // 不越过已发位置、补发位置，也不因相机补写而把队首挪到后面。
                for ((item, key) in batch) {
                    val id = item.id to key
                    val slot = slots[id] ?: continue
                    if (slot.skipped || slot.attempts != 0 || slot.originalModified != null ||
                        item.modified <= 0 || item.modified >= slot.modified || confirmedNewDownload(item)) continue
                    val (lastTime, lastRow) = lastAttempt(key)
                    if (item.modified < lastTime || (item.modified == lastTime && slot.rowId < lastRow)) continue
                    db.execSQL("""UPDATE live_send_queue SET modified=? WHERE media_id=? AND channel_key=?
                        AND attempts=0 AND skipped=0 AND original_modified IS NULL""", arrayOf(item.modified, item.id, key))
                    slots[id] = slot.copy(modified = item.modified)
                }
                if (batch.all { (item, key) -> (item.id to key) in slots }) continue
                val discoveries = mutableMapOf<String, Long>()
                db.rawQuery("""SELECT media_id,discovered_ms FROM media_trace
                    WHERE media_id IN ($params) AND log_scope='realtime'""", ids).use { c ->
                    while (c.moveToNext()) discoveries[c.getString(0)] = c.getLong(1)
                }
                val checkpoints = mutableMapOf<Pair<String, String>, PriorLiveRequest>()
                db.rawQuery("""SELECT p.media_id,p.channel_key,p.updated_at,r.revision FROM pending_delivery p
                    LEFT JOIN pending_gallery_revision r ON r.delivery_id=p.id
                    WHERE p.media_id IN ($params) AND p.log_scope='realtime' AND p.divider=0""", ids).use { c ->
                    while (c.moveToNext()) checkpoints[c.getString(0) to c.getString(1)] =
                        PriorLiveRequest(c.getLong(2), c.getString(3))
                }
                for ((item, key) in batch) {
                    val id = item.id to key
                    if (id in slots) continue
                    val prior = checkpoints[id]
                    val firstRequest = prior?.at
                    val discovered = discoveries[item.id] ?: firstRequest ?: now
                    val saved = item.savedSecondOr(discovered / 1_000L)
                    val row = ContentUris.parseId(item.uri)
                    val attempts = if (firstRequest == null) 0 else 1
                    // 只有来源可核实的新增项能获得补发位置。保留原时间用于说明，不能把
                    // 已有发送尝试的记录挪到队尾，也不能因为旧图重新入库就重发。
                    val added = item.added
                    val shifted = if (prior == null && item.trustedFreshSource && item.modified > 0 &&
                        added != null && added in saved..(now / 1000L + 1L)) {
                        val (lastTime, lastRow) = lastAttempt(key)
                        val late = saved < lastTime || (saved == lastTime && row < lastRow)
                        when {
                            confirmedNewDownload(item) -> added
                            late && added - saved <= 120L -> maxOf(added, discovered / 1000L)
                            else -> null
                        }
                    } else null
                    val position = shifted ?: saved
                    insert.bindString(1, item.id)
                    insert.bindString(2, key)
                    insert.bindLong(3, position)
                    insert.bindLong(4, row)
                    insert.bindLong(5, discovered)
                    insert.bindLong(6, attempts.toLong())
                    if (firstRequest == null) insert.bindNull(7) else insert.bindLong(7, firstRequest)
                    if (prior?.revision == null) insert.bindNull(8) else insert.bindString(8, prior.revision)
                    if (shifted == null) insert.bindNull(9) else insert.bindLong(9, saved)
                    insert.executeInsert()
                    slots[id] = LiveQueueSlot(position, row, discovered, attempts, false, shifted?.let { saved })
                }
            }
        }
        slots
    }
}

/** 行号变了也不重复投递同一原件。不同接收方、同名不同内容、仅尝试过都不算成功。 */
internal fun SyncDbHelper.alreadyDeliveredCopy(item: MediaItem, key: String, contentDigest: String): Boolean {
    if (item.modified <= 0 || contentDigest.isBlank()) return false
    return readableDatabase.rawQuery("""SELECT 1 FROM live_send_queue q
        LEFT JOIN gallery_target_delivery t ON t.media_id=q.media_id AND t.channel_key=q.channel_key
        LEFT JOIN media_records r ON r.media_id=q.media_id
        WHERE q.channel_key=? AND q.content_digest=? AND q.media_id!=? AND q.attempts>0
        AND COALESCE(q.original_modified,q.modified)=CAST(? AS INTEGER) AND
        (t.confirmed_at IS NOT NULL OR (t.media_id IS NULL AND r.status='ok'))
        AND (r.file_name=? OR EXISTS (SELECT 1 FROM media_trace m WHERE m.media_id=q.media_id
        AND m.log_scope='realtime' AND m.name=?)) LIMIT 1""",
        arrayOf(key, contentDigest, item.id, item.modified.toString(), item.name, item.name)).use { it.moveToFirst() }
}

// One indexed lookup per recipient and batch. Use the same frozen order again at the first body write.
private const val LAST_LIVE_REQUEST = """LEFT JOIN (
    SELECT modified AS last_time,row_id AS last_row,media_id AS last_id
    FROM live_send_queue WHERE channel_key=? AND attempts>0 AND modified IS NOT NULL
    ORDER BY modified DESC,row_id DESC,media_id DESC LIMIT 1
) ON 1"""
// 因压缩让路的超限视频不按「发现过晚」跳过：压好后作为补发件送出，其余文件的顺序规则不变。
private const val LIVE_LATE = """(compress_deferred=0 AND (last_time>modified OR
    (last_time=modified AND (last_row>row_id OR (last_row=row_id AND last_id>media_id)))))"""

// A receipt for one recipient must not hide a second recipient's missing receipt.
// Legacy rows without a per-recipient plan only have the global success marker.
private const val LIVE_UNCONFIRMED = """COALESCE((
    SELECT t.confirmed_at IS NOT NULL FROM gallery_target_delivery t
    WHERE t.media_id=live_send_queue.media_id AND t.channel_key=live_send_queue.channel_key
), EXISTS(SELECT 1 FROM media_records m WHERE m.media_id=live_send_queue.media_id AND m.status='ok'))=0"""

private fun terminalLiveSkip(exhausted: Boolean) = if (exhausted)
    LiveQueueSkip("SEND-LIMIT", "已用完首发和一次补发机会，最终送达未确认。")
else LiveQueueSkip("MEDIA-LATE", "发现过晚，早于本频道已经开始发送的照片。")

/** Retire impossible candidates before they can claim the ten-second image wait or displace a ready worker. */
internal fun SyncDbHelper.liveQueueSkips(entries: List<Pair<MediaItem, String>>, activeMediaIds: Set<String>):
    Map<Pair<String, String>, LiveQueueSkip> {
    if (entries.isEmpty()) return emptyMap()
    val candidates = entries.asSequence().filter { it.first.id !in activeMediaIds }.groupBy({ it.second }, { it.first.id })
    val db = readableDatabase
    val result = hashMapOf<Pair<String, String>, LiveQueueSkip>()
    for ((key, ids) in candidates) {
        for (batch in ids.chunked(400)) {
            val params = batch.joinToString(",") { "?" }
            db.rawQuery("""SELECT media_id,attempts FROM live_send_queue $LAST_LIVE_REQUEST
                WHERE channel_key=? AND media_id IN ($params) AND skipped=0
                AND (attempts>=2 OR $LIVE_LATE) AND $LIVE_UNCONFIRMED""",
                arrayOf(key, key, *batch.toTypedArray())).use { c ->
                while (c.moveToNext()) result[c.getString(0) to key] = terminalLiveSkip(c.getInt(1) >= 2)
            }
        }
    }
    return result
}

/** Called immediately before writing the media body. A crash after reservation conservatively uses the attempt. */
internal fun SyncDbHelper.checkLiveTurn(id: String, key: String, reserve: Boolean = false, revision: String? = null,
    contentDigest: String? = null) {
    require(!reserve || !revision.isNullOrBlank()) { "发送原件前缺少内容校验值" }
    val db = writableDatabase
    db.transaction {
        db.rawQuery("""SELECT attempts,skipped,$LIVE_LATE,retired_revision FROM live_send_queue
            $LAST_LIVE_REQUEST WHERE media_id=? AND channel_key=?""", arrayOf(key, id, key)).use {
            check(it.moveToFirst())
            val exhausted = it.getInt(1) != 0 || it.getInt(0) >= 2
            if (exhausted || it.getInt(2) != 0) throw terminalLiveSkip(exhausted)
            if (revision != null && !it.isNull(3) && it.getString(3) != revision)
                throw LiveQueueSkip("MEDIA-CHANGED", "原件内容和首次发送时不同，已跳过。")
        }
        if (reserve) {
            val now = System.currentTimeMillis()
            // Keep the first body digest when an unstarted replacement checkpoint is cleared on pause or reroute.
            db.execSQL("""UPDATE live_send_queue SET attempts=attempts+1,retired_revision=COALESCE(retired_revision,?),
                content_digest=COALESCE(content_digest,?),
                first_request=CASE WHEN attempts=0 THEN ? ELSE first_request END,
                second_request=CASE WHEN attempts=1 THEN ? ELSE second_request END
                WHERE media_id=? AND channel_key=?""", arrayOf(revision, contentDigest, now, now, id, key))
        }
    }
}

internal fun SyncDbHelper.skipLiveTurn(item: MediaItem, key: String, failure: LiveQueueSkip) {
    val db = writableDatabase
    db.transaction {
        val args = arrayOf(item.id, key)
        val changed = db.compileStatement("""UPDATE live_send_queue SET skipped=1
            WHERE skipped=0 AND media_id=? AND channel_key=? AND $LIVE_UNCONFIRMED""").use {
            it.bindString(1, item.id)
            it.bindString(2, key)
            it.executeUpdateDelete()
        }
        if (changed == 0) return@transaction
        val match = "media_id=? AND channel_key=? AND log_scope='realtime' AND divider=0"
        // A restart can occur after saving the second diagnostic but before updating last_issue.
        val diagnostic = if (failure.issue == "SEND-LIMIT") {
            db.rawQuery("SELECT diagnostic FROM pending_delivery WHERE $match", args).use {
                if (it.moveToFirst()) it.getString(0)?.takeIf { detail ->
                    detail.startsWith("[SEND-UNKNOWN] ") || detail.startsWith("[SEND-SCHEDULED] ")
                } else null
            }
        } else null
        val timing = db.rawQuery("""SELECT COALESCE(last_issue,''),
            COALESCE(strftime('%Y-%m-%d %H:%M:%S',first_request/1000,'unixepoch','localtime'),''),
            COALESCE(strftime('%Y-%m-%d %H:%M:%S',second_request/1000,'unixepoch','localtime'),'')
            FROM live_send_queue WHERE media_id=? AND channel_key=?""", args).use {
            check(it.moveToFirst())
            listOf("上次错误" to (diagnostic ?: it.getString(0)), "首发" to it.getString(1), "补发" to it.getString(2))
                .filter { pair -> pair.second.isNotEmpty() }.joinToString(" ") { pair -> "${pair.first} ${pair.second}" }
        }
        val reason = "[${failure.issue}] ${failure.message} $timing".trimEnd()
        db.execSQL("""INSERT INTO sync_log(media_id,file_name,status,detail,updated_at,log_scope,alert_target_key)
            VALUES(?,?,'skip',?,?,'realtime',?)""", arrayOf(item.id, item.name, reason, System.currentTimeMillis(), key))
        db.insertUploadEvent(item.id, "realtime", "skip", UploadLogStage.CHECKPOINT, UploadIssue.of(failure.issue))
        // The terminal log records uncertainty. Retire only this recipient's automatic media checkpoint.
        db.execSQL("DELETE FROM pending_gallery_revision WHERE delivery_id IN (SELECT id FROM pending_delivery WHERE $match)", args)
        db.delete("pending_delivery", match, args)
    }
}
