package com.local.tgphotosync

import android.content.ContentValues
import android.content.Context
import android.database.SQLException
import android.database.sqlite.SQLiteException
import android.os.SystemClock
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executor

internal enum class TransferAlertSource(val key: String, val label: Int, val galleryScope: LogMediaScope) {
    HISTORY_GALLERY("history_gallery", R.string.home_transfer_history_gallery, LogMediaScope.HISTORY),
    LIVE_GALLERY("live_gallery", R.string.home_transfer_live_gallery, LogMediaScope.REALTIME),
    LEGACY_GALLERY("legacy_gallery", R.string.home_transfer_legacy_gallery, LogMediaScope.LEGACY),
}

internal data class TransferAlert(
    val source: TransferAlertSource, val id: Long, val at: Long, val status: String,
    val pendingKey: String? = null, val diagnostic: String? = null,
    val fileName: String? = null, val automatic: Boolean = false
)

private const val HOME_LIMIT = 3

internal class TransferAlertStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("tg_transfer_alerts", Context.MODE_PRIVATE)

    fun latest(): TransferAlert? = recent().firstOrNull()

    fun recent(): List<TransferAlert> = collect(HOME_LIMIT + 1).take(HOME_LIMIT + 1)

    fun categories(): List<TransferAlert> = collect(1).distinctBy { it.source to it.status }

    private fun collect(limit: Int): List<TransferAlert> = buildList {
        SyncDbHelper.withDb(context) { gallery ->
            for (source in TransferAlertSource.entries) {
                val after = prefs.getLong(source.key, 0)
                val dismissed = prefs.getStringSet(source.key + "_pending", emptySet()).orEmpty()
                addAll(gallery.pendingTransferAlerts(source, dismissed, limit))
                addAll(gallery.recentTransferAlerts(source, after, limit))
            }
        }
    }.sortedWith(compareByDescending<TransferAlert> { it.at }.thenByDescending { it.status == "pending" }
        .thenByDescending { it.id }.thenBy { it.source.ordinal })

    fun dismiss(alert: TransferAlert): Boolean {
        val key = alert.source.key
        alert.pendingKey?.let { pendingKey ->
            val active = SyncDbHelper.withDb(context) {
                it.pendingTransferAlerts(alert.source)
            }
            val activeKeys = active.mapNotNullTo(mutableSetOf()) { it.pendingKey }
            val pendingPref = key + "_pending"
            val dismissed = prefs.getStringSet(pendingPref, emptySet()).orEmpty()
            return prefs.edit().putStringSet(pendingPref, (dismissed + pendingKey).intersect(activeKeys)).commit()
        }
        val scope = alert.source.galleryScope
        return SyncDbHelper.withDb(context) { gallery ->
            gallery.writableDatabase.update("sync_log", ContentValues().apply { put("alert_dismissed", 1) },
                "log_id=? AND log_scope=?", arrayOf(alert.id.toString(), scope.storedValue)) == 1
        }
    }
}

private fun SyncDbHelper.recentTransferAlerts(source: TransferAlertSource, after: Long, limit: Int): List<TransferAlert> {
    val scope = source.galleryScope.storedValue
    // 新日志只接受同一接收方的成功记录。升级前没有记录目标时，冻结的双窗口计划
    // 若仍有缺口，不能拿窗口二的成功当作窗口一已经恢复。
    val resolved = """m.log_scope IS l.log_scope AND m.status IN ('ok','retry')
        AND m.updated_at>=l.updated_at"""
    val blocked = """(l.alert_target_key IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM sync_log ok WHERE ok.media_id=l.media_id AND ok.log_scope=l.log_scope
        AND ok.status='ok' AND ok.alert_target_key=l.alert_target_key AND ok.log_id>l.log_id))
        OR (l.alert_target_key IS NULL AND (NOT ($resolved) OR EXISTS (
        SELECT 1 FROM gallery_target_delivery t WHERE t.media_id=l.media_id AND t.confirmed_at IS NULL)))"""
    fun query(status: String, filter: String): List<TransferAlert> = readableDatabase.rawQuery(
        """SELECT l.log_id,l.updated_at,l.file_name,l.detail FROM sync_log l
           LEFT JOIN media_records m ON m.media_id=l.media_id
           WHERE l.log_scope=? AND l.status=? AND l.log_id>? AND l.alert_dismissed=0 AND ($filter)
           AND NOT EXISTS (SELECT 1 FROM sync_log newer WHERE newer.media_id=l.media_id
             AND newer.log_scope=l.log_scope AND newer.status=l.status
             AND newer.alert_target_key IS l.alert_target_key AND newer.log_id>l.log_id)
           ORDER BY l.log_id DESC LIMIT ?""", arrayOf(scope, status, after.toString(), limit.toString())
    ).use { rows -> buildList {
        while (rows.moveToNext()) add(TransferAlert(source, rows.getLong(0), rows.getLong(1),
            if (status == GALLERY_TRANSFER_BLOCKED) "fail" else status,
            fileName = rows.getString(2), diagnostic = rows.getString(3)))
    } }
    return query("fail", "l.detail IS NOT '手动停止' AND NOT ($resolved)") +
        query("skip", "substr(l.detail,1,13)='[MEDIA-SIZE] ' AND NOT ($resolved)") +
        query(GALLERY_TRANSFER_BLOCKED, blocked)
}

