package com.local.tgphotosync

import android.content.Context
import android.net.Uri
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal fun checkLiveGalleryQueueStorage(context: Context) {
    val isolated = RecoveryTestContext(context)
    try {
        verifyChangedCheckpointUpgrade(isolated)
        verifyFrozenPositionsAndAttempts(isolated)
        verifyOriginalAfterCancelledReplacement(isolated)
        verifyEarlyQueueSkips(isolated)
        verifyLateAndReindexed(isolated)
        verifyRecoveryDelays()
        verifyCorrectedSaveTime(isolated)
    } finally {
        isolated.cleanUp()
    }
}

private fun verifyCorrectedSaveTime(context: Context) {
    val lane = "time-correction"
    val last = queueSample(930, 400)
    val newer = queueSample(931, 420)
    val unfinished = queueSample(932, 0, 425)
    val temporary = queueSample(933, 426, 426)
    SyncDbHelper(context).use { db ->
        db.liveQueueSlots(listOf(last, newer, unfinished, temporary).map { it to lane }, 427_000L)
        db.checkLiveTurn(last.id, lane, true, "first")
        fun position(item: MediaItem, time: Long) =
            db.liveQueueSlots(listOf(item.copy(modified = time) to lane), 429_000L).getValue(item.id to lane).modified
        check(position(unfinished, 410) == 410L)
        check(position(temporary, 411) == 411L)
        check(position(temporary, 399) == 411L)
        check(position(unfinished, 430) == 410L)
        db.checkLiveTurn(unfinished.id, lane, true, "second")
        check(position(unfinished, 405) == 410L)
        db.checkLiveTurn(temporary.id, lane, true, "third")
        db.checkLiveTurn(newer.id, lane, true, "fourth")
    }
}

private fun verifyLateAndReindexed(context: Context) {
    val key = "late-fixture"
    val other = "separate-fixture"
    val sent = queueSample(901, 500, 500)
    val delayed = queueSample(902, 490, 501).copy(trustedFreshSource = true, origin = PhotoOrigin.CAMERA)
    val backfill = queueSample(903, 200, 501)
    val download = queueSample(904, 150, 503).copy(trustedFreshSource = true, origin = PhotoOrigin.DOWNLOAD)
    val copy = queueSample(905, 500, 510).copy(name = sent.name)
    val digest = "identical-bytes"
    SyncDbHelper(context).use { db ->
        db.liveQueueSlots(listOf(sent to key), 500_000L)
        db.checkLiveTurn(sent.id, key, reserve = true, revision = "fixture-sent", contentDigest = digest)
        check(!db.alreadyDeliveredCopy(copy, key, digest))
        db.saveGalleryDeliveryPlans(mapOf(sent.id to setOf(key, other)))
        val pending = db.beginPendingDelivery(sent.id, sent.name, key, "2026-01-01", false,
            LogMediaScope.REALTIME, numericTarget = true, mediaRevision = "fixture-sent", targetScoped = true)
        check(db.resolvePendingDelivery(pending, delivered = true, officialReceiptMs = 501_000L))
        check(db.alreadyDeliveredCopy(copy, key, digest))
        check(!db.alreadyDeliveredCopy(copy, other, digest))
        check(!db.alreadyDeliveredCopy(copy, key, "changed"))
        check(!db.alreadyDeliveredCopy(copy.copy(name = "different.jpg"), key, digest))
        check(!db.alreadyDeliveredCopy(copy.copy(modified = 504), key, digest))
        val entries = listOf(delayed to key, delayed to other, backfill to key, download to key)
        val slots = db.liveQueueSlots(entries, 502_000L) { it.id == download.id }
        check(slots.getValue(delayed.id to key).let { it.modified == 502L && it.originalModified == 490L })
        check(slots.getValue(delayed.id to other).let { it.modified == 490L && it.originalModified == null })
        check(slots.getValue(download.id to key).let { it.modified == 503L && it.originalModified == 150L })
        check(db.liveQueueSkips(entries, emptySet()).keys == setOf(backfill.id to key))
        db.checkLiveTurn(delayed.id, key, reserve = true, revision = "fixture-delay")
    }
    SyncDbHelper(context).use { db ->
        val slot = db.liveQueueSlots(listOf(delayed to key), 900_000L).getValue(delayed.id to key)
        check(slot.modified == 502L && slot.originalModified == 490L && slot.attempts == 1)
        db.checkLiveTurn(delayed.id, key, reserve = true, revision = "fixture-delay")
        check(db.liveQueueSkips(listOf(delayed to key), emptySet()).getValue(delayed.id to key).issue == "SEND-LIMIT")
    }
}

