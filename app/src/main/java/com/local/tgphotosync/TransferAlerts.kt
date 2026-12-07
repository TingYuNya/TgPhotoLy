package com.local.tgphotosync

import android.content.ContentValues
import android.content.Context
import android.database.SQLException
import android.database.sqlite.SQLiteException
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executor

internal enum class TransferAlertSource(val key: String, val label: Int, val galleryScope: LogMediaScope? = null) {
    HISTORY_GALLERY("history_gallery", R.string.home_transfer_history_gallery, LogMediaScope.HISTORY),
    LIVE_GALLERY("live_gallery", R.string.home_transfer_live_gallery, LogMediaScope.REALTIME),
    LEGACY_GALLERY("legacy_gallery", R.string.home_transfer_legacy_gallery, LogMediaScope.LEGACY),
    HISTORY_AUDIO("history_audio", R.string.home_transfer_history_audio),
    LIVE_AUDIO("live_audio", R.string.home_transfer_live_audio)
}

internal data class TransferAlert(
    val source: TransferAlertSource, val id: Long, val at: Long, val status: String,
    val pendingKey: String? = null, val diagnostic: String? = null, val recording: RecordingReceipt? = null
)

internal class TransferAlertStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("tg_transfer_alerts", Context.MODE_PRIVATE)

    fun latest(): TransferAlert? = buildList {
        SyncDbHelper(context).use { gallery ->
            for (source in TransferAlertSource.entries) {
                val after = prefs.getLong(source.key, 0)
                val dismissed = prefs.getStringSet(source.key + "_pending", emptySet()).orEmpty()
                if (source.galleryScope != null) {
                    addAll(gallery.pendingTransferAlerts(source).filter { it.pendingKey !in dismissed })
                    gallery.latestTransferAlert(source, after)?.let(::add)
                } else RecordingJournal(context, live = source == TransferAlertSource.LIVE_AUDIO).use {
                    addAll(it.pendingTransferAlerts(source).filter { row -> row.pendingKey !in dismissed })
                    it.latestTransferAlert(source, after)?.let(::add)
                }
            }
        }
    }.maxWithOrNull(compareBy<TransferAlert> { it.status == "pending" }.thenBy { it.at }
        .thenBy { it.id }.thenBy { it.source.ordinal })

    fun dismiss(alert: TransferAlert): Boolean {
        val key = alert.source.key
        alert.pendingKey?.let { pendingKey ->
            val active = if (alert.source.galleryScope != null) SyncDbHelper(context).use {
                it.pendingTransferAlerts(alert.source)
            } else RecordingJournal(context, alert.source == TransferAlertSource.LIVE_AUDIO).use {
                it.pendingTransferAlerts(alert.source)
            }
            val activeKeys = active.mapNotNullTo(mutableSetOf()) { it.pendingKey }
            val pendingPref = key + "_pending"
            val dismissed = prefs.getStringSet(pendingPref, emptySet()).orEmpty()
            return prefs.edit().putStringSet(pendingPref, (dismissed + pendingKey).intersect(activeKeys)).commit()
        }
        return prefs.edit().putLong(key, maxOf(prefs.getLong(key, 0), alert.id)).commit()
    }
}

private fun SyncDbHelper.latestTransferAlert(source: TransferAlertSource, after: Long): TransferAlert? {
    val scope = requireNotNull(source.galleryScope).storedValue
    fun latest(status: String, detailFilter: String): TransferAlert? = readableDatabase.rawQuery(
        """SELECT l.log_id, l.updated_at FROM sync_log l LEFT JOIN media_records m ON m.media_id=l.media_id
            WHERE l.log_scope=? AND l.status=? AND l.log_id>? AND $detailFilter
                AND NOT (m.log_scope IS l.log_scope AND m.status IN ('ok','retry') AND m.updated_at>=l.updated_at)
            ORDER BY l.log_id DESC LIMIT 1""", arrayOf(scope, status, after.toString())
    ).use { if (it.moveToFirst()) TransferAlert(source, it.getLong(0), it.getLong(1), status) else null }
    val failure = latest("fail", "l.detail IS NOT '手动停止'")
    val oversized = latest("skip", "substr(l.detail,1,13)='[MEDIA-SIZE] '")
    val blocked = latest(GALLERY_TRANSFER_BLOCKED, "1")?.copy(status = "fail")
    return listOfNotNull(failure, oversized, blocked).maxByOrNull { it.id }
}

