package com.local.tgphotosync

import android.app.Instrumentation
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.net.Proxy
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.security.cert.Certificate
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import androidx.media3.common.MediaItem as Media3Item

/** 超限视频压缩：规则、压缩期间不卡后续照片、压好后以「（补）（压缩版）」送达并清理临时文件。全程离线。 */
internal fun checkVideoCompress(test: Instrumentation, output: Bundle) {
    val ctx = test.targetContext
    check(Build.VERSION.SDK_INT >= 30 && Build.HARDWARE == "ranchu")
    check(ctx.packageName == "com.local.tgphotosync.preview")
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork == null)

    checkVideoCompressPolicy()
    output.putString("video_compress_policy", "PASS: 720p sizing, single-file bitrate, volumes and 60-minute limit, caption marks")

    val source = makeSyntheticVideo(ctx)
    val sourceSize = videoSize(ctx, source)
    check(sourceSize == Triple(1920, 1080, 0)) { "合成原片尺寸不符：$sourceSize" }

    val token = "123456789:OnlyForOfflineFixtureABCDEFGHIJKLMNOP"
    val target = "-1000123456790"
    check(ForwardingRoutes.saveBotToken(ctx, token, history = false))
    check(RealtimeSyncSettings.setTarget(ctx, target, token))
    val previousSources = RealtimePhotoSources.load(ctx)
    val previousIdle = VideoCompressWorkshop.idleOnly(ctx)
    val prefix = "tg-video-compress-${UUID.randomUUID()}-"
    val videoName = prefix + "camera.mp4"
    val photoName = prefix + "after.jpg"
    val compressedName = VideoCompressPolicy.outputName(videoName)
    val photo = ByteArrayOutputStream().use { stream ->
        val image = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        try {
            image.eraseColor(0xff3366aa.toInt())
            check(image.compress(Bitmap.CompressFormat.JPEG, 90, stream))
            stream.toByteArray()
        } finally {
            image.recycle()
        }
    }
    val arrived = CopyOnWriteArrayList<String>()
    val captions = ConcurrentHashMap<String, String>()
    val compressed = ConcurrentHashMap<String, ByteArray>()
    val rows = mutableListOf<SyntheticPhotoRow>()
    val gate = CountDownLatch(1)
    val resolver = ctx.contentResolver
    val intent = Intent(ctx, SyncService::class.java).setAction(SyncService.ACTION_START_REALTIME)
    fun await(label: String, timeoutMs: Long = 60_000, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < end) {
                "$label 超时 / ${SyncService.snapshot.displayStatus} / ${SyncService.snapshot.queueHeadReason} / $arrived"
            }
            Thread.sleep(50)
        }
    }

    interceptVideoCompressReceipts { method, body ->
        if (method == "sendMessage") {
            """{"ok":true,"result":{"message_id":8400,"chat":{"id":$target,"type":"channel"},"date":1786041800,"text":"日期分割线"}}"""
        } else {
            check(method == "sendDocument") { "收到未预期的请求 $method" }
            val wire = body.toString(Charsets.ISO_8859_1)
            val boundary = wire.substringBefore("\r\n").removePrefix("--")
            check(wire.contains("name=\"chat_id\"\r\n\r\n$target\r\n"))
            val name = wire.substringAfter("filename=\"").substringBefore('"')
            val caption = String(wire.substringAfter("name=\"caption\"\r\n\r\n").substringBefore("\r\n--$boundary")
                .toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
            val document = wire.substringAfter("filename=\"$name\"").substringAfter("\r\n\r\n")
                .removeSuffix("\r\n--$boundary--\r\n").toByteArray(Charsets.ISO_8859_1)
            val mime = when (name) {
                photoName -> {
                    check(document.contentEquals(photo)) { "照片字节与原件不同" }
                    "image/jpeg"
                }
                compressedName -> {
                    check(!document.contentEquals(source)) { "超限视频仍以原件发送" }
                    compressed[name] = document
                    "video/mp4"
                }
                else -> error("收到未登记的测试媒体 $name")
            }
            captions[name] = caption
            arrived.add(name)
            JSONObject(TelegramReceiptFixtures.document(8401 + arrived.size, target.toLong())).apply {
                getJSONObject("result").getJSONObject("document")
                    .put("file_name", name).put("mime_type", mime).put("file_size", document.size)
            }.toString()
        }
    }

    check(RealtimePhotoSources.save(ctx, setOf(PhotoOrigin.CAMERA)))
    check(VideoCompressWorkshop.setIdleOnly(ctx, false))
    // 测试中把数 KB 的合成原片当作超限视频；正式运行的门槛是 Telegram 机器人上限。
    VideoCompressPolicy.oversizeThreshold = 1024L
    check(source.size > VideoCompressPolicy.oversizeThreshold)
    VideoCompressWorkshop.testGate = gate
    Closeable {
        gate.countDown()
        VideoCompressWorkshop.testGate = null
        VideoCompressPolicy.oversizeThreshold = MAX_MEDIA_BYTES
        ctx.stopService(intent)
        await("结束测试服务") { !SyncService.snapshot.running }
        try {
            rows.forEach { it.remove(test) }
        } finally {
            RealtimePhotoSources.save(ctx, previousSources)
            VideoCompressWorkshop.setIdleOnly(ctx, previousIdle)
        }
    }.use {
        ctx.startForegroundService(intent)
        await("实时相册监听启动") { SyncService.snapshot.running && SyncService.snapshot.scanComplete }
        val service = SyncService::class.java.getDeclaredField("activeService").apply { isAccessible = true }.get(null)
        // 保持系统断网，只给进程内假连接放行。
        SyncService::class.java.getDeclaredField("connectionRetry\$delegate").apply { isAccessible = true }
            .set(service, lazyOf(TelegramConnectionRetry({})))

        fun publish(collection: Uri, name: String, mime: String, bytes: ByteArray) {
            val row = checkNotNull(resolver.insert(collection, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
            rows.add(SyntheticPhotoRow(row, name, "DCIM/Camera/"))
            checkNotNull(resolver.openOutputStream(row)).use { it.write(bytes) }
            check(resolver.update(row, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
        }
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        publish(MediaStore.Video.Media.getContentUri(volume), videoName, "video/mp4", source)
        await("超限视频进入压缩车间") { SyncService.snapshot.total == 1 && SyncService.snapshot.queueHeadReason?.contains("压缩") == true }
        check(arrived.isEmpty())
        // 视频更早，照片更晚。压缩闸门未放行时，照片必须照常送达。
        Thread.sleep(1_100)
        publish(MediaStore.Images.Media.getContentUri(volume), photoName, "image/jpeg", photo)
        await("压缩期间后续照片照常送达", 90_000) { arrived.toList() == listOf(photoName) && SyncService.snapshot.uploaded == 1 }
        check(!captions.getValue(photoName).contains("压缩版"))
        output.putString("video_compress_not_blocking", "PASS: a later photo was delivered while the earlier oversized video waited in the compression workshop")

        gate.countDown()
        await("压缩版视频送达", 120_000) { arrived.size == 2 && SyncService.snapshot.uploaded == 2 }
        check(arrived.toList() == listOf(photoName, compressedName)) { "送达顺序不符：$arrived" }
        val caption = captions.getValue(compressedName)
        check(caption.contains("（补）（压缩版）")) { "压缩版配文缺少标记：$caption" }
        check(SyncService.snapshot.failed == 0)
        val delivered = File(ctx.cacheDir, "video-compress-received.mp4").apply { writeBytes(compressed.getValue(compressedName)) }
        try {
            val size = videoSize(ctx, delivered.readBytes())
            check(size.first == 1280 && size.second == 720) { "压缩版尺寸不是 720p：$size" }
        } finally {
            delivered.delete()
        }
        SyncDbHelper(ctx).use { store ->
            val db = store.readableDatabase
            check(db.rawQuery("""SELECT q.compress_deferred,q.attempts,q.skipped FROM live_send_queue q
                JOIN media_trace t ON t.media_id=q.media_id AND t.log_scope='realtime' WHERE t.name=?""", arrayOf(videoName)).use {
                it.moveToFirst() && it.getInt(0) == 1 && it.getInt(1) == 1 && it.getInt(2) == 0
            }) { "超限视频的让路标记或发送次数不符" }
            check(db.rawQuery("SELECT COUNT(*) FROM pending_delivery", null).use { it.moveToFirst() && it.getInt(0) == 0 })
        }
        await("压缩文件已清理") {
            File(ctx.cacheDir, "video-compress").listFiles().orEmpty().none { it.name.endsWith(".mp4") } &&
                File(ctx.filesDir, "video-compress").listFiles().orEmpty().none { it.name.endsWith(".mp4") }
        }
        output.putString("video_compress_delivered", "PASS: compressed 1280x720 copy delivered after the photo, caption marked resend and compressed, no pending checkpoint, temporary file removed")
    }
}

private fun checkVideoCompressPolicy() {
    val cap = VideoCompressPolicy.VIDEO_BITRATE_CAP
    check(VideoCompressPolicy.plan(60_000) == VideoCompressPolicy.SingleFile(cap))
    val middle = VideoCompressPolicy.plan(200_000)
    check(middle is VideoCompressPolicy.SingleFile && middle.videoBitrate in VideoCompressPolicy.VIDEO_BITRATE_FLOOR until cap)
    check(VideoCompressPolicy.plan(10 * 60_000L) == VideoCompressPolicy.NeedsVolumes)
    check(VideoCompressPolicy.plan(61 * 60_000L) == VideoCompressPolicy.TooLong)
    check(VideoCompressPolicy.plan(0) == VideoCompressPolicy.TooLong)
    check(VideoCompressPolicy.outputSize(1920, 1080, 0) == 1280 to 720)
    check(VideoCompressPolicy.outputSize(1920, 1080, 90) == 720 to 1280)
    check(VideoCompressPolicy.outputSize(3840, 2160, 270) == 720 to 1280)
    check(VideoCompressPolicy.outputSize(640, 480, 0) == null)
    check(VideoCompressPolicy.outputName("VID_1.mov") == "VID_1.720p.mp4")
    val time = LocalDateTime.of(2026, 12, 15, 9, 30)
    check(formatMediaCaption(time, resend = true, compressed = true) == "2026-12-15 09:30:00（补）（压缩版）")
    check(formatMediaCaption(time) == "2026-12-15 09:30:00")
}

/** 用同一压缩库把一张 1920×1080 的合成图生成 2 秒视频，作为离线测试的原片。 */
@Suppress("DEPRECATION")
@OptIn(UnstableApi::class)
private fun makeSyntheticVideo(context: Context): ByteArray {
    val image = File(context.cacheDir, "video-compress-source.png")
    val video = File(context.cacheDir, "video-compress-source.mp4")
    val bitmap = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888)
    try {
        Canvas(bitmap).apply {
            drawColor(Color.rgb(20, 70, 120))
            val paint = Paint().apply { color = Color.rgb(240, 200, 40) }
            for (i in 0 until 12) drawCircle(160f * i + 80f, 540f + (i % 3) * 120f, 70f, paint)
        }
        image.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    } finally {
        bitmap.recycle()
    }
    val thread = HandlerThread("video-compress-fixture").apply { start() }
    val done = CountDownLatch(1)
    var failure: ExportException? = null
    try {
        val item = EditedMediaItem.Builder(Media3Item.Builder().setUri(Uri.fromFile(image))
            .setMimeType(MimeTypes.IMAGE_PNG).setImageDurationMs(2_000).build())
            // 1.4.1 的图片素材要求在编辑项上同时给出时长和帧率。
            .setDurationUs(2_000_000).setFrameRate(30).build()
        Handler(thread.looper).post {
            Transformer.Builder(context).setLooper(thread.looper).setVideoMimeType(MimeTypes.VIDEO_H264)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) = done.countDown()
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        failure = exportException
                        done.countDown()
                    }
                }).build().start(item, video.absolutePath)
        }
        check(done.await(90, TimeUnit.SECONDS)) { "生成合成原片超时" }
        failure?.let { throw IllegalStateException("生成合成原片失败", it) }
        return video.readBytes()
    } finally {
        thread.quitSafely()
        image.delete()
        video.delete()
    }
}

