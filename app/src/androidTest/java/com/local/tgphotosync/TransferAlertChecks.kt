package com.local.tgphotosync

import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.TextView
import java.io.InputStream

internal fun checkTransferAlerts(test: Instrumentation, output: Bundle) {
    val app = test.targetContext
    val isolated = RecoveryTestContext(app)
    try {
        val store = TransferAlertStore(isolated)
        check(store.latest() == null)
        SyncDbHelper(isolated).use { gallery ->
            gallery.markRecord("img_fixture", "fixture.jpg", "fail", "[MEDIA-READ] 无法读取", LogMediaScope.REALTIME)
            val alert = checkNotNull(store.latest())
            check(alert.source == TransferAlertSource.LIVE_GALLERY && store.dismiss(alert))
            check(TransferAlertStore(isolated).latest() == null)
            gallery.markRecord("img_fixture", "fixture.jpg", "fail", "[MEDIA-READ] 无法读取", LogMediaScope.REALTIME)
            val repeated = checkNotNull(store.latest())
            check(repeated.source == alert.source && repeated.id > alert.id)
            check(store.dismiss(repeated))
            gallery.markRecord("img_fixture", "fixture.jpg", "fail", "手动停止", LogMediaScope.REALTIME)
            gallery.markRecord("img_filtered", "filtered.jpg", "skip", "不符合规则", LogMediaScope.HISTORY)
            check(store.latest() == null)
            val blocked = MediaItem("img_blocked", Uri.EMPTY, "blocked.jpg", 1024, 0, true)
            gallery.noteGalleryTransferFailure(blocked, LogMediaScope.REALTIME, "[TG-403] 分割线被拒绝")
            check(store.latest()?.source == TransferAlertSource.LIVE_GALLERY)
            check(gallery.getFailureRecords(LogMediaScope.REALTIME).isEmpty())
            check(gallery.getSyncLog(LogMediaScope.REALTIME, "fail").first().fileName == blocked.name)
            gallery.markRecord(blocked.id, blocked.name, "ok", "", LogMediaScope.REALTIME)
            check(store.latest() == null)
            val held = gallery.beginPendingDelivery("img_pending", "pending.jpg", "qa-route", "2000-01-01", false,
                LogMediaScope.REALTIME)
            check(store.latest() == null) { "A request in flight must stay quiet" }
            gallery.savePendingDiagnostic(held, "[SEND-UNKNOWN] [NET-TIMEOUT] 等待 Telegram 回执超时")
            val ambiguous = checkNotNull(store.latest())
            check(ambiguous.diagnostic?.contains("NET-TIMEOUT") == true && ambiguous.status == "pending")
            check(store.dismiss(ambiguous) && store.dismiss(ambiguous))
            check(TransferAlertStore(isolated).latest() == null && gallery.getPendingDeliveryKeys().size == 1)
            check(gallery.resolvePendingDelivery(held, delivered = false, scope = LogMediaScope.REALTIME))
            val retried = gallery.beginPendingDelivery("img_pending", "pending.jpg", "qa-route", "2000-01-01", false,
                LogMediaScope.REALTIME)
            gallery.savePendingDiagnostic(retried, "[SEND-UNKNOWN] [NET-TIMEOUT] 等待 Telegram 回执超时")
            check(store.latest()?.id == retried)
            check(gallery.resolvePendingDelivery(retried, delivered = true, scope = LogMediaScope.REALTIME))
            check(store.latest() == null)
        }
        output.putString("transfer_alert_identity", "PASS: newer failures/holds reappear; in-flight sends and manual stops stay quiet; resolution clears the alert")
    } finally { isolated.cleanUp() }

    val staged = runCatching {
        OriginalMediaStage.withStaged(app.cacheDir, {}, { read ->
            read(object : InputStream() {
                var remaining = MAX_MEDIA_BYTES + 1
                override fun read(): Int = if (remaining-- > 0) 1 else -1
                override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                    if (remaining == 0L) return -1
                    val count = minOf(remaining, len.toLong()).toInt()
                    buffer.fill(1, off, off + count)
                    remaining -= count
                    return count
                }
            })
        }) { _, _ -> error("超过上限的文件不应进入发送阶段") }
    }.exceptionOrNull() as? MediaFailure ?: error("超限文件应明确跳过")
    check(staged.code == "MEDIA-SIZE" && staged.status == "skip")

    val activity = test.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    fun onMain(block: () -> Unit) {
        var outcome = Result.success(Unit)
        test.runOnMainSync { outcome = runCatching(block) }
        outcome.getOrThrow()
    }
    fun await(label: String, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 12_000L
        do {
            var passed = false
            onMain { passed = predicate() }
            if (passed) return
            Thread.sleep(80)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("等待超时：$label")
    }
    fun click(id: Int) = onMain {
        val view = requireNotNull(activity.findViewById<View>(id))
        check(view.isShown && view.isEnabled && view.performClick())
    }
    val alertId = R.id.homeTransferAlert
    val titleId = R.id.homeTransferAlertTitle
    val closeId = R.id.homeTransferAlertDismiss
    val detailsId = R.id.homeTransferAlertDetails
    fun title() = activity.findViewById<TextView>(titleId).text.toString()
    try {
        await("空闲主页") { activity.findViewById<View>(R.id.homeScreen).isShown }
        SyncDbHelper(app).use { gallery ->
            gallery.markRecord("vid_size_fixture", "oversized-fixture.mp4", staged.status, staged.diagnostic, LogMediaScope.HISTORY)
            check(gallery.getSyncLog(LogMediaScope.HISTORY, "ok").isEmpty())
            check(gallery.getPendingDeliveryKeys().isEmpty())
        }
        await("历史超限提醒") { activity.findViewById<View>(alertId).isShown && title().contains("超限") }
        click(detailsId)
        await("历史跳过日志") {
            val log = activity.findViewById<View>(R.id.recordsScreen)
            log.isShown && log.containsTransferText("[MEDIA-SIZE]") && log.containsTransferText("oversized-fixture.mp4")
        }
        test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        await("返回主页") { activity.findViewById<View>(alertId).isShown }
        click(closeId)
        await("历史提醒关闭") { !activity.findViewById<View>(alertId).isShown }
        check(TransferAlertStore(app).latest() == null)
        output.putString("historical_oversized_skip", "PASS: size guard skips before transmission; old-size record has explicit reason in history log")

        val pendingPhoto = SyncDbHelper(app).use { gallery ->
            gallery.beginPendingDelivery("img_hold_fixture", "held-fixture.jpg", "qa-route", "2000-01-01", false,
                LogMediaScope.HISTORY).also {
                gallery.savePendingDiagnostic(it, "[SEND-UNKNOWN] [NET-TIMEOUT] 等待 Telegram 回执超时")
            }
        }
        await("历史待核对警告") { activity.findViewById<View>(alertId).isShown && title().contains("待核对") }
        click(detailsId)
        await("历史待核对页面") {
            val log = activity.findViewById<View>(R.id.recordsScreen)
            log.isShown && log.containsTransferText("held-fixture.jpg") && log.containsTransferText("NET-TIMEOUT")
        }
        SyncDbHelper(app).use { check(it.resolvePendingDelivery(pendingPhoto, false, LogMediaScope.HISTORY)) }
        test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        await("已处理的相册待核对消失") { !activity.findViewById<View>(alertId).isShown }

        val recording = RecordingFile("aud_fixture", Uri.EMPTY, "transfer-fixture.m4a", 1024, 0)
        RecordingJournal(app, live = true).use { it.put(recording, "-10000001", "fail", "[TG-403] 离线拒绝") }
        await("实时录音提醒") { activity.findViewById<View>(alertId).isShown && title().startsWith("实时录音") }
        click(detailsId)
        await("实时录音错误日志") {
            WindowInspector.getGlobalWindowViews().any {
                it.containsTransferText("实时录音错误日志") && it.containsTransferText("transfer-fixture.m4a")
            }
        }
        test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        click(closeId)
        await("录音提醒关闭") { !activity.findViewById<View>(alertId).isShown }
        RecordingJournal(app, live = true).use {
            it.put(recording, "-10000001", "pending", "请核对")
            it.noteUnconfirmed(recording.id, "-10000001", UploadIssue.fromLegacyDetail("[SEND-UNKNOWN] [NET-TIMEOUT] 等待回执超时"))
        }
        await("实时录音待核对") { activity.findViewById<View>(alertId).isShown && title().contains("待核对") }
        click(detailsId)
        await("精确录音回执") {
            WindowInspector.getGlobalWindowViews().any {
                it.containsTransferText("核对录音发送") && it.containsTransferText("transfer-fixture.m4a")
            }
        }
        test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        RecordingJournal(app, live = true).use { it.resolve(recording.id, "-10000001", received = true) }
        await("已收录音待核对消失") { !activity.findViewById<View>(alertId).isShown }
        output.putString("transfer_alert_navigation", "PASS: home opens scoped history skips, gallery holds, and real-time recording errors and receipt review")
    } finally {
        test.finishPreviewTask(activity)
    }
}

private fun View.containsTransferText(value: String): Boolean = when (this) {
    is TextView -> text.contains(value)
    is ViewGroup -> (0 until childCount).any { getChildAt(it).containsTransferText(value) }
    else -> false
}
