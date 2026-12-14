package com.local.tgphotosync

import android.app.Instrumentation
import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.provider.MediaStore
import android.provider.Settings
import android.system.Os
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.Proxy
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.security.cert.Certificate
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

internal fun checkMotionPhotos(context: Context, assets: AssetManager, output: Bundle) {
    val cache = File(context.cacheDir, "motion-photo-qa-${UUID.randomUUID()}")
    check(cache.mkdir())
    try {
        val jpeg = motionCoverJpeg()
        val mp4 = assets.open("motion-photo-avc-fixture.mp4").use { it.readBytes() }
        val plain = File(cache, "ordinary.jpg").apply { writeBytes(jpeg) }
        val motionJpeg = makeMotionJpeg(jpeg, mp4.size.toLong())
        val motion = File(cache, "motion.jpg").apply {
            outputStream().use {
                it.write(motionJpeg)
                it.write(mp4)
            }
        }
        val malformed = File(cache, "invalid-motion.jpg").apply {
            // A complete file-type box with no playable tracks is unsupported, with no evidence of missing bytes.
            val unsupported = mp4.copyOf(java.nio.ByteBuffer.wrap(mp4).int)
            outputStream().use {
                it.write(makeMotionJpeg(jpeg, unsupported.size.toLong()))
                it.write(unsupported)
            }
        }
        val incomplete = File(cache, "still-writing-motion.jpg").apply {
            writeBytes(motionJpeg + mp4.copyOf(24))
        }
        val oversized = File(cache, "large-motion.jpg").apply {
            val freeBoxLength = 10_000_000
            DataOutputStream(outputStream()).use {
                it.write(makeMotionJpeg(jpeg, mp4.size.toLong() + freeBoxLength))
                it.write(mp4)
                it.writeInt(freeBoxLength)
                it.writeBytes("free")
                val block = ByteArray(64 * 1024) { 0x65 }
                var remaining = freeBoxLength - 8
                while (remaining > 0) {
                    val count = minOf(block.size, remaining)
                    it.write(block, 0, count)
                    remaining -= count
                }
            }
        }
        var receive: (MotionRequest) -> MotionReply = { error("未安排此 Telegram 请求") }
        interceptMotionTelegram { receive(it) }
        val sender = TelegramSender(context, "1:OfflineMotionPhotoFixture", {}, {})
        var targetNumber = 100L

        for (size in listOf(16L * 1024 * 1024, 26L * 1024 * 1024)) {
            val placeholder = File(cache, "camera-placeholder-$size.jpg").apply {
                writeBytes(if (size == 16L * 1024 * 1024) jpeg + vendorCameraMetadata else jpeg)
            }
            RandomAccessFile(placeholder, "rw").use { it.setLength(size) }
            for (origin in listOf(PhotoOrigin.CAMERA, PhotoOrigin.OTHER)) {
                val failure = runCatching {
                    stageMotionFixture(cache, placeholder, origin) { _, _ -> error("占位文件进入了发送回调") }
                }.exceptionOrNull()
                check(failure is MediaFailure && failure.code == "MEDIA-CHANGED") { "占位文件 $size 字节未暂缓：$failure" }
            }
        }
        output.putString("camera_placeholder_sizes", "PASS: matching published and staged sizes of 16 MiB and 26 MiB both produce MEDIA-CHANGED")
        val incompleteFailure = runCatching {
            stageMotionFixture(cache, incomplete) { _, _ -> error("视频仍在写入的动态照片进入了发送回调") }
        }.exceptionOrNull()
        check(incompleteFailure is MediaFailure && incompleteFailure.code == "MEDIA-CHANGED")
        val partial = File(cache, "partial.jpg")
        for (origin in listOf(PhotoOrigin.OTHER, PhotoOrigin.CAMERA)) {
            for (bytes in listOf(jpeg.copyOf(jpeg.size - 2), motionJpeg + mp4.copyOf(4),
                    makeMotionJpeg(jpeg, 24) + mp4.copyOf(24), jpeg + mp4.copyOf(mp4.size - 9))) {
                partial.writeBytes(bytes)
                val error = runCatching { stageMotionFixture(cache, partial, origin) { _, _ -> error("已发送截断文件") } }.exceptionOrNull()
                check(error is MediaFailure && error.code == "MEDIA-CHANGED")
            }
        }
        // Unrelated formats and a complete gain map remain byte-exact even for unknown provenance.
        for (bytes in listOf(jpeg + jpeg, jpeg + mp4 + vendorCameraMetadata, motionJpeg + "vendor".toByteArray(),
                "II*\u0000synthetic-DNG".toByteArray() + ByteArray(2 * 1024 * 1024), jpeg)) {
            partial.writeBytes(bytes)
            stageMotionFixture(cache, partial, PhotoOrigin.OTHER) { staged, parts ->
                check(parts == null && staged.readBytes().contentEquals(bytes))
            }
        }
        output.putString("partial_motion_clip", "PASS: a declared video with some of its bytes still missing produces MEDIA-CHANGED")

        fun verifyUpload(file: File, native: Boolean, expectedMethods: List<String>, liveReply: MotionReply? = null,
                         refusePlain: Boolean = false) {
            val target = (-1_000_000_000_000L - targetNumber++).toString()
            val caption = "2026-12-07 08:30:00 <u>相册 &amp; &lt;原图&gt;</u>"
            val methods = mutableListOf<String>()
            val steps = mutableListOf<String>()
            receive = { request ->
                check(steps.takeLast(2) == listOf("arm", "start"))
                steps.add("request")
                methods.add(request.method)
                val parts = request.multipart()
                val plain = liveReply == invalidCaption && methods.size > 1
                check(parts.keys.containsAll(listOf("chat_id", "disable_notification", "caption")))
                check(parts.getValue("chat_id").text() == target)
                check(parts.getValue("disable_notification").text() == "true")
                check(parts["parse_mode"]?.text() == (if (plain) null else "HTML"))
                check(parts.getValue("caption").text() == (if (plain) "2026-12-07 08:30:00 相册 & <原图>" else caption))
                val normal = when (request.method) {
                    "sendLivePhoto" -> {
                        check(parts.size == if (plain) 5 else 6)
                        parts.getValue("photo").verify("photo.jpg", "image/jpeg", motionJpeg)
                        parts.getValue("live_photo").verify("live_photo.mp4", "video/mp4", mp4)
                        liveReply?.takeUnless { it == invalidCaption } ?: MotionReply(200, TelegramReceiptFixtures.livePhoto(123, target.toLong()))
                    }
                    "sendDocument" -> {
                        check(parts.size == (if (plain) 5 else 6) && parts.getValue("disable_content_type_detection").text() == "true")
                        parts.getValue("document").verify(file.name, "application/octet-stream", file.readBytes())
                        MotionReply(200, TelegramReceiptFixtures.document(123, target.toLong(), file.length()))
                    }
                    else -> error("未预期的发送方法 ${request.method}")
                }
                if (liveReply == invalidCaption && (!plain || refusePlain)) invalidCaption else normal
            }
            var classified = false
            val failure = runCatching {
                stageMotionFixture(cache, file) { staged, parts ->
                    if (file == motion) {
                        checkNotNull(parts) { "完整的动态照片未识别到视频" }
                        check(parts.photoLength == motionJpeg.size.toLong() && parts.videoOffset == motionJpeg.size.toLong())
                        check(parts.videoLength == mp4.size.toLong() && parts.photoMime == "image/jpeg")
                    } else {
                        check(parts == null) { "${file.name} 不应走原生动态照片发送" }
                    }
                    classified = true
                    sendStagedPhotoOrDocument(sender, target, file.name, caption, staged, parts, native,
                        { steps.add("arm") }, { steps.add("clear") }, { steps.add("start") }) { stage, issue ->
                        check(liveReply in listOf(rejectedMotion, photoPermissionDenied, forbiddenPhotoType, invalidCaption) && stage == UploadLogStage.RESPONSE &&
                            issue.code == "TG-${liveReply?.code}")
                        steps.add("rejected")
                    }
                }
            }.exceptionOrNull()
            check(classified && methods == expectedMethods) { "${file.name} 应使用 $expectedMethods，实际 $methods：$failure" }
            val unit = listOf("arm", "start", "request")
            when (liveReply) {
                missingMotionReceipt -> check(failure is DeliveryUnconfirmed && steps == unit)
                rejectedMotion, photoPermissionDenied, forbiddenPhotoType ->
                    check(failure == null && steps == unit + "clear" + "rejected" + unit)
                forbiddenMotion -> check(failure is MediaFailure && failure.scope == FailureScope.CHANNEL && steps == unit + "clear")
                invalidCaption -> if (refusePlain)
                    check(failure is MediaFailure && steps == unit + "clear" + "rejected" + unit + "clear")
                else check(failure == null && steps == unit + "clear" + "rejected" + unit)
                missingMethod -> check(failure is MediaFailure && failure.scope == FailureScope.ITEM && steps == unit + "clear")
                else -> check(failure == null && steps == unit) { "${file.name} 发送失败：$failure" }
            }
        }

        verifyUpload(plain, true, listOf("sendDocument"))
        verifyUpload(motion, true, listOf("sendLivePhoto"))
        verifyUpload(motion, false, listOf("sendDocument"))
        verifyUpload(malformed, true, listOf("sendDocument"))
        verifyUpload(oversized, true, listOf("sendDocument"))
        output.putString("camera_photo_routes", "PASS: JPEG document, byte-exact JPEG/AVC live photo, and unchanged documents when native is disabled, video is invalid, or video is oversized")

        verifyUpload(motion, true, listOf("sendLivePhoto"), missingMotionReceipt)
        verifyUpload(motion, true, listOf("sendLivePhoto", "sendDocument"), rejectedMotion)
        verifyUpload(motion, true, listOf("sendLivePhoto", "sendDocument"), photoPermissionDenied)
        verifyUpload(motion, true, listOf("sendLivePhoto", "sendDocument"), forbiddenPhotoType)
        verifyUpload(motion, true, listOf("sendLivePhoto", "sendLivePhoto"), invalidCaption)
        verifyUpload(plain, true, listOf("sendDocument", "sendDocument"), invalidCaption)
        verifyUpload(plain, true, listOf("sendDocument", "sendDocument"), invalidCaption, refusePlain = true)
        verifyUpload(motion, true, listOf("sendLivePhoto"), missingMethod)
        verifyUpload(motion, true, listOf("sendLivePhoto"), forbiddenMotion)
        output.putString("live_photo_receipts", "PASS: only a confirmed formatting refusal retries plain caption once with the same bytes and method; ambiguous receipts never resend")
        checkPhotoResend(context)
        output.putString("single_photo_resend", "PASS: correct scope and sent timestamp required; one photo queued once; other successes retained; unresolved delivery cannot be queued")
    } finally {
        cache.deleteRecursively()
    }
}

