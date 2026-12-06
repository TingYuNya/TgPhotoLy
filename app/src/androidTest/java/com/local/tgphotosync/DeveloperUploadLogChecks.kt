package com.local.tgphotosync

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Bundle
import org.json.JSONObject

/** Synthetic records only. The reader has no media provider or service dependency. */
internal fun checkDeveloperUploadLog(context: Context, output: Bundle) {
    val local = object : ContextWrapper(context) {
        override fun getApplicationContext(): Context = this
        override fun getContentResolver(): ContentResolver = error("developer log accessed external content")
    }
    val real = LogMediaScope.REALTIME
    val history = LogMediaScope.HISTORY
    val legacy = LogMediaScope.LEGACY
    val divider = "[TG-403] 分割线发送失败（HTTP 403，Telegram 403）"
    val media = "[TG-400] 媒体上传失败（HTTP 400，Telegram 400）"
    check(UploadIssue.fromLegacyDetail(divider).failureStage(divider) == UploadLogStage.DIVIDER)
    check(UploadIssue.fromLegacyDetail(media).failureStage(media) == UploadLogStage.RESPONSE)
    val mediaId = "private-media-id"
    val name = "private-file-name"
    val target = "private-target"
    val oldRecording = "private-recording-id"
    val forbidden = listOf("private-", "654321:Abc", "@secretuser", "/some/path", "SENSITIVE-CODE")

    SyncDbHelper(local).use { helper ->
        helper.markRecord(mediaId, name, "fail", "[TG-403] 上传失败（HTTP 502） private-exception", legacy)
        val db = helper.writableDatabase
        db.execSQL("DROP TRIGGER developer_retry")
        db.execSQL("DROP TABLE developer_upload_events")
        db.execSQL("DROP INDEX developer_sync_log_time")
        db.execSQL("DROP INDEX developer_pending_time")
        db.execSQL("DROP TABLE media_trace")
        createMediaTraceTable(db)
        db.execSQL("""INSERT INTO media_trace (media_id, log_scope, name, image, discovered_ms, locked)
            VALUES ('private-old-visit', 'realtime', ?, 1, 2000, 0)""", arrayOf(name))
        db.execSQL("UPDATE media_records SET status='retry'")
        db.version = 11
    }
    local.openOrCreateDatabase("recording_receipts.db", Context.MODE_PRIVATE, null).use { db ->
        db.execSQL("""CREATE TABLE receipts (id TEXT PRIMARY KEY, name TEXT NOT NULL, size INTEGER NOT NULL,
            modified INTEGER NOT NULL, target TEXT NOT NULL, digest TEXT, state TEXT NOT NULL, detail TEXT NOT NULL)""")
        db.execSQL("CREATE INDEX recording_digest ON receipts(digest, state)")
        db.execSQL("INSERT INTO receipts VALUES (?, ?, 1, 123, ?, ?, 'sent', '')",
            arrayOf(oldRecording, name, target, "private-audio-digest"))
        db.version = 1
    }

    val migrated = DeveloperUploadLog.read(local)
    check(!migrated.hasMore)
    val migratedFailure = migrated.entries.single { it.status == "failed" }
    check(migratedFailure.scope == "legacy" && migratedFailure.errorCode == "TG-403" && migratedFailure.httpStatus == 502)
    val queued = migrated.entries.single { it.status == "retry" }
    check(queued.eventAtMs == null && queued.mediaRef == migratedFailure.mediaRef)
    val recording = migrated.entries.single { it.scope == "recording" }
    check(recording.status == "success" && recording.eventAtMs == null && recording.mediaKind == "audio")
    check(recording.origin == null && recording.mediaFirstObservationsMs.isEmpty())
    val migratedTrace = migrated.entries.single { it.stage == "first_observations" }
    check(migratedTrace.mediaKind == "photo" && migratedTrace.origin == null)
    check(migratedFailure.mediaKind == null && migratedFailure.origin == null)
    check(JSONObject(migrated.text.lines().single { "\"scope\":\"recording\"" in it }).isNull("event_at_ms"))
    output.putString("developer_log_retains_previous_versions", "PASS")

    val observed = MediaItem(mediaId, Uri.EMPTY, name, 1, 2, true, added = 12L, origin = PhotoOrigin.CAMERA)
    SyncDbHelper(local).use { helper ->
        val db = helper.writableDatabase
        helper.recordTraceDiscovery(listOf(observed), real, 13_001)
        helper.recordTraceDiscovery(listOf(
            observed.copy(id = "private-screen", image = false, origin = PhotoOrigin.SCREENSHOT),
            observed.copy(id = "private-download", origin = PhotoOrigin.DOWNLOAD),
            observed.copy(id = "private-other", origin = PhotoOrigin.OTHER)
        ), real, 13_002)
        helper.recordTraceStage(mediaId, real, MediaTraceStage.READABLE, 14_002)
        helper.recordTraceStage(mediaId, real, MediaTraceStage.REQUEST, 15_003)
        val pending = helper.beginPendingDelivery(mediaId, name, target, "2026-12-06", false, real)
        helper.savePendingDiagnostic(pending, "[SEND-UNKNOWN] [NET-IO]（HTTP 500） /some/path 654321:Abc @secretuser")
        val live = DeveloperUploadLog.read(local).entries.single { it.status == "pending_receipt" }
        check(live.mediaRef == migratedFailure.mediaRef)
        check(live.errorCode == "SEND-UNKNOWN" && live.httpStatus == 500 && live.networkCode == "NET-IO")
        check(helper.resolvePendingDelivery(pending, false, real))
        val sent = helper.beginPendingDelivery(mediaId, name, target, "2026-12-06", false, real)
        check(helper.resolvePendingDelivery(sent, true, officialReceiptMs = 16_004))

        // Same timestamp across stores and rows, including a page boundary inside one source.
        db.beginTransaction()
        try {
            for (index in 0 until 93) {
                db.execSQL("""INSERT INTO sync_log (media_id,file_name,status,detail,updated_at,log_scope)
                    VALUES (?, ?, 'skip', ?, 1840000000000, 'history')""",
                    arrayOf("private-bulk-$index", name, "[SENSITIVE-CODE] 654321:Abc @secretuser /some/path"))
            }
            db.insertUploadEvent("private-album-retry", history.storedValue, "retry", UploadLogStage.RESPONSE,
                UploadIssue.of("TG-429", 200), at = 1840000000000)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        val archive = helper.beginPendingDelivery("archive:private-archive", name, target, "2026-12-06", false, legacy)
        db.execSQL("INSERT INTO pending_archive_members VALUES (?, ?, ?)", arrayOf(archive, "private-archive-1", name))
        db.execSQL("INSERT INTO pending_archive_members VALUES (?, ?, ?)", arrayOf(archive, "private-archive-2", name))
    }
    RecordingJournal(local).use { journal ->
        val file = RecordingFile(oldRecording, Uri.EMPTY, name, 1, 2)
        journal.put(file, target, "fail", "[AUDIO-READ] private-exception")
        check(journal.retryFailures() == 1)
        journal.put(file, target, "pending")
        journal.noteUnconfirmed(file.id, target, UploadIssue.of("SEND-SCHEDULED", 200))
        journal.resolve(file.id, target, received = true)
        journal.writableDatabase.insertUploadEvent("private-audio-retry", "recording", "retry", UploadLogStage.BODY,
            UploadIssue.of("NET-IO"), at = 1840000000000)
    }

    fun readAll(): List<DeveloperUploadLog.Entry> {
        val rows = mutableListOf<DeveloperUploadLog.Entry>()
        var before: DeveloperUploadLog.Cursor? = null
        var pageCount = 0
        do {
            val page = DeveloperUploadLog.read(local, before)
            check(++pageCount < 10)
            check(page.entries.size <= 30 && page.entries.isNotEmpty())
            check(page.entries.size == page.text.lines().count())
            check(forbidden.none { it in page.text })
            page.text.lines().forEach { check(JSONObject(it).getString("media_ref").length == 22) }
            rows.addAll(page.entries)
            before = page.next
        } while (before != null)
        return rows
    }

    val entries = readAll()
    val skipped = entries.filter { it.scope == "history" && it.status == "skipped" }
    check(skipped.size == 93 && skipped.map { it.mediaRef }.toSet().size == 93 && skipped.all { it.errorCode == null })
    check(readAll() == entries)
    val trace = entries.single { it.stage == "first_observations" && it.origin == "camera" }
    check(trace.mediaKind == "photo")
    check(trace.mediaRef == migratedFailure.mediaRef && trace.mediaFirstObservationsMs == mapOf(
        "media_store_added_estimate" to 12000L, "discovered" to 13001L, "readable" to 14002L,
        "request_started" to 15003L, "official_receipt" to 16004L
    ))
    check(entries.count { it.stage == "archive_checkpoint" && it.status == "pending_receipt" } == 2)
    check(entries.any { it.mediaRef == trace.mediaRef && it.stage == "manual_retry" })
    check(entries.any { it.mediaRef == recording.mediaRef && it.errorCode == "SEND-SCHEDULED" && it.httpStatus == 200 })
    check(entries.any { it.phaseIsTelegramThrottle() })
    val knownKinds = entries.filter { it.stage == "first_observations" && it.origin != null }
        .associate { it.origin to it.mediaKind }
    check(knownKinds == mapOf("camera" to "photo", "screenshot" to "video", "download" to "photo", "other" to "photo"))
    check(entries.filter { it.scope == "recording" }.all { it.mediaKind == "audio" && it.origin == null })
    check(entries.filter { it.mediaRef == recording.mediaRef }.map { it.status }.toSet() ==
        setOf("success", "failed", "retry", "pending_receipt"))
    output.putString("developer_log_pagination_trace_and_redaction", "PASS")
}

private fun DeveloperUploadLog.Entry.phaseIsTelegramThrottle() =
    stage == "telegram_response" && errorCode == "TG-429" && httpStatus == 200
