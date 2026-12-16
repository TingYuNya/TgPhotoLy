package com.local.tgphotosync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet

// The matching developer event has its own structured stage. This row is for the user-facing log.
internal const val GALLERY_TRANSFER_BLOCKED = "blocked"

// 已安排送达和会话不匹配均不能当作网络中断。
internal fun isGalleryNetworkRetry(detail: String?): Boolean = detail != null && (
    detail.startsWith("[SEND-UNKNOWN] [NET-") ||
    detail.startsWith("[SEND-UNKNOWN] 上次相册同步中断") ||
    detail.startsWith("[SEND-UNKNOWN] 发送过程中同步停止") ||
    detail.startsWith("[SEND-UNKNOWN] Telegram 服务或网关异常") ||
    detail.startsWith("[SEND-UNKNOWN] 未收到有效的 HTTP 状态码"))

internal enum class LogMediaScope(val storedValue: String) {
    HISTORY("history"),
    REALTIME("realtime"),
    LEGACY("legacy");

    companion object {
        fun fromStored(value: String): LogMediaScope = entries.firstOrNull { it.storedValue == value } ?: LEGACY
    }
}

internal class SyncDbHelper(context: Context) : SQLiteOpenHelper(context, "tg_sync.db", null, 23) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.rawQuery("PRAGMA busy_timeout = 10000", null).use { it.moveToFirst() }
    }

    // 日志、统计和同步各自持有 helper。序列化打开过程，避免并发实例重复迁移。
    override fun getReadableDatabase(): SQLiteDatabase = synchronized(openLock) { super.getReadableDatabase() }

    override fun getWritableDatabase(): SQLiteDatabase = synchronized(openLock) { super.getWritableDatabase() }

    data class FailureRecord(
        val mediaId: String,
        val fileName: String?,
        val detail: String,
        val updatedAt: Long,
        val status: String
    )

    data class SyncLogRecord(
        val mediaId: String,
        val fileName: String?,
        val detail: String,
        val updatedAt: Long,
        val status: String,
        val logId: Long = 0
    )

    data class FailureCounts(val failed: Int, val queued: Int)

    data class ChannelState(val lastMediaDate: String?, val lastDividerDate: String?)

    data class PendingDelivery(
        val id: Long,
        val mediaId: String,
        val fileName: String,
        val channelKey: String,
        val date: String,
        val divider: Boolean,
        val updatedAt: Long,
        val scope: LogMediaScope,
        val diagnostic: String?,
        val targetScoped: Boolean,
        val numericTarget: Boolean
    )

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE media_records (
                media_id TEXT PRIMARY KEY,
                file_name TEXT,
                status TEXT NOT NULL,
                detail TEXT,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        createChannelState(db)
        createSyncLog(db)
        createPendingDelivery(db)
        createPendingArchiveMembers(db)
        addLogScopes(db)
        addPendingDiagnostic(db)
        addNumericTargetFlag(db)
        addFileRevisions(db)
        createMediaTraceTable(db)
        addDeveloperLog(db)
        addMediaTraceOrigin(db)
        limitUploadEvents(db)
        createGalleryReviewTables(db)
        addGalleryDeliveryPlans(db)
        addGalleryAlertTarget(db)
        createLiveGalleryQueue(db)
        addLiveCompressDeferral(db)
        createRecordingLedger(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 3) {
            createChannelState(db)
            if (oldVersion == 2) migrateChannelState(db)
        }
        if (oldVersion < 4) {
            createSyncLog(db)
            db.execSQL(
                """
                INSERT INTO sync_log (media_id, file_name, status, detail, updated_at)
                SELECT media_id, file_name, status, detail, updated_at FROM media_records
                WHERE status IN ('ok', 'skip', 'fail')
                  AND NOT (status = 'fail' AND detail IS '手动停止')
                ORDER BY updated_at, media_id
                """.trimIndent()
            )
        }
        if (oldVersion < 5) createPendingDelivery(db)
        if (oldVersion < 6) createPendingArchiveMembers(db)
        if (oldVersion < 7) addLogScopes(db)
        if (oldVersion < 8) addPendingDiagnostic(db)
        if (oldVersion < 9) {
            addNumericTargetFlag(db)
            // 已被明确拒收的请求可安全重试。保留原始日志与手工核对中的发送。
            db.execSQL("""
                UPDATE media_records SET status = 'retry' WHERE status = 'fail' AND (
                    detail LIKE '[TG-401] %' OR detail LIKE '[TG-404] %' OR
                    detail LIKE '[MEDIA-CHANGED] %' OR detail LIKE '[MEDIA-EMPTY] %'
                )
            """.trimIndent())
        }
        if (oldVersion < 10) {
            addFileRevisions(db)
            // v9 没有保存尝试时的修订，升级后给这些可恢复项一次重新核验的机会。
            db.execSQL("UPDATE media_records SET status = 'retry' WHERE status = 'fail' AND " +
                "(detail LIKE '[MEDIA-CHANGED] %' OR detail LIKE '[MEDIA-EMPTY] %')")
        }
        if (oldVersion < 11) createMediaTraceTable(db)
        if (oldVersion < 12) {
            addDeveloperLog(db)
            db.execSQL("""INSERT INTO developer_upload_events(media_id, scope, status, stage, event_at)
                SELECT media_id, log_scope, 'retry', 'queued_retry', 0 FROM media_records WHERE status='retry'""")
        }
        if (oldVersion < 13) addMediaTraceOrigin(db)
        if (oldVersion < 14) {
            // 旧版仅在目标级拒绝的明细末尾附加年份，此时分割线后的原文件尚未提交。
            db.execSQL("""UPDATE media_records SET status='retry' WHERE status='fail' AND (
                detail LIKE '[TG-403] 分割线发送失败（HTTP %，Telegram 403）：%（% 年）'
                OR detail LIKE '[TG-400] 分割线发送失败（HTTP %，Telegram 400）：%（% 年）'
            )""")
        }
        if (oldVersion < 15) limitUploadEvents(db)
        if (oldVersion < 16) {
            createGalleryReviewTables(db)
            db.execSQL("""UPDATE media_records SET status='retry'
                WHERE status='skip' AND detail LIKE '[MEDIA-SIZE] %'
                  AND NOT EXISTS (SELECT 1 FROM sync_log l WHERE l.media_id=media_records.media_id AND l.status='ok')
                  AND NOT EXISTS (SELECT 1 FROM pending_delivery p WHERE p.media_id=media_records.media_id)
                  AND NOT EXISTS (SELECT 1 FROM pending_archive_members a WHERE a.media_id=media_records.media_id)""")
        }
        if (oldVersion < 18) {
            addGalleryDeliveryPlans(db)
            // 旧版没有记录究竟哪个目标在请求体未写完时断开。只重新检查已冻结的
            // 数字目标计划，已确认项不再排队，任何未知回执留给人工核对。
            db.execSQL("""UPDATE media_records SET status='retry' WHERE status='fail' AND log_scope='realtime'
                AND detail LIKE '[NET-BODY] %'
                AND EXISTS(SELECT 1 FROM gallery_target_delivery t WHERE t.media_id=media_records.media_id AND t.confirmed_at IS NULL)
                AND NOT EXISTS(SELECT 1 FROM pending_delivery p WHERE p.media_id=media_records.media_id)
                AND NOT EXISTS(SELECT 1 FROM pending_archive_members m WHERE m.media_id=media_records.media_id)""")
        }
        if (oldVersion < 19) {
            addGalleryAlertTarget(db)
            recoverRejectedGalleryCaptions(db)
        }
        if (oldVersion < 20) {
            createLiveGalleryQueue(db)
            migrateChangedLiveCheckpoints(db)
        }
        if (oldVersion == 20) {
            db.execSQL("ALTER TABLE live_send_queue ADD COLUMN original_modified INTEGER")
            db.execSQL("ALTER TABLE live_send_queue ADD COLUMN content_digest TEXT")
            createLiveRevisionIndex(db)
        }
        if (oldVersion < 22) addLiveCompressDeferral(db)
        // 23：恢复录音同步，只新增录音发送记录表。
        if (oldVersion < 23) createRecordingLedger(db)
    }

    private fun addGalleryAlertTarget(db: SQLiteDatabase) {
        val existing = db.rawQuery("PRAGMA table_info(sync_log)", null).use { columns ->
            val name = columns.getColumnIndexOrThrow("name")
            generateSequence { if (columns.moveToNext()) columns.getString(name) else null }.toSet()
        }
        if ("alert_target_key" !in existing) db.execSQL("ALTER TABLE sync_log ADD COLUMN alert_target_key TEXT")
        if ("alert_dismissed" !in existing) db.execSQL("ALTER TABLE sync_log ADD COLUMN alert_dismissed INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE INDEX IF NOT EXISTS gallery_alert_item ON sync_log(media_id,log_scope,status,alert_target_key,log_id)")
    }

    private fun addGalleryDeliveryPlans(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS gallery_target_delivery (
            media_id TEXT NOT NULL, channel_key TEXT NOT NULL, confirmed_at INTEGER,
            PRIMARY KEY(media_id, channel_key))""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS gallery_target_failure (
            media_id TEXT NOT NULL, channel_key TEXT NOT NULL, detail TEXT NOT NULL, updated_at INTEGER NOT NULL,
            PRIMARY KEY(media_id, channel_key))""")
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS gallery_retry_failed_targets AFTER UPDATE OF status ON media_records
            WHEN OLD.status='fail' AND NEW.status='retry'
            BEGIN DELETE FROM gallery_target_failure WHERE media_id=NEW.media_id; END""")
        // v17 限制每个接收方只能有一条回执，单改内存队列仍会在写下一条时发生唯一约束冲突。
        if (db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='index' AND name='pending_media_target'", null)
                .use { it.moveToFirst() }) return
        val targetScoped = db.rawQuery("PRAGMA table_info(pending_delivery)", null).use { columns ->
            val name = columns.getColumnIndexOrThrow("name")
            generateSequence { if (columns.moveToNext()) columns.getString(name) else null }.any { it == "target_scoped" }
        }
        val lastId = db.rawQuery("SELECT seq FROM sqlite_sequence WHERE name='pending_delivery'", null).use {
            if (it.moveToFirst()) it.getLong(0) else 0
        }
        db.execSQL("DROP TRIGGER IF EXISTS pending_media_not_archived")
        db.execSQL("DROP TRIGGER IF EXISTS pending_archive_member_not_already_held")
        db.execSQL("""CREATE TABLE pending_delivery_v18 (
            id INTEGER PRIMARY KEY AUTOINCREMENT, media_id TEXT NOT NULL, file_name TEXT NOT NULL,
            channel_key TEXT NOT NULL, send_date TEXT NOT NULL, divider INTEGER NOT NULL CHECK(divider IN (0,1)),
            updated_at INTEGER NOT NULL, log_scope TEXT NOT NULL DEFAULT 'legacy'
                CHECK(log_scope IN ('legacy','history','realtime')),
            diagnostic TEXT, numeric_target INTEGER NOT NULL DEFAULT 0,
            target_scoped INTEGER NOT NULL DEFAULT 0 CHECK(target_scoped IN (0,1)))""")
        val fields = "id,media_id,file_name,channel_key,send_date,divider,updated_at,log_scope,diagnostic,numeric_target" +
            if (targetScoped) ",target_scoped" else ""
        db.execSQL("INSERT INTO pending_delivery_v18($fields) SELECT $fields FROM pending_delivery")
        db.execSQL("DROP TABLE pending_delivery")
        db.execSQL("ALTER TABLE pending_delivery_v18 RENAME TO pending_delivery")
        db.execSQL("UPDATE sqlite_sequence SET seq=max(seq,?) WHERE name='pending_delivery'", arrayOf(lastId))
        db.execSQL("INSERT INTO sqlite_sequence SELECT 'pending_delivery',? WHERE NOT EXISTS " +
            "(SELECT 1 FROM sqlite_sequence WHERE name='pending_delivery')", arrayOf(lastId))
        db.execSQL("CREATE INDEX pending_scope_id ON pending_delivery(log_scope, id)")
        db.execSQL("CREATE UNIQUE INDEX pending_media_target ON pending_delivery(media_id, channel_key)")
        db.execSQL("CREATE INDEX pending_divider_date ON pending_delivery(send_date,channel_key) WHERE divider=1")
        db.execSQL("CREATE INDEX developer_pending_time ON pending_delivery(updated_at, id)")
        db.execSQL("""CREATE TRIGGER pending_media_not_archived BEFORE INSERT ON pending_delivery
            WHEN EXISTS(SELECT 1 FROM pending_archive_members WHERE media_id=NEW.media_id)
              OR EXISTS(SELECT 1 FROM pending_delivery WHERE media_id=NEW.media_id
                AND (target_scoped=0 OR NEW.target_scoped=0))
            BEGIN SELECT RAISE(ABORT, 'media already held'); END""")
        db.execSQL("""CREATE TRIGGER pending_archive_member_not_already_held BEFORE INSERT ON pending_archive_members
            WHEN EXISTS(SELECT 1 FROM pending_delivery WHERE media_id=NEW.media_id)
            BEGIN SELECT RAISE(ABORT, 'archive member already held'); END""")
    }

    fun galleryDeliveryPlans(items: List<MediaItem>): Map<String, Map<String, Boolean>> {
        val plans = HashMap<String, MutableMap<String, Boolean>>()
        val db = readableDatabase
        for (batch in items.chunked(400)) {
            val parameters = batch.joinToString(",") { "?" }
            db.rawQuery("SELECT media_id,channel_key,confirmed_at FROM gallery_target_delivery WHERE media_id IN ($parameters)",
                batch.map { it.id }.toTypedArray()).use { cursor ->
                while (cursor.moveToNext()) {
                    plans.getOrPut(cursor.getString(0)) { HashMap() }[cursor.getString(1)] = !cursor.isNull(2)
                }
            }
        }
        return plans
    }

    fun saveGalleryDeliveryPlans(plans: Map<String, Set<String>>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.compileStatement("INSERT OR IGNORE INTO gallery_target_delivery(media_id,channel_key) VALUES(?,?)").use {
                for ((id, targets) in plans) {
                    it.bindString(1, id)
                    for (target in targets) {
                        it.bindString(2, target)
                        it.executeInsert()
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun galleryTargetFailures(interrupted: MutableSet<Pair<String, String>>? = null): Map<String, Set<String>> {
        val failed = HashMap<String, MutableSet<String>>()
        readableDatabase.rawQuery("SELECT media_id,channel_key,detail FROM gallery_target_failure", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val target = c.getString(1)
                failed.getOrPut(id) { HashSet() }.add(target)
                // 26.12.8 在请求体连续中断后将原目标记为失败。只允许该目标按原计划恢复。
                if (c.getString(2).startsWith("[NET-BODY]")) interrupted?.add(id to target)
            }
        }
        return failed
    }

    fun markGalleryTargetFailure(mediaId: String, fileName: String, channelKey: String, detail: String, scope: LogMediaScope) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("""INSERT OR REPLACE INTO gallery_target_failure(media_id,channel_key,detail,updated_at)
                VALUES(?,?,?,?)""", arrayOf(mediaId, channelKey, detail, System.currentTimeMillis()))
            writeMediaRecord(db, mediaId, fileName, "fail", detail, scope)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        notifyAlertDataChanged()
    }

    private fun addDeveloperLog(db: SQLiteDatabase) {
        createDeveloperUploadEvents(db)
        db.execSQL("CREATE INDEX IF NOT EXISTS developer_sync_log_time ON sync_log(updated_at, log_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS developer_pending_time ON pending_delivery(updated_at, id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS developer_trace_time ON media_trace(discovered_ms)")
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS developer_retry AFTER UPDATE OF status ON media_records
            WHEN OLD.status <> 'retry' AND NEW.status = 'retry'
            BEGIN
                INSERT INTO developer_upload_events(media_id, scope, status, stage, event_at)
                VALUES (NEW.media_id, NEW.log_scope, 'retry', 'queued_retry',
                    CAST(strftime('%s','now') AS INTEGER)*1000 + CAST(substr(strftime('%f','now'),4,3) AS INTEGER));
            END""")
    }

    private fun addFileRevisions(db: SQLiteDatabase) {
        for (column in listOf("watch_modified", "watch_size", "watch_generation")) {
            db.execSQL("ALTER TABLE media_records ADD COLUMN $column INTEGER")
        }
        db.execSQL("CREATE INDEX watched_media ON media_records(media_id) WHERE status = 'fail' AND watch_modified IS NOT NULL")
    }

    private fun addNumericTargetFlag(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE pending_delivery ADD COLUMN numeric_target INTEGER NOT NULL DEFAULT 0")
    }

    private fun addPendingDiagnostic(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE pending_delivery ADD COLUMN diagnostic TEXT")
    }

    private fun addLogScopes(db: SQLiteDatabase) {
        // 旧版本未记录同步归属，所有原始记录及发送核对进度统一标记为旧版。
        for (table in listOf("media_records", "sync_log", "pending_delivery")) {
            db.execSQL(
                "ALTER TABLE $table ADD COLUMN log_scope TEXT NOT NULL DEFAULT 'legacy' " +
                    "CHECK (log_scope IN ('legacy', 'history', 'realtime'))"
            )
        }
        db.execSQL("DROP INDEX IF EXISTS sync_log_status_id")
        db.execSQL("CREATE INDEX sync_log_scope_id ON sync_log(log_scope, log_id)")
        db.execSQL("CREATE INDEX sync_log_scope_status_id ON sync_log(log_scope, status, log_id)")
        db.execSQL("CREATE INDEX media_scope_status ON media_records(log_scope, status)")
        db.execSQL("CREATE INDEX media_status ON media_records(status)")
        db.execSQL("CREATE INDEX pending_scope_id ON pending_delivery(log_scope, id)")
    }

    private fun createPendingDelivery(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE pending_delivery (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                media_id TEXT NOT NULL UNIQUE,
                file_name TEXT NOT NULL,
                channel_key TEXT NOT NULL UNIQUE,
                send_date TEXT NOT NULL,
                divider INTEGER NOT NULL CHECK (divider IN (0, 1)),
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun createPendingArchiveMembers(db: SQLiteDatabase) {
        // 旧版可能仍有分卷等待核对。保留成员记录供确认和发送防重使用。
        db.execSQL(
            """
            CREATE TABLE pending_archive_members (
                delivery_id INTEGER NOT NULL,
                media_id TEXT NOT NULL UNIQUE,
                file_name TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX archive_delivery_members ON pending_archive_members(delivery_id)")
        db.execSQL(
            """
            CREATE TRIGGER pending_media_not_archived BEFORE INSERT ON pending_delivery
            WHEN EXISTS(SELECT 1 FROM pending_archive_members WHERE media_id = NEW.media_id)
            BEGIN SELECT RAISE(ABORT, 'media already held in an archive'); END
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TRIGGER pending_archive_member_not_already_held BEFORE INSERT ON pending_archive_members
            WHEN EXISTS(SELECT 1 FROM pending_delivery WHERE media_id = NEW.media_id)
            BEGIN SELECT RAISE(ABORT, 'archive member already held'); END
            """.trimIndent()
        )
    }

    private fun createSyncLog(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE sync_log (
                log_id INTEGER PRIMARY KEY,
                media_id TEXT NOT NULL,
                file_name TEXT,
                status TEXT NOT NULL,
                detail TEXT,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun createChannelState(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE channel_sync_state (
                channel_key TEXT PRIMARY KEY NOT NULL,
                last_media_date TEXT,
                last_divider_date TEXT
            )
            """.trimIndent()
        )
    }

    private fun migrateChannelState(db: SQLiteDatabase) {
        val latestDates = mutableMapOf<String, String>()
        db.rawQuery("SELECT channel_id, last_date FROM channel_state", null).use { cursor ->
            while (cursor.moveToNext()) {
                val key = telegramChannelKey(cursor.getString(0))
                val date = cursor.getString(1)
                val previousDate = latestDates[key]
                if (previousDate == null || date > previousDate) latestDates[key] = date
            }
        }
        for ((key, date) in latestDates) {
            // 旧版共用一个日期字段，沿用该日期以避免升级后重复插入分割线。
            db.insertOrThrow("channel_sync_state", null, ContentValues().apply {
                put("channel_key", key)
                put("last_media_date", date)
                put("last_divider_date", date)
            })
        }
        db.rawQuery("PRAGMA secure_delete = ON", null).use { it.moveToFirst() }
        db.execSQL("DROP TABLE channel_state")
    }

    fun getDoneRecords(includeRetryableSkips: Boolean = false, items: List<MediaItem>? = null): Map<String, String> {
        val records = HashMap<String, String>()
        val query = """
            SELECT media_id, status FROM media_records
            WHERE status IN ('ok', 'skip', 'fail')
              AND (? = '1' OR status != 'skip' OR (
                  NOT ($MISSING_TARGET_REASON) AND COALESCE(detail, '') != ?
              ))
              AND NOT (status = 'fail' AND detail IS '手动停止')
            """.trimIndent()
        val args = arrayOf(if (includeRetryableSkips) "1" else "0", LEGACY_ARCHIVE_SIZE_SKIP)
        fun collect(sql: String, arguments: Array<String>) {
            readableDatabase.rawQuery(sql, arguments).use { cursor ->
                while (cursor.moveToNext()) records[cursor.getString(0)] = cursor.getString(1)
            }
        }
        if (items == null) collect(query, args)
        else for (batch in items.chunked(400)) {
            val parameters = batch.joinToString(",") { "?" }
            collect("$query AND media_id IN ($parameters)", args + batch.map { it.id })
        }
        return records
    }

    fun getUnroutedMedia(): Set<String> = readableDatabase.rawQuery(
        "SELECT media_id FROM media_records WHERE status = 'skip' AND ($MISSING_TARGET_REASON)", null
    ).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }

    /** 相机可能稍后才开放原文件，而 MediaStore 的时间、大小和代次完全不再变化。 */
    fun retryLocalReads(live: List<MediaItem>, now: Long = System.currentTimeMillis(), history: Boolean = false,
                        limit: Int = Int.MAX_VALUE): Int {
        if (live.isEmpty()) return 0
        val db = writableDatabase
        val retryable = """
            status = 'fail' AND log_scope = ? AND updated_at <= ?
            AND ($LOCAL_READ_ERRORS)
            AND NOT EXISTS (SELECT 1 FROM pending_delivery p WHERE p.media_id = media_records.media_id)
            AND NOT EXISTS (SELECT 1 FROM pending_archive_members m WHERE m.media_id = media_records.media_id)
        """.trimIndent()
        val cutoff = (if (history) now else now - 60_000).toString()
        val scope = if (history) "history" else "realtime"
        val candidates = live.mapTo(HashSet()) { it.id }
        val due = db.rawQuery("SELECT media_id FROM media_records WHERE $retryable ORDER BY updated_at,media_id", arrayOf(scope, cutoff)).use { c ->
            buildList {
                while (size < limit && c.moveToNext()) {
                    val id = c.getString(0)
                    if (id in candidates) add(id)
                }
            }
        }
        if (due.isEmpty()) return 0
        var changed = 0
        db.beginTransaction()
        try {
            db.compileStatement("UPDATE media_records SET status='retry' WHERE media_id=? AND $retryable").use { stmt ->
                stmt.bindString(2, scope)
                stmt.bindString(3, cutoff)
                for (id in due) {
                    stmt.bindString(1, id)
                    changed += stmt.executeUpdateDelete()
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return changed
    }

    /** 只有已耗尽暂态重试的同一条媒体出现可比较的新修订，才恢复发送。 */
    fun requeueChangedFiles(items: List<MediaItem>): Set<String> {
        data class Revision(val modified: Long, val size: Long, val generation: Long?)
        val watched = readableDatabase.rawQuery(
            "SELECT media_id, watch_modified, watch_size, watch_generation FROM media_records " +
                "WHERE status = 'fail' AND watch_modified IS NOT NULL " +
                "AND NOT EXISTS (SELECT 1 FROM pending_delivery p WHERE p.media_id = media_records.media_id) " +
                "AND NOT EXISTS (SELECT 1 FROM pending_archive_members m WHERE m.media_id = media_records.media_id)", null
        ).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) put(cursor.getString(0), Revision(cursor.getLong(1), cursor.getLong(2),
                    if (cursor.isNull(3)) null else cursor.getLong(3)))
            }
        }
        if (watched.isEmpty()) return emptySet()
        val changed = mutableListOf<String>()
        val waiting = mutableSetOf<String>()
        for (item in items) {
            val saved = watched[item.id] ?: continue
            if (item.modified != saved.modified || item.size != saved.size ||
                (saved.generation != null && item.generationModified != null && item.generationModified != saved.generation)) {
                changed.add(item.id)
            } else waiting.add(item.id)
        }
        if (changed.isNotEmpty()) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.compileStatement("UPDATE media_records SET status = 'retry' WHERE media_id = ? AND status = 'fail' " +
                    "AND watch_modified IS NOT NULL").use { update ->
                    for (id in changed) {
                        update.bindString(1, id)
                        update.executeUpdateDelete()
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return waiting
    }

    fun getRetryScopes(): Map<String, LogMediaScope> = readableDatabase.rawQuery(
        "SELECT media_id, log_scope FROM media_records WHERE status = 'retry'", null
    ).use { cursor ->
        buildMap {
            while (cursor.moveToNext()) put(cursor.getString(0), LogMediaScope.fromStored(cursor.getString(1)))
        }
    }

    fun getFailureCounts(scope: LogMediaScope): FailureCounts = readableDatabase.rawQuery(
        """
        SELECT COUNT(CASE WHEN status = 'fail' THEN 1 END),
               COUNT(CASE WHEN status = 'retry' THEN 1 END)
        FROM media_records
        WHERE log_scope = ? AND status IN ('fail', 'retry')
          AND NOT (status = 'fail' AND detail IS '手动停止')
        """.trimIndent(), arrayOf(scope.storedValue)
    ).use { cursor ->
        cursor.moveToFirst()
        FailureCounts(cursor.getInt(0), cursor.getInt(1))
    }

    fun getFailureRecords(scope: LogMediaScope, offset: Int = 0, limit: Int = 100): List<FailureRecord> =
        readableDatabase.rawQuery(
            """
            SELECT media_id, file_name, detail, updated_at, status
            FROM media_records
            WHERE log_scope = ? AND status IN ('fail', 'retry')
              AND NOT (status = 'fail' AND detail IS '手动停止')
            ORDER BY CASE status WHEN 'fail' THEN 0 ELSE 1 END, updated_at DESC, media_id
            LIMIT ? OFFSET ?
            """.trimIndent(),
            arrayOf(scope.storedValue, limit.coerceIn(1, 101).toString(), offset.coerceAtLeast(0).toString())
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    add(FailureRecord(id, cursor.getString(1), cursor.getString(2).orEmpty(),
                        cursor.getLong(3), cursor.getString(4)))
                }
            }
        }

    fun requestRetry(scope: LogMediaScope, mediaId: String? = null, localReadsOnly: Boolean = false): Int {
        val values = ContentValues().apply {
            put("status", "retry")
            put("updated_at", System.currentTimeMillis())
        }
        val failed = """log_scope = ? AND status = 'fail' AND detail IS NOT '手动停止'
            AND (NOT EXISTS (SELECT 1 FROM pending_delivery p WHERE p.media_id=media_records.media_id)
                 OR EXISTS (SELECT 1 FROM gallery_target_failure f WHERE f.media_id=media_records.media_id))
            AND NOT EXISTS (SELECT 1 FROM pending_archive_members a WHERE a.media_id=media_records.media_id)""" +
            if (localReadsOnly) " AND ($LOCAL_READ_ERRORS)" else ""
        return writableDatabase.update(
            "media_records", values,
            if (mediaId == null) failed else "$failed AND media_id = ?",
            if (mediaId == null) arrayOf(scope.storedValue) else arrayOf(scope.storedValue, mediaId)
        ).also { if (it > 0) notifyAlertDataChanged() }
    }

    fun getSyncLog(scope: LogMediaScope, status: String? = null, offset: Int = 0, limit: Int = 100): List<SyncLogRecord> {
        val bounds = arrayOf(limit.coerceIn(1, 101).toString(), offset.coerceAtLeast(0).toString())
        val where = when (status) {
            null -> "log_scope = ?"
            "fail" -> "log_scope = ? AND status IN (?, '$GALLERY_TRANSFER_BLOCKED')"
            else -> "log_scope = ? AND status = ?"
        }
        return readableDatabase.rawQuery(
            "SELECT media_id, file_name, status, detail, updated_at, log_id FROM sync_log WHERE $where ORDER BY log_id DESC LIMIT ? OFFSET ?",
            if (status == null) arrayOf(scope.storedValue, *bounds) else arrayOf(scope.storedValue, status, *bounds)
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val state = cursor.getString(2)
                    add(SyncLogRecord(cursor.getString(0), cursor.getString(1), cursor.getString(3).orEmpty(),
                        cursor.getLong(4), if (state == GALLERY_TRANSFER_BLOCKED) "fail" else state, cursor.getLong(5)))
                }
            }
        }
    }

    fun getChannelState(channelId: String): ChannelState {
        readableDatabase.rawQuery(
            "SELECT last_media_date, last_divider_date FROM channel_sync_state WHERE channel_key = ?",
            arrayOf(telegramChannelKey(channelId))
        ).use { cursor ->
            if (cursor.moveToFirst()) return ChannelState(cursor.getString(0), cursor.getString(1))
        }
        return ChannelState(null, null)
    }

    // 前一条媒体的分割线可能已送达。同日后续文件可继续投递，不再次尝试这条分割线。
    fun hasPendingDivider(channelKey: String, date: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM pending_delivery WHERE divider=1 AND send_date=? AND channel_key=? LIMIT 1",
            arrayOf(date, channelKey)).use { it.moveToFirst() }

    fun markRecord(
        mediaId: String, fileName: String, status: String, detail: String = "", scope: LogMediaScope = LogMediaScope.LEGACY,
        watchFile: MediaItem? = null
    ): Boolean {
        val db = writableDatabase
        val appendLog: Boolean
        db.beginTransaction()
        try {
            appendLog = watchFile == null || !db.rawQuery(
                "SELECT 1 FROM media_records WHERE media_id = ? AND watch_modified IS NOT NULL", arrayOf(mediaId)
            ).use { it.moveToFirst() }
            writeMediaRecord(db, mediaId, fileName, status, detail, scope, appendLog)
            if (!appendLog) {
                db.insertUploadEvent(mediaId, scope.storedValue, status, UploadLogStage.RESULT,
                    UploadIssue.fromLegacyDetail(detail))
            }
            if (watchFile != null) {
                val revision = ContentValues().apply {
                    put("watch_modified", watchFile.modified)
                    put("watch_size", watchFile.size)
                    put("watch_generation", watchFile.generationModified)
                }
                db.update("media_records", revision, "media_id = ?", arrayOf(mediaId))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        notifyAlertDataChanged()
        return appendLog
    }

    fun beginPendingDelivery(
        mediaId: String, fileName: String, channelKey: String, date: String, divider: Boolean, scope: LogMediaScope,
        numericTarget: Boolean = false, mediaRevision: String? = null, targetScoped: Boolean = false,
        replaceAttempt: Long? = null
    ): Long {
        val db = writableDatabase
        val id: Long
        db.beginTransaction()
        try {
            // 新请求即将发出时才原子替换旧检查点，进程退出不会丢失重试资格。
            if (replaceAttempt != null) {
                val args = arrayOf(replaceAttempt.toString(), mediaId, channelKey, scope.storedValue)
                val previous = db.rawQuery("""SELECT p.diagnostic,r.revision FROM pending_delivery p
                    LEFT JOIN pending_gallery_revision r ON r.delivery_id=p.id
                    WHERE p.id=? AND p.media_id=? AND p.channel_key=? AND p.log_scope=?""", args).use {
                    if (divider || !it.moveToFirst() || !isGalleryNetworkRetry(it.getString(0))) throw MediaAlreadyPending()
                    if (!it.isNull(1) && it.getString(1) != mediaRevision) {
                        // 保留第一次投递的证据。此异常仅属于这份原件，不能冻结同一频道。
                        db.execSQL("UPDATE pending_delivery SET diagnostic=? WHERE id=?", arrayOf(
                            "[SEND-UNKNOWN] [MEDIA-CHANGED] 首次发送的回执未确认，原件已变化。已暂缓此件，其余文件继续。",
                            replaceAttempt))
                        db.insertUploadEvent(mediaId, scope.storedValue, "blocked", UploadLogStage.CHECKPOINT,
                            UploadIssue.of("MEDIA-CHANGED"))
                        db.setTransactionSuccessful()
                        throw MediaRevisionChanged()
                    }
                    UploadIssue.fromLegacyDetail(it.getString(0))
                }
                db.insertUploadEvent(mediaId, scope.storedValue, "retry", UploadLogStage.CHECKPOINT, previous)
                db.delete("pending_gallery_revision", "delivery_id=?", arrayOf(args[0]))
                db.delete("pending_delivery", "id=?", arrayOf(args[0]))
            }
            id = try {
                insertPending(db, mediaId, fileName, channelKey, date, divider, scope, numericTarget, targetScoped)
            } catch (conflict: SQLiteConstraintException) {
                // 调度快照与落盘之间可能另有回执。只有确实存在的同项检查点可跳过。
                val alreadyHeld = db.rawQuery("""SELECT 1 FROM pending_delivery WHERE media_id=?
                    AND (channel_key=? OR target_scoped=0 OR ?='0')
                    UNION ALL SELECT 1 FROM pending_archive_members WHERE media_id=? LIMIT 1""",
                    arrayOf(mediaId, channelKey, if (targetScoped) "1" else "0", mediaId)).use { it.moveToFirst() }
                if (alreadyHeld) throw MediaAlreadyPending()
                throw conflict
            }
            if (mediaRevision != null && !divider) {
                db.execSQL("INSERT INTO pending_gallery_revision(delivery_id, revision) VALUES(?,?)", arrayOf(id, mediaRevision))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        notifyAlertDataChanged()
        return id
    }

    private fun insertPending(
        db: SQLiteDatabase, mediaId: String, fileName: String, channelKey: String, date: String, divider: Boolean,
        scope: LogMediaScope, numericTarget: Boolean, targetScoped: Boolean
    ): Long = db.insertOrThrow("pending_delivery", null, ContentValues().apply {
            put("media_id", mediaId)
            put("file_name", fileName)
            put("channel_key", channelKey)
            put("numeric_target", if (numericTarget) 1 else 0)
            put("target_scoped", if (targetScoped) 1 else 0)
            put("send_date", date)
            put("divider", if (divider) 1 else 0)
            put("updated_at", System.currentTimeMillis())
            put("log_scope", scope.storedValue)
        })

    data class HeldMedia(val channelKey: String, val mediaId: String, val numericTarget: Boolean,
                         val targetScoped: Boolean = false, val retryId: Long? = null)

    open class MediaAlreadyPending : IllegalStateException("本文件已有发送待核对记录")
    class MediaRevisionChanged : MediaAlreadyPending()

    fun getPendingDeliveryHolds(knownNumericKeys: Set<String> = emptySet(), retryScope: LogMediaScope? = null): List<HeldMedia> {
        val proven = mutableSetOf<String>()
        val holds = readableDatabase.rawQuery(
            """
            SELECT channel_key, media_id, numeric_target, target_scoped, id, log_scope, diagnostic FROM pending_delivery
            UNION ALL
            SELECT d.channel_key, m.media_id, d.numeric_target, 0, NULL, NULL, NULL FROM pending_archive_members m
            JOIN pending_delivery d ON d.id = m.delivery_id
            """.trimIndent(), null
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val key = cursor.getString(0)
                    val numeric = cursor.getInt(2) != 0
                    if (!numeric && key in knownNumericKeys) proven.add(key)
                    val mediaId = cursor.getString(1)
                    val retry = retryScope != null && retryScope != LogMediaScope.LEGACY &&
                        cursor.getString(5) == retryScope.storedValue && key in knownNumericKeys &&
                        !mediaId.startsWith("archive:") && isGalleryNetworkRetry(cursor.getString(6))
                    add(HeldMedia(key, mediaId, numeric || key in proven, cursor.getInt(3) != 0,
                        if (retry) cursor.getLong(4) else null))
                }
            }
        }
        if (proven.isNotEmpty()) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.compileStatement("UPDATE pending_delivery SET numeric_target = 1 WHERE channel_key = ?").use { stmt ->
                    for (key in proven) {
                        stmt.bindString(1, key)
                        stmt.executeUpdateDelete()
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return holds
    }

    fun getPendingDeliveryKeys(): List<Pair<String, String>> = getPendingDeliveryHolds().map { it.channelKey to it.mediaId }

    fun getPendingDeliveries(scope: LogMediaScope, offset: Int = 0, limit: Int = 100): List<PendingDelivery> = readableDatabase.rawQuery(
        "SELECT $pendingColumns FROM pending_delivery WHERE log_scope = ? ORDER BY id DESC LIMIT ? OFFSET ?",
        arrayOf(scope.storedValue, limit.coerceIn(1, 101).toString(), offset.coerceAtLeast(0).toString())
    ).use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.pendingDelivery()) }
    }

    fun savePendingDiagnostic(id: Long, diagnostic: String) {
        val values = ContentValues().apply { put("diagnostic", diagnostic) }
        check(writableDatabase.update("pending_delivery", values, "id = ?", arrayOf(id.toString())) == 1)
        notifyAlertDataChanged()
    }

    /** 仅在新服务会话启动、尚未创建任何发送线程时调用。上次进程退出前可能来不及保存原因。 */
    fun describeInterruptedDeliveries() {
        val values = ContentValues().apply {
            put("diagnostic", "[SEND-UNKNOWN] 上次相册同步中断，未保存 Telegram 回执。恢复原任务时按原接收方补发，可能重复。")
        }
        writableDatabase.update("pending_delivery", values, "diagnostic IS NULL", null)
        migrateChangedLiveCheckpoints(writableDatabase)
        notifyAlertDataChanged()
    }

    fun noteUploadEvent(
        mediaId: String, scope: LogMediaScope, status: String, stage: UploadLogStage,
        issue: UploadIssue = UploadIssue.of(null)
    ) {
        try {
            writableDatabase.insertUploadEvent(mediaId, scope.storedValue, status, stage, issue)
        } catch (_: SQLiteException) {
            // Observational events must not interrupt a send or a safe retry.
        }
    }

    fun resolvePendingDelivery(
        id: Long, delivered: Boolean, scope: LogMediaScope? = null, officialReceiptMs: Long? = null
    ): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val args = arrayOf(id.toString())
            val attempt = db.rawQuery("SELECT $pendingColumns FROM pending_delivery WHERE id = ?", args).use {
                if (it.moveToFirst()) it.pendingDelivery() else null
            } ?: return false
            if (scope != null && attempt.scope != scope) return false
            if (attempt.diagnostic != null || scope != null) {
                val stage = when {
                    attempt.divider -> UploadLogStage.DIVIDER
                    attempt.mediaId.startsWith("archive:") -> UploadLogStage.ARCHIVE
                    else -> UploadLogStage.CHECKPOINT
                }
                val members = if (stage != UploadLogStage.ARCHIVE) listOf(attempt.mediaId) else
                    db.rawQuery("SELECT media_id FROM pending_archive_members WHERE delivery_id=?", args).use { cursor ->
                        buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
                    }.ifEmpty { listOf(attempt.mediaId) }
                val issue = UploadIssue.fromLegacyDetail(attempt.diagnostic)
                for (mediaId in members) {
                    db.insertUploadEvent(mediaId, attempt.scope.storedValue, "pending", stage, issue, attempt.updatedAt)
                    if (!delivered && scope != null) {
                        db.insertUploadEvent(mediaId, attempt.scope.storedValue, "retry", UploadLogStage.MANUAL_RETRY)
                    }
                }
            }
            if (delivered) {
                if (!attempt.divider) {
                    if (attempt.mediaId.startsWith("archive:")) {
                        db.rawQuery("SELECT media_id, file_name FROM pending_archive_members WHERE delivery_id = ?", args).use { cursor ->
                            check(cursor.moveToFirst()) { "ZIP 分卷缺少成员记录" }
                            do { writeMediaRecord(db, cursor.getString(0), cursor.getString(1), "ok", "", attempt.scope) }
                            while (cursor.moveToNext())
                        }
                    } else {
                        if (attempt.targetScoped) {
                            val values = ContentValues().apply { put("confirmed_at", officialReceiptMs ?: System.currentTimeMillis()) }
                            check(db.update("gallery_target_delivery", values, "media_id=? AND channel_key=?",
                                arrayOf(attempt.mediaId, attempt.channelKey)) == 1)
                        }
                        writeMediaRecord(db, attempt.mediaId, attempt.fileName, "ok", "", attempt.scope,
                            receiptTarget = attempt.channelKey)
                        if (attempt.targetScoped) {
                            db.delete("gallery_target_failure", "media_id=? AND channel_key=?",
                                arrayOf(attempt.mediaId, attempt.channelKey))
                            // 已收到的这一份写入成功日志；另一接收方的错误仍能从失败列表重试。
                            db.execSQL("""UPDATE media_records SET status='fail', detail=(
                                SELECT detail FROM gallery_target_failure WHERE media_id=? ORDER BY updated_at DESC LIMIT 1)
                                WHERE media_id=? AND EXISTS(SELECT 1 FROM gallery_target_failure WHERE media_id=?)""",
                                arrayOf(attempt.mediaId, attempt.mediaId, attempt.mediaId))
                        }
                        db.delete("gallery_review_requests", "media_id=?", arrayOf(attempt.mediaId))
                        db.delete("gallery_receipt_revision", "media_id=?", arrayOf(attempt.mediaId))
                        db.execSQL("""INSERT INTO gallery_receipt_revision(media_id,revision)
                            SELECT ?,revision FROM pending_gallery_revision WHERE delivery_id=?""", arrayOf(attempt.mediaId, id))
                        if (officialReceiptMs != null) {
                            db.execSQL("""UPDATE media_trace SET receipt_ms = ?
                                WHERE media_id = ? AND log_scope = ? AND receipt_ms IS NULL""",
                                arrayOf(officialReceiptMs, attempt.mediaId, attempt.scope.storedValue))
                        }
                    }
                }
                writeChannelDate(db, attempt.channelKey,
                    if (attempt.divider) "last_divider_date" else "last_media_date", attempt.date,
                    lateConfirmation = officialReceiptMs == null)
            }
            if (attempt.mediaId.startsWith("archive:")) db.delete("pending_archive_members", "delivery_id = ?", args)
            db.delete("pending_delivery", "id = ?", args)
            db.delete("pending_gallery_revision", "delivery_id=?", args)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        notifyAlertDataChanged()
        return true
    }

    private fun android.database.Cursor.pendingDelivery() = PendingDelivery(
        getLong(0), getString(1), getString(2), getString(3), getString(4), getInt(5) != 0, getLong(6),
        LogMediaScope.fromStored(getString(7)), getString(8), getInt(9) != 0, getInt(10) != 0
    )

    private fun writeMediaRecord(
        db: SQLiteDatabase,
        mediaId: String,
        fileName: String,
        status: String,
        detail: String,
        scope: LogMediaScope,
        appendLog: Boolean = true,
        receiptTarget: String? = null
    ) {
        val values = ContentValues().apply {
            put("media_id", mediaId)
            put("file_name", fileName)
            put("status", status)
            put("detail", detail)
            put("updated_at", System.currentTimeMillis())
            put("log_scope", scope.storedValue)
        }
        val rowId = db.replaceOrThrow("media_records", null, values)
        if (rowId == -1L) throw SQLiteException("无法保存媒体同步记录")
        if (appendLog) {
            if (receiptTarget != null) values.put("alert_target_key", receiptTarget)
            db.insertOrThrow("sync_log", null, values)
        }
    }

    private fun writeChannelDate(db: SQLiteDatabase, key: String, column: String, date: String, lateConfirmation: Boolean) {
        // 用户可以在新日期的文件成功之后才核对旧记录。它证明过去已收到，
        // 不能把频道当前的日期推进状态倒回去，导致下一条再发一遍当天分割线。
        if (lateConfirmation && db.rawQuery("""SELECT 1 FROM channel_sync_state WHERE channel_key=?
                AND (last_media_date > ? OR last_divider_date > ?)""",
                arrayOf(key, date, date)).use { it.moveToFirst() }) return
        val values = ContentValues().apply { put(column, date) }
        if (db.update("channel_sync_state", values, "channel_key = ?", arrayOf(key)) == 0) {
            values.put("channel_key", key)
            db.insertOrThrow("channel_sync_state", null, values)
        }
    }

    companion object {
        private const val LOCAL_READ_ERRORS = """detail LIKE '[MEDIA-READ] %' OR detail LIKE '[MEDIA-EMPTY] %'
            OR detail LIKE '[MEDIA-CHANGED] %' OR detail IN ('无法打开媒体', '无法打开媒体，原文件可能已移动或移除', '无法读取媒体', '空文件')"""
        private val openLock = Any()
        private const val LEGACY_ARCHIVE_SIZE_SKIP = "打包后超过 49.5 MiB，可切换为逐个发送原文件"
        private const val MISSING_TARGET_REASON = "COALESCE(detail, '') LIKE '未配置%' OR COALESCE(detail, '') LIKE '[TARGET-MISSING] %'"
        private const val pendingColumns = "id, media_id, file_name, channel_key, send_date, divider, updated_at, log_scope, diagnostic, target_scoped, numeric_target"
        private val alertChangeListeners = CopyOnWriteArraySet<() -> Unit>()
        @Volatile private var sharedInstance: SyncDbHelper? = null

        internal fun addAlertChangeListener(listener: () -> Unit) {
            alertChangeListeners.add(listener)
        }

        internal fun removeAlertChangeListener(listener: () -> Unit) {
            alertChangeListeners.remove(listener)
        }

        internal fun notifyAlertDataChanged() {
            for (listener in alertChangeListeners) {
                runCatching { listener() }
            }
        }

        fun shared(context: Context): SyncDbHelper {
            val app = context.applicationContext
            // 隔离测试上下文保持独立数据库，避免跨用例污染。
            if (app !is android.app.Application) return SyncDbHelper(context)
            sharedInstance?.let { return it }
            return synchronized(openLock) {
                sharedInstance ?: SyncDbHelper(app).also { sharedInstance = it }
            }
        }

        inline fun <T> withDb(context: Context, block: (SyncDbHelper) -> T): T {
            val app = context.applicationContext
            if (app !is android.app.Application) {
                return SyncDbHelper(context).use(block)
            }
            return block(shared(app))
        }
    }
}

internal fun telegramChannelKey(channelId: String): String {
    val normalized = channelId.trim().lowercase(Locale.ROOT)
    return MessageDigest.getInstance("SHA-256")
        .digest(normalized.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
}