internal fun checkRealtimeMotionPhoto(test: Instrumentation, output: Bundle) {
    val context = test.targetContext
    val resolver = context.contentResolver
    check(Build.VERSION.SDK_INT >= 30 && Build.HARDWARE == "ranchu")
    check(Settings.Global.getInt(resolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(context.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
    val previousToken = ForwardingRoutes.botToken(context)
    check(previousToken.isEmpty() || previousToken.contains("OnlyForOfflineFixture"))
    val previousSources = RealtimePhotoSources.load(context)
    val previousRealtime = RealtimeSyncSettings.load(context)
    val previousNative = MotionPhotoDelivery.nativeEnabled(context)
    val jpeg = motionCoverJpeg()
    val mp4 = test.context.assets.open("motion-photo-avc-fixture.mp4").use { it.readBytes() }
    val cover = makeMotionJpeg(jpeg, mp4.size.toLong())
    val runId = UUID.randomUUID()
    val prefix = "tg-motion-qa-$runId"
    val token = previousToken.ifEmpty { "123456789:OnlyForOfflineFixture${runId.toString().replace("-", "")}" }
    val target = (-1_000_000_000_000L - (runId.leastSignificantBits and 0xffffffffL)).toString()
    val motionName = "$prefix-1.jpg"
    val plainName = "$prefix-2.jpg"
    val requests = CopyOnWriteArrayList<String>()
    val completed = AtomicBoolean(false)
    interceptMotionTelegram { request ->
        check(completed.get()) { "相机占位期间出现 ${request.method} 请求" }
        requests.add(request.method)
        when (request.method) {
            "sendMessage" -> MotionReply(200, TelegramReceiptFixtures.text(123, target.toLong()))
            "sendLivePhoto" -> {
                val parts = request.multipart()
                parts.getValue("photo").verify("photo.jpg", "image/jpeg", cover)
                parts.getValue("live_photo").verify("live_photo.mp4", "video/mp4", mp4)
                MotionReply(200, TelegramReceiptFixtures.livePhoto(124, target.toLong()))
            }
            "sendDocument" -> {
                request.multipart().getValue("document").verify(plainName, "application/octet-stream", jpeg)
                MotionReply(200, TelegramReceiptFixtures.document(125, target.toLong()))
            }
            else -> error("未预期的发送方法 ${request.method}")
        }
    }
    fun await(label: String, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 30_000L
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < end) { "$label 超时 / ${SyncService.snapshot.displayStatus} / $requests" }
            Thread.sleep(40)
        }
    }
    val rows = linkedMapOf<Uri, String>()
    val itemIds = mutableListOf<String>()
    val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val cameraPath = "DCIM/Camera/"
    fun insert(name: String) = checkNotNull(resolver.insert(images, ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        put(MediaStore.MediaColumns.RELATIVE_PATH, cameraPath)
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    })).also { rows[it] = name }
    fun pending(row: Uri, pending: Boolean) {
        check(resolver.update(row, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, if (pending) 1 else 0)
        }, null, null) == 1)
    }
    fun indexed(row: Uri, size: Long): MediaItem {
        var item: MediaItem? = null
        await("媒体索引大小更新到 $size") {
            item = GalleryScanner(context).scan(CancellationSignal(), {}).items.singleOrNull { it.uri == row }
            item?.size == size
        }
        return checkNotNull(item).also { check(it.origin == PhotoOrigin.CAMERA) }
    }

    val intent = Intent(context, SyncService::class.java).setAction(SyncService.ACTION_START_REALTIME)
    var bodyFailure: Throwable? = null
    try {
        if (previousToken.isEmpty()) check(ForwardingRoutes.saveBotToken(context, token, history = false))
        check(RealtimeSyncSettings.setTarget(context, target, token))
        check(RealtimeSyncSettings.setEnabled(context, true))
        check(RealtimePhotoSources.save(context, setOf(PhotoOrigin.CAMERA)))
        MotionPhotoDelivery.setNative(context, true)
        context.startForegroundService(intent)
        await("启动实时同步") { SyncService.snapshot.running && SyncService.snapshot.scanComplete }
        val serviceClass = SyncService::class.java
        val service = serviceClass.getDeclaredField("activeService").apply { isAccessible = true }.get(null)
        serviceClass.getDeclaredField("connectionRetry\$delegate").apply { isAccessible = true }
            .set(service, lazyOf(TelegramConnectionRetry({})))
        check(SyncService.snapshot.total == 0)

        val row = insert(motionName)
        val placeholderSize = 16 * 1024 * 1024
        checkNotNull(resolver.openFileDescriptor(row, "rw")).use { handle ->
            val cameraBytes = jpeg + vendorCameraMetadata
            check(Os.write(handle.fileDescriptor, cameraBytes, 0, cameraBytes.size) == cameraBytes.size)
            Os.ftruncate(handle.fileDescriptor, placeholderSize.toLong())
        }
        pending(row, false)
        val initial = indexed(row, placeholderSize.toLong())
        itemIds.add(initial.id)
        fun readRetries() = SyncDbHelper(context).use { db ->
            db.readableDatabase.rawQuery("""
                SELECT COUNT(*) FROM developer_upload_events WHERE media_id = ? AND scope = 'realtime'
                AND stage = 'read_retry' AND error_code = 'MEDIA-CHANGED'
            """.trimIndent(), arrayOf(initial.id)).use { it.moveToFirst(); it.getInt(0) }
        }
        await("同尺寸索引的相机占位等待重试") { readRetries() >= 1 }
        for (partial in listOf(jpeg.copyOf(jpeg.size - 2), cover + mp4.copyOf(4))) {
            val attempts = readRetries()
            pending(row, true)
            checkNotNull(resolver.openOutputStream(row, "rwt")).use { it.write(partial) }
            pending(row, false)
            check(indexed(row, partial.size.toLong()).id == initial.id)
            await("同一相册编号截断文件等待重试") { readRetries() > attempts }
        }
        check(requests.isEmpty() && SyncService.snapshot.uploaded == 0)

        pending(row, true)
        checkNotNull(resolver.openOutputStream(row, "rwt")).use {
            it.write(cover)
            it.write(mp4)
        }
        completed.set(true)
        pending(row, false)
        val final = indexed(row, cover.size.toLong() + mp4.size)
        check(final.id == initial.id)
        await("成片收到原生动态照片回执") { SyncService.snapshot.uploaded == 1 && "sendLivePhoto" in requests }

        val ordinary = insert(plainName)
        checkNotNull(resolver.openOutputStream(ordinary, "rwt")).use { it.write(jpeg) }
        pending(ordinary, false)
        itemIds.add(indexed(ordinary, jpeg.size.toLong()).id)
        await("普通照片也收到回执") { SyncService.snapshot.uploaded == 2 && "sendDocument" in requests }
        SyncService.requestGalleryScan()
        Thread.sleep(3_200L)
        check(requests.filter { it != "sendMessage" } == listOf("sendLivePhoto", "sendDocument"))
        check(SyncService.snapshot.total == 2 && SyncService.snapshot.realtimeUploadedImages == 2 &&
            SyncService.snapshot.realtimeUploadedVideos == 0 && SyncService.snapshot.failed == 0)
        SyncDbHelper(context).use { db ->
            val records = db.getSyncLog(LogMediaScope.REALTIME, "ok").filter { it.mediaId in itemIds }
            check(records.asReversed().map { it.fileName } == listOf(motionName, plainName))
            check(db.getPendingDeliveries(LogMediaScope.REALTIME).none { it.mediaId in itemIds })
        }
        output.putString("realtime_motion_photo", "PASS: reserved file, truncated still and short movie sent no requests; same MediaStore ID sent once as live photo; ordinary original followed; photo count 2, videos 0")
    } catch (failure: Throwable) {
        bodyFailure = failure
        throw failure
    } finally {
        var cleanupFailure = bodyFailure
        fun cleanup(action: () -> Unit) {
            try { action() } catch (failure: Throwable) {
                val prior = cleanupFailure
                if (prior == null) cleanupFailure = failure else prior.addSuppressed(failure)
            }
        }
        cleanup {
            SyncService.pause(context)
            check(SyncService.awaitStoppedForRules(30_000L)) { "无法结束测试同步服务" }
        }
        rows.forEach { (row, name) -> cleanup { deleteMotionFixture(test, images, row, name, cameraPath) } }
        cleanup {
            if (itemIds.isNotEmpty()) SyncDbHelper(context).use { db ->
                for (id in itemIds) {
                    for (table in listOf("pending_delivery", "media_records", "sync_log", "media_trace", "developer_upload_events")) {
                        db.writableDatabase.delete(table, "media_id = ?", arrayOf(id))
                    }
                }
            }
        }
        cleanup { check(RealtimePhotoSources.save(context, previousSources)) }
        cleanup { check(RealtimeSyncSettings.setEnabled(context, previousRealtime.enabled)) }
        cleanup {
            if (previousRealtime.useHistory) check(RealtimeSyncSettings.useHistory(context))
            else check(RealtimeSyncSettings.setTarget(context, previousRealtime.target, previousToken, previousRealtime.displayAddress))
        }
        cleanup { if (previousToken.isEmpty()) check(ForwardingRoutes.saveBotToken(context, "", history = false)) }
        cleanup { MotionPhotoDelivery.setNative(context, previousNative) }
        if (bodyFailure == null) cleanupFailure?.let { throw it }
    }
}

