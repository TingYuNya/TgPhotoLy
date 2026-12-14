package com.local.tgphotosync

import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.CancellationSignal
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

internal data class RealtimeCandidates(val live: List<MediaItem>, val uncertain: Int, val backfillCount: Int)

/** 先按相册基准拦截，再由服务按接收方排队。回填计数是待核对总数的一部分。 */
internal fun RealtimeMediaBoundary.Snapshot.realtimeCandidates(
    items: List<MediaItem>, ambiguous: Set<String>, previouslyUncertain: Set<String>, checkActive: () -> Unit
): RealtimeCandidates {
    val live = ArrayList<MediaItem>()
    val uncertain = previouslyUncertain.toMutableSet()
    var backfillCount = 0
    for (item in items) {
        checkActive()
        if (item.id in ambiguous) uncertain.add(item.id)
        else when (classify(item)) {
            RealtimeMediaScope.LIVE -> { live.add(item); uncertain.remove(item.id) }
            RealtimeMediaScope.UNVERIFIED -> {
                uncertain.add(item.id)
                if (isBackfill(item)) backfillCount++
            }
            RealtimeMediaScope.HISTORY -> Unit
        }
    }
    return RealtimeCandidates(live, uncertain.size, backfillCount)
}

/** 相册监听单独运行。完整基准和发送账本落盘，内存快照可在恢复时从系统相册重建。 */
internal class RealtimeGalleryFeed(
    private val context: Context,
    private val db: SyncDbHelper,
    private val boundary: RealtimeMediaBoundary,
    private val includeHistory: Boolean,
    private val publish: (Frame) -> Unit,
    private val report: (String) -> Unit,
    private val fatal: (Exception) -> Unit,
    private val publicationLock: Any
) : AutoCloseable {
    data class Frame(val gallery: GalleryScan, val scope: RealtimeMediaBoundary.Snapshot,
        val ambiguous: Set<String>, val live: List<MediaItem>, val uncertain: Int, val liveVersion: Long,
        val backfillCount: Int = 0)

    private data class Inventory(val volumes: List<GalleryVolume>, val history: List<MediaItem>,
        val uncertain: Set<String>, val ambiguous: Set<String>)

    @Volatile var latest: Frame? = null
        private set
    @Volatile private var catalog: Inventory? = null
    @Volatile private var legacy = true
    private val changes = ArrayBlockingQueue<Unit>(1)
    private val inventories = ArrayBlockingQueue<Unit>(1)
    private val cancel = CancellationSignal()
    private val cancelInventory = CancellationSignal()
    private val detection = Thread({ runLoop(false) }, "TgPhotoLy-media-index")
    private val inventory = Thread({ runLoop(true) }, "TgPhotoLy-gallery-count")
    private val scanner = GalleryScanner(context)
    private var recovered = emptyMap<String, String>()

    fun start() {
        legacy = db.hasLegacyGalleryKeys()
        detection.start()
        inventory.start()
    }

    fun refresh(inventory: Boolean = false) {
        changes.offer(Unit)
        if (inventory) inventories.offer(Unit)
    }

    private fun runLoop(counting: Boolean) {
        val signal = if (counting) cancelInventory else cancel
        val wake = if (counting) inventories else changes
        if (counting) android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        val lock = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, if (counting) "TgPhotoLy:inventory" else "TgPhotoLy:media-index")
        lock.setReferenceCounted(false)
        try {
            while (!signal.isCanceled) {
                lock.acquire(120_000L)
                val delay = try {
                    if (counting) updateCatalog() else discover()
                    if (counting) 120_000L else 10_000L
                } catch (_: SQLiteException) {
                    report("[MEDIA-INDEX] 相册目录或本地记录暂不可读，5 秒后重新检测。")
                    5_000L
                } finally {
                    if (lock.isHeld) lock.release()
                }
                wake.poll(delay, TimeUnit.MILLISECONDS)
            }
        } catch (error: Exception) {
            if (!signal.isCanceled && error !is InterruptedException) fatal(error)
        }
    }

    // 常规实时任务只查询总行数。只有迁移旧账本、恢复混合任务或核对重建索引才逐条盘点。
    private fun updateCatalog() {
        val scope = boundary.snapshot(context)
        val result = if (!includeHistory && !legacy && scope.recoveredVolumes.isEmpty()) {
            Inventory(scanner.countVolumes(cancelInventory), emptyList(), emptySet(), emptySet())
        } else {
            val full = scanner.scanRealtime(cancelInventory, cancelInventory::throwIfCanceled, null)
            val ambiguous = if (legacy) db.reconcileGalleryKeys(full, scope) else emptySet()
            if (legacy && full.complete) legacy = db.hasLegacyGalleryKeys()
            val history = ArrayList<MediaItem>()
            val uncertain = ambiguous.toMutableSet()
            for (item in full.items) {
                cancelInventory.throwIfCanceled()
                when (scope.classify(item)) {
                    RealtimeMediaScope.HISTORY -> if (includeHistory && item.id !in ambiguous) history.add(item)
                    RealtimeMediaScope.UNVERIFIED -> uncertain.add(item.id)
                    RealtimeMediaScope.LIVE -> Unit
                }
            }
            Inventory(full.volumes, history, uncertain, ambiguous)
        }
        if (catalog != result) {
            catalog = result
            changes.offer(Unit)
        }
    }

    private fun discover() {
        val scope = boundary.snapshot(context)
        if (recovered != scope.recoveredVolumes) {
            recovered = scope.recoveredVolumes
            inventories.offer(Unit)
        }
        val result = scanner.scanRealtime(cancel, cancel::throwIfCanceled, scope)
        val counts = catalog
        // 旧版混合队列首次恢复时先确定历史顺序；今日版的独立实时队列直接交付。
        if (includeHistory && counts == null) return
        val ambiguous = if (legacy) db.reconcileGalleryKeys(result, scope) + counts?.ambiguous.orEmpty()
            else emptySet()
        val (live, uncertain, backfillCount) = scope.realtimeCandidates(
            result.items, ambiguous, counts?.uncertain.orEmpty(), cancel::throwIfCanceled)
        val mounted = result.volumes.mapTo(HashSet()) { it.name }
        val items = if (!includeHistory) live else {
            val old = counts?.history.orEmpty().filter {
                it.uri.pathSegments.first() in mounted && scope.classify(it) == RealtimeMediaScope.HISTORY
            }
            (old + live).sortedWith(galleryOrder)
        }
        val byVolume = counts?.volumes.orEmpty().associateBy { it.name }
        val totals = result.volumes.map { byVolume[it.name] ?: it }
        val gallery = GalleryScan(items, totals, false, result.unavailable)
        val previous = latest
        if (previous == null || previous.gallery != gallery || previous.ambiguous != ambiguous ||
            previous.live != live || previous.uncertain != uncertain || previous.backfillCount != backfillCount) {
            val liveVersion = if (previous == null) 1L else if (previous.live == live) previous.liveVersion
                else previous.liveVersion + 1L
            val frame = Frame(gallery, scope, ambiguous, live, uncertain, liveVersion, backfillCount)
            synchronized(publicationLock) { latest = frame }
            publish(frame)
            if (!includeHistory && !legacy && recovered.isEmpty() && previous?.live != live) inventories.offer(Unit)
        }
    }

    override fun close() {
        cancel.cancel()
        cancelInventory.cancel()
        detection.interrupt()
        inventory.interrupt()
        var interrupted = Thread.interrupted()
        for (thread in listOf(detection, inventory)) {
            while (thread.isAlive) {
                try { thread.join() } catch (_: InterruptedException) { interrupted = true }
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}
