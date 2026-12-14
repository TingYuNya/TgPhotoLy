package com.local.tgphotosync

import android.app.Instrumentation
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Intent
import android.database.ContentObserver
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Proxy
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.security.cert.Certificate
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/** 在独立测试进程截获 HTTPS 请求；宿主只在离线 AVD 临时隔离的偏好与数据库上调用。 */
internal fun checkRealtimePipeline(test: Instrumentation, output: Bundle, withoutNotification: Boolean, locked: Boolean) {
    if (Build.VERSION.SDK_INT < 30) error("此离线用例需要 Android 11 或更高版本")
    val ctx = test.targetContext
    check(Build.HARDWARE == "ranchu" && ctx.packageName == "com.local.tgphotosync.preview")
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(ForwardingRoutes.botToken(ctx).contains("OnlyForOfflineFixture"))
    val intent = Intent(ctx, SyncService::class.java).setAction(SyncService.ACTION_START_REALTIME)
    val prefix = "tg-qa-${UUID.randomUUID()}-"
    val names = listOf(prefix + "1.png", prefix + "2.jpg", prefix + "3.mp4")
    fun pixels(format: Bitmap.CompressFormat): ByteArray = ByteArrayOutputStream().use { stream ->
        val image = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        try { check(image.compress(format, 90, stream)) } finally { image.recycle() }
        stream.toByteArray()
    }
    val movie = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
        "TgPhotoLyQA/tgphoto-newer.mp4")
    check(movie.length() in 1..100_000)
    val bytes = listOf(pixels(Bitmap.CompressFormat.PNG), pixels(Bitmap.CompressFormat.JPEG), movie.readBytes())
    val arrived = CopyOnWriteArrayList<String>()
    val started = CopyOnWriteArrayList<Long>()
    val releaseFirst = CountDownLatch(1)
    val published = mutableListOf<Long>()
    val indexed = mutableListOf<Long>()
    val discovered = mutableListOf<Long>()
    val rows = mutableListOf<Uri>()
    interceptOfflineTelegram { url, begin, body ->
        if (url.path.endsWith("/sendDocument")) {
            val wire = body.toString("ISO-8859-1")
            val index = arrived.size
            check(wire.contains("filename=\"${names[index]}\""))
            check(wire.contains("\r\n\r\n" + bytes[index].toString(Charsets.ISO_8859_1) + "\r\n--"))
            started.add(begin)
            arrived.add(names[index])
            if (index == 0) check(releaseFirst.await(45, TimeUnit.SECONDS))
        } else check(url.path.endsWith("/sendMessage"))
    }
    fun await(what: String, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 25_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < end) { "等待超时 $what / ${SyncService.snapshot.displayStatus}" }
            Thread.sleep(40)
        }
    }
    val power = ctx.getSystemService(PowerManager::class.java)
    val keyguard = ctx.getSystemService(KeyguardManager::class.java)
    fun screenKey(key: String) {
        ParcelFileDescriptor.AutoCloseInputStream(test.uiAutomation.executeShellCommand("input keyevent $key")).use { it.readBytes() }
    }
    try {
        ctx.startForegroundService(intent)
        await("实时监听") { SyncService.snapshot.scanComplete && SyncService.snapshot.running }
        check(SyncService.snapshot.total == 0)
        if (locked) {
            check(power.isInteractive && !keyguard.isKeyguardLocked)
            screenKey("KEYCODE_SLEEP")
            await("已熄屏并进入系统锁屏") { !power.isInteractive && keyguard.isKeyguardLocked }
        }
        // 仅在测试进程以假回执代替网络；测试设备保持飞行模式，正式 APK 无测试入口。
        val service = SyncService::class.java.getDeclaredField("activeService").apply { isAccessible = true }.get(null)
        if (withoutNotification) {
            val observer = SyncService::class.java.getDeclaredField("observer").apply { isAccessible = true }.get(service)
            ctx.contentResolver.unregisterContentObserver(observer as ContentObserver)
        }
        val policy = SyncService::class.java.getDeclaredField("connectionRetry\$delegate").apply { isAccessible = true }
        policy.set(service, lazyOf(TelegramConnectionRetry({})))
        val resolver = ctx.contentResolver
        for (i in names.indices) {
            val video = i == 2
            val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
            val collection = if (video) MediaStore.Video.Media.getContentUri(volume) else MediaStore.Images.Media.getContentUri(volume)
            val row = checkNotNull(resolver.insert(collection, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, names[i])
                put(MediaStore.MediaColumns.MIME_TYPE, listOf("image/png", "image/jpeg", "video/mp4")[i])
                put(MediaStore.MediaColumns.RELATIVE_PATH, if (i == 0) "Pictures/Screenshots/" else "DCIM/Camera/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
            rows.add(row)
            checkNotNull(resolver.openOutputStream(row)).use { it.write(bytes[i]) }
            published.add(SystemClock.elapsedRealtime())
            check(resolver.update(row, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
            indexed.add(SystemClock.elapsedRealtime())
            await("发现第 ${i + 1} 项") { SyncService.snapshot.total == i + 1 }
            discovered.add(SystemClock.elapsedRealtime())
            if (i == 0) await("第一项已送出并等待回执") { arrived.size == 1 }
        }
        check(arrived.size == 1)
        releaseFirst.countDown()
        await("三个原文件回执") { SyncService.snapshot.uploaded == 3 && arrived.size == 3 }
        SyncService.requestGalleryScan()
        SyncDbHelper(ctx).use { db ->
            await("三份持久记录") { db.getDoneRecords().values.count { it == "ok" } == 3 }
            check(db.getPendingDeliveryKeys().isEmpty())
            val results = db.getSyncLog(LogMediaScope.REALTIME).asReversed()
            check(results.map { it.fileName } == names)
            for (result in results) {
                val trace = checkNotNull(db.mediaTrace(result.mediaId, LogMediaScope.REALTIME))
                val stages = listOf(trace.discoveredMs, checkNotNull(trace.readableMs),
                    checkNotNull(trace.requestMs), checkNotNull(trace.receiptMs))
                check(stages == stages.sorted())
                if (result.fileName != names.last()) {
                    check(stages[2] - stages[0] >= 10_000L) { "实时照片提前上传: $stages" }
                }
            }
            check(TelegramRouteSettings(ctx).lastUploadRoute() == TelegramRoute.DIRECT)
        }
        check(arrived.toList() == names)
        if (locked) {
            check(!power.isInteractive && keyguard.isKeyguardLocked)
            output.putString("keyguard", "PASS: screen off and keyguard locked through synthetic media delivery")
            val notice = ctx.getSystemService(NotificationManager::class.java).activeNotifications.single { it.id == 1001 }.notification
            check(notice.visibility == Notification.VISIBILITY_PRIVATE)
            val publicNotice = checkNotNull(notice.publicVersion)
            val destination = RealtimeSyncSettings.activeConfig(ctx).channels.values
            val visible = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT)
                .joinToString(" ") { publicNotice.extras.getCharSequence(it)?.toString().orEmpty() }
            check(visible.trim() == "Syncing media in real time" && names.none { it in visible })
            check(destination.none { it in visible } && "OnlyForOfflineFixture" !in visible)
            // 解锁后在通知栏仍可暂停。
            notice.actions.orEmpty().first { it.actionIntent != null && "暂停" in it.title }.actionIntent.send()
            await("从通知栏暂停") { !SyncService.snapshot.running }
            output.putString("lockscreen_notice", "PASS: generic lock-screen status, no media details, Pause works")
        }
        output.putString("system_publish_ms", names.indices.map { indexed[it] - published[it] }.toString())
        output.putString("indexed_to_detected_ms", names.indices.map { discovered[it] - indexed[it] }.toString())
        output.putString("indexed_to_request_ms", names.indices.map { (started[it] - indexed[it]).coerceAtLeast(0) }.toString())
        output.putString("published_to_detected_ms", names.indices.map { discovered[it] - published[it] }.toString())
        output.putString("published_to_request_ms", names.indices.map { started[it] - published[it] }.toString())
        output.putString("ordered_original_bytes_and_receipts", "PASS")
    } finally {
        releaseFirst.countDown()
        if (locked) screenKey("KEYCODE_WAKEUP")
        ctx.stopService(intent)
        await("结束测试服务") { !SyncService.snapshot.running }
        rows.forEach { ctx.contentResolver.delete(it, null, null) }
    }
}

internal fun interceptOfflineTelegram(connectAttempt: () -> Unit = {},
    receipt: (URL, String) -> String? = { _, _ -> null },
    beforeDocumentHeader: ((String) -> Unit)? = null,
    receive: (URL, Long, ByteArrayOutputStream) -> Unit) {
    URL.setURLStreamHandlerFactory { protocol -> if (protocol != "https") null else object : URLStreamHandler() {
        override fun openConnection(url: URL): URLConnection = error("应显式指定直连")
        override fun openConnection(url: URL, proxy: Proxy): URLConnection {
            check(url.host == "api.telegram.org" && proxy == Proxy.NO_PROXY)
            return object : HttpsURLConnection(url) {
                val body = object : ByteArrayOutputStream() {
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (beforeDocumentHeader != null && size() == 0 && url.path.endsWith("/sendDocument")) {
                            beforeDocumentHeader(String(b, off, len, Charsets.ISO_8859_1))
                        }
                        super.write(b, off, len)
                    }
                }
                var begin = 0L
                override fun connect() { connectAttempt() }
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getCipherSuite() = "offline-test"
                override fun getLocalCertificates(): Array<Certificate>? = null
                override fun getServerCertificates(): Array<Certificate> = emptyArray()
                override fun getOutputStream(): ByteArrayOutputStream {
                    begin = SystemClock.elapsedRealtime()
                    return body
                }
                override fun getResponseCode(): Int {
                    receive(url, begin, body)
                    return 200
                }
                override fun getInputStream(): java.io.InputStream {
                    val wire = body.toString("ISO-8859-1")
                    val response = receipt(url, wire) ?: when (url.path.substringAfterLast('/')) {
                        "sendMessage" -> TelegramReceiptFixtures.text(123,
                            wire.substringAfter("chat_id=").substringBefore('&').toLong())
                        "sendDocument" -> TelegramReceiptFixtures.document(123,
                            wire.substringAfter("name=\"chat_id\"\r\n\r\n").substringBefore("\r\n").toLong())
                        else -> error("未预期的模拟请求")
                    }
                    return response.byteInputStream()
                }
            }
        }
    } }
}