private fun deleteMotionFixture(test: Instrumentation, collection: Uri, row: Uri, name: String, path: String) {
    val resolver = test.targetContext.contentResolver
    val columns = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH)
    val options = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE) }
    fun exists(): Boolean = checkNotNull(resolver.query(row, columns, options, null)).use {
        if (!it.moveToFirst()) return@use false
        check(it.getString(0) == name && it.getString(1) == path) { "合成相册条目的名称或目录已变化" }
        true
    }
    if (!exists()) return
    try {
        resolver.delete(row, null, null)
    } catch (failure: RecoverableSecurityException) {
        // Android may drop ownership when it reindexes this fixture. Only the isolated emulator test uses shell.
        check(Build.HARDWARE == "ranchu" && name.matches(Regex("tg-motion-qa-[0-9a-f-]{36}-[12]\\.jpg")))
        check(row == ContentUris.withAppendedId(collection, ContentUris.parseId(row)) && path == "DCIM/Camera/")
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            test.uiAutomation.executeShellCommand(command)
        ).bufferedReader().use { it.readText().trim() }
        val user = shell("am get-current-user").toInt()
        check(UserHandle.getUserHandleForUid(user * 100_000) == Process.myUserHandle())
        val where = "(_display_name='$name')AND(relative_path='$path')"
        val result = shell("content delete --user $user --uri $row --where $where")
        if (exists()) throw IllegalStateException("无法清理合成相册条目 $name：$result", failure)
    }
    check(!exists()) { "合成相册条目 $name 未清除" }
}

