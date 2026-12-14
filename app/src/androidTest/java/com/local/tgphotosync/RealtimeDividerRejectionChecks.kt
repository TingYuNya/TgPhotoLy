package com.local.tgphotosync

import android.app.Instrumentation
import android.app.Notification
import android.app.NotificationManager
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
import android.widget.Button
import android.widget.EditText
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.Proxy
import java.net.URL
import java.net.URLStreamHandler
import java.security.cert.Certificate
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

private data class DividerTestRequest(val method: String, val target: String, val fileName: String? = null)

internal fun checkRealtimeDividerRejected(test: Instrumentation, output: Bundle) {
    val context = test.targetContext
    val resolver = context.contentResolver
    check(Build.VERSION.SDK_INT >= 30 && Build.HARDWARE == "ranchu" && context.packageName.endsWith(".preview"))
    check(Settings.Global.getInt(resolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(context.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
    val runId = UUID.randomUUID()
    val botId = 100_000_000L + (runId.mostSignificantBits and 0x0fffffffL)
    val token = "$botId:OnlyForOfflineFixture${runId.toString().replace("-", "")}"
    val targetId = -1_000_000_000_000L - (runId.leastSignificantBits and 0xffffffffL) * 2
    val target = targetId.toString()
    val unknownTarget = (targetId - 1).toString()
    val filesOnlyTarget = (targetId - 2).toString()
    check(ForwardingRoutes.saveBotToken(context, token, history = false))
    check(RealtimeSyncSettings.setTarget(context, target, token))
    val previousSources = RealtimePhotoSources.load(context)
    val previousEnabled = RealtimeSyncSettings.load(context).enabled
    val origins = setOf(PhotoOrigin.CAMERA, PhotoOrigin.SCREENSHOT, PhotoOrigin.DOWNLOAD)
    check(RealtimeSyncSettings.setEnabled(context, true))
    check(RealtimePhotoSources.save(context, origins))
    val startMs = System.currentTimeMillis()
    val postingFixed = AtomicBoolean(false)
    val requests = CopyOnWriteArrayList<DividerTestRequest>()
    URL.setURLStreamHandlerFactory { protocol -> if (protocol != "https") null else object : URLStreamHandler() {
        override fun openConnection(url: URL) = error("应显式指定直连")
        override fun openConnection(url: URL, proxy: Proxy): HttpsURLConnection {
            check(url.host == "api.telegram.org" && proxy == Proxy.NO_PROXY && url.path.startsWith("/bot$token/"))
            val method = url.path.substringAfterLast('/')
            return object : HttpsURLConnection(url) {
                private val body = ByteArrayOutputStream()
                private var receipt = ""
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getCipherSuite() = "offline-test"
                override fun getLocalCertificates(): Array<Certificate>? = null
                override fun getServerCertificates(): Array<Certificate> = emptyArray()
                override fun getOutputStream() = body
                override fun getResponseCode(): Int {
                    val wire = body.toString("ISO-8859-1")
                    when (method) {
                        "sendMessage" -> {
                            val chat = wire.substringAfter("chat_id=").substringBefore('&')
                            check(chat in setOf(target, unknownTarget, filesOnlyTarget))
                            requests.add(DividerTestRequest(method, chat))
                            if (chat == filesOnlyTarget) {
                                val reason = if ("parse_mode=HTML" in wire) "can't parse entities" else "CHAT_SEND_PLAIN_FORBIDDEN"
                                receipt = """{"ok":false,"error_code":400,"description":"Bad Request: $reason"}"""
                                return HTTP_BAD_REQUEST
                            }
                            if (chat == target && !postingFixed.get()) {
                                receipt = TelegramReceiptFixtures.forbidden
                                return HTTP_FORBIDDEN
                            }
                            receipt = TelegramReceiptFixtures.text(if (chat == unknownTarget) 0 else 123, chat.toLong())
                        }
                        "sendDocument" -> {
                            val chat = wire.substringAfter("name=\"chat_id\"\r\n\r\n").substringBefore("\r\n")
                            val name = wire.substringAfter("filename=\"").substringBefore('"')
                            requests.add(DividerTestRequest(method, chat, name))
                            check(chat in setOf(target, unknownTarget, filesOnlyTarget) && postingFixed.get())
                            receipt = TelegramReceiptFixtures.document(124, chat.toLong())
                        }
                        "getChat" -> {
                            check(postingFixed.get() && wire == """{"chat_id":$target}""")
                            receipt = """{"ok":true,"result":{"id":$target,"type":"channel","title":"离线测试"}}"""
                        }
                        "getMe" -> receipt = """{"ok":true,"result":{"id":$botId,"is_bot":true}}"""
                        "getChatMember" -> {
                            check(wire == """{"chat_id":$target,"user_id":$botId}""")
                            receipt = """{"ok":true,"result":{"status":"administrator","can_post_messages":true,"user":{"id":$botId,"is_bot":true}}}"""
                        }
                        else -> error("收到意外的模拟请求")
                    }
                    return HTTP_OK
                }
                override fun getInputStream() = receipt.byteInputStream()
                override fun getErrorStream() = receipt.byteInputStream()
            }
        }
    } }

    fun await(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 30_000L
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "$label 超时 / ${SyncService.snapshot.displayDetail}" }
            Thread.sleep(50)
        }
    }
    val service = Intent(context, SyncService::class.java).setAction(SyncService.ACTION_START_REALTIME)
    val rows = mutableListOf<Uri>()
    val prefix = "tg-divider-${runId.toString().take(8)}"
    val names = listOf("$prefix-0.jpg", "$prefix-1.png", "$prefix-2.jpg")
    val serviceClass = SyncService::class.java
    val serviceField = serviceClass.getDeclaredField("activeService").apply { isAccessible = true }
    val serviceQueue = serviceClass.getDeclaredField("queue").apply { isAccessible = true }.get(null) as ExecutorService
    val retryField = serviceClass.getDeclaredField("connectionRetry\$delegate").apply { isAccessible = true }
    fun startOfflineService() {
        val release = CountDownLatch(1)
        serviceQueue.submit { check(release.await(35, TimeUnit.SECONDS)) }
        try {
            context.startForegroundService(service)
            await("实时服务启动") { SyncService.snapshot.running && serviceField.get(null) != null }
            retryField.set(serviceField.get(null), lazyOf(TelegramConnectionRetry({})))
        } finally {
            release.countDown()
        }
        await("实时监听启动") { SyncService.snapshot.running && SyncService.snapshot.scanComplete }
    }
    fun pause() {
        SyncService.pause(context)
        check(SyncService.awaitStoppedForRules(30_000L))
    }
    val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    fun publish(name: String, folder: String) {
        val screenshot = name.endsWith(".png")
        val collection = if (folder == "Download/") downloads else images
        val row = checkNotNull(resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, if (screenshot) "image/png" else "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        rows.add(row)
        val bitmap = Bitmap.createBitmap(16 + rows.size, 16, Bitmap.Config.ARGB_8888)
        try {
            checkNotNull(resolver.openOutputStream(row)).use {
                check(bitmap.compress(if (screenshot) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 90, it))
            }
        } finally {
            bitmap.recycle()
        }
        check(resolver.update(row, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
    }
    fun fixtureResults(db: SyncDbHelper): Map<String, String> = db.readableDatabase.rawQuery(
        "SELECT file_name, status FROM media_records WHERE file_name LIKE ?", arrayOf("$prefix-%")
    ).use { cursor -> buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getString(1)) } }
    fun fixturePending(db: SyncDbHelper) = db.getPendingDeliveries(LogMediaScope.REALTIME)
        .filter { it.fileName.startsWith("$prefix-") }
    try {
        startOfflineService()
        check(SyncService.snapshot.total == 0)
        for ((index, folder) in listOf("DCIM/Camera/", "Pictures/Screenshots/", "Download/").withIndex()) {
            publish(names[index], folder)
            await("发现第 ${index + 1} 项") { SyncService.snapshot.total == index + 1 }
            if (index == 0) await("日期分割线被明确拒绝") { SyncService.snapshot.rejectedTargets == 1 }
        }
        await("拒绝原因显示在目标队列") { SyncService.snapshot.queueHeadReason.orEmpty().contains("[TG-403]") }
        await("实时任务指向设置中的目标修复入口") {
            SyncService.snapshot.rejectedTargets == 1 && "设置 → 实时转发方向" in SyncService.snapshot.detail
        }
        check("TARGET-REJECTED" in RealtimeLogContext.read(context))
        val denied = DividerTestRequest("sendMessage", target)
        check(requests.toList() == listOf(denied))
        check(SyncService.snapshot.uploaded == 0 && SyncService.snapshot.failed == 0)
        SyncDbHelper(context).use { db ->
            check(fixtureResults(db).isEmpty() && fixturePending(db).isEmpty())
            check(db.getChannelState(target) == SyncDbHelper.ChannelState(null, null))
            val ordinary = db.getSyncLog(LogMediaScope.REALTIME, "fail").single { it.fileName == names.first() }
            check(ordinary.status == "fail" && ordinary.detail.startsWith("[TG-403] 分割线发送失败"))
        }
        val log = DeveloperUploadLog.read(context)
        val runEntries = log.entries.filter { it.scope == "realtime" && (it.eventAtMs ?: 0L) >= startMs }
        val rejected = runEntries.single { it.status == "failed" && it.errorCode == "TG-403" }
        check(rejected.stage == "date_divider" && rejected.httpStatus == 403)
        val observed = runEntries.filter { it.stage == "first_observations" }
        check(observed.map { it.origin }.toSet() == origins.map { it.key }.toSet())
        check(observed.single { it.mediaRef == rejected.mediaRef }.origin == PhotoOrigin.CAMERA.key)
        check("request_started" !in observed.single { it.mediaRef == rejected.mediaRef }.mediaFirstObservationsMs)
        check(prefix !in log.text && token !in log.text && target !in log.text && unknownTarget !in log.text)
        if (SyncContinuity.canShowSyncNotification(context)) {
            val manager = context.getSystemService(NotificationManager::class.java)
            val expectedTitle = context.getString(R.string.divider_target_rejected_title, context.getString(R.string.app_name))
            val expectedNotice = context.getString(R.string.divider_target_rejected_notice)
            await("系统展示频道被拒后的修复提示") {
                manager.activeNotifications.any {
                    val extras = it.notification.extras
                    extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == expectedTitle &&
                        extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == expectedNotice
                }
            }
        }

        val main = test.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        test.runOnMainSync {
            check(main.findViewById<View>(R.id.homeScreen).isShown)
            check(!main.findViewById<EditText>(R.id.etHomeRealtimeTarget).isShown)
            check(main.findViewById<View>(R.id.btnOpenDrawer).performClick())
        }
        await("侧栏已打开") {
            var opened = false
            test.runOnMainSync { opened = main.findViewById<DrawerLayout>(R.id.mainDrawer).isDrawerOpen(GravityCompat.START) }
            opened
        }
        test.runOnMainSync { check(main.findViewById<View>(R.id.navSettings).performClick()) }
        test.runOnMainSync {
            check(main.findViewById<View>(R.id.settingsScreen).isShown)
            val targetCard = main.findViewById<View>(R.id.realtimeTargetCard)
            val address = targetCard.findViewById<EditText>(R.id.etHomeRealtimeTarget)
            val verify = targetCard.findViewById<Button>(R.id.btnHomeRealtimeTarget)
            check(address.isShown && address.text.toString() == target && verify.isShown && verify.isEnabled)
            main.finish()
        }
        pause()
        postingFixed.set(true)
        val verified = checkHomeRealtimeTarget(context, token, target)
        check(verified is RealtimeTargetCheckResult.Verified && verified.target.chatId == targetId)
        check(RealtimeSyncSettings.setTarget(context, target, token, verified.target.homeDisplayAddress()))
        startOfflineService()
        await("原队列全部续传") { SyncService.snapshot.uploaded == names.size }
        val recovered = listOf(denied, DividerTestRequest("sendMessage", target)) +
            names.map { DividerTestRequest("sendDocument", target, it) }
        check(requests.toList() == recovered)
        SyncDbHelper(context).use { db ->
            check(fixtureResults(db) == names.associateWith { "ok" })
            check(fixturePending(db).isEmpty())
        }
        check(SyncService.snapshot.failed == 0 && SyncService.snapshot.rejectedTargets == 0)

        // 新的数字频道独立记录分割线日期和待核对回执。
        check(RealtimeSyncSettings.setTarget(context, unknownTarget, token))
        val unknownName = "$prefix-unknown.jpg"
        publish(unknownName, "DCIM/Camera/")
        await("独立频道的分割线回执待核对") {
            SyncService.snapshot.pendingReviewTargets == 1 &&
                JSONObject(RealtimeLogContext.read(context)).optJSONObject("held_receipt")?.optString("error_code") == "SEND-SCHEDULED"
        }
        val unknownRequest = DividerTestRequest("sendMessage", unknownTarget)
        check(requests.toList() == recovered + unknownRequest)
        fun checkHoldSnapshot(source: String) {
            val report = JSONObject(RealtimeLogContext.read(context))
            check(report.getInt("held_targets") == 1 && report.getString("held_targets_source") == source)
            val receipt = report.getJSONObject("held_receipt")
            check(receipt.getString("stage") == "date_divider" && receipt.getString("scope") == "realtime")
            check(receipt.getString("error_code") == "SEND-SCHEDULED" && receipt.getInt("http_status") == 200)
            check(prefix !in report.toString() && token !in report.toString() && unknownTarget !in report.toString())
        }
        checkHoldSnapshot("scheduler")
        SyncDbHelper(context).use { db ->
            val pending = fixturePending(db).single()
            check(pending.divider && pending.channelKey == telegramChannelKey(unknownTarget))
            check(pending.fileName == unknownName && pending.diagnostic.orEmpty().startsWith("[SEND-SCHEDULED]"))
            check(fixtureResults(db) == names.associateWith { "ok" })
            check(db.getChannelState(unknownTarget) == SyncDbHelper.ChannelState(null, null))
        }
        pause()
        checkHoldSnapshot("receipt_ledger")
        startOfflineService()
        await("重开后保持待核对") { SyncService.snapshot.pendingReviewTargets == 1 }
        check(requests.toList() == recovered + unknownRequest)
        val nextName = "$prefix-after-unknown.jpg"
        publish(nextName, "DCIM/Camera/")
        await("同日下一张已收，未重发待核对分割线和关联原件") {
            SyncDbHelper(context).use { fixtureResults(it)[nextName] == "ok" }
        }
        check(requests.toList() == recovered + unknownRequest + DividerTestRequest("sendDocument", unknownTarget, nextName))
        checkHoldSnapshot("scheduler")
        pause()
        SyncDbHelper(context).use { db ->
            check(db.resolvePendingDelivery(fixturePending(db).single().id, delivered = false, scope = LogMediaScope.REALTIME))
        }
        val cleared = JSONObject(RealtimeLogContext.read(context))
        check(cleared.getInt("held_targets") == 0 && cleared.isNull("held_receipt"))
        check("TARGET-RECEIPT-PENDING" !in cleared.getJSONArray("issues").toString())
        check(RealtimeSyncSettings.setTarget(context, filesOnlyTarget, token))
        SyncDbHelper(context).use { db ->
            db.writableDatabase.execSQL("INSERT INTO channel_sync_state(channel_key,last_divider_date) VALUES(?,?)",
                arrayOf(telegramChannelKey(filesOnlyTarget), "2000-01-01"))
        }
        startOfflineService()
        val nextNames = listOf("$prefix-text-denied-a.jpg", "$prefix-text-denied-b.jpg")
        for (name in nextNames) {
            publish(name, "DCIM/Camera/")
            await("文字被拒后原件应可单独送达，再上传下一份") {
                SyncDbHelper(context).use { fixtureResults(it)[name] == "ok" }
            }
        }
        val actual = requests.filter { it.target == filesOnlyTarget }
        val expected = listOf(DividerTestRequest("sendMessage", filesOnlyTarget), DividerTestRequest("sendMessage", filesOnlyTarget)) +
            nextNames.map { DividerTestRequest("sendDocument", filesOnlyTarget, it) }
        check(actual == expected) { "明确拒绝文字后应只留下两次分割线请求并送达两个原件。合成请求：$actual" }
        SyncDbHelper(context).use { db ->
            check(fixturePending(db).isEmpty() && db.getChannelState(filesOnlyTarget).lastDividerDate == "2000-01-01")
            check(db.readableDatabase.rawQuery("""SELECT COUNT(*) FROM developer_upload_events
                WHERE status='skip' AND stage='date_divider' AND error_code='TG-400'""", null).use {
                it.moveToFirst(); it.getInt(0) == 1
            })
        }
        output.putString("blocking_receipt_snapshot", "PASS: running, paused, restarted and manually cleared")
        output.putString("realtime_divider_rejected", "PASS: target-wide denial remained blocked; unknown divider was not duplicated; when only text was rejected, two originals arrived in order with one skipped-divider diagnostic")
    } finally {
        pause()
        SyncDbHelper(context).use { db ->
            for (pending in fixturePending(db)) db.resolvePendingDelivery(pending.id, delivered = false)
        }
        rows.forEach { resolver.delete(it, null, null) }
        RealtimePhotoSources.save(context, previousSources)
        RealtimeSyncSettings.setEnabled(context, previousEnabled)
    }
}