private fun verifyRecoveryDelays() {
    for (code in listOf("MEDIA-CORRUPT", "MEDIA-INCOMPLETE")) {
        val once = checkNotNull(SyncService.ChangingFile.next(null, code, 1000L))
        check(once.retryAt == 3000L && SyncService.ChangingFile.next(once, code, 3000L) == null)
    }
    val limited = SyncService.ChangingFile(1, 30_000L)
    val offline = limited.copy(waitingForNetwork = 3L)
    check(offline.onConnectionChange(3L) == offline)
    check(offline.onConnectionChange(4L) == limited.copy(retryAt = 0L))
    check(limited.onConnectionChange(4L) == limited)
}

private fun queueSample(row: Long, modified: Long, added: Long? = null) = MediaItem(
    "img_${row}@fixture!epoch", Uri.parse("content://media/fixture/images/media/$row"),
    "sample-$row.jpg", 3, modified, true, added = added
)

private fun verifyChangedCheckpointUpgrade(context: Context) {
    val live = LogMediaScope.REALTIME
    val first = "fixture-before-upgrade"
    val second = "fixture-other-recipient"
    val changed = queueSample(1, 80)
    val network = queueSample(2, 105)
    val marker = "[SEND-UNKNOWN] [MEDIA-CHANGED] 合成原件已变化"
    val oldRequest = 1_700_000_000_000L
    SyncDbHelper(context).use { db ->
        fun pending(item: MediaItem, key: String, scope: LogMediaScope, diagnostic: String, divider: Boolean = false): Long {
            val id = db.beginPendingDelivery(item.id, item.name, key, "2026-01-01", divider, scope,
                numericTarget = true, mediaRevision = "synthetic-revision", targetScoped = true)
            db.savePendingDiagnostic(id, diagnostic)
            return id
        }
        db.saveGalleryDeliveryPlans(mapOf(changed.id to setOf(first, second)))
        val uncertain = pending(changed, first, live, marker)
        val received = pending(changed, second, live, "[SEND-UNKNOWN]")
        check(db.resolvePendingDelivery(received, delivered = true, officialReceiptMs = oldRequest + 10))
        val retry = pending(network, first, live, "[SEND-UNKNOWN] [NET-IO] 合成断网")
        pending(queueSample(3, 100), first, LogMediaScope.HISTORY, marker)
        pending(queueSample(4, 100), first, live, marker, divider = true)
        db.writableDatabase.execSQL("UPDATE pending_delivery SET updated_at=? WHERE id IN (?,?)",
            arrayOf(oldRequest, uncertain, retry))
        // Simulate an installed rc2 schema. Trigger a real SQLiteOpenHelper upgrade on the next open.
        db.writableDatabase.execSQL("DROP TABLE live_send_queue")
        db.writableDatabase.version = 19
    }
    SyncDbHelper(context).use { db ->
        db.describeInterruptedDeliveries()
        val sql = db.readableDatabase
        check(db.galleryDeliveryPlans(listOf(changed)).getValue(changed.id) == mapOf(first to false, second to true))
        check(db.getPendingDeliveries(live).map { it.mediaId }.toSet() == setOf(network.id, queueSample(4, 100).id))
        check(db.getPendingDeliveries(LogMediaScope.HISTORY).single().diagnostic == marker)
        val history = db.getSyncLog(live).filter { it.mediaId == changed.id }
        check(history.count { it.status == "skip" && marker in it.detail } == 1 && history.count { it.status == "ok" } == 1)
        sql.rawQuery("""SELECT skipped,modified,first_request,retired_revision FROM live_send_queue
            WHERE media_id=? AND channel_key=?""", arrayOf(changed.id, first)).use {
            check(it.moveToFirst() && it.getInt(0) == 1 && it.isNull(1) &&
                it.getLong(2) == oldRequest && it.getString(3) == "synthetic-revision")
        }
        val slots = db.liveQueueSlots(listOf(changed to first, network to first), oldRequest + 9_000)
        check(slots.getValue(changed.id to first).skipped)
        check(slots.getValue(network.id to first).attempts == 1)
        val rc2Pending = db.getPendingDeliveries(live).single { it.mediaId == network.id }
        val replacement = db.beginPendingDelivery(network.id, network.name, first, "2026-01-01", false, live,
            numericTarget = true, mediaRevision = "synthetic-revision", targetScoped = true, replaceAttempt = rc2Pending.id)
        check(db.resolvePendingDelivery(replacement, delivered = false))
        val changedRevision = runCatching { db.checkLiveTurn(network.id, first, reserve = true, revision = "changed") }
        check((changedRevision.exceptionOrNull() as? LiveQueueSkip)?.issue == "MEDIA-CHANGED")
        db.checkLiveTurn(network.id, first, reserve = true, revision = "synthetic-revision")
        check((runCatching { db.checkLiveTurn(network.id, first) }.exceptionOrNull() as? LiveQueueSkip)?.issue == "SEND-LIMIT")
        sql.rawQuery("SELECT first_request,second_request FROM live_send_queue WHERE media_id=?", arrayOf(network.id)).use {
            check(it.moveToFirst() && it.getLong(0) == oldRequest && !it.isNull(1))
        }
    }
}

