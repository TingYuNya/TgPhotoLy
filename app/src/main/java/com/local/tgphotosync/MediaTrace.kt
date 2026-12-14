package com.local.tgphotosync

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException

/** The feed republishes cumulative snapshots. Only submit unseen IDs to SQLite during this service run. */
internal class MediaTraceDiscovery(private val db: SyncDbHelper) {
    private val seenLive = HashSet<String>()
    private var previousLive: List<MediaItem>? = null

    @Synchronized
    fun observeLive(items: List<MediaItem>) {
        if (items === previousLive) return
        val now = System.currentTimeMillis()
        for (batch in items.asSequence().filter { it.id !in seenLive }.chunked(200)) {
            try {
                db.recordTraceDiscovery(batch, LogMediaScope.REALTIME, now)
            } catch (_: SQLiteException) {
                // Diagnostics must not stop a transfer. Another scan may obtain a later observation.
                return
            }
            batch.forEach { seenLive.add(it.id) }
        }
        previousLive = items
    }
}

internal data class MediaTrace(
    val name: String,
    val publishedEstimateMs: Long?,
    val discoveredMs: Long,
    val readableMs: Long?,
    val requestMs: Long?,
    val receiptMs: Long?,
    val origin: PhotoOrigin? = null
)

internal fun createMediaTraceTable(db: SQLiteDatabase) {
    db.execSQL("""CREATE TABLE media_trace (
        media_id TEXT NOT NULL, log_scope TEXT NOT NULL, name TEXT NOT NULL,
        image INTEGER NOT NULL, added_ms INTEGER, discovered_ms INTEGER NOT NULL,
        locked INTEGER NOT NULL, readable_ms INTEGER, request_ms INTEGER, receipt_ms INTEGER,
        PRIMARY KEY (media_id, log_scope)
    )""")
    db.execSQL("""CREATE INDEX trace_locked_photos ON media_trace(discovered_ms)
        WHERE log_scope = 'realtime' AND image = 1 AND locked = 1""")
}

internal fun addMediaTraceOrigin(db: SQLiteDatabase) {
    db.execSQL("""ALTER TABLE media_trace ADD COLUMN origin TEXT
        CHECK (origin IN ('camera','screenshot','download','other'))""")
}

private const val TRACE_COLUMNS = "name, added_ms, discovered_ms, readable_ms, request_ms, receipt_ms, origin"

/** The first observation is immutable across rescans and restarts. Do not invent stages for older completed rows. */
internal fun SyncDbHelper.recordTraceDiscovery(
    items: List<MediaItem>, scope: LogMediaScope, at: Long
) {
    val db = writableDatabase
    db.beginTransaction()
    try {
        db.compileStatement("""INSERT OR IGNORE INTO media_trace
            (media_id, log_scope, name, image, added_ms, discovered_ms, locked, origin)
            SELECT ?, ?, ?, ?, ?, ?, 0, ? WHERE NOT EXISTS (
                SELECT 1 FROM media_records WHERE media_id = ? AND status IN ('ok','skip','fail'))
            AND NOT EXISTS (SELECT 1 FROM pending_delivery WHERE media_id = ?)""").use { insert ->
            for (item in items) {
                insert.bindString(1, item.id)
                insert.bindString(2, scope.storedValue)
                insert.bindString(3, item.name)
                insert.bindLong(4, if (item.image) 1 else 0)
                val added = item.added?.takeIf { it in 1..at / 1_000 }
                if (added == null) insert.bindNull(5) else insert.bindLong(5, added * 1_000)
                insert.bindLong(6, at)
                insert.bindString(7, item.origin.key)
                insert.bindString(8, item.id)
                insert.bindString(9, item.id)
                insert.executeInsert()
            }
        }
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
}

internal enum class MediaTraceStage(val column: String) {
    READABLE("readable_ms"), REQUEST("request_ms")
}

internal fun SyncDbHelper.recordTraceStage(id: String, scope: LogMediaScope, stage: MediaTraceStage, at: Long) {
    writableDatabase.execSQL("UPDATE media_trace SET ${stage.column} = ? WHERE media_id = ? AND log_scope = ? AND ${stage.column} IS NULL",
        arrayOf(at, id, scope.storedValue))
}

internal fun SyncDbHelper.mediaTrace(id: String, scope: LogMediaScope): MediaTrace? =
    readableDatabase.rawQuery("SELECT $TRACE_COLUMNS FROM media_trace WHERE media_id = ? AND log_scope = ?",
        arrayOf(id, scope.storedValue)).use { if (it.moveToFirst()) it.toTrace() else null }

private fun Cursor.toTrace(): MediaTrace {
    fun timestamp(column: Int): Long? = if (isNull(column)) null else getLong(column)
    return MediaTrace(getString(0), timestamp(1), getLong(2), timestamp(3), timestamp(4), timestamp(5),
        getString(6)?.let(PhotoOrigin::of))
}
