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
    val photos = (1..4).map { "$prefix-$it.jpg" }
    val uncertain get() = photos.take(if (received) 1 else 2)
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
    interceptOfflineTelegram(receipt = { url, wire ->
        if (!url.path.endsWith("/sendDocument")) null else {
            val target = wire.substringAfter("name=\"chat_id\"\r\n\r\n").substringBefore("\r\n")
            val fixture = destinations.getValue(target)
            val name = wire.substringAfter("filename=\"").substringBefore('"')
            if (!fixture.received && name == fixture.photos[1] && fixture.requests.count { it == name } == 1)
                TelegramReceiptFixtures.document(456, (target.toLong() - 200)) else null
        }
    }) { url, _, body ->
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
            for ((index, photo) in fixture.photos.dropLast(1).withIndex()) {
                publish(photo)
                await("发现第 ${index + 1} 张新照片") { SyncService.snapshot.total == alreadySent + index + 1 }
                if (index == 0) await("首份原文件已提交") { fixture.requests.size == 1 }
            }
            val firstPhotoOnly = listOf(fixture.photos.first())
            check(fixture.requests.toList() == firstPhotoOnly)
            check(!SyncService.snapshot.waitingForReceiptReview)
            fixture.finishFirstRequest.countDown()
            val beforeRestart = fixture.photos.dropLast(1)
            fun committed(names: List<String>) = SyncDbHelper(context).use { db ->
                val ok = db.getSyncLog(scope).filter { it.status == "ok" }.map { it.fileName }.toSet()
                names.all { it in ok }
            }
            await("同频道越过待核对项并收到后续照片") {
                fixture.requests.toList() == beforeRestart && committed(beforeRestart - fixture.uncertain.toSet())
            }
            check(SyncService.snapshot.failed == 0 && SyncService.snapshot.rejectedTargets == 0)
            val pending = SyncDbHelper(context).use { db ->
                val attempts = db.getPendingDeliveries(scope).sortedBy { it.id }
                check(attempts.map { it.fileName } == fixture.uncertain)
                attempts.forEachIndexed { i, attempt ->
                    check(!attempt.divider && attempt.channelKey == telegramChannelKey(fixture.target))
                    check(attempt.diagnostic.orEmpty().startsWith("[SEND-UNKNOWN]"))
                    check(if (i == 0) "[NET-TIMEOUT]" in attempt.diagnostic.orEmpty() else "HTTP 200" in attempt.diagnostic.orEmpty())
                    val trace = checkNotNull(db.mediaTrace(attempt.mediaId, scope))
                    check(trace.requestMs != null && trace.receiptMs == null && attempt.mediaId !in db.getDoneRecords())
                }
                attempts
            }
            pause()
            val stopped = JSONObject(RealtimeLogContext.read(context))
            check(stopped.getInt("held_targets") == 1)
            check(stopped.getJSONObject("held_receipt").getString("stage") == "delivery_checkpoint")
            if (pending.size == 1) check(stopped.getJSONObject("held_receipt").getString("network_code") == "NET-TIMEOUT")

            check(startOfflineService() !== firstService)
            publish(fixture.photos.last())
            await("重建服务后只发新增，旧回执与已送达项目不重复请求") {
                committed(listOf(fixture.photos.last()))
            }
            check(fixture.requests.toList() == fixture.photos)
            pause()
            check(SyncService.withPausedSync {
                SyncDbHelper(context).use { db ->
                    check(db.getPendingDeliveries(scope).sortedBy { it.id } == pending)
                    for (attempt in pending.reversed()) { // 故意反序点击重试；实际补发仍按原文件顺序。
                        check(db.resolvePendingDelivery(attempt.id, fixture.received, scope))
                        check(db.mediaTrace(attempt.mediaId, scope)?.receiptMs == null)
                        check(db.getDoneRecords()[attempt.mediaId] == if (fixture.received) "ok" else null)
                    }
                    check(db.getPendingDeliveries(scope).isEmpty())
                    true
                }
            } == true)
            check(JSONObject(RealtimeLogContext.read(context)).getInt("held_targets") == 0)
            check(fixture.requests.toList() == fixture.photos)

            startOfflineService()
            await("人工核对后同目标继续发送") {
                SyncService.snapshot.uploaded == alreadySent + fixture.photos.size
            }
            val expectedNew = if (fixture.received) emptyList() else fixture.uncertain
            check(fixture.requests.toList() == fixture.photos + expectedNew)
            check(SyncService.snapshot.realtimeUploadedImages == expectedNew.size)
            pause()
            SyncDbHelper(context).use { db ->
                check(db.getPendingDeliveries(scope).isEmpty())
                val results = db.getSyncLog(scope).asReversed().filter { it.fileName in fixture.photos }
                check(results.size == fixture.photos.size && results.map { it.fileName }.toSet() == fixture.photos.toSet())
                check(results.all { it.status == "ok" })
                check(results.mapNotNull { row ->
                    row.fileName.takeIf { db.mediaTrace(row.mediaId, scope)?.receiptMs != null }
                }.toSet() == (if (fixture.received) fixture.photos - fixture.uncertain.toSet() else fixture.photos).toSet())
            }
        }
        output.putString("realtime_manual_received", "PASS: later originals and a new photo after restart received in order; unknown media was never automatically resent")
        output.putString("realtime_manual_retry", "PASS: timeout and mismatched HTTP 200 in one chat remained pending; retrying in reverse selection order sent only the two missing files in original order")
    } finally {
        fixtures.forEach { it.finishFirstRequest.countDown() }
        pause()
        rows.forEach { resolver.delete(it, null, null) }
        RealtimePhotoSources.save(context, previousSources)
        RealtimeSyncSettings.setEnabled(context, previousEnabled)
    }
}
