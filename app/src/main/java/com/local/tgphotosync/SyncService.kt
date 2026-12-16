package com.local.tgphotosync

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.database.sqlite.SQLiteAccessPermException
import android.database.sqlite.SQLiteCantOpenDatabaseException
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteDatatypeMismatchException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteMisuseException
import android.database.sqlite.SQLiteReadOnlyDatabaseException
import android.database.sqlite.SQLiteTableLockedException
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.PowerManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal data class SyncSnapshot(
    val status: String = "未运行", val detail: String = "等待启动",
    val uploaded: Int = 0, val skipped: Int = 0, val failed: Int = 0, val total: Int = 0,
    val running: Boolean = false, val scanned: Boolean = false,
    val imageCount: Int = 0, val videoCount: Int = 0,
    val volumeSummary: String = "", val scanComplete: Boolean = false, val filtered: Int = 0,
    val mode: SyncMode? = null,
    val realtimeStartedAtElapsedMs: Long? = null,
    val realtimeUploadedImages: Int = 0,
    val realtimeUploadedVideos: Int = 0,
    val realtimeScanSummary: String = "",
    val backfillCount: Int = 0,
    val pendingReviewTargets: Int = 0,
    val waitingForReceiptReview: Boolean = false,
    val rejectedTargets: Int = 0,
    val connectionWait: String? = null,
    val queueHead: MediaQueueTrace? = null,
    val targetHeads: Map<String, MediaQueueTrace> = emptyMap()
) {
    val displayStatus: String get() = if (connectionWait != null) "等待网络" else status
    val displayDetail: String get() = connectionWait ?: detail
    val queueHeadReason: String? get() = queueHead?.description(connectionWait, SystemClock.elapsedRealtime())
    fun targetQueueDetails(context: Context): String? {
        if (targetHeads.size < 2) return null
        val now = SystemClock.elapsedRealtime()
        return targetHeads.entries.joinToString("\n") { (target, head) ->
            "${context.savedForwardingTargetLabel(target)} · ${head.description(connectionWait, now)}"
        }
    }
}

class SyncService : BackupForegroundService() {
    companion object {
        internal fun interface SnapshotListener {
            fun onSnapshotChanged(snapshot: SyncSnapshot)
        }

        internal const val CHANNEL = "tg_photo_sync_channel"
        internal const val ACTION_RESUME_AFTER_BOOT = "com.local.tgphotosync.RESUME_AFTER_BOOT"
        internal const val ACTION_START_REALTIME = "com.local.tgphotosync.START_REALTIME"
        private const val ACTION_PAUSE = "com.local.tgphotosync.PAUSE"
        private const val ACTION_END_HISTORY_PRIORITY = "com.local.tgphotosync.END_HISTORY_PRIORITY"
        private const val NOTIFICATION = 1001
        private const val FAILURE_NOTIFICATION = 1002
        const val EXTRA_SHOW_LOG = "com.local.tgphotosync.SHOW_LOG"
        const val EXTRA_LOG_SCOPE = "com.local.tgphotosync.LOG_SCOPE"
        const val EXTRA_LOG_PENDING = "com.local.tgphotosync.LOG_PENDING"
        const val EXTRA_REJECTED_TARGET = "com.local.tgphotosync.REJECTED_TARGET"
        const val EXTRA_REJECTED_TOKEN = "com.local.tgphotosync.REJECTED_TOKEN"
        private const val WAKE_WINDOW_MS = 15 * 60_000L
        private const val MAX_PERSIST_RETRIES = 12
        private val queue = Executors.newSingleThreadExecutor()
        private val activeSessions = AtomicInteger()
        private val startLock = Object()
        private val snapshotListeners = CopyOnWriteArraySet<SnapshotListener>()
        private val mainDispatch = Handler(Looper.getMainLooper())
        private val snapshotDispatchPending = AtomicBoolean(false)
        @Volatile internal var snapshot = SyncSnapshot()
            private set
        @Volatile private var activeService: SyncService? = null

        private val dispatchSnapshotRunnable: Runnable = object : Runnable {
            override fun run() {
                snapshotDispatchPending.set(false)
                val current = snapshot
                for (listener in snapshotListeners) {
                    runCatching { listener.onSnapshotChanged(current) }
                }
                if (snapshot !== current && snapshotDispatchPending.compareAndSet(false, true)) {
                    mainDispatch.post(this)
                }
            }
        }

        internal fun addSnapshotListener(listener: SnapshotListener) {
            snapshotListeners.add(listener)
            val current = snapshot
            if (Looper.myLooper() == Looper.getMainLooper()) {
                runCatching { listener.onSnapshotChanged(current) }
            } else {
                notifySnapshotListeners()
            }
        }

        internal fun removeSnapshotListener(listener: SnapshotListener) {
            snapshotListeners.remove(listener)
        }

        private fun notifySnapshotListeners() {
            if (snapshotListeners.isEmpty()) return
            if (snapshotDispatchPending.compareAndSet(false, true)) {
                mainDispatch.post(dispatchSnapshotRunnable)
            }
        }

        internal fun pause(context: Context) = synchronized(startLock) {
            val saved = SyncContinuity.recordPaused(context)
            val reason = if (saved) R.string.background_paused else R.string.background_pause_write_failed
            activeService?.let { service ->
                service.finishing = true
                service.stopReason = context.getString(reason)
                service.userPaused = true
            }
            if (!saved) {
                Toast.makeText(context, R.string.background_pause_write_failed, Toast.LENGTH_LONG).show()
            }
            context.stopService(Intent(context, SyncService::class.java))
        }

        internal fun pauseHistory(context: Context) = pauseMode(context, SyncMode.HISTORY_ONLY)

        /** 历史与实时同时运行、实时照片正在等待历史时为真。 */
        internal val realtimeWaitingForHistory: Boolean
            get() = snapshot.running && activeService?.sessionMode == SyncMode.COMBINED

        /** 运行中结束本次历史优先：保留已发送记录、待核对回执和失败记录，随即转入实时同步。 */
        internal fun endHistoryPriority(context: Context) {
            if (activeService == null) return
            context.startService(Intent(context, SyncService::class.java).setAction(ACTION_END_HISTORY_PRIORITY))
        }

        internal fun pauseRealtime(context: Context) = pauseMode(context, SyncMode.REALTIME_ONLY)

        private fun pauseMode(context: Context, mode: SyncMode) {
            synchronized(startLock) {
                val service = activeService ?: return
                when (service.sessionMode) {
                    mode -> pause(context)
                    SyncMode.COMBINED -> if (mode == SyncMode.HISTORY_ONLY) pause(context)
                        else service.updateMode(SyncMode.HISTORY_ONLY)
                    else -> Unit
                }
            }
        }

        internal fun awaitStoppedForRules(timeoutMs: Long): Boolean {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            synchronized(startLock) {
                while (snapshot.running || activeSessions.get() != 0) {
                    val delay = deadline - SystemClock.elapsedRealtime()
                    if (delay <= 0L) return false
                    try {
                        startLock.wait(delay)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return false
                    }
                }
                return true
            }
        }

        internal fun <T> withPausedSync(action: () -> T): T? = synchronized(startLock) {
            if (snapshot.running || activeSessions.get() != 0) null else action()
        }

        /** 录音设置变化后立即检查一次录音文件夹（按需惰性启动录音中继）。 */
        fun requestRecordingScan() {
            activeService?.wakeRecordingRelay()
        }

        fun requestGalleryScan() {
            activeService?.let { service ->
                service.liveFeed?.refresh(inventory = true)
                service.events.offer(Unit)
            }
        }

        internal fun onRealtimeEnabledChanged(enabled: Boolean) {
            activeService?.let { service ->
                service.change {
                    if (it.mode == SyncMode.HISTORY_ONLY) it
                    else it.copy(
                        realtimeStartedAtElapsedMs = if (enabled) SystemClock.elapsedRealtime() else null,
                        realtimeUploadedImages = 0, realtimeUploadedVideos = 0
                    )
                }
                LiveCapsuleNotifier.notifyWidgets(service.applicationContext, force = true)
                if (enabled) service.ensureRecordingRelayIfNeeded(force = false)?.wake()
            }
        }

        fun requestRescan() {
            activeService?.let { service ->
                service.rebuildQueue.set(true)
                service.liveFeed?.refresh()
                service.events.offer(Unit)
            }
        }
    }

    private val events = ArrayBlockingQueue<Unit>(1)
    @Volatile private var liveFeed: RealtimeGalleryFeed? = null
    @Volatile private var sessionMode: SyncMode? = null

    private fun updateMode(mode: SyncMode, historyBinding: String? = null): Boolean {
        if (finishing || stopped) return false
        if (!SyncContinuity.recordStarted(this, mode, historyBinding)) {
            finishWith("无法保存同步模式，请检查设备存储后重试")
            return false
        }
        sessionMode = mode
        change { state ->
            state.copy(mode = mode, realtimeStartedAtElapsedMs =
                if (mode != SyncMode.HISTORY_ONLY) state.realtimeStartedAtElapsedMs ?: SystemClock.elapsedRealtime() else null)
        }
        if (mode != SyncMode.HISTORY_ONLY) ensureRecordingRelayIfNeeded(force = false)?.wake()
        events.offer(Unit)
        return true
    }

    private fun endHistoryPriorityNow() = synchronized(startLock) {
        if (finishing || stopped || sessionMode != SyncMode.COMBINED) return@synchronized
        // 与历史自然完成时的切换相同：先清除历史优先标记，再转入实时；正在发送的请求照常收取回执。
        if (!SyncContinuity.recordHistoryCompleted(this)) {
            change { it.copy(detail = getString(R.string.end_history_priority_failed)) }
            notifyStatus(force = true)
            return@synchronized
        }
        if (updateMode(SyncMode.REALTIME_ONLY)) {
            change { it.copy(detail = getString(R.string.end_history_priority_done)) }
            notifyStatus(force = true)
        }
    }

    private fun requestedPhase(): SyncMode =
        if (sessionMode == SyncMode.REALTIME_ONLY) SyncMode.REALTIME_ONLY else SyncMode.HISTORY_ONLY

    private fun galleryChanged() {
        val feed = liveFeed
        if (feed != null) feed.refresh() else events.offer(Unit)
    }
    private val rebuildQueue = AtomicBoolean()
    private val rejectedTextDividers = ConcurrentHashMap.newKeySet<Pair<String, String>>()
    private val stateLock = Any()
    // Scheduler order is already oldest first (including stable tie breaking). Parallel workers update only their own row.
    private var queueItems = MediaQueueTraceIndex()
    private val workerStages = HashMap<String, MediaQueueTrace>()
    private var serverLimitUntil = 0L

    private fun publishQueueHeadLocked(): Boolean {
        if (stopped) return false
        snapshot = snapshot.copy(queueHead = queueItems.head(workerStages, serverLimitUntil),
            targetHeads = queueItems.targetHeads(workerStages, serverLimitUntil))
        return true
    }

    private fun stage(entry: RoutedItem, reason: String, connecting: Boolean = false) {
        val updated = synchronized(stateLock) {
            workerStages[entry.queueId] = MediaQueueTrace(entry.item.name, reason, connecting)
            publishQueueHeadLocked()
        }
        if (updated) notifySnapshotListeners()
    }

