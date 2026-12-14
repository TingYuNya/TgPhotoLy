package com.local.tgphotosync

import android.content.Context
import android.net.Uri

internal fun checkPhotoTargetLedger(context: Context) {
    val media = MediaItem("img_1@fixture!epoch", Uri.parse("content://media/fixture/images/media/1"),
        "sample.jpg", 1L, 16L, true)
    val scope = LogMediaScope.REALTIME
    val first = telegramChannelKey("-1000100000001")
    val second = telegramChannelKey("-1000100000002")

    val uncertain = SyncDbHelper(context).use { db ->
        db.saveGalleryDeliveryPlans(mapOf(media.id to setOf(first, second)))
        fun begin(target: String) = db.beginPendingDelivery(media.id, media.name, target, "2026-01-01",
            false, scope, numericTarget = true, mediaRevision = "fixture-revision", targetScoped = true)
        val pending = begin(first)
        val other = begin(second)
        check(db.getPendingDeliveries(scope).map { it.id }.toSet() == setOf(pending, other))
        check(db.resolvePendingDelivery(other, delivered = true, officialReceiptMs = 123L))
        check(db.getDoneRecords()[media.id] == "ok")
        pending
    }
    SyncDbHelper(context).use { db ->
        check(db.galleryDeliveryPlans(listOf(media)).getValue(media.id) == mapOf(first to false, second to true))
        val hold = db.getPendingDeliveryHolds().single()
        check(hold.targetScoped && hold.mediaId == media.id && hold.channelKey == first)
        val holds = SyncService.DeliveryHolds(listOf(hold), setOf(first, second), hasAliases = false)
        check(holds.blocks(media.id, first) && !holds.blocks(media.id, second))
        db.savePendingDiagnostic(uncertain, "[SEND-UNKNOWN] [NET-IO] 网络中断")
        check(db.getPendingDeliveryHolds(setOf(first), LogMediaScope.HISTORY).single().retryId == null)
        check(db.getPendingDeliveryHolds(setOf(second), scope).single().retryId == null)
        val recovered = db.getPendingDeliveryHolds(setOf(first, second), scope).single()
        check(recovered.retryId == uncertain)
        val wrongTarget = runCatching {
            db.beginPendingDelivery(media.id, media.name, second, "2026-01-01", false, scope,
                numericTarget = true, targetScoped = true, replaceAttempt = uncertain)
        }.exceptionOrNull()
        check(wrongTarget is SyncDbHelper.MediaAlreadyPending)
        val changed = runCatching {
            db.beginPendingDelivery(media.id, media.name, first, "2026-01-01", false, scope,
                numericTarget = true, mediaRevision = "other", targetScoped = true, replaceAttempt = uncertain)
        }.exceptionOrNull()
        check(changed is SyncDbHelper.MediaAlreadyPending)
        val heldOriginal = db.getPendingDeliveries(scope).single()
        check(heldOriginal.id == uncertain && "MEDIA-CHANGED" in heldOriginal.diagnostic.orEmpty())
        check(db.getPendingDeliveryHolds(setOf(first), scope).single().retryId == null)
        check(db.galleryDeliveryPlans(listOf(media)).getValue(media.id) == mapOf(first to false, second to true))
        // 用户单独处理了变更件后，才可为该目标重新建立检查点。
        check(db.resolvePendingDelivery(uncertain, false, scope))
        val retry = db.beginPendingDelivery(media.id, media.name, first, "2026-01-01", false, scope,
            numericTarget = true, mediaRevision = "fixture-revision", targetScoped = true)
        check(retry != uncertain && db.getPendingDeliveries(scope).single().id == retry)
        check(db.resolvePendingDelivery(retry, delivered = true, scope = scope))
    }
    SyncDbHelper(context).use { db ->
        check(db.galleryDeliveryPlans(listOf(media)).getValue(media.id) == mapOf(first to true, second to true))
        check(db.getPendingDeliveries(scope).isEmpty())
    }

    val broken = media.copy(id = "img_2@fixture!epoch", name = "test-second.jpg")
    SyncDbHelper(context).use { db ->
        db.saveGalleryDeliveryPlans(mapOf(broken.id to setOf(first, second)))
        db.markGalleryTargetFailure(broken.id, broken.name, first, "[NET-BODY] 合成文件未完整送达", scope)
        val interrupted = mutableSetOf<Pair<String, String>>()
        check(db.galleryTargetFailures(interrupted)[broken.id] == setOf(first))
        check(interrupted == setOf(broken.id to first))
        val other = db.beginPendingDelivery(broken.id, broken.name, second, "2026-01-02", false, scope,
            numericTarget = true, targetScoped = true)
        check(db.resolvePendingDelivery(other, delivered = true, officialReceiptMs = 130L))
    }
    SyncDbHelper(context).use { db ->
        check(db.galleryDeliveryPlans(listOf(broken))[broken.id] == mapOf(first to false, second to true))
        check(db.galleryTargetFailures()[broken.id] == setOf(first))
        check(db.getFailureRecords(scope).single { it.mediaId == broken.id }.detail.contains("NET-BODY"))
        check(db.requestRetry(scope, broken.id) == 1)
        check(db.galleryTargetFailures()[broken.id].isNullOrEmpty())
        check(db.galleryDeliveryPlans(listOf(broken))[broken.id] == mapOf(first to false, second to true))
    }
    SyncDbHelper(context).use { db ->
        val rejected = "[TG-400] 媒体上传失败（HTTP 400，Telegram 400）：Telegram 无法解析消息的文字格式，请检查同步说明后重试"
        val other = "[TG-400] 另一种拒绝原因"
        val items = (1..5).map { media.copy(id = "caption-upgrade-$it") }
        items.forEach { item ->
            db.saveGalleryDeliveryPlans(mapOf(item.id to setOf(first, second)))
            db.markGalleryTargetFailure(item.id, item.name, first, rejected, scope)
        }
        val delivered = db.beginPendingDelivery(items[0].id, media.name, second, "2026-01-01", false,
            scope, numericTarget = true, targetScoped = true)
        check(db.resolvePendingDelivery(delivered, delivered = true, officialReceiptMs = 180L))
        db.markGalleryTargetFailure(items[1].id, media.name, second, other, scope)
        val hold = db.beginPendingDelivery(items[2].id, media.name, second, "2026-01-01", false,
            scope, numericTarget = true, targetScoped = true)
        db.markGalleryTargetFailure(items[3].id, media.name, first, other, scope)
        db.writableDatabase.delete("gallery_target_delivery", "media_id=? AND channel_key=?", arrayOf(items[4].id, first))
        recoverRejectedGalleryCaptions(db.writableDatabase)
        val failed = db.galleryTargetFailures()
        check(failed[items[0].id].isNullOrEmpty())
        check(db.galleryDeliveryPlans(items).getValue(items[0].id) == mapOf(first to false, second to true))
        check(db.getDoneRecords()[items[0].id] != "fail")
        check(failed[items[1].id] == setOf(second) && db.getDoneRecords()[items[1].id] == "fail")
        check(failed[items[2].id] == setOf(first) && db.getPendingDeliveries(scope).any { it.id == hold })
        check(failed[items[3].id] == setOf(first) && failed[items[4].id] == setOf(first))
        check(db.resolvePendingDelivery(hold, delivered = false, scope = scope))
    }
}
