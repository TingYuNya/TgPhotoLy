package com.local.tgphotosync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper

internal data class RecordingReceipt(val id: String, val name: String, val target: String, val state: String, val detail: String)

internal class RecordingJournal(context: Context, live: Boolean = false) : SQLiteOpenHelper(
    context, if (live) "recording_live_receipts.db" else "recording_receipts.db", null, 5
) {
    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() }
    }

    override fun getReadableDatabase(): SQLiteDatabase = synchronized(openLock) { super.getReadableDatabase() }

    override fun getWritableDatabase(): SQLiteDatabase = synchronized(openLock) { super.getWritableDatabase() }

    override fun onCreate(db: SQLiteDatabase) {
        createReceipts(db)
        createDeveloperUploadEvents(db)
        createCounters(db)
        createContentEvidence(db)
        limitUploadEvents(db)
    }

    private fun createReceipts(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE receipts (id TEXT NOT NULL, name TEXT NOT NULL, size INTEGER NOT NULL,
            modified INTEGER NOT NULL, target TEXT NOT NULL, digest TEXT, state TEXT NOT NULL, detail TEXT NOT NULL,
            pending_at INTEGER, pending_code TEXT, pending_http INTEGER, pending_network TEXT, PRIMARY KEY(target,id))""")
        db.execSQL("CREATE INDEX recording_digest ON receipts(target,digest,state)")
        db.execSQL("CREATE INDEX recording_pending ON receipts(state) WHERE state='pending'")
    }

    private fun createContentEvidence(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE receipts ADD COLUMN generation INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE receipts ADD COLUMN confirmed_digest TEXT")
        db.execSQL("""CREATE TABLE recording_content (target TEXT NOT NULL, digest TEXT NOT NULL,
            PRIMARY KEY(target,digest))""")
        db.execSQL("""CREATE INDEX recording_content_by_digest ON recording_content(digest,target)""")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            addDeveloperLog(db)
            db.rawQuery("""SELECT id, state, substr(detail, 1, 384) FROM receipts
                WHERE state IN ('sent','skip','fail','retry') ORDER BY rowid""", null).use { rows ->
                while (rows.moveToNext()) {
                    db.insertUploadEvent(rows.getString(0), "recording", rows.getString(1), UploadLogStage.RESULT,
                        UploadIssue.fromLegacyDetail(rows.getString(2)), at = 0)
                }
            }
        }
        if (oldVersion < 3) {
            // 原版本仅因体积而跳过的录音可以使用分片重试。原审计事件仍保留。
            db.execSQL("UPDATE receipts SET state='retry' WHERE state='skip' AND detail LIKE '[MEDIA-SIZE] %'")
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE receipts RENAME TO old_recording_receipts")
            db.execSQL("DROP INDEX IF EXISTS recording_digest")
            db.execSQL("DROP INDEX IF EXISTS recording_pending")
            createReceipts(db)
            db.execSQL("""INSERT INTO receipts (id,name,size,modified,target,digest,state,detail,pending_at,pending_code,pending_http,pending_network)
                SELECT id,name,size,modified,target,digest,state,detail,pending_at,pending_code,pending_http,pending_network
                FROM old_recording_receipts""")
            // 旧版重复项可能继承了别处的回执，不能用它证明本目标已经收到。
            db.execSQL("""UPDATE receipts SET state='legacy_duplicate', digest=NULL WHERE state='sent' AND
                (SELECT status FROM developer_upload_events e WHERE e.media_id=receipts.id
                AND e.status IN ('sent','skip') ORDER BY e.id DESC LIMIT 1)='skip'""")
            db.execSQL("DROP TABLE old_recording_receipts")
            createCounters(db)
            limitUploadEvents(db)
        }
        if (oldVersion < 5) {
            createContentEvidence(db)
            // 早期未分卷的成功记录可能来自跨目标去重，轮换后的日志无法证明收件。
            db.execSQL("""UPDATE receipts SET state='legacy_duplicate',digest=NULL WHERE state='sent'
                AND id LIKE 'aud_%' AND instr(id,'@')=0 AND NOT EXISTS (SELECT 1 FROM developer_upload_events e
                WHERE e.media_id=receipts.id AND e.status='sent' AND e.stage IN ('official_receipt','result') AND e.event_at>0)""")
            db.execSQL("""INSERT OR IGNORE INTO recording_content(target,digest)
                SELECT target,digest FROM receipts WHERE state='sent' AND digest IS NOT NULL""")
        }
    }

    private fun createCounters(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE recorded_parent_sends(media_id TEXT PRIMARY KEY, last_event INTEGER NOT NULL)")
        db.execSQL("""INSERT INTO recorded_parent_sends SELECT media_id, MAX(id) FROM developer_upload_events
            WHERE status='sent' AND media_id NOT GLOB 'part:*' GROUP BY media_id""")
        db.execSQL("CREATE INDEX parent_send_time ON recorded_parent_sends(last_event)")
        db.execSQL("""CREATE TRIGGER record_parent_send AFTER INSERT ON developer_upload_events
            WHEN NEW.status='sent' AND NEW.media_id NOT GLOB 'part:*' BEGIN
            INSERT OR REPLACE INTO recorded_parent_sends VALUES(NEW.media_id,NEW.id); END""")
    }

    private fun addDeveloperLog(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE receipts ADD COLUMN pending_at INTEGER")
        db.execSQL("ALTER TABLE receipts ADD COLUMN pending_code TEXT")
        db.execSQL("ALTER TABLE receipts ADD COLUMN pending_http INTEGER")
        db.execSQL("ALTER TABLE receipts ADD COLUMN pending_network TEXT")
        db.execSQL("CREATE INDEX recording_pending ON receipts(state) WHERE state='pending'")
        createDeveloperUploadEvents(db)
    }

    fun terminalStates(target: String, files: List<RecordingFile>): Map<String, String> =
        statesForVersions(target, files.associate { it.id to it.revision })

    fun statesForVersions(target: String, versions: Map<String, RecordingRevision>): Map<String, String> = buildMap {
        for (ids in versions.keys.chunked(400)) {
            val slots = ids.joinToString(",") { "?" }
            readableDatabase.rawQuery("SELECT id,size,modified,state,generation,confirmed_digest,digest FROM receipts " +
                "WHERE target=? AND id IN ($slots) AND state IN ('sent','skip','fail','changed')", (listOf(target) + ids).toTypedArray()).use { rows ->
                while (rows.moveToNext()) {
                    val id = rows.getString(0)
                    val file = versions.getValue(id)
                    if (file.size != rows.getLong(1) || file.modified != rows.getLong(2)) continue
                    val sameContent = file.digest != null && file.digest == (rows.getString(5) ?: rows.getString(6))
                    val sameGeneration = file.generation > 0 && file.generation == rows.getLong(4)
                    if (if (file.digest == null) sameGeneration else sameContent) put(id, rows.getString(3))
                }
            }
        }
    }

    /** 缺少内容摘要的旧回执无法唯一确认卷身份。先请用户核对，一次决定随检查点一起保存。 */
    fun reviewLegacyIfNeeded(file: RecordingFile, target: String, digest: String): Boolean {
        if (!file.id.startsWith("aud_") || '@' !in file.id) return false
        val db = writableDatabase
        db.beginTransaction()
        try {
            val legacyId = file.id.substringBefore('@')
            val changed = db.compileStatement("""UPDATE receipts SET state='legacy_reviewed' WHERE id=? AND target=?
                AND name=? AND size=? AND modified=? AND digest IS NULL AND state IN ('sent','legacy_duplicate')""").use {
                it.bindString(1, legacyId); it.bindString(2, target); it.bindString(3, file.name)
                it.bindLong(4, file.size); it.bindLong(5, file.modified); it.executeUpdateDelete()
            }
            if (changed > 0) put(file, target, "pending", "旧版回执缺少内容校验，请核对原接收会话。", digest)
            db.setTransactionSuccessful()
            return changed > 0
        } finally { db.endTransaction() }
    }

    fun hasSent(target: String, digest: String) = readableDatabase.rawQuery(
        "SELECT 1 FROM recording_content WHERE target=? AND digest=?", arrayOf(target, digest)).use { it.moveToFirst() }

    private fun sentElsewhere(target: String, digest: String) = readableDatabase.rawQuery(
        "SELECT 1 FROM recording_content WHERE digest=? AND target<>? LIMIT 1", arrayOf(digest, target)).use { it.moveToFirst() }

    fun latestEventId(): Long = readableDatabase.rawQuery(
        "SELECT COALESCE(MAX(id), 0) FROM developer_upload_events", null
    ).use { it.moveToFirst(); it.getLong(0) }

    fun sentParentsAfter(eventId: Long): Int = readableDatabase.rawQuery(
        """SELECT COUNT(*) FROM recorded_parent_sends WHERE last_event > ?""", arrayOf(eventId.toString())
    ).use { it.moveToFirst(); it.getInt(0) }

    fun sentPart(id: String) = readableDatabase.rawQuery(
        "SELECT 1 FROM receipts WHERE id=? AND state='sent'", arrayOf(id)).use { it.moveToFirst() }

    fun put(
        file: RecordingFile, target: String, state: String, detail: String = "", digest: String? = null,
        logStage: UploadLogStage = UploadLogStage.RESULT,
        logStatus: String = state,
        issue: UploadIssue = UploadIssue.fromLegacyDetail(detail)
    ) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val history = if (state == "sent" && digest != null && sentElsewhere(target, digest))
                "此前有其他目标的回执，本次已确认发送到此目标。" else detail
            db.replaceOrThrow("receipts", null, ContentValues().apply {
                put("id", file.id); put("name", file.name); put("size", file.size); put("modified", file.modified)
                put("target", target); put("state", state); put("detail", history); put("digest", digest)
                put("generation", file.generationModified); put("confirmed_digest", file.expectedDigest)
                if (state == "pending") put("pending_at", now)
            })
            if (state == "sent" && digest != null) db.execSQL(
                "INSERT OR IGNORE INTO recording_content(target,digest) VALUES(?,?)", arrayOf(target, digest))
            if (state != "pending") db.insertUploadEvent(file.id, "recording", logStatus, logStage, issue, now)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun noteUploadEvent(id: String, status: String, stage: UploadLogStage, issue: UploadIssue = UploadIssue.of(null)) {
        try {
            writableDatabase.insertUploadEvent(id, "recording", status, stage, issue)
        } catch (_: SQLiteException) {
            // Auxiliary timestamps or retry observations can be absent if storage is unavailable.
        }
    }

    fun noteUnconfirmed(id: String, target: String, issue: UploadIssue) {
        try {
            writableDatabase.update("receipts", ContentValues().apply {
                put("pending_code", issue.code)
                put("pending_http", issue.http)
                put("pending_network", issue.network)
            }, "id=? AND target=? AND state='pending'", arrayOf(id, target))
        } catch (_: SQLiteException) {
            // The pending delivery checkpoint already protects against a blind retry.
        }
    }

    fun clearUnsent(id: String, target: String) {
        writableDatabase.delete("receipts", "id=? AND target=? AND state='pending'", arrayOf(id, target))
    }

    private fun rows(where: String, limit: Int, vararg args: String) = readableDatabase.rawQuery(
        "SELECT id,name,target,state,detail FROM receipts $where ORDER BY rowid DESC LIMIT ?", arrayOf(*args, limit.toString())
    ).use {
        buildList { while (it.moveToNext()) add(RecordingReceipt(it.getString(0), it.getString(1), it.getString(2),
            it.getString(3), it.getString(4))) }
    }

    fun pending(target: String? = null): RecordingReceipt? = if (target == null) {
        rows("WHERE state='pending'", 1).firstOrNull()
    } else {
        rows("WHERE state='pending' AND target=?", 1, target).firstOrNull()
    }

    fun pending(id: String, target: String): RecordingReceipt? =
        rows("WHERE state='pending' AND id=? AND target=?", 1, id, target).firstOrNull()

    fun pendingTargets(): Set<String> = readableDatabase.rawQuery(
        "SELECT DISTINCT target FROM receipts WHERE state='pending'", null
    ).use { rows -> buildSet { while (rows.moveToNext()) add(rows.getString(0)) } }
    fun recent() = rows("", 12)
    fun hasFailures() = readableDatabase.rawQuery("SELECT 1 FROM receipts WHERE state='fail' LIMIT 1", null)
        .use { it.moveToFirst() }
    fun retryFailures(target: String? = null): Int {
        val filter = if (target == null) "state='fail'" else "state='fail' AND target=?"
        val args = target?.let { arrayOf(it) }
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("""INSERT INTO developer_upload_events(media_id, scope, status, stage, event_at)
                SELECT id, 'recording', 'retry', 'manual_retry', ? FROM receipts WHERE $filter""",
                listOfNotNull<Any>(System.currentTimeMillis(), target).toTypedArray())
            val count = db.delete("receipts", filter, args)
            db.setTransactionSuccessful()
            return count
        } finally {
            db.endTransaction()
        }
    }

    fun resolve(id: String, target: String, received: Boolean) {
        val db = writableDatabase
        val args = arrayOf(id, target)
        db.beginTransaction()
        try {
            val present = db.rawQuery("""SELECT pending_at, pending_code, pending_http, pending_network
                FROM receipts WHERE id=? AND target=? AND state='pending'""", args).use { row ->
                if (!row.moveToFirst()) false else {
                    val issue = UploadIssue.of(row.getString(1),
                        if (row.isNull(2)) null else row.getInt(2), row.getString(3))
                    db.insertUploadEvent(id, "recording", "pending", UploadLogStage.CHECKPOINT, issue, row.getLong(0))
                    true
                }
            }
            if (present) {
                if (received) {
                    db.execSQL("""INSERT OR IGNORE INTO recording_content(target,digest)
                        SELECT target,digest FROM receipts WHERE id=? AND target=? AND state='pending' AND digest IS NOT NULL""", args)
                    db.execSQL("UPDATE receipts SET state='sent',detail='' WHERE id=? AND target=? AND state='pending'", args)
                    db.insertUploadEvent(id, "recording", "sent", UploadLogStage.RESULT)
                } else {
                    db.delete("receipts", "id=? AND target=? AND state='pending'", args)
                    db.insertUploadEvent(id, "recording", "retry", UploadLogStage.MANUAL_RETRY)
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private companion object {
        val openLock = Any()
    }
}
