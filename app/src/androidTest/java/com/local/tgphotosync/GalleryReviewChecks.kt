package com.local.tgphotosync

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.CancellationSignal
import android.provider.MediaStore
import java.util.UUID

internal fun runGalleryReviewChecks(context: Context) {
    check(context.packageName.endsWith(".preview") && Build.HARDWARE == "ranchu")
    val volume = if (Build.VERSION.SDK_INT >= 29) MediaStore.VOLUME_EXTERNAL_PRIMARY else MediaStore.VOLUME_EXTERNAL
    val resolver = context.contentResolver
    val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.getContentUri(volume), ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "tg-gallery-review-" + UUID.randomUUID() + ".jpg")
        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        if (Build.VERSION.SDK_INT >= 29) {
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
    }))
    var deleted = false
    try {
        val bitmap = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888)
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        } finally { bitmap.recycle() }
        if (Build.VERSION.SDK_INT >= 29) check(resolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null) == 1)
        val version = checkNotNull(mediaIndexVersion(context, volume))
        val bare = "img_" + ContentUris.parseId(uri)
        val id = bare + "@" + volume + "!" + mediaIndexEpoch(version)
        val scanner = GalleryScanner(context)
        val cancel = CancellationSignal()
        val item = checkNotNull(scanner.findExact(id, cancel))
        val revision = readGalleryRevision(context, item, cancel)
        check(revision == readGalleryRevision(context, item, cancel))
        check(scanner.findExact(id.substringBefore('!') + "!" + mediaIndexEpoch("other-index"), cancel) == null)
        val scope = LogMediaScope.HISTORY
        SyncDbHelper(context).use { db ->
            val request = GalleryReviewRequest(id, item.name, revision, "test-recipient", scope)
            db.markRecord(id, item.name, "fail", "[MEDIA-READ] fixture", scope, item)
            check(db.retryLocalReads(listOf(item), history = true) == 1)
            check(db.retryLocalReads(listOf(item), history = true) == 0)
            check(db.getRetryScopes()[id] == scope)
            val first = db.beginPendingDelivery(id, item.name, "test-recipient", "2026-01-01", false, scope, mediaRevision = revision)
            check(!db.queueGalleryReview(request, null))
            check(db.resolvePendingDelivery(first, true))
            val time = db.getSyncLog(scope, "ok").first { it.mediaId == id }.updatedAt
            check(!db.queueGalleryReview(request.copy(revision = "changed-content"), time))
            check(db.queueGalleryReview(request, time))
            check(!db.queueGalleryReview(request, time))
            val second = db.beginPendingDelivery(id, item.name, "test-recipient", "2026-01-01", false, scope, mediaRevision = revision)
            db.savePendingDiagnostic(second, "模拟服务端回执缺失")
            db.endGalleryRequest(request, "不能清除已有待核对项")
            check(db.galleryRequests()[id] == request && db.getDoneRecords()[id] == "ok")
            check(db.resolvePendingDelivery(second, true, scope))
            check(db.galleryRequests()[id] == null && db.getSyncLog(scope, "ok").count { it.mediaId == id } == 2)
            check(resolver.delete(uri, null, null) == 1)
            deleted = true
            check(scanner.findExact(id, cancel) == null && db.getDoneRecords()[id] == "ok")
        }
        val edge = 1700000000L
        val point = RealtimeMediaBoundary.VolumeCheckpoint(version, -1, existingInSecond = setOf(bare), measuredSecond = edge)
        val boundary = RealtimeMediaBoundary.Snapshot(edge, mapOf(volume to point), setOf(volume), false)
        check(boundary.classify(item.copy(added = edge)) == RealtimeMediaScope.HISTORY)
        val next = item.copy(id = "img_9999999@" + volume + "!" + mediaIndexEpoch(version), added = edge)
        check(boundary.classify(next) == RealtimeMediaScope.LIVE)
        val rebuilt = RealtimeMediaBoundary.Snapshot(edge, mapOf(volume to point.copy(recoveredAt = edge)), setOf(volume), false)
        check(rebuilt.classify(item.copy(added = edge)) == RealtimeMediaScope.UNVERIFIED)
    } finally {
        if (!deleted) resolver.delete(uri, null, null)
    }
    if (Build.VERSION.SDK_INT == 29) checkAndroid10StartSecond(context)
}

private fun checkAndroid10StartSecond(context: Context) {
    val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
    val images = MediaStore.Images.Media.getContentUri(volume)
    val resolver = context.contentResolver
    val scanner = GalleryScanner(context)
    val epoch = mediaIndexEpoch(checkNotNull(mediaIndexVersion(context, volume)))
    val output = java.io.ByteArrayOutputStream()
    val image = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
    try { check(image.compress(Bitmap.CompressFormat.JPEG, 80, output)) } finally { image.recycle() }
    val jpeg = output.toByteArray()
    repeat(8) {
        val isolated = RecoveryTestContext(context)
        val rows = mutableListOf<android.net.Uri>()
        fun publish(): MediaItem {
            val row = checkNotNull(resolver.insert(images, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "tg-second-${UUID.randomUUID()}.jpg")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
            rows.add(row)
            checkNotNull(resolver.openOutputStream(row)).use { it.write(jpeg) }
            check(resolver.update(row, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
            return checkNotNull(scanner.findExact("img_${ContentUris.parseId(row)}@${volume}!${epoch}", CancellationSignal()))
        }
        try {
            Thread.sleep(1020L - System.currentTimeMillis() % 1000L)
            val before = publish()
            RealtimeMediaBoundary.loadOrCapture(isolated)
            val after = publish()
            if (before.added != null && before.added == after.added && after.added == System.currentTimeMillis() / 1000L) {
                val restored = checkNotNull(RealtimeMediaBoundary.load(isolated)).snapshot(isolated)
                check(restored.classify(before) == RealtimeMediaScope.HISTORY)
                check(restored.classify(after) == RealtimeMediaScope.LIVE)
                return
            }
        } finally {
            rows.forEach { resolver.delete(it, null, null) }
            isolated.cleanUp()
        }
    }
    error("Android 10 未能在同一系统入库秒内夹住实时启动边界")
}
