package com.local.tgphotosync

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

internal class RecordingService : BackupForegroundService() {
    companion object {
        private const val NOTICE = 1012
        private const val PAUSE = "com.local.tgphotosync.PAUSE_RECORDINGS"
        private const val START_HOME = "com.local.tgphotosync.START_HOME_RECORDINGS"
        private val worker = Executors.newSingleThreadExecutor()
        @Volatile var activeSession: String? = null
            private set
        @Volatile var activeHomeSession: String? = null
            private set
        @Volatile private var owner: RecordingService? = null
        @Volatile var progress: String = ""
            private set
        @Volatile var historyStarting: Boolean = false
            private set

        fun cancelRun(run: String) {
            owner?.takeIf { it.session == run }?.let {
                it.transport?.cancel()
                it.homeEvents?.offer(Unit)
                it.main.post {
                    if (it.session == run && !RecordingConsent.grantedHere(run)) it.stopSelfResult(it.latestStartId)
                }
            }
        }

        fun startHistory(context: Context, inventory: HistoricalRecordingInventory,
                         expectedTarget: String? = null, expectedRevision: Long? = null) {
            val prefs = RecordingSettings.prefs(context)
            synchronized(HomeRecordingSync) {
                require(!historyStarting && !prefs.contains("session") && activeSession == null &&
                    !HomeRecordingSync.isActive(context)) { "请先暂停正在运行的录音同步，等它停止后再开启。" }
                historyStarting = true
            }
            try {
                require(RecordingLibrary.granted(context)) { "请先允许应用读取录音。" }
                require(inventory.sources.isNotEmpty() && inventory.sources == RecordingSources.load(context)) {
                    "录音来源已变化，请重新统计后开启。"
                }
                val target = HistoricalRecordingSettings.target(context)
                val revision = HistoricalRecordingSettings.revision(context)
                require((expectedTarget == null || expectedTarget == target) &&
                    (expectedRevision == null || expectedRevision == revision)) {
                    "历史录音接收设置已变化，请重新确认录音清单。"
                }
                SyncContinuity.ensureSyncNotificationChannel(context)
                require(SyncContinuity.canShowSyncNotification(context)) { "请先允许同步通知，再开启历史录音同步。" }
                RecordingJournal(context).use {
                    require(it.pending() == null) { "请先核对上一条历史录音是否已收到。" }
                }
                val run = UUID.randomUUID().toString()
                try {
                    inventory.save(context, run, target, revision)
                } catch (_: Exception) {
                    throw RecordingProblem("无法保存本次录音清单，请检查手机剩余空间。")
                }
                require(HistoricalRecordingSettings.revision(context) == revision &&
                    HistoricalRecordingSettings.target(context) == target && RecordingSources.load(context) == inventory.sources) {
                    "录音设置已变化，请重新统计后开启。"
                }
                if (!RecordingSources.save(context, inventory.sources) ||
                    !RecordingConsent.grant(context, run, prefs.edit().putString("session", run)
                        .putString("status", "正在启动历史录音同步"))) {
                    prefs.edit().remove("session").commit()
                    throw RecordingProblem("无法保存历史录音任务，请检查手机剩余空间。")
                }
                try {
                    ContextCompat.startForegroundService(context, Intent(context, RecordingService::class.java))
                } catch (_: RuntimeException) {
                    val reason = "系统未能开启历史录音，请检查通知后重新开启。"
                    paused(context, reason)
                    throw RecordingProblem(reason)
                }
            } finally {
                historyStarting = false
            }
        }

        fun resume(context: Context) {
            val run = RecordingSettings.prefs(context).getString("session", null)
            if (run == null) {
                HomeRecordingSync.ensureResumed(context)
                return
            }
            if (HomeRecordingSync.isActive(context)) return
            if (!mayResumeHistory(context, run)) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, RecordingService::class.java))
            } catch (_: IllegalStateException) {
                paused(context, "系统限制了后台启动，请打开历史录音同步页重新开启。")
            } catch (_: SecurityException) {
                paused(context, "缺少前台运行权限，请检查通知和电池设置后重新开启。")
            }
        }

        private fun mayResumeHistory(context: Context, run: String): Boolean {
            if (RecordingConsent.allowProcess(context, run)) return true
            paused(context, "录音已停止，请在历史录音页重新确认清单。")
            return false
        }

        fun paused(context: Context, message: String): Boolean = synchronized(HomeRecordingSync) {
            val prefs = RecordingSettings.prefs(context)
            val run = prefs.getString("session", null) ?: return@synchronized true
            val revoked = RecordingConsent.revoke(context, run)
            cancelRun(run)
            val saved = prefs.edit().remove("session").putString("status", message).commit()
            if (!saved) prefs.edit().remove("session")
                .putString("status", "已停止本次发送，暂停状态未能写入。请检查手机存储后再试。").commit()
            revoked && saved
        }

        fun launchHome(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, RecordingService::class.java).setAction(START_HOME))
        }

        fun wakeHome() {
            owner?.homeEvents?.offer(Unit)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var latestStartId = 0
    @Volatile private var session: String? = null
    @Volatile private var sessionStartedWallMs = 0L
    private var homeMode = false
    @Volatile private var homeEvents: ArrayBlockingQueue<Unit>? = null
    private var task: Future<*>? = null
    @Volatile private var transport: TelegramSender? = null
    @Volatile private var cancelled = false
    private val shutdown = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SHUTDOWN) session?.let { RecordingConsent.noteShutdown(context, it) }
        }
    }
    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(this, shutdown, IntentFilter(Intent.ACTION_SHUTDOWN), ContextCompat.RECEIVER_NOT_EXPORTED)
    }
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        // Android can terminate the process even after stopSelf if this foreground start was never acknowledged.
        // Promote before looking up credentials, querying exit history, or rejecting a stale command.
        val promoted = try {
            SyncContinuity.ensureSyncNotificationChannel(this)
            startForeground(NOTICE, session?.let { notice(it, homeMode) } ?: checkingNotice())
            true
        } catch (_: RuntimeException) { false }
        val prefs = RecordingSettings.prefs(this)
        val history = prefs.getString("session", null)?.takeIf { mayResumeHistory(this, it) }
        val home = HomeRecordingSync.session(this)?.takeIf { HomeRecordingSync.mayRun(this, it) }
        val homeRequested = home != null && (history == null || (homeMode && session == home))
        val wanted = if (homeRequested) home else history
        if (!promoted || !SyncContinuity.canShowSyncNotification(this)) {
            if (wanted != null) finish(wanted, homeRequested, "请允许同步通知，再重新开启录音同步。")
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == PAUSE) {
            if (wanted != null && wanted == intent.getStringExtra("session")) {
                val saved = if (homeRequested) HomeRecordingSync.finish(this, wanted, HomeRecordingSync.PAUSED)
                    else paused(this, "已暂停历史录音同步。")
                if (!saved) android.widget.Toast.makeText(this, "已停止本次发送，暂停状态未能写入。请检查手机存储后再试。",
                    android.widget.Toast.LENGTH_LONG).show()
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
            return if (session != null) START_STICKY else {
                stopSelfResult(startId)
                START_NOT_STICKY
            }
        }
        if (wanted == null) { stopSelfResult(startId); return START_NOT_STICKY }
        if (session != wanted || sessionStartedWallMs == 0L) {
            sessionStartedWallMs = System.currentTimeMillis()
        }
        try {
            startForeground(NOTICE, notice(wanted, homeRequested))
        } catch (_: RuntimeException) {
            finish(wanted, homeRequested, "请允许同步通知，再重新开启录音同步。")
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (session == wanted && task?.isDone == false) return START_STICKY
        if (homeRequested) getSystemService(NotificationManager::class.java).cancel(NOTICE + 1)
        transport?.cancel()
        task?.cancel(true)
        session = wanted
        homeMode = homeRequested
        owner = this
        activeSession = wanted
        activeHomeSession = wanted.takeIf { homeRequested }
        progress = "正在检查录音"
        LiveCapsuleNotifier.notifyWidgets(this, force = true)
        task = worker.submit {
            var reason: String? = null
            try {
                reason = synchronize(wanted, homeRequested)
            } catch (stop: InterruptedException) {
                reason = stop.message ?: "录音同步已停止，可重新开启。"
                Thread.currentThread().interrupt()
            } catch (_: SecurityException) {
                reason = "读取录音的权限已关闭，请在系统设置里允许读取音乐和音频。"
            } catch (error: RecordingProblem) {
                reason = error.message
            } catch (_: IllegalArgumentException) {
                reason = "请核验机器人令牌和录音接收目标后重新开启。"
            } catch (_: Exception) {
                reason = "无法读取录音或保存进度，请检查存储空间后重新开启。"
            } finally {
                main.post {
                    if (session == wanted && !cancelled) {
                        if (homeRequested && HomeRecordingSync.session(this) == wanted && reason != null &&
                            SyncContinuity.canShowSyncNotification(this)) notifyHomeError(requireNotNull(reason))
                        finish(wanted, homeRequested, reason ?: "录音同步已停止，可重新开启。")
                        stopSelfResult(latestStartId)
                    }
                }
            }
        }
        return START_STICKY
    }

    private fun finish(run: String, home: Boolean, message: String) {
        if (home) HomeRecordingSync.finish(this, run, message)
        else if (RecordingSettings.prefs(this).getString("session", null) == run) paused(this, message)
        LiveCapsuleNotifier.notifyWidgets(this, force = true)
    }

    private fun synchronize(run: String, home: Boolean): String? {
        if (!RecordingConsent.grantedHere(run)) throw InterruptedException()
        val prefs = RecordingSettings.prefs(this)
        if (!RecordingLibrary.granted(this)) throw SecurityException()
        val frozen = if (home) null else {
            HistoricalRecordingInventory.load(this, run)
                ?: throw RecordingProblem("旧版任务已暂停，请在历史录音同步页使用历史录音专用机器人并重新确认清单。")
        }
        val homeRoute = if (home) RecordingConsent.liveRoute(this) else null
        if (homeRoute != null && !RecordingConsent.sameLiveRoute(this, homeRoute))
            throw RecordingProblem("实时录音接收设置已变化，请重新确认后再开启。")
        val revision = homeRoute?.credential ?: HistoricalRecordingSettings.revision(this)
        val historicalTarget = if (frozen != null) HistoricalRecordingSettings.target(this) else null
        val token = if (home) HomeAudioDestination.token(this) else HistoricalRecordingSettings.token(this)
        if (frozen != null && (frozen.revision != revision || frozen.target != historicalTarget))
            throw RecordingProblem("历史录音接收设置已变化，请重新确认录音清单。")
        fun active() {
            val wanted = if (home) HomeRecordingSync.session(this) else prefs.getString("session", null)
            if (cancelled || Thread.currentThread().isInterrupted || wanted != run || !RecordingConsent.grantedHere(run))
                throw InterruptedException()
            val currentRevision = if (home) HomeAudioDestination.revision(this) else HistoricalRecordingSettings.revision(this)
            if (revision != currentRevision)
                throw InterruptedException("机器人令牌已变化，请重新核验录音接收目标。")
            if (home) {
                val routeRevision = LiveForwardRoutes.recordingRevision(this)
                if (routeRevision != homeRoute?.route) {
                    throw InterruptedException("实时录音接收设置已变化，重新核验后再开启。")
                }
            } else if (HistoricalRecordingSettings.savedDestination(this)?.id != historicalTarget) {
                throw InterruptedException("历史录音接收设置已变化，请重新确认清单。")
            }
        }
        fun report(message: String) {
            active()
            progress = message
        }
        active()
        val events = ArrayBlockingQueue<Unit>(1)
        if (home) homeEvents = events
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) { events.offer(Unit) }
        }
        if (home) contentResolver.registerContentObserver(android.net.Uri.parse("content://media"), true, observer)
        try {
            OriginalMediaStage.prune(cacheDir)
            var beforeDelivery: (() -> Unit)? = null
            val sender = TelegramSender(this, token, {
                active()
                if (!SyncContinuity.canShowSyncNotification(this) ||
                    getSystemService(NotificationManager::class.java).activeNotifications.none { it.id == NOTICE })
                    throw InterruptedException("同步通知已关闭或移除，请允许通知后重新开启。")
                beforeDelivery?.invoke()
            }, ::report)
            transport = sender
            RecordingJournal(this, live = home).use { journal ->
                val boundary = if (home) HomeRecordingBoundary(this, run) else null
                fun pump(target: String) = RecordingPump(cacheDir, journal, target, ::active, ::report,
                    describe = { it.withAudioMetadata(this) }, live = home,
                    onRejectedCredential = { code -> ForwardingRoutes.recordRejectedCredential(this, token, code) },
                    includeCallParticipant = { RecordingCaptionSettings.includesCallParticipant(this) })
                val liveTargets = homeRoute?.targets.orEmpty()
                if (home && liveTargets.isEmpty()) {
                    throw RecordingProblem("未配置有效的实时录音接收方向，请先在设置中核验转发方向。")
                }
                val livePumps = liveTargets.keys.associateWith(::pump)
                val historyPump = historicalTarget?.let(::pump)
                val blocked = mutableMapOf<String, String>()
                if (home) HomeRecordingSync.beginCounting(this, run, journal, liveTargets.keys)
                val open: (RecordingFile) -> InputStream = { contentResolver.openInputStream(it.uri) ?: throw IOException() }
                while (true) {
                    active()
                    if (!SyncContinuity.canShowSyncNotification(this))
                        throw RecordingProblem("同步通知已关闭，请允许通知后重新开启。")
                    try {
                        if (frozen != null) {
                            val target = checkNotNull(historicalTarget)
                            val pump = checkNotNull(historyPump)
                            pump.requireNoPending()
                            val inventory = frozen.inventory
                            val scan = inventory.inspect(this)
                            val prior = journal.statesForVersions(target, inventory.confirmedVersions)
                            val outstandingOffline = scan.offlineIds - prior.keys
                            val offline = outstandingOffline.size
                            val offlineLabel = inventory.choices.filter { it.id in outstandingOffline }.groupingBy { it.volume }
                                .eachCount().entries.joinToString("、") { "${it.key}（${it.value} 条）" }
                            if (offline > 0 && !inventory.continueOnline) {
                                report("等待存储卷 $offlineLabel 重新连接；暂停后可重新选择只发送可读项。")
                                events.poll(10, TimeUnit.SECONDS)
                                continue
                            }
                            val files = scan.files
                            pump.pass(files, { inventory.currentFile(this, it) }, open, sender, finishEmpty = true)
                            val states = journal.statesForVersions(target, inventory.confirmedVersions)
                            if (files.all { it.id in states }) {
                                val accounted = states.filterValues { it != "changed" }.keys + outstandingOffline
                                val changed = inventory.confirmedCount - accounted.size
                                val sent = states.values.count { it == "sent" }
                                val skipped = states.values.count { it == "skip" }
                                val failed = states.values.count { it == "fail" }
                                return "已确认 ${inventory.confirmedCount} 条，已发送 $sent，已跳过 $skipped，失败 $failed，" +
                                    "已移除或发生变化 $changed。" + (if (offline > 0) "离线 $offline 条：$offlineLabel。" else "") +
                                    (if (changed > 0) "请重新核对：" + inventory.missingExamples(accounted).joinToString("、") else "")
                            }
                            report("正在处理已确认的历史录音")
                        } else {
                            if (!RecordingLibrary.granted(this)) throw SecurityException()
                            val scan = checkNotNull(boundary).scan()
                            val unfinished = mutableSetOf<String>()
                            for ((target, sources) in liveTargets) {
                                val candidates = scan.filter { it.origin in sources }.associateBy { it.entry.file }
                                if (target !in blocked) {
                                    try {
                                        livePumps.getValue(target).pass(candidates.keys.toList(),
                                            { file -> candidates[file]?.currentFile(this) }, open, sender,
                                            selected = { file -> candidates[file]?.selected(this) == true },
                                            guard = { beforeDelivery = it },
                                            onParentSent = {
                                                HomeRecordingSync.refreshCount(this, journal)
                                                LiveCapsuleNotifier.notifyWidgets(this, force = false)
                                            })
                                    } catch (hold: RecordingTargetBlocked) {
                                        blocked[target] = checkNotNull(hold.message)
                                    }
                                }
                                val terminal = journal.terminalStates(target, candidates.keys.toList())
                                unfinished += candidates.keys.filter { it.id !in terminal }.map { it.id }
                            }
                            boundary.forgetTerminal(scan.map { it.entry.file.id }.filterNot(unfinished::contains).toSet())
                            if (blocked.size == liveTargets.size) {
                                if (blocked.size == 1) throw RecordingProblem(blocked.values.single())
                                val pending = journal.pendingTargets().count { it in blocked }
                                throw RecordingProblem(if (pending == blocked.size) "两个实时接收方向均有录音待核对。"
                                    else "两个实时接收方向均已暂停。请检查转发设置，并核对发送结果后再开启。")
                            }
                            report(if (blocked.isEmpty()) "正在监听新录音"
                                else if (journal.pendingTargets().any { it in blocked }) "一个方向待核对，另一方向继续接收新录音。"
                                else "一个方向发送受阻，另一方向继续接收新录音。")
                        }
                    } catch (_: IOException) {
                        report("系统媒体库暂时无法读取录音，将自动重试")
                    }
                    val delay = historyPump?.nextCheckDelay() ?: livePumps.filterKeys { it !in blocked }
                        .values.minOfOrNull(RecordingPump::nextCheckDelay) ?: 60_000L
                    events.poll(delay, TimeUnit.MILLISECONDS)
                }
            }
        } finally {
            if (home) {
                homeEvents = null
                HomeRecordingSync.clearReadiness(run)
            }
            if (home) contentResolver.unregisterContentObserver(observer)
        }
    }

    private fun notifyHomeError(reason: String) {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_OPEN_HOME, true)
        val open = PendingIntent.getActivity(this, NOTICE + 1, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(this, SyncService.CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_error).setContentTitle("实时录音已暂停")
            .setContentText(reason).setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            .setContentIntent(open).setAutoCancel(true).setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build()
        try {
            getSystemService(NotificationManager::class.java).notify(NOTICE + 1, notification)
        } catch (_: SecurityException) {
            // The system can revoke notifications between the channel check and delivery.
        }
    }

    private fun notice(run: String, home: Boolean): Notification {
        val destination = if (home) MainActivity::class.java else RecordingActivity::class.java
        val open = PendingIntent.getActivity(this, NOTICE, Intent(this, destination),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val pause = PendingIntent.getService(this, NOTICE, Intent(this, RecordingService::class.java)
            .setAction(PAUSE).putExtra("session", run), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val twoTargets = home && runCatching { RecordingConsent.liveRoute(this).targets.size == 2 }.getOrDefault(false)
        return LiveCapsuleNotifier.buildRecordingNotification(
            context = this,
            channelId = SyncService.CHANNEL,
            title = getString(R.string.lock_notice_recording),
            contentText = if (twoTargets) "备份至两个已核验的接收方向，可在通知中暂停" else getString(R.string.lock_notice_active),
            publicTitle = "录音备份运行中",
            publicText = if (twoTargets) "备份至两个方向，可在通知中暂停" else "可在通知中暂停",
            openIntent = open,
            pauseIntent = pause,
            startedAtWallMs = sessionStartedWallMs,
            shortCriticalText = if (home) "实时录音" else "历史录音"
        )
    }

    private fun checkingNotice(): Notification = LiveCapsuleNotifier.buildRecordingCheckingNotification(
        context = this,
        channelId = SyncService.CHANNEL,
        title = "正在核对录音备份授权"
    )

    override fun onDataSyncTimeout() {
        session?.let { finish(it, homeMode, "系统后台备份时间已用完，已暂停。请打开应用重新确认后继续。") }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        cancelled = true
        unregisterReceiver(shutdown)
        transport?.cancel()
        task?.cancel(true)
        // 等发送线程退出后再开放待核对操作，以免旧请求的回执覆盖手动确认。
        worker.execute {
            main.post {
                if (owner === this) {
                    owner = null
                    activeSession = null
                    activeHomeSession = null
                    progress = ""
                    LiveCapsuleNotifier.notifyWidgets(this, force = true)
                }
            }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