private fun checkPhotoResend(context: Context) {
    val scope = LogMediaScope.REALTIME
    SyncDbHelper(context).use { db ->
        val image = "img_motion_resend"
        val other = "img_already_sent"
        val historical = "img_history"
        val revision = "motion-fixture-revision"
        val first = db.beginPendingDelivery(image, "motion.jpg", "qa-target", "2026-01-01", false, scope,
            mediaRevision = revision)
        check(db.resolvePendingDelivery(first, delivered = true))
        db.markRecord(other, "unchanged.jpg", "ok", scope = scope)
        db.markRecord(historical, "history.jpg", "ok", scope = LogMediaScope.HISTORY)
        val originalRealtime = db.getSyncLog(scope, "ok")
        val originalHistory = db.getSyncLog(LogMediaScope.HISTORY, "ok")
        val time = originalRealtime.single { it.mediaId == image }.updatedAt
        val request = GalleryReviewRequest(image, "motion.jpg", revision, "qa-recipient", scope)
        check(!db.queueGalleryReview(request.copy(scope = LogMediaScope.HISTORY), time))
        check(!db.queueGalleryReview(request, time - 1))
        val pending = db.beginPendingDelivery(image, "motion.jpg", "qa-target", "2026-01-01", false, scope)
        check(!db.queueGalleryReview(request, time))
        check(db.resolvePendingDelivery(pending, delivered = false))
        check(db.queueGalleryReview(request, time))
        check(!db.queueGalleryReview(request, time))
        check(db.galleryRequests()[image] == request && image !in db.getRetryScopes())
        check(db.getDoneRecords()[image] == "ok" && db.getDoneRecords()[other] == "ok" && db.getDoneRecords()[historical] == "ok")
        check(db.getSyncLog(scope, "ok") == originalRealtime && db.getSyncLog(LogMediaScope.HISTORY, "ok") == originalHistory)
        db.endGalleryRequest(request, "QA 清除尚未发出的补选")
    }
}