private fun videoSize(context: Context, bytes: ByteArray): Triple<Int, Int, Int> {
    val file = File(context.cacheDir, "video-compress-probe-${UUID.randomUUID()}.mp4").apply { writeBytes(bytes) }
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(file.absolutePath)
        fun number(key: Int) = retriever.extractMetadata(key)?.toIntOrNull() ?: -1
        val duration = number(MediaMetadataRetriever.METADATA_KEY_DURATION)
        check(duration in 1_500..2_600) { "视频时长不符：$duration" }
        return Triple(number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH),
            number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT),
            number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION))
    } finally {
        retriever.release()
        file.delete()
    }
}

private fun interceptVideoCompressReceipts(reply: (String, ByteArrayOutputStream) -> String) {
    URL.setURLStreamHandlerFactory { protocol ->
        if (protocol != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL): URLConnection = error("应显式指定直连")

            override fun openConnection(url: URL, proxy: Proxy): URLConnection {
                check(url.host == "api.telegram.org" && proxy == Proxy.NO_PROXY)
                return object : HttpsURLConnection(url) {
                    private val request = ByteArrayOutputStream()

                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getCipherSuite() = "offline-test"
                    override fun getLocalCertificates(): Array<Certificate>? = null
                    override fun getServerCertificates(): Array<Certificate> = emptyArray()
                    override fun getOutputStream(): ByteArrayOutputStream = request
                    override fun getResponseCode() = HTTP_OK
                    override fun getInputStream() =
                        reply(url.path.substringAfterLast('/'), request).byteInputStream()
                }
            }
        }
    }
}
