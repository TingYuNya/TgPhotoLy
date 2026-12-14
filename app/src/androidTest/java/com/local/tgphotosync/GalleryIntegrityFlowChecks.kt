package com.local.tgphotosync

import android.app.Instrumentation
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentValues
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/** 使用下载目录的单一接收方，观察从相册发布到写出请求体首段、确认回执的完整流程。 */
internal fun checkGalleryIntegrityFlow(test: Instrumentation, output: Bundle) {
    val context = test.targetContext
    val resolver = context.contentResolver
    val rows = mutableListOf<Uri>()
    val headers = CopyOnWriteArrayList<String>()
    val prefix = "tg-integrity-${UUID.randomUUID().toString().take(8)}"

    fun publishDamaged(extension: String, mime: String, format: Bitmap.CompressFormat): String {
        val name = "$prefix.$extension"
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val row = checkNotNull(resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        rows.add(row)
        val bytes = shiftedImage(format)
        checkNotNull(resolver.openOutputStream(row)).use { it.write(bytes) }
        check(resolver.update(row, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
        return name
    }

    try {
        GalleryRoutingFixture(context) { header ->
            headers.add(header.substringAfter("filename=\"").substringBefore('"'))
        }.use { fixture -> with(fixture) {
            start(realtime = true)
            await("建立实时相册边界") { SyncService.snapshot.running && SyncService.snapshot.scanComplete }
            val damaged = listOf(publishDamaged("jpg", "image/jpeg", Bitmap.CompressFormat.JPEG),
                publishDamaged("png", "image/png", Bitmap.CompressFormat.PNG))
            await("两张文件头错位的图片已在相册中登记") {
                val items = GalleryScanner(context).scan(CancellationSignal(), {}).items.filter { it.name in damaged }
                items.size == 2 && items.all { it.origin == PhotoOrigin.DOWNLOAD && it.size > 32 * 1024 }
            }
            val valid = publish("intact", PhotoOrigin.DOWNLOAD)
            await("两张坏图各自跳过，后面的完整照片收到回执", timeoutMs = 60_000L) {
                receiptsConfirmed(listOf(valid)) && SyncDbHelper(context).use { db ->
                    db.getSyncLog(LogMediaScope.REALTIME, "skip").map { it.fileName }.containsAll(damaged)
                }
            }
            check(headers.toList() == listOf(valid.name)) { "请求体首段出现了非预期文件" }
            check(requests.single().let { it.name == valid.name && it.bot == "realtime" })
            check(pending(LogMediaScope.REALTIME).isEmpty())
            SyncDbHelper(context).use { db ->
                val records = db.getSyncLog(LogMediaScope.REALTIME)
                for (name in damaged) {
                    val log = records.single { it.fileName == name }
                    check(log.status == "skip" && log.detail.startsWith("[MEDIA-CORRUPT]"))
                    val trace = checkNotNull(db.mediaTrace(log.mediaId, LogMediaScope.REALTIME))
                    check(trace.requestMs == null && trace.receiptMs == null)
                    db.readableDatabase.rawQuery("""SELECT attempts, skipped,
                        (SELECT COUNT(*) FROM developer_upload_events e WHERE e.media_id=q.media_id
                        AND e.status='retry' AND e.stage='read_retry' AND e.error_code='MEDIA-CORRUPT')
                        FROM live_send_queue q WHERE media_id=?""", arrayOf(log.mediaId)).use { cursor ->
                        check(cursor.count == 1 && cursor.moveToFirst())
                        check(cursor.getInt(0) == 0 && cursor.getInt(1) == 1 && cursor.getInt(2) == 1) {
                            "坏图应只在本机复查一次，不占用上传次数"
                        }
                    }
                }
            }
            output.putString("gallery_integrity_flow", "PASS")

            val manager = context.getSystemService(NotificationManager::class.java)
            fun notice() = manager.activeNotifications.firstOrNull { it.id == 1001 }?.notification
            val pause = context.getString(R.string.dashboard_pause)
            await("实时同步通知使用指定标题并保留暂停操作") {
                val current = notice()
                current != null && current.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ==
                    "Syncing media in real time" && current.extras.getCharSequence(Notification.EXTRA_TEXT).isNullOrBlank() &&
                    current.actions.orEmpty().any { it.title.toString() == pause }
            }
            checkNotNull(notice()).actions.first { it.title.toString() == pause }.actionIntent.send()
            await("通知暂停按钮结束实时同步") { !SyncService.snapshot.running }
            output.putString("gallery_realtime_notice", "PASS")
        } }
    } finally {
        rows.forEach { resolver.delete(it, null, null) }
    }
}

private fun shiftedImage(format: Bitmap.CompressFormat): ByteArray {
    val noise = Random(1214)
    val pixels = IntArray(320 * 240) { noise.nextInt() or 0xff000000.toInt() }
    val image = Bitmap.createBitmap(pixels, 320, 240, Bitmap.Config.ARGB_8888)
    val bytes = try {
        ByteArrayOutputStream().use { stream ->
            check(image.compress(format, 90, stream))
            stream.toByteArray()
        }
    } finally {
        image.recycle()
    }
    // 文件长度与压缩后的普通图片一致，文件头却从偏移 64 开始。
    check(bytes.size > 32 * 1024)
    bytes.copyInto(bytes, destinationOffset = 64, endIndex = bytes.size - 64)
    bytes.fill(0, 0, 64)
    return bytes
}