private fun stageMotionFixture(cache: File, source: File, origin: PhotoOrigin = PhotoOrigin.CAMERA, use: (File, MotionParts?) -> Unit) {
    val item = MediaItem("motion-test", Uri.parse("content://media/external/images/media/1"),
        source.name, source.length(), 1, true, origin = origin)
    OriginalMediaStage.withStaged(cache, {}, { copy -> source.inputStream().use(copy) }) { staged, size ->
        check(size == item.size)
        use(staged, inspectMotionPhoto(staged, item))
    }
}

internal fun motionCoverJpeg(): ByteArray = ByteArrayOutputStream().use { stream ->
    val image = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
    try {
        image.eraseColor(0xff26728c.toInt())
        check(image.compress(Bitmap.CompressFormat.JPEG, 90, stream))
    } finally {
        image.recycle()
    }
    stream.toByteArray()
}

private fun makeMotionJpeg(jpeg: ByteArray, videoLength: Long): ByteArray {
    val xmp = ("http://ns.adobe.com/xap/1.0/\u0000" + """
        <x:xmpmeta xmlns:x="adobe:ns:meta/">
          <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
            <rdf:Description xmlns:Camera="http://ns.google.com/photos/1.0/camera/"
                xmlns:Container="http://ns.google.com/photos/1.0/container/"
                xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
                Camera:MotionPhoto="1" Camera:MotionPhotoVersion="1">
              <Container:Directory><rdf:Seq>
                <rdf:li rdf:parseType="Resource"><Container:Item Item:Semantic="Primary" Item:Mime="image/jpeg"/></rdf:li>
                <rdf:li rdf:parseType="Resource"><Container:Item Item:Semantic="MotionPhoto" Item:Mime="video/mp4" Item:Length="$videoLength"/></rdf:li>
              </rdf:Seq></Container:Directory>
            </rdf:Description>
          </rdf:RDF>
        </x:xmpmeta>
    """.trimIndent()).toByteArray()
    return ByteArrayOutputStream().use { stream ->
        DataOutputStream(stream).use {
            it.write(jpeg, 0, 2)
            it.writeShort(0xffe1)
            it.writeShort(xmp.size + 2)
            it.write(xmp)
            it.write(jpeg, 2, jpeg.size - 2)
        }
        stream.toByteArray()
    }
}