private fun verifyFrozenPositionsAndAttempts(context: Context) {
    val target = "fixture-frozen-position"
    val other = "fixture-independent-position"
    val timed = queueSample(10, 100)
    val adding = queueSample(11, 0, added = 102)
    val observed = queueSample(12, -1)
    val sameSecond = queueSample(13, 102)
    val earlier = queueSample(14, 99)
    SyncDbHelper(context).use { db ->
        db.recordTraceDiscovery(listOf(observed), LogMediaScope.REALTIME, 103_900L)
        val slots = db.liveQueueSlots(listOf(timed, adding, observed, sameSecond, earlier).map { it to target } +
            (earlier to other), 106_000L)
        check(slots.getValue(adding.id to target).modified == 102L)
        check(slots.getValue(observed.id to target).modified == 103L)
        db.checkLiveTurn(timed.id, target, reserve = true, revision = "fixture-timed")
        db.checkLiveTurn(adding.id, target, reserve = true, revision = "fixture-adding")
        db.checkLiveTurn(sameSecond.id, target, reserve = true, revision = "fixture-same-second")
        check((runCatching { db.checkLiveTurn(adding.id, target) }.exceptionOrNull() as? LiveQueueSkip)?.issue == "MEDIA-LATE")
        db.checkLiveTurn(earlier.id, other)
    }
    SyncDbHelper(context).use { db ->
        val slot = db.liveQueueSlots(listOf(adding.copy(modified = 999L) to target), 999_000L).getValue(adding.id to target)
        check(slot.modified == 102L && slot.attempts == 1)
        val peers = List(4) { SyncDbHelper(context).apply { writableDatabase } }
        val pool = Executors.newFixedThreadPool(peers.size)
        val start = CountDownLatch(1)
        try {
            val reservations = peers.map { peer ->
                pool.submit(Callable {
                    start.await()
                    try {
                        peer.checkLiveTurn(observed.id, target, reserve = true, revision = "fixture-concurrent")
                        "reserved"
                    } catch (skip: LiveQueueSkip) { skip.issue }
                })
            }
            start.countDown()
            val outcomes = reservations.map { it.get(10, TimeUnit.SECONDS) }
            check(outcomes.count { it == "reserved" } == 2 && outcomes.count { it == "SEND-LIMIT" } == 2)
        } finally {
            start.countDown()
            pool.shutdownNow()
            peers.forEach { it.close() }
        }
        repeat(2) { db.skipLiveTurn(observed, target, LiveQueueSkip("SEND-LIMIT", "合成限次记录")) }
        check(db.getSyncLog(LogMediaScope.REALTIME).count {
            it.mediaId == observed.id && it.status == "skip" && "首发" in it.detail && "补发" in it.detail
        } == 1)
    }
}

private fun verifyOriginalAfterCancelledReplacement(context: Context) {
    val item = queueSample(20, 200)
    val target = "fixture-cancelled"
    val other = "fixture-alternate"
    val scope = LogMediaScope.REALTIME
    val original = "fixture-original"
    val modified = "fixture-modified"
    SyncDbHelper(context).use { db ->
        db.liveQueueSlots(listOf(item to target, item to other), 200_000L)
        // A read before the first body write neither freezes the digest nor consumes the retry.
        db.checkLiveTurn(item.id, target, revision = "fixture-while-saving")
        fun begin(replace: Long? = null) = db.beginPendingDelivery(item.id, item.name, target, "2026-01-01", false,
            scope, numericTarget = true, mediaRevision = original, targetScoped = true, replaceAttempt = replace)
        val first = begin()
        db.checkLiveTurn(item.id, target, reserve = true, revision = original)
        db.savePendingDiagnostic(first, "[SEND-UNKNOWN] [NET-IO] 合成回执丢失")
        val unstarted = begin(first)
        check(db.resolvePendingDelivery(unstarted, delivered = false))
    }
    SyncDbHelper(context).use { db ->
        check(db.getPendingDeliveries(scope).none { it.mediaId == item.id })
        val mismatch = runCatching { db.checkLiveTurn(item.id, target, reserve = true, revision = modified) }
            .exceptionOrNull() as? LiveQueueSkip
        check(mismatch?.issue == "MEDIA-CHANGED")
        db.skipLiveTurn(item, target, checkNotNull(mismatch))
        val slot = db.liveQueueSlots(listOf(item to target), 201_000L).getValue(item.id to target)
        check(slot.skipped && slot.attempts == 1)
        check(db.getSyncLog(scope, "skip").single { it.mediaId == item.id }.detail.contains("MEDIA-CHANGED"))
        db.checkLiveTurn(item.id, other, reserve = true, revision = modified)
    }
}

