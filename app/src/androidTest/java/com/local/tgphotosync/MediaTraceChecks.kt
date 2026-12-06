package com.local.tgphotosync

import android.content.Context
import android.net.Uri

/** Synthetic SQLite fixtures; these tests never contact Telegram. */
internal fun checkMediaTrace(context: Context) {
    checkParallelQueueTrace()
    val live = LogMediaScope.REALTIME
    val history = LogMediaScope.HISTORY
    fun media(id: String, added: Long?, image: Boolean = true) =
        MediaItem(id, Uri.EMPTY, id, 1, 10, image, added = added)
    val earlier = media("old-completed", 20)
    SyncDbHelper(context).use { db ->
        db.markRecord(earlier.id, earlier.name, "ok", scope = live)
        // Materialize the preceding schema in the instrumentation runner's isolated database.
        db.writableDatabase.execSQL("DROP TABLE media_trace")
        db.writableDatabase.version = 10
    }
    val photo = media("camera", 22)
    SyncDbHelper(context).use { db ->
        check(db.getDoneRecords()[earlier.id] == "ok")
        db.recordTraceDiscovery(listOf(earlier), live, 21_123)
        check(db.mediaTrace(earlier.id, live) == null)
        db.recordTraceDiscovery(listOf(media("old-index", 10), media("uncertain-second", 20),
            media("unknown", null), media("future-index", 999), media("video", 21, false)), live, 21_700)
        db.recordTraceDiscovery(listOf(media("backfill", 21)), history, 21_999)
        check(db.mediaTrace("old-index", live)?.publishedEstimateMs == 10_000L)
        check(db.mediaTrace("video", live)?.publishedEstimateMs == 21_000L)
        check(checkNotNull(db.mediaTrace("future-index", live)).publishedEstimateMs == null)
        check(checkNotNull(db.mediaTrace("unknown", live)).publishedEstimateMs == null)
        check(db.mediaTrace("backfill", live) == null && db.mediaTrace("backfill", history) != null)
        db.recordTraceDiscovery(listOf(photo), live, 22_300)
        db.recordTraceDiscovery(listOf(photo), live, 23_000)
        val discovered = checkNotNull(db.mediaTrace(photo.id, live))
        check(discovered.name == photo.name && discovered.discoveredMs == 22_300L)
        check(discovered.publishedEstimateMs == 22_000L && discovered.readableMs == null)
        db.recordTraceStage(photo.id, live, MediaTraceStage.READABLE, 22_500)
        db.recordTraceStage(photo.id, live, MediaTraceStage.REQUEST, 22_800)
        db.recordTraceStage(photo.id, live, MediaTraceStage.REQUEST, 23_100)
        fun begin(divider: Boolean) = db.beginPendingDelivery(photo.id, photo.name, "test-channel", "2020-01-01", divider, live)
        check(db.resolvePendingDelivery(begin(true), delivered = true, officialReceiptMs = 22_600))
        check(db.mediaTrace(photo.id, live)?.receiptMs == null)
        val uncertain = begin(false)
        db.savePendingDiagnostic(uncertain, "synthetic lost receipt")
        check(db.mediaTrace(photo.id, live)?.receiptMs == null)
        check(db.resolvePendingDelivery(uncertain, delivered = true, scope = live))
        check(db.mediaTrace(photo.id, live)?.receiptMs == null)
        val next = media("accepted", 24)
        db.recordTraceDiscovery(listOf(next), live, 24_500)
        check(db.mediaTrace(next.id, live)?.receiptMs == null)
        val confirmed = db.beginPendingDelivery(next.id, next.name, "test-channel", "2020-01-01", false, live)
        check(db.resolvePendingDelivery(confirmed, true, officialReceiptMs = 27_000))
        check(db.mediaTrace(next.id, live)?.receiptMs == 27_000L)
    }
    SyncDbHelper(context).use { db ->
        val restored = checkNotNull(db.mediaTrace(photo.id, live))
        check(restored.readableMs == 22_500L && restored.requestMs == 22_800L && restored.receiptMs == null)
        check(db.mediaTrace(photo.id, history) == null)
        db.readableDatabase.rawQuery("SELECT locked FROM media_trace WHERE media_id = ?", arrayOf(photo.id)).use {
            check(it.moveToFirst() && it.getInt(0) == 0)
        }
    }
}