private data class MotionReply(val code: Int, val json: String)

private val vendorCameraMetadata = "Synthetic vendor camera metadata".toByteArray()
private val missingMotionReceipt = MotionReply(200, """{"ok":true,"result":{"message_id":123}}""")
private val rejectedMotion = MotionReply(400, """{"ok":false,"error_code":400,"description":"Bad Request: LIVE_PHOTO_INVALID"}""")
private val forbiddenMotion = MotionReply(403, TelegramReceiptFixtures.forbidden)
private val photoPermissionDenied = MotionReply(400, """{"ok":false,"error_code":400,"description":"Bad Request: not enough rights to send photos to the chat"}""")
private val forbiddenPhotoType = MotionReply(403, """{"ok":false,"error_code":403,"description":"Forbidden: CHAT_SEND_PHOTOS_FORBIDDEN"}""")
private val invalidCaption = MotionReply(400, """{"ok":false,"error_code":400,"description":"Bad Request: can't parse entities"}""")
private val missingMethod = MotionReply(404, """{"ok":false,"error_code":404,"description":"Not Found"}""")

private data class MotionRequest(val method: String, val contentType: String, val byteCount: Long, val bytes: ByteArray) {
    fun multipart(): Map<String, MotionPart> {
        check(byteCount == bytes.size.toLong()) { "发送长度与实际请求体不符" }
        val typePrefix = "multipart/form-data; boundary="
        check(contentType.startsWith(typePrefix))
        val boundary = contentType.removePrefix(typePrefix)
        check(boundary.isNotEmpty())
        val raw = bytes.toString(Charsets.ISO_8859_1).split("--$boundary")
        check(raw.first().isEmpty() && raw.last() == "--\r\n")
        val parts = linkedMapOf<String, MotionPart>()
        for (part in raw.subList(1, raw.lastIndex)) {
            check(part.startsWith("\r\n") && part.endsWith("\r\n"))
            val separator = part.indexOf("\r\n\r\n", 2)
            check(separator > 2)
            val headers = part.substring(2, separator)
            val name = checkNotNull(Regex("^Content-Disposition: form-data; name=\"([a-z_]+)\"").find(headers)).groupValues[1]
            check(!parts.containsKey(name))
            parts[name] = MotionPart(headers, part.substring(separator + 4, part.length - 2))
        }
        return parts
    }
}

