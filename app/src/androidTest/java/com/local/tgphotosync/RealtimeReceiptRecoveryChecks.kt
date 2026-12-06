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
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

private class ReceiptRecoveryFixture(val target: String, val prefix: String, val received: Boolean) {
    val photos = (1..3).map { "$prefix-$it.jpg" }
    val requests = CopyOnWriteArrayList<String>()
    val finishFirstRequest = CountDownLatch(1)
}

/** 让媒体请求真正到达等待响应阶段，再从持久回执恢复实时队列。 */
internal fun checkRealtimeReceiptRecovery(test: Instrumentation, output: Bundle) {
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
        ReceiptRecoveryFixture(firstTarget.toString(), "$prefix-received", received = true),
        ReceiptRecoveryFixture((firstTarget - 1).toString(), "$prefix-retry", received = false)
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
                check(photo in fixture.photos)
                fixture.requests.add(photo)
                if (fixture.requests.size == 1) {
                    check(photo == fixture.photos.first())
                    // 模拟完整请求体写出后读响应超时，不能按上传中断自动重发。
                    check(fixture.finishFirstRequest.await(40, TimeUnit.SECONDS))
                    throw SocketTimeoutException("synthetic response timeout")
                }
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
            (serviceField.get(null) as SyncService).also { retryField.set(it, lazyOf(TelegramConnectionRetry({}))) }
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
    fun waitingForReview(): Boolean {
        val state = SyncService.snapshot
        return state.waitingForReceiptReview && state.pendingReviewTargets == 1 &&
            state.status == context.getString(R.string.delivery_holds_status, 1)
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

    try {
        check(ForwardingRoutes.saveBotToken(context, token, history = false))
        check(RealtimeSyncSettings.setEnabled(context, true))
        check(RealtimePhotoSources.save(context, setOf(PhotoOrigin.CAMERA)))
        for ((caseIndex, fixture) in fixtures.withIndex()) {
            check(RealtimeSyncSettings.setTarget(context, fixture.target, token))
            val firstService = startOfflineService()
            val alreadySent = caseIndex * fixture.photos.size
            check(SyncService.snapshot.total == alreadySent && SyncService.snapshot.uploaded == alreadySent)
            for ((index, photo) in fixture.photos.withIndex()) {
                publish(photo)
                await("发现第 ${index + 1} 张新照片") { SyncService.snapshot.total == alreadySent + index + 1 }
                if (index == 0) await("首份原文件已提交") { fixture.requests.size == 1 }
            }
            val firstPhotoOnly = listOf(fixture.photos.first())
            check(fixture.requests.toList() == firstPhotoOnly)
            check(!SyncService.snapshot.waitingForReceiptReview)
            fixture.finishFirstRequest.countDown()
            await("媒体超时后目标等待核对", ::waitingForReview)
            check(fixture.requests.toList() == firstPhotoOnly)
            check(SyncService.snapshot.failed == 0 && SyncService.snapshot.rejectedTargets == 0)
            val pending = SyncDbHelper(context).use { db ->
                val attempt = db.getPendingDeliveries(scope).single()
                check(!attempt.divider && attempt.fileName == firstPhotoOnly.single())
                check(attempt.channelKey == telegramChannelKey(fixture.target))
                check(attempt.diagnostic.orEmpty().startsWith("[SEND-UNKNOWN] [NET-TIMEOUT]"))
                val trace = checkNotNull(db.mediaTrace(attempt.mediaId, scope))
                check(trace.requestMs != null && trace.receiptMs == null)
                db.readableDatabase.rawQuery("""
                    SELECT name, request_ms FROM media_trace WHERE log_scope = ? AND name LIKE ?
                """.trimIndent(), arrayOf(scope.storedValue, "${fixture.prefix}-%")).use { cursor ->
                    val beforeSending = buildSet {
                        while (cursor.moveToNext()) if (cursor.isNull(1)) add(cursor.getString(0))
                    }
                    check(beforeSending == fixture.photos.drop(1).toSet())
                }
                attempt
            }
            pause()
            val stopped = JSONObject(RealtimeLogContext.read(context))
            check(stopped.getInt("held_targets") == 1)
            check(stopped.getJSONObject("held_receipt").getString("stage") == "delivery_checkpoint")
            check(stopped.getJSONObject("held_receipt").getString("network_code") == "NET-TIMEOUT")

            check(startOfflineService() !== firstService)
            await("重建服务后仍然等待核对", ::waitingForReview)
            check(fixture.requests.toList() == firstPhotoOnly)
            pause()
            check(SyncService.withPausedSync {
                SyncDbHelper(context).use { db ->
                    check(db.getPendingDeliveries(scope).single() == pending)
                    check(db.resolvePendingDelivery(pending.id, fixture.received, scope))
                    check(db.getPendingDeliveries(scope).isEmpty())
                    val trace = checkNotNull(db.mediaTrace(pending.mediaId, scope))
                    check(trace.receiptMs == null)
                    val recorded = db.getDoneRecords()[pending.mediaId]
                    recorded == if (fixture.received) "ok" else null
                }
            } == true)
            check(JSONObject(RealtimeLogContext.read(context)).getInt("held_targets") == 0)
            check(fixture.requests.toList() == firstPhotoOnly)

            startOfflineService()
            await("人工核对后同目标继续发送") {
                SyncService.snapshot.uploaded == alreadySent + fixture.photos.size
            }
            val expectedNew = if (fixture.received) fixture.photos.drop(1) else fixture.photos
            check(fixture.requests.toList() == firstPhotoOnly + expectedNew)
            check(SyncService.snapshot.realtimeUploadedImages == expectedNew.size)
            pause()
            SyncDbHelper(context).use { db ->
                check(db.getPendingDeliveries(scope).isEmpty())
                val results = db.getSyncLog(scope).asReversed().filter { it.fileName in fixture.photos }
                check(results.map { it.fileName } == fixture.photos && results.all { it.status == "ok" })
                check(results.mapNotNull { row ->
                    row.fileName.takeIf { db.mediaTrace(row.mediaId, scope)?.receiptMs != null }
                } == expectedNew)
            }
        }
        output.putString("realtime_manual_received", "PASS: timeout survived service rebuild; manually received photo was not re-sent; later photos sent in order")
        output.putString("realtime_manual_retry", "PASS: timeout survived service rebuild; manually missing photo was sent once again, before later photos")
    } finally {
        fixtures.forEach { it.finishFirstRequest.countDown() }
        pause()
        rows.forEach { resolver.delete(it, null, null) }
        RealtimePhotoSources.save(context, previousSources)
        RealtimeSyncSettings.setEnabled(context, previousEnabled)
    }
}