private fun RecordingJournal.latestTransferAlert(source: TransferAlertSource, after: Long): TransferAlert? =
    readableDatabase.rawQuery(
        """SELECT e.id, e.event_at FROM developer_upload_events e
            LEFT JOIN recorded_parent_sends sent ON sent.media_id=e.media_id
            WHERE e.status='fail' AND e.id>? AND COALESCE(sent.last_event,0)<e.id ORDER BY e.id DESC LIMIT 1""",
        arrayOf(after.toString())
    ).use { if (it.moveToFirst()) TransferAlert(source, it.getLong(0), it.getLong(1), "fail") else null }

private fun SyncDbHelper.pendingTransferAlerts(source: TransferAlertSource): List<TransferAlert> =
    readableDatabase.rawQuery(
        "SELECT id,updated_at,diagnostic FROM pending_delivery WHERE log_scope=? AND diagnostic IS NOT NULL ORDER BY id DESC",
        arrayOf(requireNotNull(source.galleryScope).storedValue)
    ).use { rows ->
        buildList {
            while (rows.moveToNext()) {
                val id = rows.getLong(0)
                val detail = rows.getString(2)
                if (UploadIssue.fromLegacyDetail(detail).code in setOf("SEND-UNKNOWN", "SEND-SCHEDULED"))
                    add(TransferAlert(source, id, rows.getLong(1), "pending", id.toString(), detail))
            }
        }
    }

private fun RecordingJournal.pendingTransferAlerts(source: TransferAlertSource): List<TransferAlert> =
    readableDatabase.rawQuery(
        """SELECT rowid,pending_at,pending_code,pending_http,pending_network,id,name,target,detail
            FROM receipts WHERE state='pending' AND pending_code IN ('SEND-UNKNOWN','SEND-SCHEDULED') ORDER BY rowid DESC""", null
    ).use { rows ->
        buildList {
            while (rows.moveToNext()) {
                val id = rows.getLong(0)
                val at = rows.getLong(1)
                val code = rows.getString(2)
                val network = UploadIssue.of(null, network = rows.getString(4)).network
                val http = rows.getInt(3).takeIf { it in 100..599 }
                val diagnostic = listOfNotNull("[$code]", network?.let { "[$it]" }, http?.let { "HTTP $it" })
                    .joinToString(" ")
                val receipt = RecordingReceipt(rows.getString(5), rows.getString(6), rows.getString(7), "pending", rows.getString(8))
                add(TransferAlert(source, id, at, "pending", "$at:$id", diagnostic, receipt))
            }
        }
    }

/** A blocked route needs a visible log entry without changing the media's retry, receipt or queue state. */
internal fun SyncDbHelper.noteGalleryTransferFailure(item: MediaItem, scope: LogMediaScope, detail: String) {
    try {
        writableDatabase.insertOrThrow("sync_log", null, ContentValues().apply {
            put("media_id", item.id)
            put("file_name", item.name)
            put("status", GALLERY_TRANSFER_BLOCKED)
            put("detail", detail)
            put("updated_at", System.currentTimeMillis())
            put("log_scope", scope.storedValue)
        })
    } catch (_: SQLiteException) {
        // This display record is separate from the checkpoint that controls whether sending can continue.
    }
}