/** 根据与日志相同的筛选及排序定位本条，即使前面已有多页旧错误。 */
internal fun SyncDbHelper.alertPosition(alert: TransferAlert): Int {
    val filter = when (alert.status) {
        "pending" -> "pending_delivery WHERE log_scope=? AND id>?"
        "skip" -> "sync_log WHERE log_scope=? AND status='skip' AND log_id>?"
        else -> "sync_log WHERE log_scope=? AND status IN ('fail','$GALLERY_TRANSFER_BLOCKED') AND log_id>?"
    }
    return readableDatabase.rawQuery("SELECT COUNT(*) FROM $filter",
        arrayOf(alert.source.galleryScope.storedValue, alert.id.toString())).use {
        it.moveToFirst()
        it.getInt(0)
    }
}

private fun SyncDbHelper.pendingTransferAlerts(source: TransferAlertSource, dismissed: Set<String> = emptySet(),
                                              limit: Int = Int.MAX_VALUE): List<TransferAlert> =
    readableDatabase.rawQuery(
        "SELECT id,updated_at,diagnostic,file_name,numeric_target,media_id FROM pending_delivery WHERE log_scope=? AND diagnostic IS NOT NULL ORDER BY id DESC",
        arrayOf(source.galleryScope.storedValue)
    ).use { rows ->
        buildList {
            while (size < limit && rows.moveToNext()) {
                val id = rows.getLong(0)
                val detail = rows.getString(2)
                if (id.toString() !in dismissed && UploadIssue.fromLegacyDetail(detail).code in setOf("SEND-UNKNOWN", "SEND-SCHEDULED"))
                    add(TransferAlert(source, id, rows.getLong(1), "pending", id.toString(), detail, fileName = rows.getString(3),
                        automatic = rows.getInt(4) != 0 && source.galleryScope != LogMediaScope.LEGACY &&
                            !rows.getString(5).startsWith("archive:") && isGalleryNetworkRetry(detail)))
            }
        }
    }