    private fun leaveQueue(id: String, completed: Boolean) {
        val updated = synchronized(stateLock) {
            workerStages.remove(id)
            if (completed) queueItems.remove(id)
            publishQueueHeadLocked()
        }
        if (updated) notifySnapshotListeners()
    }
    private val cancelScan = CancellationSignal()
    @Volatile private var stopped = false
    @Volatile private var finishing = false
    private var task: Future<*>? = null
    private val senders = ConcurrentHashMap.newKeySet<TelegramSender>()
    private val recentFailureNotices = HashMap<Pair<LogMediaScope, String>, Long>()
    private var nextProgressNotification = 0L
    private var lastNoticeRealtime = false
    private var registered = false
    private var networkRegistered = false
    @Volatile private var stopReason = "已停止"
    @Volatile private var userPaused = false
    private val main = Handler(Looper.getMainLooper())
    private val checkBackgroundAccess = object : Runnable {
        override fun run() {
            if (stopped) return
            BackgroundAccessReminder.check(this@SyncService)
            if (!SyncContinuity.canShowSyncNotification(this@SyncService)) {
                finishSync(getString(R.string.sync_notice_required))
                return
            }
            main.postDelayed(this, 15_000L)
        }
    }
    // 回调只向线程安全队列投递；主界面的绘制不应推迟相册事件。
    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) {
            galleryChanged()
        }
    }
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val connectionRetry by lazy {
        TelegramConnectionRetry(onWaitChanged = { detail ->
            if (snapshot.connectionWait != detail) {
                change { it.copy(connectionWait = detail) }
                notifyStatus(force = true)
            }
        }, hasNetwork = { connectivity?.activeNetwork != null })
    }
    private val wakeLock by lazy {
        runCatching {
            getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TgPhotoLy:upload")
                ?.apply { setReferenceCounted(false) }
        }.getOrNull()
    }
    private val wakeLockGuard = Any()
    private var wakeHolders = 0
    private var wakeRenewAt = 0L
    @Volatile private var startedAtWallMs = 0L

    private fun acquireWakeLock() {
        val wl = wakeLock ?: return
        synchronized(wakeLockGuard) {
            wakeHolders++
            val now = SystemClock.elapsedRealtime()
            if (!wl.isHeld || now >= wakeRenewAt) {
                runCatching { wl.acquire(WAKE_WINDOW_MS) }
                wakeRenewAt = now + WAKE_WINDOW_MS / 2
            }
        }
    }

    private fun renewWakeLock() {
        val wl = wakeLock ?: return
        synchronized(wakeLockGuard) {
            if (wakeHolders <= 0) return
            val now = SystemClock.elapsedRealtime()
            if (now >= wakeRenewAt) {
                runCatching { wl.acquire(WAKE_WINDOW_MS) }
                wakeRenewAt = now + WAKE_WINDOW_MS / 2
            }
        }
    }

    private fun releaseWakeLock() {
        val wl = wakeLock ?: return
        synchronized(wakeLockGuard) {
            if (wakeHolders > 0) wakeHolders--
            if (wakeHolders == 0 && wl.isHeld) {
                runCatching { wl.release() }
                wakeRenewAt = 0L
            }
        }
    }

    private fun forceReleaseWakeLock() {
        val wl = wakeLock ?: return
        synchronized(wakeLockGuard) {
            wakeHolders = 0
            wakeRenewAt = 0L
            if (wl.isHeld) runCatching { wl.release() }
        }
    }
    @Volatile private var catchUpBefore = System.currentTimeMillis() / 1000L
    private val connectionGeneration = AtomicLong()
    private val networkObserver = object : ConnectivityManager.NetworkCallback() {
        @Volatile var wasOffline = false

        override fun onLost(network: Network) { wasOffline = true }

        override fun onAvailable(network: Network) {
            if (!stopped) {
                // DATE_ADDED 仅精确到秒，恢复连接当秒也包含断网期间入库的文件。
                if (wasOffline) {
                    catchUpBefore = System.currentTimeMillis() / 1000L + 1
                    connectionGeneration.incrementAndGet()
                }
                wasOffline = false
                connectionRetry.retryNow()
                events.offer(Unit)
            }
        }
    }
    private val mediaReader by lazy { StableMediaReader(applicationContext) }

    // 超限视频压缩期间让路：只登记在这里，不占用发送通道。键为队列编号。
    @Volatile private var compressAttached = false
    // 实时录音发送，与相册队列分开运行，按需惰性启动。
    private val recordingRelayLock = Any()
    @Volatile private var recordingRelay: RecordingRelay? = null
    private val compressingEntries = ConcurrentHashMap<String, RoutedItem>()
    private val compressDeferredMarked = ConcurrentHashMap.newKeySet<String>()

    private fun ensureRecordingRelayIfNeeded(force: Boolean = false): RecordingRelay? {
        if (stopped || finishing) return null
        recordingRelay?.let { return it }
        if (!force && !RecordingAccess.anyEnabled(this) && SharedRecordings.files(this).isEmpty()) return null
        return synchronized(recordingRelayLock) {
            if (stopped || finishing) return@synchronized null
            recordingRelay ?: RecordingRelay(this, { connectionRetry }) {
                !stopped && !finishing && snapshot.running && sessionMode != SyncMode.HISTORY_ONLY &&
                    RealtimeSyncSettings.load(this).enabled
            }.also {
                recordingRelay = it
                it.start()
            }
        }
    }

    private fun wakeRecordingRelay() {
        ensureRecordingRelayIfNeeded(force = true)?.wake()
    }

    private fun compressionStatus(entry: RoutedItem): CompressStatus? =
        if (compressAttached && entry.liveSlot != null && VideoCompressPolicy.applies(entry.item))
            VideoCompressWorkshop.status(this, entry.item) else null

    /** 压缩未完成时返回 true：本件暂离发送队列，同一接收方的后续照片照常发送。 */
    private fun yieldsForCompression(db: SyncDbHelper, entry: RoutedItem): Boolean {
        val status = compressionStatus(entry) ?: return false
        if (status.stage == CompressStage.UNAVAILABLE) {
            compressingEntries.remove(entry.queueId)
            return false
        }
        if (compressDeferredMarked.add(entry.queueId)) {
            try {
                db.markCompressDeferred(entry.item.id, checkNotNull(entry.channelKey))
            } catch (_: SQLiteException) {
                // 无法登记让路时保持原顺序，避免压好后被判为发现过晚。
                compressDeferredMarked.remove(entry.queueId)
                return false
            }
        }
        if (status.stage == CompressStage.READY) {
            compressingEntries.remove(entry.queueId)
            return false
        }
        compressingEntries[entry.queueId] = entry
        stage(entry, status.describe())
        return true
    }

    /** 压缩车间进度变化：只更新说明；完成或放弃压缩时唤醒调度，让该视频重新排队。 */
    private fun onCompressionChanged() {
        if (stopped) return
        var wake = false
        for (entry in compressingEntries.values) {
            val status = VideoCompressWorkshop.status(this, entry.item)
            if (status.stage == CompressStage.READY || status.stage == CompressStage.UNAVAILABLE) {
                compressingEntries.remove(entry.queueId)
                wake = true
            } else {
                stage(entry, status.describe())
            }
        }
        if (wake) events.offer(Unit)
    }

    private fun releaseCompressedIfUnused(db: SyncDbHelper, entry: RoutedItem) {
        compressingEntries.remove(entry.queueId)
        compressDeferredMarked.remove(entry.queueId)
        if (!VideoCompressPolicy.applies(entry.item)) return
        val key = entry.channelKey
        try {
            if (key == null || !db.hasOtherLiveRecipients(entry.item.id, key)) {
                VideoCompressWorkshop.release(this, entry.item)
            }
        } catch (_: SQLiteException) {
            // 保留文件，由车间定期清理。
        }
    }
    private val mediaAnnotations by lazy { MediaAnnotations(applicationContext) }

    override fun onCreate() {
        super.onCreate()
        SyncContinuity.ensureSyncNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE) {
            userPaused = true
            return finishSync(getString(R.string.background_paused))
        }
        if (intent?.action == ACTION_END_HISTORY_PRIORITY) {
            val hasTask = synchronized(startLock) { task != null }
            if (!hasTask) {
                // 服务已结束时，通知按钮不再有效；不新建同步任务。
                stopSelf(startId)
                return START_NOT_STICKY
            }
            endHistoryPriorityNow()
            return START_STICKY
        }
        val alreadyRunning = synchronized(startLock) { task != null }
        if (alreadyRunning) {
            val requested = when {
                intent == null -> return START_STICKY
                intent.action == ACTION_START_REALTIME -> SyncMode.REALTIME_ONLY
                intent.action == null -> SyncMode.HISTORY_ONLY
                else -> return START_STICKY
            }
            synchronized(startLock) {
                val current = sessionMode
                if (!finishing && current != null && current != requested && current != SyncMode.COMBINED) {
                    val config = try {
                        requested.startupConfig(this, restoring = false)
                    } catch (error: IllegalArgumentException) {
                        change { it.copy(detail = error.message.orEmpty()) }
                        return START_STICKY
                    }
                    val historyBinding = if (requested == SyncMode.HISTORY_ONLY) {
                        val rules = try { SyncRulesStore.load(this) } catch (_: IllegalStateException) {
                            change { it.copy(detail = getString(R.string.dashboard_rules_invalid)) }
                            return START_STICKY
                        }
                        SyncContinuity.historyPassBinding(config, rules)
                    } else null
                    // 任务可能仍在长时间等待上一个文件的回执；模式入口不能等工作线程下一轮才出现。
                    if (updateMode(SyncMode.COMBINED, historyBinding)) notifyStatus(force = true)
                }
            }
            return START_STICKY
        }
        val afterBoot = intent?.action == ACTION_RESUME_AFTER_BOOT
        try {
            startForeground(NOTIFICATION, notification("正在检查同步条件"))
        } catch (_: IllegalStateException) {
            return finishSync(getString(R.string.sync_start_unavailable), deferBoot = afterBoot)
        } catch (_: SecurityException) {
            return finishSync(getString(R.string.sync_start_unavailable), deferBoot = afterBoot)
        }
        val restoring = afterBoot || intent == null
        if (!SyncContinuity.canShowSyncNotification(this)) {
            return finishSync(getString(R.string.sync_notice_required), deferBoot = afterBoot)
        }
        if (afterBoot && (!SyncContinuity.mayResumeAfterBoot(this) || !SyncContinuity.noticeRequirementMet(this) ||
                SyncContinuity.isBackgroundRestricted(this) == true)
        ) {
            BackgroundAccessReminder.check(this)
            return finishSync(getString(R.string.background_paused), deferBoot = true)
        }
        val requestedMode = when {
            afterBoot -> SyncContinuity.restoreMode(this, legacyBoot = true)
            intent == null -> SyncContinuity.restoreMode(this)
            intent.action == ACTION_START_REALTIME -> SyncMode.REALTIME_ONLY
            intent.action == null -> SyncMode.HISTORY_ONLY
            else -> return finishSync("无法识别同步请求，请从应用内重新开始")
        } ?: return finishSync("无法确认上次同步模式，请手动重新启动")
        if (restoring && requestedMode != SyncMode.HISTORY_ONLY && !SyncContinuity.mayRestoreLiveAuthorization(this)) {
            return finishSync("实时接收方或来源已改变，请在主页确认后重新开启。")
        }
        if (!MainActivity.hasFullMediaAccess(this)) {
            BackgroundAccessReminder.check(this)
            return finishSync("需要完整相册读取权限", deferBoot = afterBoot)
        }
        synchronized(startLock) {
            if (task != null) return START_STICKY
            val config = try {
                requestedMode.startupConfig(this, restoring = restoring)
            } catch (error: IllegalArgumentException) {
                return finishSync(
                    error.message ?: "请核验并保存转发方向",
                    deferBoot = afterBoot && SyncContinuity.hasUnavailableToken(this, requestedMode)
                )
            }
            val rules = try { SyncRulesStore.load(this) } catch (_: IllegalStateException) {
                return finishSync(getString(R.string.dashboard_rules_invalid))
            }
            val unfinished = SyncContinuity.unfinishedHistory(this)
            val resumeHistory = requestedMode == SyncMode.REALTIME_ONLY && unfinished != null
            val mode = if (resumeHistory) SyncMode.COMBINED else requestedMode
            val historyConfig = if (resumeHistory) {
                SyncContinuity.historyResumeIssue(this)?.let {
                    return finishSync(
                        it,
                        deferBoot = afterBoot && SyncContinuity.hasUnavailableToken(this, SyncMode.HISTORY_ONLY)
                    )
                }
                try { SyncMode.HISTORY_ONLY.startupConfig(this, restoring = true) }
                catch (_: IllegalArgumentException) {
                    return finishSync(
                        "上次历史相册同步尚未完成，请先核验历史转发方向。",
                        deferBoot = afterBoot && SyncContinuity.hasUnavailableToken(this, SyncMode.HISTORY_ONLY)
                    )
                }
            } else config.takeUnless { mode == SyncMode.REALTIME_ONLY }
            val historyBinding = historyConfig?.let { SyncContinuity.historyPassBinding(it, rules) }
            if (restoring && unfinished != null && historyBinding != null && historyBinding != unfinished) {
                return finishSync("上次历史相册同步尚未完成，配置已变化。请从历史相册页面重新开始。")
            }
            val realtimeEnabled = mode != SyncMode.HISTORY_ONLY && RealtimeSyncSettings.load(this).enabled
            if (mode == SyncMode.REALTIME_ONLY && !realtimeEnabled) {
                return finishSync(getString(R.string.realtime_sync_paused))
            }
            // 只为已通过启动检查的任务订阅相册，先订阅再扫描以免漏掉新增项。
            try {
                contentResolver.registerContentObserver(Uri.parse("content://media"), true, observer)
            } catch (_: SecurityException) {
                return finishSync("需要完整相册读取权限", deferBoot = afterBoot)
            }
            registered = true
            if (!SyncContinuity.recordStarted(this, mode, historyBinding)) {
                return finishSync("无法保存同步模式，请检查设备存储后重试")
            }
            sessionMode = mode
            startedAtWallMs = System.currentTimeMillis()
            synchronized(stateLock) {
                snapshot = SyncSnapshot(status = "正在扫描相册",
                    detail = if (mode == SyncMode.REALTIME_ONLY) "正在检查相册新增" else "按保存时间从旧到新同步",
                    running = true, mode = mode,
                    realtimeStartedAtElapsedMs = if (realtimeEnabled) SystemClock.elapsedRealtime() else null)
            }
            activeService = this
            VideoCompressWorkshop.attach(this, ::onCompressionChanged)
            compressAttached = true
            task = queue.submit {
                activeSessions.incrementAndGet()
                try {
                    checkActive()
                    runSession(SyncDbHelper.shared(applicationContext), rules, restoring)
                } catch (_: InterruptedException) {
                    // 正常停止，尚未确认的媒体留到下次处理。
                } catch (_: SecurityException) {
                    finishWith("[MEDIA-PERMISSION] 相册读取权限已变化，请重新授权", remindAboutAccess = true)
                } catch (_: SQLiteException) {
                    finishWith("[SYNC-DB] 同步已暂停。无法读取或保存本地进度，请检查手机存储空间后重试。")
                } catch (_: Exception) {
                    finishWith("[SYNC-INTERNAL] 同步遇到内部错误并已暂停。请重开应用后重试。")
                } finally {
                    synchronized(startLock) {
                        activeSessions.decrementAndGet()
                        startLock.notifyAll()
                    }
                }
            }
        }
        notifySnapshotListeners()
        try {
            val conn = connectivity
            if (conn != null) {
                networkObserver.wasOffline = conn.activeNetwork == null
                conn.registerDefaultNetworkCallback(networkObserver)
                networkRegistered = true
            }
        } catch (_: RuntimeException) {
            // 系统回调不可用时保留发送队列自身的重试。
        }
        ensureRecordingRelayIfNeeded(force = false)
        runCatching { manager?.notify(NOTIFICATION, notification(snapshot.status)) }
        LiveCapsuleNotifier.notifyWidgets(applicationContext, force = true)
        lastNoticeRealtime = sessionMode == SyncMode.REALTIME_ONLY
        main.post(checkBackgroundAccess)
        events.offer(Unit)
        return START_STICKY
    }

    private fun finishWith(reason: String, remindAboutAccess: Boolean = false) {
        finishing = true
        main.post {
            if (!stopped) {
                if (remindAboutAccess) BackgroundAccessReminder.check(this)
                finishSync(reason)
            }
        }
    }

    private fun finishSync(reason: String, deferBoot: Boolean = false): Int {
        finishing = true
        stopReason = if (deferBoot) {
            SyncContinuity.deferBootResume(this)
            reason
        } else if (SyncContinuity.recordPaused(this)) reason else getString(R.string.background_pause_write_failed)
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onDataSyncTimeout() {
        finishing = true
        senders.forEach { it.cancel() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        finishSync(getString(R.string.sync_system_timeout))
    }

    private data class RoutedItem(
        val item: MediaItem, val local: LocalDateTime, val target: String?, val channelKey: String?,
        val realtimeRevision: Long?,
        val logScope: LogMediaScope, val historyObservation: Long?, val review: GalleryReviewRequest? = null,
        val targetScoped: Boolean = false, val queuedAtResume: Boolean = false,
        val liveSlot: LiveQueueSlot? = null
    ) {
        val queueId: String get() = if (targetScoped) "${item.id}:$channelKey" else item.id
    }

    private val liveOrder = compareBy<RoutedItem> { checkNotNull(it.liveSlot).modified }
        .thenBy { checkNotNull(it.liveSlot).rowId }.thenBy { it.item.id }
    // 队首发布与第一字节记次共用一把锁。一个快照中的同目标工作本来就按顺序执行。
    private val liveOrderLock = Object()
    private class LiveOrderSnapshot(sorted: List<RoutedItem>, holds: DeliveryHolds, val liveVersion: Long) {
        private val lanes = HashMap<String, LinkedHashMap<String, RoutedItem>>()
        private val held = HashMap<Pair<String, String>, MediaItem>()
        init {
            for (e in sorted) {
                val key = checkNotNull(e.channelKey)
                // 写首块前本次请求已建立检查点。仍在扫描结果中的原件并未因此离队。
                if (holds.hasHold(e.item.id, key)) held[key to e.item.id] = e.item
                else lanes.getOrPut(key) { LinkedHashMap() }[e.item.id] = e
            }
        }

        fun stillIncludes(entry: RoutedItem): Boolean {
            val key = checkNotNull(entry.channelKey)
            return (lanes[key]?.get(entry.item.id)?.item ?: held[key to entry.item.id]) == entry.item
        }

        fun hasNewPredecessor(entry: RoutedItem, previous: LiveOrderSnapshot, order: Comparator<RoutedItem>): Boolean {
            val key = checkNotNull(entry.channelKey)
            val original = previous.lanes[key]
            for ((id, candidate) in lanes[key].orEmpty()) {
                if (order.compare(candidate, entry) >= 0) break
                // 此工作批次原本就排在前面的项已经处理过，旧快照可能暂时还显示它们。
                val earlier = original?.get(id) ?: return true
                if (order.compare(earlier, entry) >= 0) return true
            }
            return false
        }
    }
    private var liveOrderSnapshot: LiveOrderSnapshot? = null
    private class EarlierLiveItemQueued : InterruptedException()

    // 扫描线程已发现新件时，等调度线程把这一批按来源和目标排好。超时即让位，不占用发送次数。
    private fun awaitLiveOrder() = synchronized(liveOrderLock) {
        val required = liveFeed?.latest?.liveVersion ?: throw SyncPhaseChanged()
        val deadline = SystemClock.elapsedRealtime() + 2_000L
        while (checkNotNull(liveOrderSnapshot).liveVersion < required) {
            checkActive()
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) throw EarlierLiveItemQueued()
            events.offer(Unit)
            liveOrderLock.wait(remaining)
        }
    }

    private class DividerTargetRejected(val failure: MediaFailure) : Exception(failure)
    private class RetryGalleryConnection(val issue: UploadIssue, val stage: UploadLogStage = UploadLogStage.CONNECT) : Exception()

    private class RealtimeRouteChanged : InterruptedException()
    private class GalleryReviewChanged : InterruptedException()
    private class SyncPhaseChanged : InterruptedException()
    private enum class PhaseResult { CHANGED, HISTORY_FINISHED, HISTORY_WAITING }

    // 只有调度线程维护此表。已结束的任务在下一次读取账本之前回收，避免重复发送。
    private data class ActiveUpload(val target: String?, val exclusive: Boolean,
        val ids: Set<String>, val task: FutureTask<Unit>)

    internal class DeliveryHolds(
        attempts: List<SyncDbHelper.HeldMedia>, activeChannels: Set<String>, hasAliases: Boolean
    ) {
        // 不明确的回执只保留本件。别名和旧版归档成员不能辨别两个接收方时，
        // 对这同一件跨目标防重；不影响任何其他照片或视频。
        private val pairs = ConcurrentHashMap.newKeySet<Pair<String, String>>()
        private val retries = mutableMapOf<Pair<String, String>, Long>()
        private val legacyMedia = ConcurrentHashMap<String, String>()
        private val relevant = ConcurrentHashMap.newKeySet<String>()
        init {
            for (attempt in attempts) {
                if (attempt.retryId != null && attempt.channelKey in activeChannels) {
                    retries[attempt.mediaId to attempt.channelKey] = attempt.retryId
                    if (!attempt.targetScoped) legacyMedia[attempt.mediaId] = attempt.channelKey
                    continue
                }
                pairs.add(attempt.mediaId to attempt.channelKey)
                if (!attempt.targetScoped || !attempt.numericTarget || hasAliases) {
                    legacyMedia[attempt.mediaId] = attempt.channelKey
                }
                if (hasAliases || !attempt.numericTarget || attempt.channelKey in activeChannels)
                    relevant.add(attempt.channelKey)
            }
        }
        val count: Int get() = relevant.size

        fun blocks(mediaId: String, channelKey: String?): Boolean {
            if (retryId(mediaId, channelKey) != null) return false
            legacyMedia[mediaId]?.let { relevant.add(it) }
            return hasHold(mediaId, channelKey)
        }

        fun retryId(mediaId: String, channelKey: String?): Long? = channelKey?.let { retries[mediaId to it] }

        fun hasHold(mediaId: String, channelKey: String?): Boolean = retryId(mediaId, channelKey) == null &&
            (hasLegacyAttempt(mediaId) || (channelKey != null && (mediaId to channelKey) in pairs))

        fun hasLegacyAttempt(mediaId: String): Boolean = legacyMedia.containsKey(mediaId)

        fun hold(mediaId: String, channelKey: String, targetScoped: Boolean = false) {
            pairs.add(mediaId to channelKey)
            relevant.add(channelKey)
            if (!targetScoped) legacyMedia[mediaId] = channelKey
        }
    }

    internal data class ChangingFile(val attempts: Int, val retryAt: Long, val target: String? = null,
        val waitingForNetwork: Long? = null) {
        fun onConnectionChange(generation: Long): ChangingFile =
            if (waitingForNetwork != null && generation > waitingForNetwork) copy(retryAt = 0L, waitingForNetwork = null)
            else this

        companion object {
            private val delaysMs = longArrayOf(2_000L, 6_000L, 18_000L)

            fun canWaitForChange(failureCode: String) =
                failureCode == "MEDIA-CHANGED" || failureCode == "MEDIA-EMPTY" || failureCode == "MEDIA-READ"

            fun next(previous: ChangingFile?, failureCode: String, now: Long): ChangingFile? {
                if (failureCode == "MEDIA-CORRUPT" || failureCode == "MEDIA-INCOMPLETE") {
                    // 只重新读取一次，尚未发送到网络，不消耗上传次数。
                    return if (previous == null) ChangingFile(1, now + 2_000L) else null
                }
                if (!canWaitForChange(failureCode)) return null
                val attempts = previous?.attempts ?: 0
                val delay = delaysMs.getOrNull(attempts) ?: return null
                return ChangingFile(attempts + 1, now + delay)
            }

            fun afterNetworkError(previous: ChangingFile?, now: Long): ChangingFile {
                val attempts = (previous?.attempts ?: 0).coerceAtMost(4)
                return ChangingFile(attempts + 1, now + (5_000L shl attempts).coerceAtMost(60_000L))
            }
        }
    }

    private fun runSession(db: SyncDbHelper, rules: SyncRules, restoring: Boolean) {
        persist { db.describeInterruptedDeliveries() }
        var resume = restoring
        while (true) {
            checkActive()
            val phase = requestedPhase()
            val config = try { phase.startupConfig(this, resume) } catch (error: IllegalArgumentException) {
                finishWith(error.message ?: getString(R.string.realtime_target_required))
                return
            }
            if (phase == SyncMode.HISTORY_ONLY &&
                SyncContinuity.unfinishedHistory(this) != SyncContinuity.historyPassBinding(config, rules)) {
                finishWith("历史转发方向或规则已变化，请从历史相册页面重新开始。")
                return
            }
            change { it.copy(scanned = false, scanComplete = false, uploaded = 0, skipped = 0,
                total = 0, failed = 0, filtered = 0, pendingReviewTargets = 0, waitingForReceiptReview = false) }
            events.offer(Unit)
            val result = sync(db, config, rules, phase, resume)
            checkActive()
            synchronized(startLock) {
                if (result != PhaseResult.CHANGED && requestedPhase() == phase) {
                    if (result == PhaseResult.HISTORY_FINISHED && !SyncContinuity.recordHistoryCompleted(this)) {
                        finishWith(getString(R.string.background_pause_write_failed))
                        return
                    }
                    if (sessionMode == SyncMode.COMBINED && result == PhaseResult.HISTORY_FINISHED) {
                        if (!updateMode(SyncMode.REALTIME_ONLY)) return
                        resume = false
                    } else if (sessionMode != SyncMode.COMBINED) {
                        finishWith(snapshot.status)
                        return
                    }
                }
            }
        }
    }

    private fun sync(db: SyncDbHelper, config: SyncConfig, rules: SyncRules, mode: SyncMode, restoring: Boolean): PhaseResult {
        val historyOnly = mode == SyncMode.HISTORY_ONLY
        val realtimeOnly = mode == SyncMode.REALTIME_ONLY
        val boundary = try { RealtimeMediaBoundary.loadOrCapture(this) } catch (_: IllegalStateException) { null }
        if (boundary == null) {
            finishWith(getString(R.string.sync_boundary_error))
            return PhaseResult.CHANGED
        }
        val scanner = GalleryScanner(this)
        rejectedTextDividers.clear()
        val changing = ConcurrentHashMap<String, ChangingFile>()
        val networkRetries = ConcurrentHashMap<String, ChangingFile>()
        var observedConnection = connectionGeneration.get()
        val blocked = ConcurrentHashMap<String, String>()
        val authProblem = AtomicReference<String?>(null)
        val workers = Executors.newFixedThreadPool(rules.maxChannels)
        val completion = ExecutorCompletionService<Unit>(workers)
        val activeUploads = mutableListOf<ActiveUpload>()
        val rate = TelegramRateGate(this)
        val discovery = MediaTraceDiscovery(db)
        val historyObservations = HashMap<String, Long>()
        val settleDeadlines = HashMap<String, Long>()
        fun settleRemaining(entry: RoutedItem, now: Long): Long {
            if (!entry.item.image) return 0
            val firstSeen = entry.liveSlot?.discovered ?: return 0
            val deadline = settleDeadlines.getOrPut(entry.item.id) {
                val age = (System.currentTimeMillis() - firstSeen).coerceIn(0L, LIVE_IMAGE_SETTLE_MS)
                now + LIVE_IMAGE_SETTLE_MS - age
            }
            return (deadline - now).coerceAtLeast(0L)
        }
        var resumeBacklog: Set<String>? = null
        val historicalKeys = config.channels.filterKeys { config.unified || it != "default" }
            .values.associateWith(::telegramChannelKey)
        OriginalMediaStage.prune(cacheDir)
        var lastRealtimeTargets = emptySet<String>()
        var lastRealtimeRevision: Long? = null
        var retryAt = Long.MAX_VALUE
        var nextReadRecovery = 0L
        var checkedFinalHistoryChange = false
        var checkedHistoryReads = false
        val feed = if (!historyOnly) RealtimeGalleryFeed(this, db, boundary, includeHistory = false, { frame ->
            discovery.observeLive(frame.live)
            val images = frame.live.count { it.image }
            val zone = ZoneId.systemDefault()
            val routes = LiveForwardRoutes.photoRoutes(this, restoring)
            val excluded = frame.live.count {
                val year = Instant.ofEpochSecond(it.savedSecondOr(System.currentTimeMillis() / 1000)).atZone(zone).year
                !rules.allows(year, it.image, screenshot = false) || routes.targetsFor(it.origin, year).isEmpty()
            }
            val summary = getString(R.string.realtime_scan_summary, images, frame.live.size - images, excluded, frame.uncertain)
            change { it.copy(scanned = true, total = if (realtimeOnly) frame.live.size else it.total, realtimeScanSummary = summary,
                backfillCount = frame.backfillCount,
                imageCount = frame.gallery.volumes.sumOf { v -> v.images },
                videoCount = frame.gallery.volumes.sumOf { v -> v.videos }) }
            notifyStatus(force = true)
            events.offer(Unit)
        }, { message -> change { it.copy(detail = message) }; notifyStatus(force = true) }, { error ->
            finishWith(if (error is SecurityException) "[MEDIA-PERMISSION] 请检查完整相册权限。"
                else "[MEDIA-INDEX] 实时检测中断，请重新开启同步。")
        }, publicationLock = liveOrderLock) else null
        liveFeed = feed
        try {
            feed?.start()
            while (true) {
                val signaled = if (retryAt == Long.MAX_VALUE) {
                    events.take()
                    true
                } else {
                    val untilRetry = (retryAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                    events.poll(untilRetry, TimeUnit.MILLISECONDS) != null
                }
                checkActive()
                val finished = activeUploads.filter { it.task.isDone }
                finished.forEach {
                    try { it.task.get() } catch (e: ExecutionException) { throw e.cause ?: e }
                }
                activeUploads.removeAll(finished.toSet())
                if (requestedPhase() != mode) {
                    if (activeUploads.isEmpty()) return PhaseResult.CHANGED
                    retryAt = Long.MAX_VALUE
                    continue
                }
                val frame = feed?.latest
                if (feed != null && frame == null) continue
                if (!signaled && SystemClock.elapsedRealtime() < retryAt) continue
                if (authProblem.get() != null) {
                    change { it.copy(detail = authProblem.get().orEmpty()) }
                    finishWith("请检查机器人令牌")
                    return PhaseResult.CHANGED
                }
                if (rebuildQueue.getAndSet(false)) {
                    changing.clear()
                    networkRetries.clear()
                    rejectedTextDividers.clear()
                    blocked.clear()
                }
                val currentConnection = connectionGeneration.get()
                if (currentConnection != observedConnection) {
                    // 连接恢复只提前唤醒断网前等待建连的项目，保留补发标识及服务端限流时间。
                    observedConnection = currentConnection
                    networkRetries.replaceAll { _, retry -> retry.onConnectionChange(currentConnection) }
                }
                acquireWakeLock()
                try {
                    if (!MainActivity.hasFullMediaAccess(this)) throw SecurityException()
                    val realtime = RealtimeSyncSettings.load(this)
                    val liveRoutes = if (realtimeOnly && config.token == ForwardingRoutes.botToken(this))
                        LiveForwardRoutes.photoRoutes(this, restoring) else null
                    val liveTargets = liveRoutes?.targets.orEmpty()
                    if (lastRealtimeTargets != liveTargets || lastRealtimeRevision != liveRoutes?.revision) {
                        lastRealtimeTargets.forEach(blocked::remove)
                        lastRealtimeTargets = liveTargets
                        lastRealtimeRevision = liveRoutes?.revision
                    }
                    val liveBlockedNoRoute = realtimeOnly && liveRoutes?.hasConfiguredRoute != true
                    val liveKeys = liveTargets.associateWith(::telegramChannelKey)
                    val gallery = frame?.gallery ?: try { scanner.scan(cancelScan, ::checkActive) } catch (_: SQLiteException) {
                        change { it.copy(detail = "[MEDIA-INDEX] 读取系统相册索引失败，5 秒后重试。", scanComplete = false) }
                        Thread.sleep(5000)
                        events.offer(Unit)
                        continue
                    }
                    val historyObserved = if (realtimeOnly) null else System.currentTimeMillis()
                    val lastScanAt = SystemClock.elapsedRealtime()
                    val scanScope = frame?.scope ?: boundary.snapshot(this)
                    val ambiguousIds = frame?.ambiguous ?: db.reconcileGalleryKeys(gallery, scanScope)
                    val zone = ZoneId.systemDefault()
                    val eligibleItems = if (realtimeOnly || config.unified) gallery.items else gallery.items.filter { item ->
                        checkActive()
                        config.historyTarget(Instant.ofEpochSecond(item.modified).atZone(zone).year) != null
                    }
                    val waitingForChange = db.requeueChangedFiles(eligibleItems)
                    if (historyOnly && ((!restoring && !checkedHistoryReads) ||
                            (sessionMode == SyncMode.COMBINED && lastScanAt >= nextReadRecovery))) {
                        val immediate = !restoring && !checkedHistoryReads
                        db.retryLocalReads(eligibleItems.filter { it.id !in ambiguousIds &&
                            scanScope.classify(it) == RealtimeMediaScope.HISTORY },
                            now = System.currentTimeMillis() - if (immediate) 0L else 60_000L, history = true)
                        nextReadRecovery = lastScanAt + 60_000L
                        checkedHistoryReads = true
                    }
                    val done = db.getDoneRecords(items = if (realtimeOnly) frame?.gallery?.items else null)
                    val previouslyUnrouted = db.getUnroutedMedia()
                    val activeRoutes = if (historyOnly) historicalKeys else liveKeys
                    val savedTargets = ForwardingRoutes.load(this)
                    val knownNumericChannels = buildSet {
                        (historicalKeys + liveKeys).forEach { (target, key) -> if (target.toLongOrNull() != null) add(key) }
                        realtime.target?.takeIf { it.toLongOrNull() != null }?.let { add(telegramChannelKey(it)) }
                        savedTargets?.years?.values?.forEach { add(telegramChannelKey(it.chatId.toString())) }
                        savedTargets?.unified?.let { add(telegramChannelKey(it.chatId.toString())) }
                    }
                    val activeScope = if (historyOnly) LogMediaScope.HISTORY else LogMediaScope.REALTIME
                    val holds = DeliveryHolds(db.getPendingDeliveryHolds(knownNumericChannels, activeScope), activeRoutes.values.toSet(),
                        activeRoutes.keys.any { it.startsWith('@') })
                    val retryScopes = db.getRetryScopes()
                    val pending = ArrayList<RoutedItem>()
                    val reviewRequests = db.galleryRequests()
                    val deliveryPlans = if (realtimeOnly) db.galleryDeliveryPlans(eligibleItems) else emptyMap()
                    val oldNetworkFailures = mutableSetOf<Pair<String, String>>()
                    val targetFailures = if (realtimeOnly) db.galleryTargetFailures(oldNetworkFailures) else emptyMap()
                    val newDeliveryPlans = LinkedHashMap<String, Set<String>>()
                    var total = 0
                    var uploaded = 0
                    var skipped = 0
                    var failed = 0
                    var filtered = 0
                    var liveWaiting = 0
                    var unverified = 0
                    var livePhotos = 0
                    var liveVideos = 0
                    var liveFiltered = 0
                    val waitingCount = AtomicInteger()
                    fun unresolvedInScope(item: MediaItem): Boolean {
                        if (!historyOnly) return !done.containsKey(item.id)
                        when (done[item.id]) { "ok", "skip" -> return false }
                        val year = Instant.ofEpochSecond(item.modified).atZone(zone).year
                        return config.historyTarget(year) != null && rules.allows(year, item.image, item.screenshot)
                    }
                    // 首次扫描只记已获授权、尚未发完的实时项，覆盖同秒暂停恢复和缺少 DATE_ADDED 的设备。
                    if (frame != null && resumeBacklog == null) {
                        resumeBacklog = frame.live.filter { done[it.id] == null || it.id in deliveryPlans }
                            .mapTo(HashSet()) { it.id }
                    }
                    for (item in eligibleItems) {
                        checkActive()
                        if (item.id in reviewRequests) continue
                        if (item.id in ambiguousIds) {
                            if (unresolvedInScope(item)) unverified++
                            continue
                        }
                        val scope = scanScope.classify(item)
                        if (!historyOnly && scope == RealtimeMediaScope.LIVE) {
                            if (item.image) livePhotos++ else liveVideos++
                        }
                        if (scope == RealtimeMediaScope.UNVERIFIED ||
                            (historyOnly && scope != RealtimeMediaScope.HISTORY) ||
                            (realtimeOnly && scope != RealtimeMediaScope.LIVE)
                        ) {
                            if (scope == RealtimeMediaScope.UNVERIFIED && unresolvedInScope(item)) unverified++
                            continue
                        }
                        total++
                        val logScope = when (scope) {
                            RealtimeMediaScope.HISTORY -> LogMediaScope.HISTORY
                            RealtimeMediaScope.LIVE -> LogMediaScope.REALTIME
                            RealtimeMediaScope.UNVERIFIED -> LogMediaScope.LEGACY
                        }
                        val retryScope = retryScopes[item.id]
                        if (retryScope != null && retryScope != LogMediaScope.LEGACY && retryScope != logScope) {
                            filtered++
                            if (scope == RealtimeMediaScope.LIVE) liveFiltered++
                            continue
                        }
                        val savedTime = if (realtimeOnly) item.savedSecondOr(System.currentTimeMillis() / 1000) else item.modified
                        val local = Instant.ofEpochSecond(savedTime).atZone(zone).toLocalDateTime()
                        val status = done[item.id]
                        val plan = deliveryPlans[item.id]
                        val failedKeys = targetFailures[item.id].orEmpty()
                        val partialFailure = status == "fail" && failedKeys.isNotEmpty() && plan != null
                        if (status == "ok" && plan == null) {
                            uploaded++
                            continue
                        }
                        if (historyOnly && !rules.allows(local.year, item.image, item.screenshot)) {
                            filtered++
                            continue
                        }
                        if (historyOnly && status == "fail" && config.historyTarget(local.year) == null) {
                            skipped++
                            continue
                        }
                        if (partialFailure) failed++
                        when (if (partialFailure) null else status) {
                            "skip" -> skipped++
                            "fail" -> {
                                failed++
                                if (item.id in waitingForChange) waitingCount.incrementAndGet()
                            }
                            else -> {
                                if (scope == RealtimeMediaScope.LIVE) {
                                    if (!realtime.enabled || liveBlockedNoRoute) {
                                        liveWaiting++
                                        continue
                                    }
                                    val targets = liveRoutes?.targetsFor(item.origin, local.year).orEmpty().distinct()
                                    if (targets.isEmpty() || !rules.allows(local.year, item.image, screenshot = false)) {
                                        filtered++
                                        liveFiltered++
                                        continue
                                    }
                                    val targetKeys = targets.mapNotNull(liveKeys::get)
                                    val scoped = targets.all { it.toLongOrNull() != null } &&
                                        !holds.hasLegacyAttempt(item.id)
                                    if (plan == null && scoped) newDeliveryPlans[item.id] = targetKeys.toSet()
                                    val undelivered = targets.filter {
                                        val key = liveKeys.getValue(it)
                                        (plan == null || plan[key] == false) && (key !in failedKeys ||
                                            (plan?.get(key) == false && (item.id to key) in oldNetworkFailures))
                                    }
                                    if (undelivered.isEmpty()) {
                                        if (!partialFailure) {
                                            if (plan?.containsValue(true) == true) uploaded++ else skipped++
                                        }
                                        continue
                                    }
                                    for (target in undelivered) {
                                        pending.add(RoutedItem(item, local, target, liveKeys.getValue(target),
                                            liveRoutes?.revision, logScope, null, targetScoped = scoped,
                                            queuedAtResume = resumeBacklog?.contains(item.id) == true ||
                                                (item.id to liveKeys.getValue(target)) in oldNetworkFailures))
                                    }
                                    continue
                                }
                                val target = config.historyTarget(local.year)
                                if (target == null && item.id in previouslyUnrouted) {
                                    skipped++
                                    continue
                                }
                                val observation = historyObserved?.let { historyObservations.getOrPut(item.id) { it } }
                                pending.add(RoutedItem(item, local, target, historicalKeys[target], null, logScope, observation))
                            }
                        }
                    }
                    if (newDeliveryPlans.isNotEmpty()) persist { db.saveGalleryDeliveryPlans(newDeliveryPlans) }
                    for (request in reviewRequests.values) {
                        if ((historyOnly && request.scope != LogMediaScope.HISTORY) ||
                            (realtimeOnly && request.scope != LogMediaScope.REALTIME)) continue
                        val item = scanner.findExact(request.mediaId, cancelScan)
                        val destination = item?.let { galleryDestination(this, it, request.scope, request.recipient) }
                        if (item == null || destination == null || destination.binding != request.recipient ||
                            galleryRecipientBinding(config.token, destination.target) != request.recipient) {
                            db.endGalleryRequest(request, "补选已取消：文件已移除、存储卷离线、规则或接收目标已变化。请重新预览。")
                            continue
                        }
                        val local = Instant.ofEpochSecond(item.modified).atZone(zone).toLocalDateTime()
                        total++
                        pending.add(RoutedItem(item, local, destination.target, telegramChannelKey(destination.target),
                            realtime.revision.takeIf { request.scope == LogMediaScope.REALTIME }, request.scope, null, request))
                    }
                    // 补写中的照片可能暂时离开某个接收方的可发送列表，重新发布时修改时间还会改变。
                    val dispatchedOrder = if (realtimeOnly) synchronized(liveOrderLock) {
                        val entries = pending.map { it.item to checkNotNull(it.channelKey) }
                        val slots = db.liveQueueSlots(entries, System.currentTimeMillis(), scanScope::confirmedNewDownload)
                        val inFlight = activeUploads.flatMapTo(HashSet()) { it.ids }
                        val terminal = db.liveQueueSkips(entries, inFlight)
                        for (i in pending.indices) {
                            val e = pending[i]
                            val key = checkNotNull(e.channelKey)
                            val id = e.item.id to key
                            var slot = slots.getValue(id)
                            val skip = terminal[id]
                            if (skip != null && (!holds.hasHold(e.item.id, key) || skip.issue == "SEND-LIMIT")) {
                                db.skipLiveTurn(e.item, key, skip)
                                changing.remove(e.queueId)
                                networkRetries.remove(e.queueId)
                                slot = slot.copy(skipped = true)
                            }
                            pending[i] = e.copy(liveSlot = slot, local = Instant.ofEpochSecond(slot.modified).atZone(zone).toLocalDateTime())
                            if (slot.skipped) {
                                skipped++
                                e.review?.let { db.endGalleryRequest(it, "此件已在原目标结束自动发送，请查看已有跳过日志。", "skip") }
                            }
                        }
                        pending.removeAll { it.liveSlot?.skipped == true }
                        pending.sortWith(liveOrder)
                        LiveOrderSnapshot(pending, holds, checkNotNull(frame).liveVersion).also {
                            liveOrderSnapshot = it
                            liveOrderLock.notifyAll()
                        }
                    } else null
                    if (compressingEntries.isNotEmpty()) {
                        val activeQueueIds = pending.mapTo(HashSet()) { it.queueId }
                        val stale = compressingEntries.entries.filter { it.key !in activeQueueIds }
                        for ((qid, removed) in stale) {
                            if (compressingEntries.remove(qid, removed)) {
                                releaseCompressedIfUnused(db, removed)
                            }
                        }
                    }
                    val missingHeads = mutableMapOf<String, Long>()
                    if (!realtimeOnly && reviewRequests.isNotEmpty()) pending.sortWith { a, b -> galleryOrder.compare(a.item, b.item) }
                    if (changing.isNotEmpty() || networkRetries.isNotEmpty()) {
                        val present = pending.mapTo(HashSet()) { it.queueId }
                        val heads = HashSet<String>()
                        for (waiting in listOf(changing, networkRetries)) {
                            for ((id, retry) in waiting) {
                                if (id in present) {
                                    heads.add(id)
                                    continue
                                }
                                val target = retry.target ?: continue
                                val until = retry.retryAt + 15_000L
                                if (until > lastScanAt) missingHeads[target] = until else waiting.remove(id, retry)
                            }
                        }
                        // 已尝试的队首先于后来发现的文件。稳定排序保留其余项目的保存时间和同秒顺序。
                        if (!realtimeOnly && heads.isNotEmpty()) pending.sortBy { it.queueId !in heads }
                    }
                    if (settleDeadlines.isNotEmpty()) settleDeadlines.keys.retainAll(pending.mapTo(HashSet()) { it.item.id })
                    val lanes = planChannelLanes(pending) { it.target }
                    // A scheduler wake can race the live feed's publication callback.
                    if (frame != null) discovery.observeLive(frame.live)
                    val now = SystemClock.elapsedRealtime()
                    val limitedUntil = if (pending.isEmpty()) 0L else now + rate.serverWaitRemainingMs()
                    val nextQueue = MediaQueueTraceIndex(pending.size)
                    val ahead = mutableMapOf<String?, Int>()
                    for (entry in pending) {
                        val item = entry.item
                        if (holds.hasHold(item.id, entry.channelKey)) continue
                        val prior = ahead[entry.channelKey] ?: 0
                        ahead[entry.channelKey] = prior + 1
                        val reason = when {
                            entry.target != null && blocked.containsKey(entry.target) -> blocked[entry.target].orEmpty()
                            settleRemaining(entry, now) > 0L -> "新图片已发现，等待满 10 秒"
                            (changing[entry.queueId]?.retryAt ?: 0) > now -> "本机文件尚未稳定可读，等待重新读取"
                            (networkRetries[entry.queueId]?.retryAt ?: 0) > now -> "等待自动补发，此接收方后续文件按序排队"
                            prior > 0 -> "已排队，同一接收方前面还有 ${prior} 项"
                            else -> "已排入发送队列"
                        }
                        nextQueue.add(entry.queueId, entry.target, MediaQueueTrace(item.name, reason))
                    }
                    historyObservations.keys.retainAll(nextQueue.ids)
                    val headUpdated = synchronized(stateLock) {
                        queueItems = nextQueue
                        workerStages.keys.retainAll(queueItems.ids)
                        serverLimitUntil = limitedUntil
                        publishQueueHeadLocked()
                    }
                    if (headUpdated) notifySnapshotListeners()
                    val channels = lanes.count { lane -> lane.first().target != null }
                        .coerceAtMost(rules.maxChannels)
                    val status = if (channels > 1) "$channels 个频道并行同步" else if (historyOnly) "历史补传" else "实时同步"
                    if (frame != null) unverified = maxOf(unverified, frame.uncertain)
                    val realtimeSummary = if (historyOnly) "" else getString(
                        R.string.realtime_scan_summary, livePhotos, liveVideos, liveFiltered, unverified
                    )
                    change {
                        it.copy(status = status, uploaded = uploaded, skipped = skipped, failed = failed,
                            total = total, scanned = true, scanComplete = true, filtered = filtered,
                            imageCount = gallery.volumes.sumOf { volume -> volume.images },
                            videoCount = gallery.volumes.sumOf { volume -> volume.videos },
                            realtimeScanSummary = realtimeSummary, backfillCount = frame?.backfillCount ?: 0,
                            pendingReviewTargets = holds.count,
                            waitingForReceiptReview = false,
                            rejectedTargets = blocked.size,
                            volumeSummary = gallery.volumes.joinToString("\n") { volume ->
                                "${galleryVolumeLabel(volume.name)}：图片 ${volume.images} · 视频 ${volume.videos}"
                            })
                    }
                    notifyStatus(force = true)
                    val nextRetry = AtomicLong(Long.MAX_VALUE)
                    missingHeads.values.minOrNull()?.let { nextRetry.set(it) }
                    if (feed != null) {
                        val reserved = activeUploads.flatMapTo(HashSet()) { it.ids }
                        val exclusive = pending.any { it.target?.startsWith('@') == true }
                        for (lane in lanes) {
                            if (activeUploads.size >= rules.maxChannels) break
                            val target = lane.first().target
                            if (activeUploads.any { it.exclusive || exclusive || it.target == target }) continue
                            if (target in missingHeads) continue
                            val ready = lane.asSequence()
                                .filter { !holds.blocks(it.item.id, it.channelKey) && (it.target == null || it.target !in blocked.keys) &&
                                    !yieldsForCompression(db, it) }
                                .takeWhile { entry ->
                                    val retry = maxOf(changing[entry.queueId]?.retryAt ?: 0L,
                                        networkRetries[entry.queueId]?.retryAt ?: 0L, now + settleRemaining(entry, now))
                                    if (retry > now) nextRetry.accumulateAndGet(retry, ::minOf)
                                    retry <= now
                                }
                                .takeWhile { it.item.id !in reserved }
                                .take(16).toList()
                            if (ready.isEmpty()) continue
                            val task = object : FutureTask<Unit>({
                                acquireWakeLock()
                                try {
                                    sendLane(db, config, rules, rate, ready, changing, networkRetries, AtomicLong(Long.MAX_VALUE),
                                        waitingCount, blocked, holds, authProblem, ::renewWakeLock, dispatchedOrder)
                                } finally { releaseWakeLock() }
                            }, Unit) {
                                override fun done() { events.offer(Unit) }
                            }
                            activeUploads.add(ActiveUpload(target, exclusive, ready.mapTo(HashSet()) { it.item.id }, task))
                            ready.mapTo(reserved) { it.item.id }
                            workers.execute(task)
                        }
                    } else {
                        val readyLanes = lanes.filterNot { it.first().target in missingHeads }
                        for (lane in readyLanes) {
                            completion.submit {
                                sendLane(db, config, rules, rate, lane, changing, networkRetries, nextRetry, waitingCount, blocked, holds,
                                    authProblem, ::renewWakeLock)
                            }
                        }
                        repeat(readyLanes.size) {
                            try { completion.take().get() } catch (e: ExecutionException) { throw e.cause ?: e }
                        }
                    }
                    retryAt = nextRetry.get()
                    if (activeUploads.isNotEmpty()) continue
                    authProblem.get()?.let { reason ->
                        change { it.copy(detail = reason) }
                        finishWith("请检查机器人令牌")
                        return PhaseResult.CHANGED
                    }
                    if (rebuildQueue.get() || retryAt != Long.MAX_VALUE) continue
                    // 未变化的旧失败件只在没有可立即投递的实时任务时补查，避免
                    // 周期性重排把一长串坏文件再次插到刚拍的照片前面。
                    if (frame != null && lastScanAt >= nextReadRecovery && frame.live.isNotEmpty()) {
                        nextReadRecovery = lastScanAt + 60_000L
                        if (db.retryLocalReads(frame.live, limit = 1) > 0) {
                            events.offer(Unit)
                            continue
                        }
                    }
                    val waiting = waitingCount.get()
                    if (historyOnly && !checkedFinalHistoryChange && waiting > 0 && events.peek() != null) {
                        checkedFinalHistoryChange = true
                        continue
                    }
                    val problemCount = blocked.size
                    val missingVolumes = (gallery.unavailable + scanScope.unavailableVolumes).distinct().size
                    val incompleteHistoryScan = !gallery.complete || missingVolumes != 0 || gallery.volumes.isEmpty()
                    change { state ->
                        if (problemCount > 0) state.copy(
                            status = "$problemCount 个接收目标待修复",
                            rejectedTargets = problemCount,
                            detail = blocked.values.sorted().joinToString("\n") +
                                "\n" + getString(when {
                                    historyOnly || realtime.useHistory -> R.string.rejected_history_target_help
                                    realtimeOnly -> R.string.rejected_realtime_target_help
                                    else -> R.string.rejected_combined_target_help
                                })
                        ) else if (historyOnly && incompleteHistoryScan) state.copy(
                            status = getString(R.string.history_pass_unfinished),
                            detail = getString(if (sessionMode == SyncMode.COMBINED)
                                R.string.history_pass_unfinished_detail_combined
                                else R.string.history_pass_unfinished_detail, state.failed, unverified,
                                waiting, missingVolumes)
                        ) else if (holds.count != 0) state.copy(
                            pendingReviewTargets = holds.count,
                            waitingForReceiptReview = false,
                            status = getString(R.string.delivery_holds_status, holds.count),
                            detail = getString(R.string.delivery_holds_help)
                        ) else if (historyOnly) state.copy(
                            status = getString(R.string.history_pass_finished),
                            detail = (if (unverified == 0) getString(R.string.history_pass_summary,
                                state.uploaded, state.skipped, state.failed)
                            else getString(R.string.history_unverified_count, unverified)) +
                                if (waiting == 0) "" else "\n有 $waiting 个文件等待写入完成，下次历史补传会检查变化。"
                        ) else if (!realtime.enabled) state.copy(
                            status = getString(R.string.realtime_sync_paused),
                            detail = getString(R.string.realtime_waiting_count, liveWaiting + unverified)
                        ) else if (liveBlockedNoRoute) state.copy(
                            status = getString(R.string.realtime_target_required),
                            detail = getString(R.string.realtime_waiting_count, liveWaiting + unverified)
                        ) else if (gallery.unavailable.isNotEmpty()) state.copy(status = "实时监听中",
                            detail = "[MEDIA-INDEX] 部分存储暂不可读，其余相册继续同步，稍后自动补扫。"
                        ) else if (unverified != 0) state.copy(
                            status = "实时监听中", detail = getString(R.string.realtime_index_unverified_count, unverified)
                        ) else state.copy(status = "实时监听中", detail =
                            if (waiting > 0) "有 $waiting 个文件仍在写入，检测到文件变化后会自动重试。"
                            else if (realtimeOnly && pending.isEmpty()) "等待相册新增照片或视频" else state.detail)
                    }
                    notifyStatus(force = true)
                    if (historyOnly) {
                        // 本轮能明确处置的文件已走完。逐项失败或回执待核对继续保存在账本中，
                        // 不能让一个历史文件无限占住实时同步；卷未就绪或目标无权限仍须等待。
                        val complete = !incompleteHistoryScan && problemCount == 0
                        if (complete) return PhaseResult.HISTORY_FINISHED
                        if (sessionMode != SyncMode.COMBINED) return PhaseResult.HISTORY_WAITING
                        retryAt = SystemClock.elapsedRealtime() + 60_000L
                    } else if (failed > 0 || gallery.unavailable.isNotEmpty()) {
                        retryAt = SystemClock.elapsedRealtime() + 60_000L
                    }
                } finally {
                    releaseWakeLock()
                }
            }
        } finally {
            liveFeed = null
            feed?.close()
            workers.shutdownNow()
            senders.forEach { it.cancel() }
            // 上次暂停的请求完全退出后，才允许新服务继续更新频道的日期分割线。
            var interrupted = Thread.interrupted()
            while (!workers.isTerminated) {
                try { workers.awaitTermination(1, TimeUnit.SECONDS) } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun sendLane(
        db: SyncDbHelper,
        config: SyncConfig,
        rules: SyncRules,
        rate: TelegramRateGate,
        lane: List<RoutedItem>,
        changing: MutableMap<String, ChangingFile>,
        networkRetries: MutableMap<String, ChangingFile>,
        nextRetry: AtomicLong,
        waitingCount: AtomicInteger,
        blocked: MutableMap<String, String>,
        holds: DeliveryHolds,
        authProblem: AtomicReference<String?>,
        renewWakeLock: () -> Unit,
        dispatchedOrder: LiveOrderSnapshot? = null
    ) {
        var waitingRevision: Long? = null
        var transmitting = false
        var activeAttachment: GalleryAttachmentAccess? = null
        var currentEntry: RoutedItem? = null
        var nextConsentCheck = 0L
        val phase = if (lane.first().logScope == LogMediaScope.REALTIME) SyncMode.REALTIME_ONLY else SyncMode.HISTORY_ONLY
        fun checkRealtimeRevision() {
            val expected = waitingRevision
            if (expected != null && RealtimeSyncSettings.currentRevision(this) != expected) throw RealtimeRouteChanged()
        }
        fun checkTransferActive() {
            checkActive()
            if (authProblem.get() != null) throw InterruptedException()
        }
        val checkRoute = {
            if (!transmitting && requestedPhase() != phase) throw SyncPhaseChanged()
            if (!SyncContinuity.canShowSyncNotification(this) || !MainActivity.hasFullMediaAccess(this)) {
                finishWith(getString(R.string.sync_upload_permission_changed), remindAboutAccess = true)
                throw InterruptedException()
            }
            checkRealtimeRevision()
        }
        val transport = TelegramSender(this, config.token, {
            checkTransferActive()
            val now = SystemClock.elapsedRealtime()
            if (!transmitting || now >= nextConsentCheck) {
                checkRoute()
                nextConsentCheck = now + 2_500L
            }
        }, { detail ->
            if (detail.startsWith("[TG-429]")) {
                val until = SystemClock.elapsedRealtime() + rate.serverWaitRemainingMs()
                synchronized(stateLock) {
                    serverLimitUntil = until
                    currentEntry?.let { stage(it, "等待发送下一次请求", connecting = true) }
                }
            }
            change { it.copy(detail = detail) }
        }, rate, connectionRetry, beforeBodyWrite = {
            checkTransferActive()
            checkRealtimeRevision()
            if (!MainActivity.hasFullMediaAccess(this) || activeAttachment != GalleryAttachmentAccess.current(this)) {
                finishWith(getString(R.string.attachment_access_changed))
                throw InterruptedException()
            }
        },
            checkReceiptActive = ::checkTransferActive,
            onGalleryAwaitingReceipt = { currentEntry?.let { stage(it, "请求体已写完，等待 Telegram 回执") } })
        fun progress(entry: RoutedItem, status: String, realtimeStartedAt: Long? = null) {
            val item = entry.item
            change { state ->
                when (status) {
                    "ok" -> {
                        val live = realtimeStartedAt != null && realtimeStartedAt == state.realtimeStartedAtElapsedMs
                        state.copy(
                            uploaded = state.uploaded + 1,
                            realtimeUploadedImages = state.realtimeUploadedImages + if (live && item.image) 1 else 0,
                            realtimeUploadedVideos = state.realtimeUploadedVideos + if (live && !item.image) 1 else 0,
                            detail = if (authProblem.get() == null && blocked.isEmpty()) "已同步 ${item.name}" else state.detail
                        )
                    }
                    "skip" -> state.copy(skipped = state.skipped + 1)
                    else -> state.copy(failed = state.failed + 1)
                }
            }
            notifyStatus()
        }
        fun blockTarget(target: String, reason: String) {
            blocked[target] = reason
            synchronized(stateLock) { queueItems.blockTarget(target, reason) }
        }
        fun finishSkipped(entry: RoutedItem, failure: LiveQueueSkip) {
            persist { db.skipLiveTurn(entry.item, checkNotNull(entry.channelKey), failure) }
            networkRetries.remove(entry.queueId)
            changing.remove(entry.queueId)
            releaseCompressedIfUnused(db, entry)
            progress(entry, "skip")
            leaveQueue(entry.queueId, completed = true)
            events.offer(Unit)
        }

        fun retryInOrder(entry: RoutedItem, stage: UploadLogStage, issue: UploadIssue) {
            val code = issue.network ?: issue.code ?: "SEND-UNKNOWN"
            if (entry.liveSlot != null) {
                db.writableDatabase.execSQL("UPDATE live_send_queue SET last_issue=? WHERE media_id=? AND channel_key=?",
                    arrayOf(code, entry.item.id, checkNotNull(entry.channelKey)))
                try {
                    db.checkLiveTurn(entry.item.id, entry.channelKey)
                } catch (limit: LiveQueueSkip) {
                    finishSkipped(entry, limit)
                    return
                }
            }
            val retry = ChangingFile.afterNetworkError(networkRetries[entry.queueId], SystemClock.elapsedRealtime())
            networkRetries[entry.queueId] = retry.copy(target = entry.target,
                waitingForNetwork = if (stage == UploadLogStage.CONNECT) connectionGeneration.get() else null)
            nextRetry.accumulateAndGet(retry.retryAt, ::minOf)
            db.noteUploadEvent(entry.item.id, entry.logScope, "retry", stage, issue)
            val waitMs = maxOf(retry.retryAt - SystemClock.elapsedRealtime(), rate.serverWaitRemainingMs(), 0L)
            val waitSeconds = (waitMs + 999L) / 1000L
            change { it.copy(detail = "[$code] ${entry.item.name} 等待自动补发，约 ${waitSeconds} 秒后重试。后续文件按序排队。") }
            leaveQueue(entry.queueId, completed = false)
        }

        senders.add(transport)
        try {
            for (entry in lane) {
                checkActive()
                if (requestedPhase() != phase || rebuildQueue.get() || authProblem.get() != null) return
                // 大批历史文件可持续数小时；某个补试到期时，在两份文件之间重新按时间排队。
                if (SystemClock.elapsedRealtime() >= nextRetry.get()) return
                val item = entry.item
                val target = entry.target
                if (holds.blocks(item.id, entry.channelKey)) continue
                if (target != null && blocked.containsKey(target)) continue
                if (yieldsForCompression(db, entry)) continue
                val previousChange = changing[entry.queueId]
                val deferredUntil = maxOf(previousChange?.retryAt ?: 0L, networkRetries[entry.queueId]?.retryAt ?: 0L)
                if (SystemClock.elapsedRealtime() < deferredUntil) {
                    nextRetry.accumulateAndGet(deferredUntil, ::minOf)
                    return
                }
                renewWakeLock()
                waitingRevision = entry.realtimeRevision
                val realtimeStartedAt = if (waitingRevision != null) snapshot.realtimeStartedAtElapsedMs else null
                try {
                    currentEntry = entry
                    stage(entry, "正在核对和读取本机原文件")
                    checkRoute()
                    val retryId = holds.retryId(item.id, entry.channelKey)
                    val catchUp = entry.logScope == LogMediaScope.REALTIME &&
                        (entry.queuedAtResume || (item.added ?: Long.MAX_VALUE) < catchUpBefore)
                    if (entry.liveSlot != null) db.checkLiveTurn(item.id, checkNotNull(entry.channelKey))
                    val resend = retryId != null || entry.queueId in networkRetries.keys || catchUp ||
                        entry.liveSlot?.originalModified != null ||
                        (entry.liveSlot?.attempts ?: 0) > 0
                    val access = GalleryAttachmentAccess.current(this)
                    activeAttachment = access
                    upload(db, entry, transport, rules, checkRoute, retryId, resend, access, dispatchedOrder) { transmitting = it }
                    changing.remove(entry.queueId)
                    networkRetries.remove(entry.queueId)
                    progress(entry, "ok", realtimeStartedAt)
                    leaveQueue(entry.queueId, completed = true)
                } catch (limit: LiveQueueSkip) {
                    finishSkipped(entry, limit)
                } catch (_: EarlierLiveItemQueued) {
                    leaveQueue(entry.queueId, completed = false)
                    return
                } catch (_: SyncPhaseChanged) {
                    leaveQueue(entry.queueId, completed = false)
                    return
                } catch (_: GalleryReviewChanged) {
                    db.endGalleryRequest(checkNotNull(entry.review), "补选已取消：原件、授权或接收目标已变化。请重新预览。")
                    leaveQueue(entry.queueId, completed = false)
                } catch (_: RealtimeRouteChanged) {
                    leaveQueue(entry.queueId, completed = false)
                    events.offer(Unit)
                } catch (held: SyncDbHelper.MediaAlreadyPending) {
                    // 旧请求已经持有检查点；本次未发出请求体，下一轮重新从账本取其范围。
                    if (held is SyncDbHelper.MediaRevisionChanged && entry.liveSlot != null) {
                        finishSkipped(entry, LiveQueueSkip("MEDIA-CHANGED", "上次发送未获回执，原件已变化，已跳过。"))
                        continue
                    }
                    changing.remove(entry.queueId)
                    networkRetries.remove(entry.queueId)
                    leaveQueue(entry.queueId, completed = true)
                    events.offer(Unit)
                } catch (retry: RetryGalleryConnection) {
                    retryInOrder(entry, retry.stage, retry.issue)
                    return
                } catch (uncertain: DeliveryUnconfirmed) {
                    if (isGalleryNetworkRetry(uncertain.diagnostic) && target?.toLongOrNull() != null) {
                        retryInOrder(entry, UploadLogStage.RESPONSE, UploadIssue.fromLegacyDetail(uncertain.diagnostic))
                        return
                    }
                    if (entry.liveSlot != null) {
                        try {
                            db.checkLiveTurn(item.id, checkNotNull(entry.channelKey))
                        } catch (limit: LiveQueueSkip) {
                            finishSkipped(entry, limit)
                            continue
                        }
                    }
                    holds.hold(item.id, checkNotNull(entry.channelKey), entry.targetScoped)
                    leaveQueue(entry.queueId, completed = true)
                    change { it.copy(detail = "${item.name}：${uncertain.diagnostic}", pendingReviewTargets = holds.count) }
                    notifyFailure(uncertain.diagnostic, entry.logScope, needsVerification = true)
                } catch (rejection: DividerTargetRejected) {
                    val diagnostic = rejection.failure.diagnostic
                    db.noteUploadEvent(item.id, entry.logScope, "fail", UploadLogStage.DIVIDER,
                        UploadIssue.fromLegacyDetail(diagnostic))
                    db.noteGalleryTransferFailure(item, entry.logScope, diagnostic, entry.channelKey)
                    changing.remove(entry.queueId)
                    blockTarget(checkNotNull(target), "$diagnostic（${entry.local.year} 年）")
                    leaveQueue(entry.queueId, completed = false)
                    notifyFailure(diagnostic, entry.logScope, targetRejected = true)
                    return
                } catch (failure: MediaFailure) {
                    val oversized = failure.status == "skip" && failure.code == "MEDIA-SIZE"
                    val affected = if (target != null && failure.scope != FailureScope.ITEM) {
                        "${failure.diagnostic}（${entry.local.year} 年）"
                    } else if (oversized) getString(R.string.transfer_oversized_reason) else failure.diagnostic
                    if (failure.scope == FailureScope.BOT_AUTH) {
                        val issue = UploadIssue.fromLegacyDetail(failure.diagnostic)
                        db.noteUploadEvent(item.id, entry.logScope, "fail", issue.failureStage(failure.diagnostic), issue)
                        stage(entry, "机器人令牌已被 Telegram 拒绝")
                        if (authProblem.compareAndSet(null, affected)) {
                            db.noteGalleryTransferFailure(item, entry.logScope, affected, entry.channelKey)
                            if (!ForwardingRoutes.recordRejectedCredential(this, config.token)) {
                                authProblem.set("$affected；无法保存令牌状态，请检查手机剩余空间。")
                            }
                            senders.forEach { if (it !== transport) it.cancel() }
                            notifyFailure(failure.diagnostic, entry.logScope, rejectedToken = true)
                        }
                        return
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (failure.code == "NET-BODY" && failure.scope == FailureScope.ITEM) {
                        retryInOrder(entry, UploadLogStage.BODY, UploadIssue.of(failure.code))
                        return
                    }
                    networkRetries.remove(entry.queueId)
                    if (entry.review != null) {
                        if (oversized) db.endGalleryRequest(entry.review, affected, status = "skip")
                        else db.endGalleryRequest(entry.review, "此次补选未完成：$affected")
                        if (target != null && failure.scope == FailureScope.CHANNEL) blockTarget(target, affected)
                        notifyFailure(affected, entry.logScope)
                        progress(entry, failure.status)
                        leaveQueue(entry.queueId, completed = false)
                        continue
                    }
                    if (failure.scope == FailureScope.CHANNEL && target != null) {
                        db.noteUploadEvent(item.id, entry.logScope, "fail", UploadLogStage.CHECKPOINT,
                            UploadIssue.fromLegacyDetail(affected))
                        db.noteGalleryTransferFailure(item, entry.logScope, affected, entry.channelKey)
                        blockTarget(target, affected)
                        notifyFailure(affected, entry.logScope, targetRejected = true)
                        leaveQueue(entry.queueId, completed = false)
                        return
                    }
                    val retry = ChangingFile.next(previousChange, failure.code, now)
                    if (retry != null) {
                        db.noteUploadEvent(item.id, entry.logScope, "retry", UploadLogStage.READ_RETRY,
                            UploadIssue.of(failure.code))
                        changing[entry.queueId] = retry.copy(target = target)
                        stage(entry, "本机文件尚未稳定可读，等待重新读取")
                        liveFeed?.refresh()
                        nextRetry.accumulateAndGet(retry.retryAt, ::minOf)
                        change { it.copy(detail = "${item.name} 暂不可读，稍后按序重试。") }
                        leaveQueue(entry.queueId, completed = true)
                        return
                    }
                    changing.remove(entry.queueId)
                    if (entry.liveSlot != null && failure.code in setOf("MEDIA-CORRUPT", "MEDIA-INCOMPLETE")) {
                        finishSkipped(entry, LiveQueueSkip(failure.code, "重新读取后原件仍不完整或无法解码，未上传。"))
                        continue
                    }
                    val watch = item.takeIf { ChangingFile.canWaitForChange(failure.code) }
                    if (watch != null && entry.liveSlot != null) {
                        finishSkipped(entry, LiveQueueSkip(failure.code, "多次读取仍未取得稳定原件，已跳过。"))
                        continue
                    }
                    val detail = if (watch == null) affected else
                        "$affected 下次历史补传或实时恢复时会重新打开。"
                    val remoteItemFailure = failure.status == "fail" &&
                        (failure.code == "NET-BODY" || failure.code.startsWith("TG-"))
                    val firstNotice = if (entry.targetScoped && remoteItemFailure) {
                        persist { db.markGalleryTargetFailure(item.id, item.name, checkNotNull(entry.channelKey), detail, entry.logScope) }
                        true
                    } else persist { db.markRecord(item.id, item.name, failure.status, detail, entry.logScope, watch) }
                    if (watch != null) waitingCount.incrementAndGet()
                    releaseCompressedIfUnused(db, entry)
                    change { it.copy(detail = "${item.name}：$detail") }
                    if (failure.status == "fail" && firstNotice) notifyFailure(detail, entry.logScope)
                    progress(entry, failure.status)
                    leaveQueue(entry.queueId, completed = true)
                } finally {
                    currentEntry = null
                    activeAttachment = null
                    waitingRevision = null
                    transmitting = false
                }
            }
        } catch (e: InterruptedException) {
            if (authProblem.get() == null) throw e
        } finally {
            senders.remove(transport)
        }
    }

    private fun upload(
        db: SyncDbHelper, entry: RoutedItem, transport: TelegramSender, rules: SyncRules,
        checkRoute: () -> Unit, retryId: Long?, resend: Boolean, access: GalleryAttachmentAccess,
        dispatchedOrder: LiveOrderSnapshot?,
        onTransmit: (Boolean) -> Unit
    ) {
        val (item, local, channel) = entry
        // A large historical scan only retains observation stamps in memory. Persist a row when it reaches a lane.
        entry.historyObservation?.let { observation ->
            try { db.recordTraceDiscovery(listOf(item), entry.logScope, observation) }
            catch (_: SQLiteException) { /* Delivery progress has its own mandatory checkpoint. */ }
        }
        val target = channel ?: throw MediaFailure("未配置 ${local.year} 年转发目标", "skip", code = "TARGET-MISSING")
        val targetKey = checkNotNull(entry.channelKey)
        val digest = galleryRevisionDigest(item, access)
        // 原件复核摘要含相册行号，不能用于辨认同一文件重新登记。复用同一遍读取计算内容摘要。
        val bytesHash = if (entry.liveSlot != null) java.security.MessageDigest.getInstance("SHA-256") else null
        fun checkAttachmentAccess() {
            if (access.original && !access.locationGranted || access != GalleryAttachmentAccess.current(this)) {
                finishWith(getString(R.string.attachment_access_changed))
                throw InterruptedException()
            }
        }
        checkAttachmentAccess()
        val checkApprovedRoute = {
            checkRoute()
            checkAttachmentAccess()
            entry.review?.let { review ->
                val current = GalleryScanner(this).findExact(item.id, cancelScan)
                if (current != item || galleryDestination(this, item, review.scope, review.recipient)?.binding != review.recipient ||
                    db.galleryRequests()[item.id] != review) throw GalleryReviewChanged()
            }
            Unit
        }
        lateinit var annotation: MediaAnnotation
        fun captionTime() = entry.liveSlot?.originalModified?.let {
            Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()).toLocalDateTime()
        } ?: local
        // 原件与 720p 压缩版共用同一套检查点、去重与发送流程，校验值始终来自原件。
        fun deliver(staged: File, sendName: String, compressed: Boolean) {
            val revision = digest.galleryHex()
            // 压缩版是否曾让路：让路的视频压好时后续照片已发出，配文标「（补）」，且不补插旧日期分割线。
            val late = compressed && db.isCompressDeferred(item.id, targetKey)
            val contentDigest = bytesHash?.galleryHex()
            if (entry.liveSlot != null) db.checkLiveTurn(item.id, targetKey, revision = revision)
            if (entry.review != null && revision != entry.review.revision) throw GalleryReviewChanged()
            if (contentDigest != null && db.alreadyDeliveredCopy(item, targetKey, contentDigest))
                throw LiveQueueSkip("MEDIA-DUPLICATE", "此接收方已确认收到相同原件，未重复发送。")
            val motion = inspectMotionPhoto(staged, item)
            checkGalleryIntegrity(staged, if (compressed) item.copy(name = sendName) else item) { checkActive() }
            checkRoute()
            // MIME 只作回执核对的附加证据，提供方缺少类型时仍可以按文档发送原件。
            val videoMime = if (compressed) "video/mp4" else if (item.image) null else try {
                contentResolver.getType(item.uri)?.lowercase(java.util.Locale.ROOT)?.takeIf { it.startsWith("video/") }
            } catch (_: RuntimeException) { null }
            recordObservedStage(db, entry, MediaTraceStage.READABLE)
            stage(entry, "准备按频道顺序投递", connecting = true)
            // 分割线回执丢失时直接续发该日原件，避免重复发送装饰消息。
            if (retryId == null) sendDividerIfNeeded(db, entry, transport, checkApprovedRoute, onTransmit, skipOlder = late)
            stage(entry, "正在准备媒体请求", connecting = true)
            var replaceAttempt = retryId
            withDeliveryCheckpoint(db, checkApprovedRoute, onTransmit, {
                db.beginPendingDelivery(item.id, item.name, targetKey, local.toLocalDate().toString(), false,
                    entry.logScope, numericTarget = target.toLongOrNull() != null, mediaRevision = revision,
                    targetScoped = entry.targetScoped, replaceAttempt = replaceAttempt).also { replaceAttempt = null }
            }) { arm, clear ->
                var reserved = false
                fun beforeGalleryAttempt() {
                    if (entry.liveSlot == null) return
                    if (reserved || entry.liveSlot.attempts > 0) {
                        verifyGalleryRetryOriginal(item, access, revision, mediaReader::read) {
                            checkActive()
                            checkAttachmentAccess()
                        }
                    }
                    awaitLiveOrder()
                }
                fun reserveMediaAttempt() {
                    checkActive()
                    checkRoute()
                    checkAttachmentAccess()
                    if (entry.liveSlot != null) synchronized(liveOrderLock) {
                        val latest = checkNotNull(liveOrderSnapshot)
                        if (latest.liveVersion != liveFeed?.latest?.liveVersion) throw EarlierLiveItemQueued()
                        if (latest !== dispatchedOrder && (!latest.stillIncludes(entry) ||
                                latest.hasNewPredecessor(entry, checkNotNull(dispatchedOrder), liveOrder)))
                            throw EarlierLiveItemQueued()
                        db.checkLiveTurn(item.id, targetKey, reserve = true, revision = revision, contentDigest = contentDigest)
                    }
                    reserved = true
                }
                try {
                    sendStagedPhotoOrDocument(transport, target, sendName, annotation.telegramCaption(resend || late, compressed), staged,
                        motion, MotionPhotoDelivery.nativeEnabled(this), arm, clear, onStart = {
                            reserveMediaAttempt()
                            recordObservedStage(db, entry, MediaTraceStage.REQUEST)
                            stage(entry, "正在上传媒体")
                        }, beforeGalleryAttempt = ::beforeGalleryAttempt, onRetry = { phase, issue ->
                            if (phase == UploadLogStage.CONNECT && (entry.liveSlot != null || !resend))
                                throw RetryGalleryConnection(issue)
                            if (entry.liveSlot != null && phase == UploadLogStage.RESPONSE && issue.code == "TG-429")
                                throw RetryGalleryConnection(issue, phase)
                            db.noteUploadEvent(item.id, entry.logScope, "retry", phase, issue)
                        }, videoMime = videoMime, fallbackCaption = annotation.telegramCaption(true, compressed).takeIf { entry.liveSlot != null })
                } catch (failure: MediaFailure) {
                    // An established connection can repeatedly fail while opening its output stream.
                    // Count that failed media operation once; an offline, cancelled or rerouted wait is free.
                    if (entry.liveSlot != null && !reserved && failure.code == "NET-BODY" && connectionRetry.networkAvailable())
                        reserveMediaAttempt()
                    throw failure
                }
            }
        }
        val compress = compressionStatus(entry)
        if (compress?.stage == CompressStage.UNAVAILABLE) {
            releaseCompressedIfUnused(db, entry)
            throw MediaFailure(compress.reason ?: getString(R.string.transfer_oversized_reason), "skip", code = "MEDIA-SIZE")
        }
        val compressedFile = compress?.takeIf { it.stage == CompressStage.READY }?.file
        if (compressedFile != null) {
            // 超限视频发送压缩版。原件仍完整读一遍，得到与原件发送时相同的校验值，用于检查点、去重和改动核对。
            mediaReader.read(item, access) { input ->
                val original = java.security.DigestInputStream(input, digest)
                val counted = if (bytesHash == null) original else java.security.DigestInputStream(original, bytesHash)
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkActive()
                    checkRoute()
                    val count = try { counted.read(buffer) } catch (_: IOException) {
                        throw MediaFailure("无法读取媒体内容。")
                    }
                    if (count < 0) break
                }
                annotation = mediaAnnotations.describe(item, captionTime(), rules)
            }
            if (!compressedFile.isFile) throw MediaFailure("压缩文件已被清理，稍后重新压缩。", code = "MEDIA-READ")
            deliver(compressedFile, VideoCompressPolicy.outputName(item.name), compressed = true)
            releaseCompressedIfUnused(db, entry)
            return
        }
        OriginalMediaStage.withStaged(cacheDir, {
            checkActive()
            checkRoute()
        }, { copy ->
            mediaReader.read(item, access) { input ->
                val original = java.security.DigestInputStream(input, digest)
                copy(if (bytesHash == null) original else java.security.DigestInputStream(original, bytesHash))
            }
        }) { staged, _ ->
            annotation = mediaAnnotations.describe(item, captionTime(), rules, stagedFile = staged, stagedIsOriginal = access.original)
            deliver(staged, item.name, compressed = false)
        }
    }

    private fun recordObservedStage(db: SyncDbHelper, entry: RoutedItem, mark: MediaTraceStage) {
        try {
            db.recordTraceStage(entry.item.id, entry.logScope, mark, System.currentTimeMillis())
        } catch (_: SQLiteException) {
            // Auxiliary timestamps may remain unknown. The existing delivery checkpoint is authoritative.
        }
    }

    private fun sendDividerIfNeeded(
        db: SyncDbHelper, entry: RoutedItem, transport: TelegramSender, checkRoute: () -> Unit, onTransmit: (Boolean) -> Unit,
        skipOlder: Boolean = false
    ) {
        val target = checkNotNull(entry.target)
        val date = entry.local.toLocalDate()
        val dividerKey = checkNotNull(entry.channelKey) to date.toString()
        if (dividerKey in rejectedTextDividers) return
        val state = db.getChannelState(target)
        val previous = state.lastDividerDate ?: state.lastMediaDate
        // 让路后补发的压缩版早于已发内容时，不在后面补插旧日期的分割线。
        if (skipOlder && previous != null && date.toString() < previous) return
        val divider = dividerFor(date, previous) ?: return
        if (db.hasPendingDivider(dividerKey.first, dividerKey.second)) return
        try {
            withDeliveryCheckpoint(db, checkRoute, onTransmit, {
                db.beginPendingDelivery(entry.item.id, entry.item.name, dividerKey.first, dividerKey.second,
                    true, entry.logScope, numericTarget = target.toLongOrNull() != null, targetScoped = entry.targetScoped)
            }) { arm, clear ->
                transport.sendDivider(target, divider, arm, clear, onRetry = { phase, issue ->
                    if (phase == UploadLogStage.CONNECT) throw RetryGalleryConnection(issue)
                    if (entry.liveSlot != null && issue.code == "TG-429") {
                        // The transport has recorded the server deadline and released the text checkpoint.
                        // Let the photograph take the next permitted turn instead of repeatedly posting decoration.
                        throw OptionalDividerRejected(MediaFailure("分割线被限流，媒体等待限流解除后发送。", code = "TG-429"))
                    }
                    db.noteUploadEvent(entry.item.id, entry.logScope, "retry", UploadLogStage.DIVIDER, issue)
                })
            }
        } catch (rejection: OptionalDividerRejected) {
            // 仅 Telegram 明确拒绝文字本身，并已清除其发送检查点时，才能略过该装饰消息。
            rejectedTextDividers.add(dividerKey)
            db.noteUploadEvent(entry.item.id, entry.logScope, "skip", UploadLogStage.DIVIDER,
                UploadIssue.fromLegacyDetail(rejection.failure.diagnostic))
        } catch (failure: MediaFailure) {
            if (failure.scope == FailureScope.CHANNEL) throw DividerTargetRejected(failure)
            if (entry.liveSlot != null && failure.code == "NET-BODY") {
                rejectedTextDividers.add(dividerKey)
                db.noteUploadEvent(entry.item.id, entry.logScope, "skip", UploadLogStage.DIVIDER, UploadIssue.of(failure.code))
                return
            }
            throw failure
        }
    }

    private fun withDeliveryCheckpoint(
        db: SyncDbHelper, checkRoute: () -> Unit, onTransmit: (Boolean) -> Unit, begin: () -> Long,
        send: (beforeTransmit: () -> Unit, definitelyNotDelivered: () -> Unit) -> Unit
    ) {
        var attempt: Long? = null
        try {
            send(
                {
                    checkActive()
                    check(attempt == null)
                    checkRoute()
                    attempt = persist(begin)
                    try {
                        synchronized(startLock) {
                            checkActive()
                            checkRoute()
                            onTransmit(true)
                        }
                    } catch (changed: InterruptedException) {
                        val id = checkNotNull(attempt)
                        persist { db.resolvePendingDelivery(id, delivered = false) }
                        throw changed
                    }
                },
                {
                    attempt?.let { id -> persist { db.resolvePendingDelivery(id, delivered = false) } }
                    attempt = null
                    onTransmit(false)
                }
            )
        } catch (uncertain: DeliveryUnconfirmed) {
            val id = checkNotNull(attempt)
            persist { db.savePendingDiagnostic(id, uncertain.diagnostic) }
            throw uncertain
        }
        val confirmed = checkNotNull(attempt)
        val receivedAt = System.currentTimeMillis()
        check(persist { db.resolvePendingDelivery(confirmed, delivered = true, officialReceiptMs = receivedAt) })
        onTransmit(false)
    }

    private fun isRetryableSqliteError(error: SQLiteException): Boolean = when (error) {
        is SQLiteFullException,
        is SQLiteDatabaseLockedException,
        is SQLiteTableLockedException -> true
        is SQLiteConstraintException,
        is SQLiteDatabaseCorruptException,
        is SQLiteReadOnlyDatabaseException,
        is SQLiteCantOpenDatabaseException,
        is SQLiteMisuseException,
        is SQLiteAccessPermException,
        is SQLiteDatatypeMismatchException -> false
        else -> {
            val msg = error.message.orEmpty().lowercase(Locale.ROOT)
            "database is locked" in msg || "database is full" in msg || "busy" in msg
        }
    }

    private fun <T> persist(write: () -> T): T {
        var retries = 0
        while (true) {
            try {
                return write()
            } catch (error: SQLiteException) {
                if (!isRetryableSqliteError(error) || ++retries > MAX_PERSIST_RETRIES) {
                    throw error
                }
                change { it.copy(detail = "[SYNC-DB] 等待写入本地进度，请检查剩余空间。") }
                checkActive()
                Thread.sleep(5000)
            }
        }
    }

    private fun checkActive() {
        if (stopped || finishing || Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    private fun change(transform: (SyncSnapshot) -> SyncSnapshot) {
        val updated = synchronized(stateLock) {
            if (stopped) return@synchronized false
            snapshot = transform(snapshot)
            true
        }
        if (updated) notifySnapshotListeners()
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val pause = PendingIntent.getService(
            this, 2, Intent(this, SyncService::class.java).setAction(ACTION_PAUSE), PendingIntent.FLAG_IMMUTABLE
        )
        // 历史与实时同时开启时，实时照片要等历史完成。标题直接说明，并提供一键先发实时照片。
        val waitingForHistory = sessionMode == SyncMode.COMBINED && !finishing
        val realtimeOnly = sessionMode == SyncMode.REALTIME_ONLY && !finishing
        val endHistory = PendingIntent.getService(
            this, 3, Intent(this, SyncService::class.java).setAction(ACTION_END_HISTORY_PRIORITY), PendingIntent.FLAG_IMMUTABLE
        )
        val title = when {
            realtimeOnly -> getString(R.string.sync_notice_realtime_active)
            waitingForHistory -> getString(R.string.sync_notice_waiting_history_title)
            else -> getString(R.string.sync_notification_title, getString(R.string.app_name))
        }
        val state = snapshot
        val contentText = when {
            realtimeOnly -> null
            waitingForHistory -> getString(R.string.sync_notice_waiting_history) + "\n" + text
            else -> text
        }
        val progressMax = if (!realtimeOnly && state.scanComplete && state.total > 0) state.total else 0
        val progressCurrent = if (progressMax > 0) (state.uploaded + state.skipped).coerceIn(0, progressMax) else 0
        val indeterminate = !realtimeOnly && !state.scanComplete
        val shortCriticalText = when {
            realtimeOnly -> "实时同步"
            waitingForHistory -> "历史补传"
            progressMax > 0 -> "${state.uploaded}/$progressMax"
            else -> "同步中"
        }
        return LiveCapsuleNotifier.buildSyncNotification(
            context = this,
            channelId = CHANNEL,
            title = title,
            contentText = contentText,
            openIntent = open,
            pauseIntent = pause,
            waitingForHistory = waitingForHistory,
            endHistoryIntent = endHistory,
            startedAtWallMs = if (realtimeOnly) 0L else startedAtWallMs,
            progressCurrent = progressCurrent,
            progressMax = progressMax,
            indeterminate = indeterminate,
            shortCriticalText = shortCriticalText
        )
    }

    private fun notifyStatus(force: Boolean = false) {
        val notice = synchronized(stateLock) {
            val now = SystemClock.elapsedRealtime()
            if (stopped || finishing || (!force && now < nextProgressNotification)) return
            val realtime = sessionMode == SyncMode.REALTIME_ONLY
            if (realtime && lastNoticeRealtime) null else {
                lastNoticeRealtime = realtime
                nextProgressNotification = now + 1500
                val state = snapshot
                val progress = "${state.displayStatus} · 已同步 ${state.uploaded} / ${state.total}"
                notification(progress)
            }
        }
        if (notice != null) {
            runCatching { manager?.notify(NOTIFICATION, notice) }
        }
        LiveCapsuleNotifier.notifyWidgets(applicationContext, force = force)
    }

    private fun notifyFailure(reason: String, scope: LogMediaScope, needsVerification: Boolean = false,
        rejectedToken: Boolean = false, targetRejected: Boolean = false) {
        val mgr = manager ?: return
        val notice = synchronized(stateLock) {
            val now = SystemClock.elapsedRealtime()
            if (stopped || !mgr.areNotificationsEnabled()) return
            recentFailureNotices.entries.removeAll { it.value <= now }
            if (recentFailureNotices.putIfAbsent(scope to reason, now + 60_000L) != null) return
            val intent = Intent(this, MainActivity::class.java)
                .putExtra(EXTRA_REJECTED_TARGET, targetRejected)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_SHOW_LOG, true)
                .putExtra(EXTRA_LOG_SCOPE, scope.name)
                .putExtra(EXTRA_LOG_PENDING, needsVerification)
                .putExtra(EXTRA_REJECTED_TOKEN, rejectedToken)
            val request = when {
                targetRejected -> 40 + scope.ordinal
                rejectedToken -> 30 + scope.ordinal
                else -> 10 + 2 * scope.ordinal + if (needsVerification) 1 else 0
            }
            val open = PendingIntent.getActivity(this, request, intent, PendingIntent.FLAG_IMMUTABLE)
            val title = when {
                targetRejected -> R.string.divider_target_rejected_title
                needsVerification -> R.string.sync_verification_title
                else -> R.string.sync_failure_title
            }
            NotificationCompat.Builder(this, CHANNEL)
                .setSilent(true)
                .setContentTitle(getString(title, getString(R.string.app_name)))
                .setContentText(getString(if (targetRejected) R.string.divider_target_rejected_notice
                    else R.string.trace_notification_check_log))
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setContentIntent(open)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .build()
        }
        runCatching { mgr.notify(FAILURE_NOTIFICATION, notice) }
    }

    override fun onDestroy() {
        val activeTask = synchronized(startLock) {
            stopped = true
            if (activeService === this) activeService = null
            synchronized(stateLock) {
                val detail = if (userPaused) getString(R.string.background_paused_detail) else snapshot.displayDetail
                snapshot = snapshot.copy(
                    running = false, status = stopReason, detail = detail, realtimeStartedAtElapsedMs = null,
                    connectionWait = null, queueHead = null, targetHeads = emptyMap(), pendingReviewTargets = 0,
                    waitingForReceiptReview = false
                )
            }
            val currentTask = task
            task = null
            startLock.notifyAll()
            currentTask
        }
        notifySnapshotListeners()
        ForwardingRoutes.clearDecryptedCache()
        LiveCapsuleNotifier.notifyWidgets(applicationContext, force = true)
        main.removeCallbacks(checkBackgroundAccess)
        activeTask?.cancel(true)
        senders.forEach { it.cancel() }
        cancelScan.cancel()
        if (compressAttached) VideoCompressWorkshop.detach()
        compressingEntries.clear()
        compressDeferredMarked.clear()
        recordingRelay?.stop(joinTimeoutMs = 500L)
        recordingRelay = null
        LockedRecordings.release()
        // 仅当内置代理核心在运行时才启动后台停止线程，避免空闲退出时创建无用线程。
        if (ClashCore.isRunning) {
            Thread(ClashCore::stop, "TgPhotoLy-clash-stop").start()
        }
        if (registered) runCatching { contentResolver.unregisterContentObserver(observer) }
        if (networkRegistered) runCatching { connectivity?.unregisterNetworkCallback(networkObserver) }
        forceReleaseWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { manager?.cancel(NOTIFICATION) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

/** 实时同步：年份和照片 / 视频规则照旧，截屏与否只由实时来源勾选决定。 */
internal fun allowsLive(rules: SyncRules, sources: Set<PhotoOrigin>, year: Int, item: MediaItem): Boolean =
    item.origin in sources && rules.allows(year, item.image, screenshot = false)
