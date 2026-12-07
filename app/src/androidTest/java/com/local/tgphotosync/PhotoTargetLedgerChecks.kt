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
        check(db.resolvePendingDelivery(uncertain, delivered = false, scope = scope))
        check(db.galleryDeliveryPlans(listOf(media)).getValue(media.id) == mapOf(first to false, second to true))
        val retry = db.beginPendingDelivery(media.id, media.name, first, "2026-01-01", false, scope,
            numericTarget = true, targetScoped = true)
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
        check(db.galleryTargetFailures()[broken.id] == setOf(first))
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
}