private data class MotionPart(val headers: String, val payload: String) {
    fun text(): String = payload.toByteArray(Charsets.ISO_8859_1).toString(Charsets.UTF_8)

    fun verify(name: String, mime: String, expected: ByteArray) {
        check("filename=\"$name\"" in headers && "\r\nContent-Type: $mime" in headers)
        check(payload.toByteArray(Charsets.ISO_8859_1).contentEquals(expected)) { "$name 的发送字节与暂存内容不符" }
    }
}

private fun interceptMotionTelegram(receive: (MotionRequest) -> MotionReply) {
    URL.setURLStreamHandlerFactory { protocol -> if (protocol != "https") null else object : URLStreamHandler() {
        override fun openConnection(url: URL): URLConnection = error("应显式指定直连")

        override fun openConnection(url: URL, proxy: Proxy): URLConnection {
            check(url.host == "api.telegram.org" && proxy == Proxy.NO_PROXY)
            return object : HttpsURLConnection(url) {
                private val body = ByteArrayOutputStream()
                private var byteCount = -1L
                private val reply by lazy {
                    receive(MotionRequest(url.path.substringAfterLast('/'), checkNotNull(getRequestProperty("Content-Type")),
                        byteCount, body.toByteArray()))
                }

                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getCipherSuite() = "offline-test"
                override fun getLocalCertificates(): Array<Certificate>? = null
                override fun getServerCertificates(): Array<Certificate> = emptyArray()
                override fun setFixedLengthStreamingMode(contentLength: Long) { byteCount = contentLength }
                override fun getOutputStream() = body
                override fun getResponseCode() = reply.code
                override fun getInputStream() = reply.json.byteInputStream()
                override fun getErrorStream() = reply.json.byteInputStream()
            }
        }
    } }
}
