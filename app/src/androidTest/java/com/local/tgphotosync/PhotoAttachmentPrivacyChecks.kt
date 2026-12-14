package com.local.tgphotosync

import android.app.Instrumentation
import android.media.ExifInterface
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Run separately with ACCESS_MEDIA_LOCATION revoked and granted on the isolated emulator. */
internal fun checkPhotoAttachmentPrivacy(test: Instrumentation, output: Bundle) {
    check(Build.HARDWARE == "ranchu" && Build.VERSION.SDK_INT >= 31)
    val context = test.targetContext
    check(!SyncService.snapshot.running)
    val previous = GalleryAttachmentAccess.current(context)
    val name = "tg-attachment-qa-${UUID.randomUUID()}.jpg"
    val local = File(context.cacheDir, name)
    val shared = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), name)
    fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(test.uiAutomation.executeShellCommand(command))
        .bufferedReader().use { it.readText().trim() }
    var published: Uri? = null
    try {
        local.writeBytes(motionCoverJpeg())
        ExifInterface(local.path).apply {
            setAttribute(ExifInterface.TAG_GPS_LATITUDE, "30/1,3/1,19/1")
            setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
            setAttribute(ExifInterface.TAG_GPS_LONGITUDE, "119/1,57/1,0/1")
            setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, "E")
            saveAttributes()
        }
        val expected = local.readBytes()
        check(ExifInterface(local.path).getLatLong(FloatArray(2)))
        // The shell publishes the media so the app's ownership cannot accidentally grant unredacted access.
        check(shell("mkdir -p ${shared.parent}").isEmpty())
        val pipes = test.uiAutomation.executeShellCommandRw("dd of=${shared.path}")
        ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).use { it.write(expected) }
        ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).use { it.readBytes() }
        val scanned = CountDownLatch(1)
        MediaScannerConnection.scanFile(context, arrayOf(shared.path), arrayOf("image/jpeg")) { _, uri ->
            published = uri
            scanned.countDown()
        }
        check(scanned.await(20, TimeUnit.SECONDS))
        val uri = checkNotNull(published)
        val item = GalleryScanner(context).scan(CancellationSignal(), {}).items.single { it.name == name }
        val resolver = context.contentResolver
        val systemBytes = checkNotNull(resolver.openInputStream(item.uri)).use { it.readBytes() }
        val reader = StableMediaReader(context)
        val annotations = MediaAnnotations(context)
        check(optionalExifValue<String> { throw IllegalStateException("模拟厂商拒绝读取附加信息") } == null)
        check(runCatching { optionalExifValue<String> { throw java.util.concurrent.CancellationException() } }
            .exceptionOrNull() is java.util.concurrent.CancellationException)
        for (original in listOf(false, true)) {
            GalleryAttachmentAccess.select(context, original)
            val access = GalleryAttachmentAccess.current(context)
            if (original && !access.locationGranted) {
                var consumed = false
                val failure = runCatching { reader.read(item, access) { consumed = true } }.exceptionOrNull()
                check(failure is MediaFailure && failure.code == "MEDIA-PERMISSION" && !consumed)
                continue
            }
            for (includeCity in listOf(false, true)) {
                var attachment = ByteArray(0)
                reader.read(item, access) { attachment = it.readBytes() }
                check(attachment.contentEquals(if (original) expected else systemBytes))
                val annotation = annotations.describe(item, LocalDateTime.of(2026, 1, 1, 0, 0),
                    SyncRules(includeLocation = includeCity))
                if (includeCity && access.locationGranted) {
                    check(annotation.city == "浙江省,杭州市") { "合成坐标匹配结果为 ${annotation.city}" }
                } else check(annotation.city == null)
                if (original) check(ExifInterface(attachment.inputStream()).getLatLong(FloatArray(2)))
            }
        }
        GalleryAttachmentAccess.select(context, false)
        val stagedAccess = GalleryAttachmentAccess.current(context)
        val changed = runCatching {
            reader.read(item, stagedAccess) { it.readBytes(); GalleryAttachmentAccess.select(context, true) }
        }.exceptionOrNull()
        check(changed is MediaFailure && changed.code == "MEDIA-CHANGED")
        check(MediaStore.getRequireOriginal(GalleryAttachmentAccess(true, true).source(uri)))
        output.putString("attachment_privacy", "PASS: grant=${previous.locationGranted}, system GPS=" +
            ExifInterface(systemBytes.inputStream()).getLatLong(FloatArray(2)) +
            ", selected bytes and city captions checked independently, changed selection withheld")
    } finally {
        GalleryAttachmentAccess.select(context, previous.original)
        local.delete()
        published?.let { uri ->
            val verified = context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                ?.use { it.moveToFirst() && it.getString(0) == name } == true
            if (verified) shell("content delete --uri $uri")
        }
        shell("rm -f ${shared.path}")
    }
}
