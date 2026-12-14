package com.local.tgphotosync

import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.View
import android.widget.TextView
import java.io.Closeable
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private class ReceiptRecoveryFixture(val target: String, val prefix: String, val restart: Boolean) {
    val photos = (1..4).map { "$prefix-$it.jpg" }
    val offlinePhoto = "$prefix-offline.jpg"
    val captions = CopyOnWriteArrayList<String>()
    val requests = CopyOnWriteArrayList<String>()
    val finishFirstRequest = CountDownLatch(1)
}

/** 让媒体请求真正到达等待响应阶段，再从持久回执恢复实时队列。 */
internal fun checkRealtimeReceiptRecovery(test: Instrumentation, output: Bundle, changedOriginal: Boolean = false,
                                         changeWhileRunning: Boolean = false, exhaustRetry: Boolean = false) {
    val context = test.targetContext
    val resolver = context.contentResolver
    check(Build.VERSION.SDK_INT >= 30 && Build.HARDWARE == "ranchu" && context.packageName.endsWith(".preview"))
    check(Settings.Global.getInt(resolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(context.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
    check(TelegramRouteSettings(context).read().mode == TelegramRouteMode.DIRECT_ONLY)
    val scope = LogMediaScope.REALTIME
    val runId = UUID.randomUUID()
    val botId = 100_000_000L + (runId.mostSignificantBits and 0x0fffffffL)
    val token = "$botId:OnlyForOfflineFixture${runId.toString().replace("-", "")}"
    val firstTarget = -1_000_000_000_000L - (runId.leastSignificantBits and 0xffffffffL) * 2
    val prefix = "tg-timeout-${runId.toString().take(8)}"
    val fixtures = listOf(
        ReceiptRecoveryFixture(firstTarget.toString(), "$prefix-received", restart = !changeWhileRunning),
        ReceiptRecoveryFixture((firstTarget - 1).toString(), "$prefix-retry", restart = false)
    )
    val destinations = fixtures.associateBy { it.target }
    interceptOfflineTelegram { url, _, body ->
        check(url.path.startsWith("/bot$token/"))
        val wire = body.toString(Charsets.ISO_8859_1.name())
        when (url.path.substringAfterLast('/')) {
            "sendMessage" -> check(wire.substringAfter("chat_id=").substringBefore('&') in destinations)
            "sendDocument" -> {
                val target = wire.substringAfter("name=\"chat_id\"\r\n\r\n").substringBefore("\r\n")
                val fixture = destinations.getValue(target)
                val photo = wire.substringAfter("filename=\"").substringBefore('"')
                check(photo in fixture.photos || photo == fixture.offlinePhoto)
                val caption = body.toString(Charsets.UTF_8.name()).substringAfter("name=\"caption\"\r\n\r\n").substringBefore("\r\n")
                fixture.captions.add(caption)
                fixture.requests.add(photo)
                if (fixture.requests.size == 1) {
                    check(photo == fixture.photos.first())
                    // 模拟请求已交给连接，但没有收到任何 HTTP 状态。
                    check(fixture.finishFirstRequest.await(40, TimeUnit.SECONDS))
                    if (fixture.restart && !exhaustRetry) throw IOException("synthetic connection reset")
                    throw SocketTimeoutException("synthetic response timeout")
                }
                if (exhaustRetry && photo == fixture.photos.first()) throw SocketTimeoutException("synthetic retry timeout")
            }
            else -> error("收到意外的离线请求")
        }
    }

    val previousSources = RealtimePhotoSources.load(context)
    val previousEnabled = RealtimeSyncSettings.load(context).enabled
    val rows = mutableListOf<Uri>()
    val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val start = Intent(context, SyncService::class.java).setAction(SyncService.ACTION_START_REALTIME)
    val serviceClass = SyncService::class.java
    val serviceField = serviceClass.getDeclaredField("activeService").apply { isAccessible = true }
    val serviceQueue = serviceClass.getDeclaredField("queue").apply { isAccessible = true }.get(null) as ExecutorService
    val retryField = serviceClass.getDeclaredField("connectionRetry\$delegate").apply { isAccessible = true }
    val disconnectOnce = AtomicBoolean(false)
    fun await(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 30_000L
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "$label 超时 / ${SyncService.snapshot.displayDetail}" }
            Thread.sleep(50)
        }
    }
    fun startOfflineService(): SyncService {
        val release = CountDownLatch(1)
        serviceQueue.submit { check(release.await(35, TimeUnit.SECONDS)) }
        val service = try {
            context.startForegroundService(start)
            await("实时服务启动") { SyncService.snapshot.running && serviceField.get(null) != null }
            (serviceField.get(null) as SyncService).also {
                retryField.set(it, lazyOf(TelegramConnectionRetry({}, hasNetwork = { !disconnectOnce.getAndSet(false) })))
            }
        } finally {
            release.countDown()
        }
        await("首次扫描完成") { SyncService.snapshot.running && SyncService.snapshot.scanComplete }
        return service
    }
    fun pause() {
        SyncService.pause(context)
        check(SyncService.awaitStoppedForRules(30_000L))
    }
    fun publish(name: String) {
        val row = checkNotNull(resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        rows.add(row)
        val bitmap = Bitmap.createBitmap(16 + rows.size, 16, Bitmap.Config.ARGB_8888)
        try {
            checkNotNull(resolver.openOutputStream(row)).use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it))
            }
        } finally {
            bitmap.recycle()
        }
        check(resolver.update(row, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
    }

    val recordsActivity = if (exhaustRetry) test.startActivitySync(Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(SyncService.EXTRA_SHOW_LOG, true)) else null
    fun awaitQueueLabel(photo: String? = null, stage: String = "") {
        val main = checkNotNull(recordsActivity)
        await("实时同步日志显示${photo?.let { stage } ?: "暂停状态"}") {
            var matched = false
            test.runOnMainSync {
                val page = main.findViewById<View>(R.id.recordsScreen)
                val label = page.findViewById<TextView>(R.id.recordRealtimeQueue)
                val message = label.text.toString()
                matched = page.isShown && if (photo == null) !label.isShown else
                    label.isShown && photo in message && stage in message
            }
            matched
        }
    }

    // Closeable preserves the original assertion if fixture cleanup fails too.
    Closeable {
        fixtures.forEach { it.finishFirstRequest.countDown() }
        recordsActivity?.let { main -> test.runOnMainSync { main.finish() } }
        pause()
        try {
            rows.forEach { resolver.delete(it, null, null) }
        } finally {
            RealtimePhotoSources.save(context, previousSources)
            RealtimeSyncSettings.setEnabled(context, previousEnabled)
        }
    }.use {
        if (exhaustRetry) awaitQueueLabel()
        check(ForwardingRoutes.saveBotToken(context, token, history = false))
        check(RealtimeSyncSettings.setEnabled(context, true))
        check(RealtimePhotoSources.save(context, setOf(PhotoOrigin.CAMERA)))
        for ((caseIndex, fixture) in fixtures.withIndex()) {
            check(RealtimeSyncSettings.setTarget(context, fixture.target, token))
            val firstService = startOfflineService()
            val alreadySent = caseIndex * fixture.photos.size
            check(SyncService.snapshot.total == alreadySent && SyncService.snapshot.uploaded == alreadySent)
            val initial = if (changedOriginal) fixture.photos.take(1) else fixture.photos.dropLast(1)
            for ((index, photo) in initial.withIndex()) {
                publish(photo)
                await("发现第 ${index + 1} 张新照片") { SyncService.snapshot.total == alreadySent + index + 1 }
                if (index == 0) {
                    if (exhaustRetry) awaitQueueLabel(photo, "10 秒")
                    await("首份原文件已提交") { fixture.requests.size == 1 }
                    if (exhaustRetry) awaitQueueLabel(photo, "回执")
                }
            }
            val firstPhotoOnly = listOf(fixture.photos.first())
            check(fixture.requests.toList() == firstPhotoOnly)
            check(!SyncService.snapshot.waitingForReceiptReview)
            fixture.finishFirstRequest.countDown()
            await("首张收件不明已落盘") {
                SyncDbHelper(context).use { db ->
                    db.getPendingDeliveries(scope).any { it.fileName == fixture.photos.first() &&
                        it.diagnostic.orEmpty().contains(if (fixture.restart && !exhaustRetry) "[NET-IO]" else "[NET-TIMEOUT]") }
                }
            }
            check(fixture.requests.toList() == firstPhotoOnly)
            if (fixture.restart || changedOriginal) {
                if (fixture.restart) pause()
                if (changedOriginal) {
                    val replacement = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
                    try {
                        checkNotNull(resolver.openOutputStream(rows.first(), "rwt")).use {
                            check(replacement.compress(Bitmap.CompressFormat.JPEG, 90, it))
                        }
                    } finally { replacement.recycle() }
                    fixture.photos.drop(1).dropLast(1).forEach(::publish)
                }
                publish(fixture.photos.last())
                if (fixture.restart) {
                    check(fixture.requests.toList() == firstPhotoOnly)
                    check(startOfflineService() !== firstService)
                }
            } else publish(fixture.photos.last())
            if (exhaustRetry) {
                await("两次回执丢失后其余三张按序送达") {
                    fixture.requests.toList() == firstPhotoOnly + fixture.photos && SyncService.snapshot.uploaded == 3
                }
                val original = fixture.captions.first()
                check("（补）" !in original && fixture.captions[1] == original.take(19) + "（补）" + original.drop(19))
                pause()
                awaitQueueLabel()
                fun checkTerminalLog() = SyncDbHelper(context).use { db ->
                    check(db.getPendingDeliveries(scope).isEmpty())
                    val log = db.getSyncLog(scope).single { it.fileName == fixture.photos.first() && it.status == "skip" }
                    check("[SEND-LIMIT]" in log.detail && "NET-TIMEOUT" in log.detail)
                    val timestamp = """\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}"""
                    check(listOf("首发", "补发").all { Regex("$it $timestamp").containsMatchIn(log.detail) })
                    val confirmed = db.getSyncLog(scope).asReversed().filter { it.status == "ok" && it.fileName in fixture.photos }
                    check(confirmed.map { it.fileName } == fixture.photos.drop(1))
                }
                checkTerminalLog()
                startOfflineService()
                publish(fixture.offlinePhoto)
                await("重启后又收到一份新照片") { SyncService.snapshot.uploaded == 4 && fixture.offlinePhoto in fixture.requests }
                pause()
                check(fixture.requests.toList() == firstPhotoOnly + fixture.photos + fixture.offlinePhoto)
                checkTerminalLog()
                output.putString("bounded_ordered_retry", "PASS: first timeout, restart, retry timeout, B/C/D confirmed in order; both timestamps persisted and a fresh photo arrived after restart")
                return
            }
            if (changedOriginal) {
                await("旧照片已改变，同一频道其余三张仍应按序送达") {
                    check(SyncService.snapshot.rejectedTargets == 0) { SyncService.snapshot.displayDetail }
                    fixture.requests.toList() == fixture.photos && SyncService.snapshot.uploaded == 3
                }
                pause()
                SyncDbHelper(context).use { db ->
                    check(db.getPendingDeliveries(scope).isEmpty())
                    val skip = db.getSyncLog(scope).single { it.fileName == fixture.photos.first() && it.status == "skip" }
                    check("[MEDIA-CHANGED]" in skip.detail)
                }
                startOfflineService()
                await("重启保留已确认的三份回执") { SyncService.snapshot.uploaded == 3 }
                check(fixture.requests.toList() == fixture.photos)
                output.putString("changed_receipt_progress", "PASS: changed original isolated, three later photos confirmed in order, restart=${fixture.restart}")
                return
            }
            await("同一接收方先补第一张再依次发送，停机期间新增也能恢复") {
                SyncService.snapshot.uploaded == alreadySent + fixture.photos.size
            }
            check(fixture.requests.toList() == firstPhotoOnly + fixture.photos) { fixture.requests.toString() }
            check("（补）" !in fixture.captions.first())
            check(fixture.captions[1] == fixture.captions.first().take(19) + "（补）" + fixture.captions.first().drop(19))
            check(fixture.captions.last().contains("（补）") == fixture.restart)
            pause()
            SyncDbHelper(context).use { db ->
                check(db.getPendingDeliveries(scope).isEmpty())
                val results = db.getSyncLog(scope).asReversed().filter { it.fileName in fixture.photos && it.status == "ok" }
                check(results.map { it.fileName } == fixture.photos)
                check(results.all { db.mediaTrace(it.mediaId, scope)?.receiptMs != null })
            }
            startOfflineService()
            await("重启后已确认的文件不会再次上传") { SyncService.snapshot.uploaded == alreadySent + fixture.photos.size }
            check(fixture.requests.toList() == firstPhotoOnly + fixture.photos)
            if (caseIndex == fixtures.lastIndex) {
                disconnectOnce.set(true)
                publish(fixture.offlinePhoto)
                await("首次建连前断网，恢复后自动追加补发标记") {
                    SyncService.snapshot.uploaded == alreadySent + fixture.photos.size + 1
                }
                check(fixture.requests.toList() == firstPhotoOnly + fixture.photos + fixture.offlinePhoto)
                check(fixture.captions.last().drop(19).startsWith("（补）"))
                output.putString("realtime_ordered_offline", "PASS: offline before connection, single marked delivery")
            }
            pause()
        }
        output.putString("realtime_ordered_restart", "PASS: NET-IO, restart with new media and exact retry caption")
        output.putString("realtime_ordered_timeout", "PASS: timeout retries first file before later items, confirmed files skipped")
    }
}