internal class HomeTransferAlerts(
    private val activity: MainActivity,
    private val executor: Executor,
    private val openLog: (TransferAlert) -> Unit
) {
    private val store = TransferAlertStore(activity.applicationContext)
    private val card = activity.findViewById<View>(R.id.homeTransferAlert)
    private val title = card.findViewById<TextView>(R.id.homeTransferAlertTitle)
    private val diagnostic = card.findViewById<TextView>(R.id.homeTransferAlertDiagnostic)
    private val details = card.findViewById<TextView>(R.id.homeTransferAlertDetails)
    private val dismissButton = card.findViewById<View>(R.id.homeTransferAlertDismiss)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var current: TransferAlert? = null
    private var loading = false
    private var nextRead = 0L
    private var watching = false
    private val watcher = object : Runnable {
        override fun run() {
            if (!watching) return
            refresh()
            mainHandler.postDelayed(this, WATCH_INTERVAL_MS)
        }
    }

    init {
        details.setOnClickListener { current?.let(openLog) }
        dismissButton.setOnClickListener { current?.let(::dismiss) }
    }

    fun startWatching() {
        if (watching) return
        watching = true
        nextRead = 0L
        refresh()
        mainHandler.removeCallbacks(watcher)
        mainHandler.postDelayed(watcher, WATCH_INTERVAL_MS)
    }

    fun stopWatching() {
        watching = false
        mainHandler.removeCallbacks(watcher)
    }

    fun refresh() {
        val now = SystemClock.elapsedRealtime()
        if (loading || now < nextRead) return
        loading = true
        nextRead = now + 2_000
        executor.execute {
            val result = runCatching { store.latest() }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                loading = false
                result.onSuccess(::render)
            }
        }
    }

    private fun dismiss(alert: TransferAlert) {
        dismissButton.isEnabled = false
        executor.execute {
            val saved = runCatching { store.dismiss(alert) }.getOrDefault(false)
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                dismissButton.isEnabled = true
                if (saved) {
                    if (current == alert) render(null)
                    nextRead = 0L
                    refresh()
                } else Toast.makeText(activity, R.string.home_transfer_alert_dismiss_error, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun render(alert: TransferAlert?) {
        if (current == alert) return
        current = alert
        card.isVisible = alert != null
        if (alert != null) {
            val label = when (alert.status) {
                "pending" -> R.string.home_transfer_alert_pending
                "skip" -> R.string.home_transfer_alert_oversized
                else -> R.string.home_transfer_alert_failed
            }
            title.text = activity.getString(label, activity.getString(alert.source.label))
            diagnostic.text = alert.diagnostic
            diagnostic.isVisible = alert.diagnostic != null
            details.setText(if (alert.status == "pending") R.string.home_transfer_alert_review else R.string.home_transfer_alert_details)
        }
    }

    private companion object {
        const val WATCH_INTERVAL_MS = 2_500L
    }
}

internal fun showRecordingFailureLog(activity: AppCompatActivity, executor: Executor, live: Boolean) {
    val context = activity.applicationContext
    val dialog = AlertDialog.Builder(activity)
        .setTitle(if (live) R.string.recording_failure_log_live else R.string.recording_failure_log_history)
        .setMessage(R.string.recording_failure_log_loading)
        .setPositiveButton(R.string.close_dialog, null)
        .show()
    executor.execute {
        val log = try {
            RecordingJournal(context, live).use { it.recordingFailureLog(context) }
        } catch (_: SQLException) {
            context.getString(R.string.recording_failure_log_error)
        }
        activity.runOnUiThread {
            if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) dialog.setMessage(log)
        }
    }
}

private fun RecordingJournal.recordingFailureLog(context: Context): String {
    val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    val rows = readableDatabase.rawQuery(
        """SELECT e.event_at, e.error_code, r.name, r.detail FROM developer_upload_events e
            LEFT JOIN receipts r ON r.rowid=(SELECT rowid FROM receipts WHERE id=e.media_id ORDER BY rowid DESC LIMIT 1)
            WHERE e.status='fail' ORDER BY e.id DESC LIMIT 20""", null
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                val date = cursor.getLong(0).takeIf { it > 0 }?.let { time.format(Date(it)) }
                val code = cursor.getString(1)
                val name = cursor.getString(2)
                val detail = cursor.getString(3)?.takeIf {
                    code != null && UploadIssue.fromLegacyDetail(it).code == code
                } ?: listOfNotNull(code?.let { "[$it]" }, context.getString(R.string.recording_failure_log_generic))
                    .joinToString(" ")
                add(listOfNotNull(date, name, detail).joinToString("\n"))
            }
        }
    }
    return if (rows.isEmpty()) context.getString(R.string.recording_failure_log_empty) else rows.joinToString("\n\n")
}
