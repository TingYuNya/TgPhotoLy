package com.local.tgphotosync

import android.app.Instrumentation
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.security.cert.Certificate
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

/** 只勾选「拍摄」时，截屏和下载的新增图片不发送；运行中补勾「下载」后，本次实时会话中的下载图片随即发送。 */
internal fun checkRealtimeSources(test: Instrumentation, output: Bundle) {
    val ctx = test.targetContext
    check(Build.HARDWARE == "ranchu" && ctx.packageName == "com.local.tgphotosync.preview")
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(ForwardingRoutes.botToken(ctx).contains("OnlyForOfflineFixture"))
    val prefix = "tg-src-${UUID.randomUUID().toString().take(8)}-"
    val screenshot = prefix + "screen.png"
    val camera = prefix + "camera.jpg"
    val download = prefix + "download.jpg"
    val arrived = CopyOnWriteArrayList<String>()
    interceptOfflineTelegram { url, _, body ->
        if (url.path.endsWith("/sendDocument"))
            arrived.add(body.toString("ISO-8859-1").substringAfter("filename=\"").substringBefore('"'))
    }
    fun await(what: String, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 25_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < end) { "等待超时 $what / ${SyncService.snapshot.displayStatus} / $arrived" }
            Thread.sleep(40)
        }
    }
    fun jpeg(): ByteArray = ByteArrayOutputStream().use { stream ->
        val image = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        try { check(image.compress(Bitmap.CompressFormat.JPEG, 90, stream)) } finally { image.recycle() }
        stream.toByteArray()
    }
    val intent = Intent(ctx, SyncService::class.java).setAction(SyncService.ACTION_START_REALTIME)
    val rows = mutableListOf<Uri>()
    check(RealtimePhotoSources.save(ctx, setOf(PhotoOrigin.CAMERA)))
    try {
        ctx.startForegroundService(intent)
        await("实时监听") { SyncService.snapshot.scanComplete && SyncService.snapshot.running }
        val service = SyncService::class.java.getDeclaredField("activeService").apply { isAccessible = true }.get(null)
        SyncService::class.java.getDeclaredField("connectionRetry\$delegate").apply { isAccessible = true }
            .set(service, lazyOf(TelegramConnectionRetry({})))
        val resolver = ctx.contentResolver
        val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        // 浏览器等应用通过系统「下载」库保存到 Download/，该图片同样出现在相册图片中。
        val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        for ((name, folder) in listOf(screenshot to "Pictures/Screenshots/", camera to "DCIM/Camera/", download to "Download/")) {
            val collection = if (folder == "Download/") downloads else images
            val row = checkNotNull(resolver.insert(collection, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, if (name.endsWith(".png")) "image/png" else "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
            rows.add(row)
            checkNotNull(resolver.openOutputStream(row)).use { it.write(jpeg()) }
            check(resolver.update(row, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
        }
        await("发现三项并只发送拍摄") { SyncService.snapshot.total == 3 && SyncService.snapshot.uploaded == 1 }
        // 再等几轮调度，确认未勾选的来源确实不会发送。
        Thread.sleep(4_000)
        check(arrived.toList() == listOf(camera)) { "只勾选拍摄时发送了 $arrived" }
        output.putString("unchecked_sources_skipped", "PASS: screenshot and download not sent")

        check(RealtimePhotoSources.save(ctx, setOf(PhotoOrigin.CAMERA, PhotoOrigin.DOWNLOAD)))
        SyncService.requestGalleryScan()
        await("补勾下载后发送") { arrived.size == 2 }
        Thread.sleep(3_000)
        check(arrived.toList() == listOf(camera, download)) { "补勾下载后发送了 $arrived" }
        output.putString("recheck_sends_session_items", "PASS: download sent after re-checking, screenshot still skipped")
    } finally {
        ctx.stopService(intent)
        await("结束测试服务") { !SyncService.snapshot.running }
        rows.forEach { ctx.contentResolver.delete(it, null, null) }
        RealtimePhotoSources.save(ctx, PhotoOrigin.entries.toSet())
    }
}

/** 原文件经同一实时会话进入相同目标，传输层以 Telegram Message 结构返回离线回执。 */
internal fun checkRealtimeSourcesAll(test: Instrumentation, output: Bundle, revokeCamera: Boolean = false, locked: Boolean = false) {
    val ctx = test.targetContext
    check(Build.VERSION.SDK_INT >= 30 && Build.HARDWARE == "ranchu")
    check(ctx.packageName == "com.local.tgphotosync.preview")
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    val connectivity = ctx.getSystemService(ConnectivityManager::class.java)
    check(connectivity.activeNetwork == null)
    val offlineIssues = mutableListOf<String>()
    val regularPolicy = TelegramConnectionRetry({}, hasNetwork = { connectivity.activeNetwork != null })
    check(!regularPolicy.connect({}, offlineIssues::add) { error("断网时不应建立 HTTPS 连接") })
    check(offlineIssues == listOf(TelegramNetworkIssue.OFFLINE.detail))

    val token = "123456789:OnlyForOfflineFixtureABCDEFGHIJKLMNOP"
    val target = "-1000123456789"
    check(ForwardingRoutes.saveBotToken(ctx, token, history = false))
    check(RealtimeSyncSettings.setTarget(ctx, target, token))
    val previousSources = RealtimePhotoSources.load(ctx)
    val origins = listOf(PhotoOrigin.CAMERA, PhotoOrigin.SCREENSHOT, PhotoOrigin.DOWNLOAD)
    val folders = listOf("DCIM/Camera/", "Pictures/Screenshots/", "Download/")
    val mimeTypes = listOf("image/jpeg", "image/png", "image/jpeg")
    val prefix = "tg-sources-all-${UUID.randomUUID()}-"
    val names = origins.mapIndexed { i, origin -> prefix + origin.key + if (i == 1) ".png" else ".jpg" }
    val freshCamera = prefix + "camera-after-recheck.jpg"
    val bytes = origins.indices.map { i ->
        ByteArrayOutputStream().use { stream ->
            val image = Bitmap.createBitmap(16 + i, 16, Bitmap.Config.ARGB_8888)
            try {
                image.eraseColor(0xff225588.toInt() + i * 0x093300)
                val format = if (i == 1) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                check(image.compress(format, 90, stream))
                stream.toByteArray()
            } finally {
                image.recycle()
            }
        }
    }
    val arrived = CopyOnWriteArrayList<String>()
    val requestStarts = CopyOnWriteArrayList<Long>()
    val publishedElapsed = mutableListOf<Long>()
    val publishedWall = mutableListOf<Long>()
    val rows = mutableListOf<SyntheticPhotoRow>()
    val releaseFirst = CountDownLatch(1)
    val revoked = CountDownLatch(1)
    val revokeOnDocumentOutput = AtomicBoolean(false)
    val outputAtRevocation = AtomicReference<ByteArrayOutputStream>()
    val revokeWhileAwaitingReceipt = AtomicBoolean(false)
    val resolver = ctx.contentResolver
    val intent = Intent(ctx, SyncService::class.java).setAction(SyncService.ACTION_START_REALTIME)
    fun await(label: String, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 30_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < end) { "$label 超时 / ${SyncService.snapshot.displayStatus}" }
            Thread.sleep(40)
        }
    }
    interceptOfficialStyleReceipts(onOutput = { method, body ->
        if (method == "sendDocument" && revokeOnDocumentOutput.compareAndSet(true, false)) {
            check(RealtimePhotoSources.save(ctx, origins.drop(1).toSet()))
            outputAtRevocation.set(body)
        }
    }) { method, started, body ->
        if (method == "sendMessage") {
            if (revokeCamera && revoked.count > 0) {
                check(RealtimePhotoSources.save(ctx, origins.drop(1).toSet()))
                SyncService.requestRescan()
                revoked.countDown()
                // 模拟一个超过发送中授权复查间隔才返回的有效分割线回执。
                SystemClock.sleep(300)
            }
            """{"ok":true,"result":{"message_id":8300,"chat":{"id":$target,"type":"channel"},"date":1786041800,"text":"日期分割线"}}"""
        } else {
            check(method == "sendDocument")
            val wire = body.toString(Charsets.ISO_8859_1)
            val name = wire.substringAfter("filename=\"").substringBefore('"')
            val index = if (revokeCamera && name == freshCamera) 0 else names.indexOf(name)
            check(index >= 0) { "收到未登记的测试媒体 $name" }
            val boundary = wire.substringBefore("\r\n").removePrefix("--")
            check(wire.contains("name=\"chat_id\"\r\n\r\n$target\r\n"))
            val document = wire.substringAfter("filename=\"$name\"").substringAfter("\r\n\r\n")
                .removeSuffix("\r\n--$boundary--\r\n")
            check(document.toByteArray(Charsets.ISO_8859_1).contentEquals(bytes[index]))
            requestStarts.add(started)
            arrived.add(name)
            if (index == 0 && !revokeCamera) check(releaseFirst.await(40, TimeUnit.SECONDS))
            if (index == 0 && revokeWhileAwaitingReceipt.compareAndSet(true, false)) {
                check(RealtimePhotoSources.save(ctx, origins.drop(1).toSet()))
                throw SocketTimeoutException("Offline fixture lost the receipt")
            }
            JSONObject(TelegramReceiptFixtures.document(8301 + index, target.toLong())).apply {
                getJSONObject("result").getJSONObject("document")
                    .put("file_name", name).put("mime_type", mimeTypes[index]).put("file_size", bytes[index].size)
            }.toString()
        }
    }

    check(RealtimePhotoSources.save(ctx, origins.toSet()))
    val power = ctx.getSystemService(PowerManager::class.java)
    val guard = ctx.getSystemService(KeyguardManager::class.java)
    fun command(value: String) {
        ParcelFileDescriptor.AutoCloseInputStream(test.uiAutomation.executeShellCommand(value)).use { it.readBytes() }
    }
    // Keep the first failing check in the stack trace even if cleanup also fails.
    Closeable {
        releaseFirst.countDown()
        if (locked) {
            command("input keyevent KEYCODE_WAKEUP")
            command("wm dismiss-keyguard")
        }
        ctx.stopService(intent)
        await("结束测试服务") { !SyncService.snapshot.running }
        try {
            rows.forEach { it.remove(test) }
        } finally {
            RealtimePhotoSources.save(ctx, previousSources)
        }
    }.use {
        check(RealtimePhotoSources.load(ctx) == origins.toSet())
        ctx.startForegroundService(intent)
        await("实时相册监听启动") { SyncService.snapshot.running && SyncService.snapshot.scanComplete }
        val session = checkNotNull(SyncService.snapshot.realtimeStartedAtElapsedMs)
        check(SyncService.snapshot.total == 0)
        if (locked) {
            command("input keyevent KEYCODE_SLEEP")
            await("模拟器已锁屏") { !power.isInteractive && guard.isKeyguardLocked }
        }
        val service = SyncService::class.java.getDeclaredField("activeService").apply { isAccessible = true }.get(null)
        // 保持系统断网，只给进程内假连接放行。正式包的预检仍使用 ConnectivityManager。
        SyncService::class.java.getDeclaredField("connectionRetry\$delegate").apply { isAccessible = true }
            .set(service, lazyOf(TelegramConnectionRetry({})))
        val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        fun publish(i: Int, name: String) {
            val collection = if (origins[i] == PhotoOrigin.DOWNLOAD) downloads else images
            val row = checkNotNull(resolver.insert(collection, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeTypes[i])
                put(MediaStore.MediaColumns.RELATIVE_PATH, folders[i])
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
            rows.add(SyntheticPhotoRow(row, name, folders[i]))
            checkNotNull(resolver.openOutputStream(row)).use { it.write(bytes[i]) }
            publishedElapsed.add(SystemClock.elapsedRealtime())
            publishedWall.add(System.currentTimeMillis())
            check(resolver.update(row, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
        }
        for (i in origins.indices) {
            publish(i, names[i])
            if (revokeCamera) {
                if (i == 0) check(revoked.await(30, TimeUnit.SECONDS))
                else await("保留来源的文件已确认 $i") { SyncService.snapshot.uploaded == i }
                continue
            }
            await("媒体已登记并发现") { SyncService.snapshot.total == i + 1 }
            if (i == 0) await("第一份原文件正在等回执") { arrived.size == 1 }
        }
        if (revokeCamera) {
            check(arrived.toList() == names.drop(1))
            SyncDbHelper(ctx).use { db ->
                check(db.getPendingDeliveries(LogMediaScope.REALTIME).isEmpty()) { "已收到的分割线回执仍然待核对" }
            }
            // 原相机图早于已确认的截图和下载图。恢复勾选后先核验其终态，再用一张新图测试写入边界。
            check(RealtimePhotoSources.save(ctx, origins.toSet()))
            await("原相机图恢复勾选后按保存顺序跳过") {
                SyncDbHelper(ctx).use { db ->
                    db.getSyncLog(LogMediaScope.REALTIME, "skip").singleOrNull { it.fileName == names.first() }
                        ?.detail?.startsWith("[MEDIA-LATE]") == true
                }
            }
            revokeOnDocumentOutput.set(true)
            publish(0, freshCamera)
            await("打开待撤销文件的请求体") { outputAtRevocation.get() != null }
            await("撤销后清理未写完的检查点") {
                SyncDbHelper(ctx).use { it.getPendingDeliveries(LogMediaScope.REALTIME).isEmpty() }
            }
            check(checkNotNull(outputAtRevocation.get()).size() == 0) { "来源撤销后请求体仍写入了字节" }
            check(SyncService.snapshot.running && arrived.toList() == names.drop(1))
            // 已交出完整请求体时，撤销来源不能把缺失的回执当作从未发送。
            revokeWhileAwaitingReceipt.set(true)
            check(RealtimePhotoSources.save(ctx, origins.toSet()))
            await("保留已写完但回执未知的待核对记录") {
                SyncDbHelper(ctx).use { db ->
                    val pending = db.getPendingDeliveries(LogMediaScope.REALTIME).singleOrNull()
                    pending != null && pending.fileName == freshCamera && !pending.divider && pending.diagnostic != null
                }
            }
            check(SyncService.snapshot.running && arrived.toList() == names.drop(1) + freshCamera)
            output.putString("source_revocation", "PASS: no bytes after pre-body revocation; two selected originals received in order; fully written request retained for review")
            return
        }
        val indexed = GalleryScanner(ctx).scan(CancellationSignal(), {}).items.filter { it.name in names }
        check(indexed.map { it.name } == names && indexed.map { it.origin } == origins)
        check(arrived.toList() == listOf(names.first()))
        releaseFirst.countDown()
        await("三个文件均成功") { SyncService.snapshot.uploaded == 3 && arrived.size == 3 }
        check(SyncService.snapshot.realtimeStartedAtElapsedMs == session)
        check(SyncService.snapshot.realtimeUploadedImages == 3 && SyncService.snapshot.failed == 0)
        check(arrived.toList() == names && TelegramRouteSettings(ctx).lastUploadRoute() == TelegramRoute.DIRECT)
        if (locked) {
            check(!power.isInteractive && guard.isKeyguardLocked)
            val notice = ctx.getSystemService(NotificationManager::class.java).activeNotifications.single { it.id == 1001 }.notification
            check(notice.visibility == Notification.VISIBILITY_PRIVATE)
            val public = checkNotNull(notice.publicVersion).extras
            check(public.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "Syncing media in real time")
            check(public.getCharSequence(Notification.EXTRA_TEXT).isNullOrEmpty() &&
                public.getCharSequence(Notification.EXTRA_BIG_TEXT).isNullOrEmpty())
            output.putString("keyguard", "PASS: three synthetic originals delivered under keyguard, no media details in lock screen text")
        }
        val traces = SyncDbHelper(ctx).use { db ->
            val done = db.getSyncLog(LogMediaScope.REALTIME).asReversed()
            check(done.map { it.fileName } == names && done.all { it.status == "ok" })
            check(db.getDoneRecords().values.toList() == List(3) { "ok" } && db.getPendingDeliveries(LogMediaScope.REALTIME).isEmpty())
            done.map { checkNotNull(db.mediaTrace(it.mediaId, LogMediaScope.REALTIME)) }
        }
        val log = DeveloperUploadLog.read(ctx)
        val successes = log.entries.filter { it.scope == "realtime" && it.status == "success" && it.stage == "result" }
        val observations = log.entries.filter { it.scope == "realtime" && it.stage == "first_observations" }
        check(successes.size == 3 && observations.size == 3)
        check(successes.map { it.mediaRef }.toSet().size == 3)
        check(successes.map { it.mediaRef }.toSet() == observations.map { it.mediaRef }.toSet())
        val stages = listOf("discovered", "readable", "request_started", "official_receipt")
        check(observations.all { it.mediaKind == "photo" })
        val loggedOrigins = observations.associate { entry -> stages.map(entry.mediaFirstObservationsMs::getValue) to entry.origin }
        val indexedOrigins = traces.zip(origins).associate { (trace, origin) ->
            listOf(trace.discoveredMs, trace.readableMs, trace.requestMs, trace.receiptMs) to origin.key
        }
        check(loggedOrigins == indexedOrigins)
        traces.forEachIndexed { i, trace ->
            val moments = listOf(publishedWall[i], trace.discoveredMs, checkNotNull(trace.readableMs),
                checkNotNull(trace.requestMs), checkNotNull(trace.receiptMs))
            check(moments == moments.sorted())
            check(checkNotNull(trace.requestMs) - trace.discoveredMs >= 10_000L) {
                "第 ${i + 1} 张实时照片在发现后不足 10 秒便发起请求"
            }
        }
        check(names.none { it in log.text } && token !in log.text && target !in log.text)
        check(connectivity.activeNetwork == null)
        output.putString("realtime_sources_all", "PASS: camera, screenshot and download published and sent in one session; original bytes and three structured fixture receipts")
        output.putString("fixture_network_boundary", "PASS: normal preflight refused offline transport; only the test process admitted simulated HTTPS")
        output.putString("sqlite_and_developer_log", "PASS: three ordered successes, zero pending, three matching anonymized traces")
        output.putString("published_to_discovered_ms", names.indices.map { traces[it].discoveredMs - publishedWall[it] }.toString())
        output.putString("discovered_to_request_ms", traces.map { checkNotNull(it.requestMs) - it.discoveredMs }.toString())
        output.putString("published_to_request_ms", names.indices.map { requestStarts[it] - publishedElapsed[it] }.toString())
        output.putString("published_to_fixture_receipt_ms", names.indices.map { checkNotNull(traces[it].receiptMs) - publishedWall[it] }.toString())
    }
}

private fun interceptOfficialStyleReceipts(
    onOutput: (String, ByteArrayOutputStream) -> Unit,
    reply: (String, Long, ByteArray) -> String
) {
    URL.setURLStreamHandlerFactory { protocol ->
        if (protocol != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL): URLConnection = error("应显式指定直连")

            override fun openConnection(url: URL, proxy: Proxy): URLConnection {
                check(url.host == "api.telegram.org" && proxy == Proxy.NO_PROXY)
                return object : HttpsURLConnection(url) {
                    private val request = ByteArrayOutputStream()
                    private var started = 0L

                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getCipherSuite() = "offline-test"
                    override fun getLocalCertificates(): Array<Certificate>? = null
                    override fun getServerCertificates(): Array<Certificate> = emptyArray()
                    override fun getOutputStream(): ByteArrayOutputStream {
                        started = SystemClock.elapsedRealtime()
                        onOutput(url.path.substringAfterLast('/'), request)
                        return request
                    }
                    override fun getResponseCode() = HTTP_OK
                    override fun getInputStream() =
                        reply(url.path.substringAfterLast('/'), started, request.toByteArray()).byteInputStream()
                }
            }
        }
    }
}