private fun verifyEarlyQueueSkips(context: Context) {
    val target = "fixture-early-skip"
    val other = "fixture-early-other"
    val scope = LogMediaScope.REALTIME
    val archived = queueSample(30, 480)
    val legacy = queueSample(31, 481)
    val confirmed = queueSample(32, 482)
    val racing = queueSample(33, 483)
    val capped = queueSample(34, 484)
    val earlier = queueSample(35, 500)
    val started = queueSample(36, 500)
    val later = queueSample(37, 500)
    val entries = listOf(archived, legacy, confirmed, racing, capped, earlier, started, later).map { it to target } +
        listOf(confirmed to other, started to other, earlier to "fixture-unused-target")
    SyncDbHelper(context).use { db ->
        db.liveQueueSlots(entries, 501_000L)
        db.skipLiveTurn(archived, target, LiveQueueSkip("MEDIA-CHANGED", "已结束"))
        db.markRecord(legacy.id, legacy.name, "ok", scope = scope)
        db.saveGalleryDeliveryPlans(mapOf(confirmed.id to setOf(target, other), racing.id to setOf(target)))
        fun begin(item: MediaItem) = db.beginPendingDelivery(item.id, item.name, target, "2026-01-01", false, scope,
            numericTarget = true, targetScoped = true, mediaRevision = "fixture")
        check(db.resolvePendingDelivery(begin(confirmed), delivered = true))
        val pending = begin(racing)
        repeat(2) { db.checkLiveTurn(capped.id, target, reserve = true, revision = "fixture") }
        db.writableDatabase.execSQL("UPDATE live_send_queue SET last_issue='NET-IO' WHERE media_id=?", arrayOf(capped.id))
        val diagnostic = "[SEND-UNKNOWN] [NET-TIMEOUT] 合成补发回执超时"
        db.savePendingDiagnostic(begin(capped), diagnostic)
        for (key in listOf(target, other)) db.checkLiveTurn(started.id, key, reserve = true, revision = "fixture")

        // Include an entire earlier batch of unregistered candidates and let the camera change the live timestamp.
        val current = List(400) { queueSample(500L + it, 480) to target } +
            entries.map { (item, key) -> (if (item == earlier) item.copy(modified = 999) else item) to key }
        val active = setOf(capped.id, earlier.id)
        val whileActive = db.liveQueueSkips(current, active)
        check(whileActive.keys == setOf(racing.id to target, confirmed.id to other))
        val skips = db.liveQueueSkips(current, emptySet())
        check(skips.mapValues { it.value.issue } == mapOf(
            (racing.id to target) to "MEDIA-LATE", (confirmed.id to other) to "MEDIA-LATE",
            (earlier.id to target) to "MEDIA-LATE", (capped.id to target) to "SEND-LIMIT"))
        check(db.liveQueueSlots(entries, 502_000L).values.count { it.skipped } == 1)

        // A confirmation between classification and persistence must still win.
        check(db.resolvePendingDelivery(pending, delivered = true))
        db.skipLiveTurn(racing, target, skips.getValue(racing.id to target))
        db.skipLiveTurn(capped, target, skips.getValue(capped.id to target))
        val remaining = db.liveQueueSkips(current, emptySet())
        check(remaining.keys == setOf(confirmed.id to other, earlier.id to target))
        check(db.getSyncLog(scope, "skip").none { it.mediaId == racing.id })
        val log = db.getSyncLog(scope, "skip").single { it.mediaId == capped.id }
        check(diagnostic in log.detail && "首发" in log.detail && "补发" in log.detail)
        check(db.getPendingDeliveries(scope).none { it.mediaId == capped.id })
        check(!db.liveQueueSlots(entries, 503_000L).getValue(racing.id to target).skipped)
    }
}