/** A blocked route needs a visible log entry without changing the media's retry, receipt or queue state. */
internal fun SyncDbHelper.noteGalleryTransferFailure(item: MediaItem, scope: LogMediaScope, detail: String,
                                                    channelKey: String? = null) {
    try {
        writableDatabase.insertOrThrow("sync_log", null, ContentValues().apply {
            put("media_id", item.id)
            put("file_name", item.name)
            put("status", GALLERY_TRANSFER_BLOCKED)
            put("detail", detail)
            if (channelKey != null) put("alert_target_key", channelKey)
            put("updated_at", System.currentTimeMillis())
            put("log_scope", scope.storedValue)
        })
        SyncDbHelper.notifyAlertDataChanged()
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
    private val extra = card.findViewById<LinearLayout>(R.id.homeTransferAlertRows)
    private val more = card.findViewById<View>(R.id.homeTransferAlertMore)
    private var current: List<TransferAlert> = emptyList()
    private var loading = false
    private var dirtyWhileLoading = false
    private var nextRead = 0L
    private val dbChangeListener: () -> Unit = {
        activity.runOnUiThread {
            if (!activity.isFinishing && !activity.isDestroyed) {
                forceRefresh()
            }
        }
    }

    init {
        details.setOnClickListener { current.firstOrNull()?.let(openLog) }
        dismissButton.setOnClickListener { current.firstOrNull()?.let(::dismiss) }
        more.setOnClickListener {
            more.isEnabled = false
            executor.execute {
                val groups = runCatching { store.categories() }
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    more.isEnabled = true
                    groups.onSuccess { choices ->
                        if (choices.isNotEmpty()) AlertDialog.Builder(activity)
                            .setTitle(R.string.home_transfer_alert_log_choice)
                            .setItems(choices.map(::heading).toTypedArray()) { _, i -> openLog(choices[i]) }
                            .setNegativeButton(R.string.close_dialog, null).show()
                        else forceRefresh()
                    }.onFailure { Toast.makeText(activity, R.string.home_transfer_alert_load_error, Toast.LENGTH_SHORT).show() }
                }
            }
        }
    }

    fun startObserving() {
        SyncDbHelper.addAlertChangeListener(dbChangeListener)
        forceRefresh()
    }

    fun stopObserving() {
        SyncDbHelper.removeAlertChangeListener(dbChangeListener)
    }

    fun forceRefresh() {
        nextRead = 0L
        if (loading) {
            dirtyWhileLoading = true
            return
        }
        refresh()
    }

    fun refresh() {
        val now = SystemClock.elapsedRealtime()
        if (loading || now < nextRead) return
        loading = true
        dirtyWhileLoading = false
        nextRead = now + 2_000
        executor.execute {
            val result = runCatching { store.recent() }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                loading = false
                result.onSuccess(::render)
                if (dirtyWhileLoading) {
                    dirtyWhileLoading = false
                    nextRead = 0L
                    refresh()
                }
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
                    if (current.firstOrNull() == alert) render(emptyList())
                    forceRefresh()
                } else Toast.makeText(activity, R.string.home_transfer_alert_dismiss_error, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun heading(alert: TransferAlert): String = activity.getString(when (alert.status) {
        "pending" -> if (alert.automatic) R.string.home_transfer_alert_retry else R.string.home_transfer_alert_pending
        "skip" -> R.string.home_transfer_alert_oversized
        else -> R.string.home_transfer_alert_failed
    }, activity.getString(alert.source.label))

    private fun render(rows: List<TransferAlert>) {
        if (current == rows) return
        current = rows
        card.isVisible = rows.isNotEmpty()
        extra.removeAllViews()
        val first = rows.firstOrNull() ?: return
        title.text = heading(first)
        diagnostic.text = first.footerDetail()
        diagnostic.isVisible = diagnostic.text.isNotBlank()
        details.setText(if (first.status == "pending" && !first.automatic) R.string.home_transfer_alert_review else R.string.home_transfer_alert_details)
        for (row in rows.take(HOME_LIMIT).drop(1)) {
            val button = activity.layoutInflater.inflate(R.layout.home_transfer_alert_row, extra, false) as TextView
            button.text = listOf(heading(row), row.footerDetail()).filter { it.isNotBlank() }.joinToString("\n")
            button.setOnClickListener { openLog(row) }
            extra.addView(button)
        }
        more.isVisible = rows.size > HOME_LIMIT
    }
}

// 文件名用于本机认领异常项；只取 basename，去除控制符并遮盖令牌。旧版或网络返回
// 的任意诊断文字不直接搬到首页，只显示已识别的错误和固定、可执行的说明。
private val botTokenPattern = Regex("""[0-9]{5,}:[A-Za-z0-9_-]{12,}""")
private val unsafeLabel = Regex("""[\p{Cc}\p{Cf}]""")

private fun TransferAlert.footerDetail(): String {
    val name = fileName?.let {
        botTokenPattern.replace(unsafeLabel.replace(it.substringAfterLast('/').substringAfterLast('\\'), " "), "•••").take(160)
    }
    val raw = diagnostic.orEmpty()
    val issue = UploadIssue.fromLegacyDetail(raw)
    val reason = when {
        automatic -> "网络中断，恢复同步后按序补发，可能重复。"
        status == "pending" && issue.network == "NET-TIMEOUT" -> "等待 Telegram 回执超时，请核对是否收到。"
        status == "pending" && "大小" in raw -> "Telegram 回执的文件大小不符，请核对原件。"
        status == "pending" && "会话" in raw -> "Telegram 回执未确认所选会话，请核对收件。"
        status == "pending" && "类型" in raw -> "Telegram 回执未确认消息类型，请核对收件。"
        status == "pending" -> "缺少可核验的回执，可能已经收到，请勿直接重发。"
        issue.code == "MEDIA-CHANGED" -> "读取时文件仍在变化，请等系统保存完成。"
        issue.code == "MEDIA-PERMISSION" -> "系统未允许按所选方式读取此文件，请检查相册授权。"
        issue.code == "MEDIA-READ" -> "目前无法读取原文件，请在相册核对能否打开。"
        issue.code == "MEDIA-EMPTY" -> "读取到空文件，请等原件保存完成。"
        issue.code == "MEDIA-STAGE" -> "无法暂存原件，请检查设备可用空间。"
        issue.code == "MEDIA-SIZE" -> "超过机器人上传上限，可在日志里选择手动发送。"
        issue.code == "NET-BODY" -> "上传中断，此目标未收到完整文件。"
        issue.code == "TG-401" -> "Telegram 拒绝了机器人令牌，请检查凭据。"
        issue.code == "TG-403" -> "机器人不能向此目标发帖，请检查会话权限。"
        issue.code == "TG-400" && ("文字格式" in raw || "说明格式" in raw) -> "Telegram 拒绝了附件说明的格式，照片本身可能正常。"
        issue.code == "TG-400" && "空文件" in raw -> "Telegram 拒绝了空文件，请等待原件保存完成。"
        issue.code == "TG-400" && ("目标" in raw || "频道" in raw) -> "Telegram 拒绝了请求，请核对接收目标和发帖权限。"
        issue.code == "TARGET-MISSING" -> "没有可用的接收目标，请检查转发方向。"
        issue.code?.startsWith("TG-") == true -> "Telegram 拒绝了请求，请在日志中查看详情。"
        else -> "此次转发未能完成，请在日志中查看详情。"
    }
    val codes = listOfNotNull(issue.code, issue.network, issue.http?.let { "HTTP $it" }).joinToString(" ") { "[$it]" }
    return listOfNotNull(name, listOf(codes, reason).filter { it.isNotBlank() }.joinToString(" ")).joinToString("\n")
}
