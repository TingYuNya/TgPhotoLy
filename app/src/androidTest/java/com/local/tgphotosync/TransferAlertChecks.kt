package com.local.tgphotosync

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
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
            check(ambiguous.diagnostic?.contains("NET-TIMEOUT") == true && ambiguous.status == "pending" && !ambiguous.automatic)
            check(store.dismiss(ambiguous) && store.dismiss(ambiguous))
            check(TransferAlertStore(isolated).latest() == null && gallery.getPendingDeliveryKeys().size == 1)
            check(gallery.resolvePendingDelivery(held, delivered = false, scope = LogMediaScope.REALTIME))
            val retried = gallery.beginPendingDelivery("img_pending", "pending.jpg", "qa-route", "2000-01-01", false,
                LogMediaScope.REALTIME)
            gallery.savePendingDiagnostic(retried, "[SEND-UNKNOWN] [NET-TIMEOUT] 等待 Telegram 回执超时")
            check(store.latest()?.id == retried)
            check(gallery.resolvePendingDelivery(retried, delivered = true, scope = LogMediaScope.REALTIME))
            check(store.latest() == null)
            // A 无权限时 B 的成功回执不能抹掉 A 的失败；A 随后收到才移除提醒。
            val partial = MediaItem("img_two_dest", Uri.EMPTY, "two-windows.jpg", 600, 0, true)
            val a = telegramChannelKey("offline-A")
            val b = telegramChannelKey("offline-B")
            gallery.saveGalleryDeliveryPlans(mapOf(partial.id to setOf(a, b)))
            gallery.noteGalleryTransferFailure(partial, LogMediaScope.REALTIME, "[TG-403] 限制发帖", a)
            fun received(target: String) {
                val id = gallery.beginPendingDelivery(partial.id, partial.name, target, "2000-01-01", false,
                    LogMediaScope.REALTIME, numericTarget = true, targetScoped = true)
                check(gallery.resolvePendingDelivery(id, true, LogMediaScope.REALTIME, officialReceiptMs = System.currentTimeMillis()))
            }
            received(b)
            check(store.recent().single().let { it.fileName == partial.name && it.status == "fail" && it.diagnostic!!.contains("TG-403") })
            received(a)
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
        await("首页底部显示历史超限的文件名和原因") {
            val card = activity.findViewById<View>(alertId)
            val home = activity.findViewById<ViewGroup>(R.id.homeScrollContent)
            card.isShown && home.getChildAt(home.childCount - 1) === card && title().contains("超限") &&
                card.containsTransferText("oversized-fixture.mp4") && card.containsTransferText("[MEDIA-SIZE]")
        }
        click(detailsId)
        await("历史跳过日志") {
            val log = activity.findViewById<View>(R.id.historyRecordsHost)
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
                LogMediaScope.HISTORY, numericTarget = true).also {
                gallery.savePendingDiagnostic(it, "[SEND-UNKNOWN] [NET-TIMEOUT] 等待 Telegram 回执超时")
            }
        }
        await("历史补发提示") { activity.findViewById<View>(alertId).isShown && title().contains("等待自动补发") }
        click(detailsId)
        await("历史补发页面") {
            val log = activity.findViewById<View>(R.id.historyRecordsHost)
            log.isShown && log.containsTransferText("held-fixture.jpg") && log.containsTransferText("NET-TIMEOUT") &&
                log.containsTransferText("待自动补发") && !log.containsTransferText("允许重试")
        }
        SyncDbHelper(app).use { check(it.resolvePendingDelivery(pendingPhoto, false, LogMediaScope.HISTORY)) }
        test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        await("已处理的相册待核对消失") { !activity.findViewById<View>(alertId).isShown }

        val keys = (1..4).map { "footer-gallery-$it" }
        SyncDbHelper(app).use { gallery ->
            keys.forEachIndexed { i, key ->
                gallery.markRecord(key, "footer-${i + 1}.jpg", "fail",
                    "[MEDIA-READ] offline-only-private-marker", LogMediaScope.REALTIME)
            }
        }
        await("最近三项与更多日志") {
            val card = activity.findViewById<View>(alertId)
            card.isShown && card.containsTransferText("footer-4.jpg") && card.containsTransferText("footer-3.jpg") &&
                card.containsTransferText("footer-2.jpg") && !card.containsTransferText("footer-1.jpg") &&
                card.containsTransferText("目前无法读取原文件") && !card.containsTransferText("offline-only-private-marker") &&
                activity.findViewById<View>(R.id.homeTransferAlertMore).isShown
        }
        onMain {
            val more = activity.findViewById<View>(R.id.homeTransferAlertMore)
            more.requestRectangleOnScreen(Rect(0, 0, more.width, more.height), true)
        }
        await("滚动到底部可点击完整入口") {
            val more = activity.findViewById<View>(R.id.homeTransferAlertMore)
            val visible = Rect()
            more.getGlobalVisibleRect(visible) && visible.height() >= more.height - 1
        }
        click(R.id.homeTransferAlertMore)
        await("完整日志类别") {
            WindowInspector.getGlobalWindowViews().any { it.containsTransferText("要查看哪份日志") && it.containsTransferText("实时相册") }
        }
        test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        onMain {
            val rows = activity.findViewById<ViewGroup>(R.id.homeTransferAlertRows)
            check(rows.getChildAt(0).performClick())
        }
        await("第二条直接打开实时相册日志") {
            val page = activity.findViewById<View>(R.id.recordsScreen)
            page.isShown && page.containsTransferText("footer-3.jpg")
        }
        test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        await("返回展开的提醒清单") { activity.findViewById<View>(alertId).isShown }
        click(closeId)
        await("只关闭当前照片，保留其他未完成项") {
            val card = activity.findViewById<View>(alertId)
            card.isShown && card.containsTransferText("footer-3.jpg") && !card.containsTransferText("footer-4.jpg")
        }
        SyncDbHelper(app).use { gallery ->
            keys.forEachIndexed { i, key ->
                gallery.markRecord(key, "footer-${i + 1}.jpg", "ok", "", LogMediaScope.REALTIME)
            }
        }
        await("文件成功后底部区域收起") { !activity.findViewById<View>(alertId).isShown }

        output.putString("transfer_alert_navigation", "PASS: home opens matching history skips and gallery holds and dismisses only the selected alert")
    } finally {
        test.finishPreviewTask(activity)
    }
}

private fun View.containsTransferText(value: String): Boolean = when (this) {
    is TextView -> text.contains(value)
    is ViewGroup -> (0 until childCount).any { getChildAt(it).containsTransferText(value) }
    else -> false
}
