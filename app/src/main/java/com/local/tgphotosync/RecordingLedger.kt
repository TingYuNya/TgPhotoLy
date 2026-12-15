package com.local.tgphotosync

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

/**
 * 录音发送记录。每条录音（按文件夹内编号、大小和修改时间区分版本）对每个接收方一行。
 * state：sending 已开始发送；sent 已确认送达；unconfirmed 回执丢失；skipped 不能自动发送（如超过 49.5 MiB）。
 * 只新增此表，不改动相册的任何表。
 */
internal fun createRecordingLedger(db: SQLiteDatabase) {
    db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS recording_deliveries (
            document_id TEXT NOT NULL, channel_key TEXT NOT NULL, file_name TEXT NOT NULL,
            size INTEGER NOT NULL, modified INTEGER NOT NULL,
            state TEXT NOT NULL CHECK(state IN ('sending','sent','unconfirmed','skipped')),
            attempts INTEGER NOT NULL DEFAULT 0, detail TEXT, updated_at INTEGER NOT NULL,
            PRIMARY KEY(document_id, channel_key))
        """.trimIndent()
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS recording_deliveries_time ON recording_deliveries(updated_at)")
}

internal data class RecordingDelivery(val state: String, val attempts: Int, val size: Long, val modified: Long)

internal data class RecordingSummary(val sent: Int, val lastSentAt: Long?, val skipped: Int, val unconfirmed: Int)

internal fun SyncDbHelper.recordingDelivery(documentId: String, channelKey: String): RecordingDelivery? =
    readableDatabase.rawQuery(
        "SELECT state, attempts, size, modified FROM recording_deliveries WHERE document_id=? AND channel_key=?",
        arrayOf(documentId, channelKey)
    ).use { if (it.moveToFirst()) RecordingDelivery(it.getString(0), it.getInt(1), it.getLong(2), it.getLong(3)) else null }

/** 开始一次发送并计入次数。返回本次是第几次。 */
internal fun SyncDbHelper.beginRecordingDelivery(file: RecordingDocument, channelKey: String): Int {
    val db = writableDatabase
    db.beginTransaction()
    try {
        val previous = recordingDelivery(file.documentId, channelKey)
        // 大小变了视为新版本，次数重新计算。与「是否还需发送」的判断保持一致：修改时间可能被系统重写，
        // 若也按修改时间算新版本，失败次数会被反复清零，导致同一条录音无限重发。
        val sameVersion = previous != null && previous.size == file.size
        val attempts = (if (sameVersion) previous!!.attempts else 0) + 1
        db.insertWithOnConflict("recording_deliveries", null, ContentValues().apply {
            put("document_id", file.documentId)
            put("channel_key", channelKey)
            put("file_name", file.name)
            put("size", file.size)
            put("modified", file.modified)
            put("state", "sending")
            put("attempts", attempts)
            putNull("detail")
            put("updated_at", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
        db.setTransactionSuccessful()
        return attempts
    } finally {
        db.endTransaction()
    }
}

internal fun SyncDbHelper.finishRecordingDelivery(documentId: String, channelKey: String, state: String,
                                                  detail: String? = null, refundAttempt: Boolean = false) {
    writableDatabase.execSQL(
        "UPDATE recording_deliveries SET state=?, detail=?, updated_at=?, " +
            "attempts=CASE WHEN ? THEN MAX(attempts-1,0) ELSE attempts END WHERE document_id=? AND channel_key=?",
        arrayOf<Any?>(state, detail, System.currentTimeMillis(), if (refundAttempt) 1 else 0, documentId, channelKey)
    )
}

/** 主页显示的录音发送概况。 */
internal fun SyncDbHelper.recordingSummary(): RecordingSummary = readableDatabase.rawQuery(
    "SELECT SUM(state='sent'), MAX(CASE WHEN state='sent' THEN updated_at END), SUM(state='skipped'), " +
        "SUM(state='unconfirmed') FROM recording_deliveries", null
).use {
    it.moveToFirst()
    RecordingSummary(it.getInt(0), if (it.isNull(1)) null else it.getLong(1), it.getInt(2), it.getInt(3))
}
