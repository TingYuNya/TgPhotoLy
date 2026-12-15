package com.local.tgphotosync

import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.SystemClock
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 实时录音发送。与相册队列完全分开，独立线程定时检查已授权的录音文件夹：
 * 来源：授权的录音文件夹、录音机私有目录（经 Shizuku，可选）、从其他 App 分享过来的录音。
 * 授权之后新增或仍在写入的录音，等大小和修改时间稳定后，按接收窗口发送原文件。
 * 授权之前已有的录音自动补传：新录音优先，每轮最多补一条，从最早的开始，配文注明「历史补传」。
 * 同一录音对同一接收方只发一次；回执丢失时最多自动补发一次并标「（补）」。
 */
internal class RecordingRelay(
    private val context: Context,
    /** 共用同步服务的断网等待与恢复，断网时不空转。 */
    private val connectionRetry: () -> TelegramConnectionRetry,
    /** 实时同步正在运行（非仅历史模式）时为 true。 */
    private val realtimeActive: () -> Boolean
) {
    companion object {
        internal const val STABLE_MS = 10_000L
        private const val BUSY_DELAY_MS = 4_000L
        private const val IDLE_DELAY_MS = 20_000L
        private const val ERROR_DELAY_MS = 60_000L
        private const val MAX_ATTEMPTS = 2

        /** 给主页看的当前状态；null 表示一切正常。 */
        @Volatile internal var status: String? = null
            private set

        /** 最近一轮检查走到哪一步，只含计数和阶段，不含文件名，供离线检查诊断。 */
        @Volatile internal var trace: String = "未开始"
            private set

        /** 离线检查在启动服务前注入的断网处理，避免依赖服务启动后的替换。 */
        @Volatile internal var testConnectionRetry: TelegramConnectionRetry? = null

        /** 还没补传完的历史录音条数（按录音计，不按接收方），0 表示补完或没有。 */
        @Volatile internal var backlog: Int = 0
            private set

        /** 离线检查可缩短稳定等待。 */
        @Volatile internal var stableMs = STABLE_MS
    }

    private data class Observation(val size: Long, val modified: Long, val seenAt: Long)

    private val wake = ArrayBlockingQueue<Unit>(1)
    private val seen = HashMap<String, Observation>()
    @Volatile private var stopped = false
    @Volatile private var sender: TelegramSender? = null
    private var senderToken: String? = null
    private var thread: Thread? = null

    fun start() {
        thread = Thread(::loop, "TgPhotoLy-recording").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        stopped = true
        sender?.cancel()
        thread?.interrupt()
    }

    fun wake() {
        wake.offer(Unit)
    }

    private fun checkActive() {
        if (stopped || Thread.currentThread().isInterrupted || !realtimeActive()) throw InterruptedException()
    }

    private fun loop() {
        val db = SyncDbHelper(context)
        try {
            while (!stopped) {
                val delay = try {
                    pass(db)
                } catch (_: InterruptedException) {
                    if (stopped) break
                    trace = "检查被中断"
                    IDLE_DELAY_MS
                } catch (_: SQLiteException) {
                    status = "录音发送记录暂时无法写入，稍后自动重试"
                    ERROR_DELAY_MS
                } catch (_: IOException) {
                    status = "录音文件夹暂时无法读取，稍后自动重试"
                    ERROR_DELAY_MS
                } catch (_: SecurityException) {
                    status = "录音文件夹授权已失效，请在主页重新授权"
                    ERROR_DELAY_MS
                }
                try {
                    wake.poll(delay, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    if (stopped) break
                }
            }
        } finally {
            db.close()
        }
    }

    /** 检查一轮，返回下一轮前的等待时间。 */
    private fun pass(db: SyncDbHelper): Long {
        trace = "开始检查"
        if (!realtimeActive() || !RecordingAccess.anyEnabled(context)) {
            trace = "未运行或未勾选"
            status = null
            backlog = 0
            seen.clear()
            return IDLE_DELAY_MS
        }
        val targets = RealtimeSyncSettings.recordingTargets(context)
        // 每条录音按录音年份确定接收方（与照片规则一致），同一年份只查一次。
        val byYear = HashMap<Int, List<String>>()
        fun targetsOf(file: RecordingDocument): List<String> {
            val year = Instant.ofEpochMilli(file.recordedAt).atZone(ZoneId.systemDefault()).year
            return byYear.getOrPut(year) { RealtimeSyncSettings.recordingTargets(context, year) }
        }
        if (targets.isEmpty()) {
            status = "勾选了录音的接收窗口还没有确认接收方"
            return IDLE_DELAY_MS
        }
        val token = try {
            ForwardingRoutes.usableToken(context, ForwardingRoutes.botToken(context))
        } catch (_: IllegalArgumentException) {
            status = "机器人令牌不可用，录音暂停发送"
            return IDLE_DELAY_MS
        }
        // 三个来源：授权的录音文件夹、录音机私有目录（Shizuku）、手动分享过来的录音。某个来源不可用时其他照常发送。
        var problem: String? = null
        val all = ArrayList<RecordingDocument>()
        if (RecordingAccess.state(context) == RecordingAccessState.READY) {
            all += RecordingAccess.files(context)
        } else {
            problem = "录音文件夹授权已失效，请在主页点「录音」重新授权"
        }
        if (LockedRecordings.enabled(context)) {
            try {
                all += LockedRecordings.files(context)
            } catch (unavailable: LockedRecordingsUnavailable) {
                problem = problem ?: unavailable.message
            }
        }
        all.retainAll { it.size > 0 }
        val shared = SharedRecordings.files(context)
        val since = RecordingAccess.since(context)
        val now = System.currentTimeMillis()
        val clock = SystemClock.elapsedRealtime()
        val files = all.filter { it.modified >= since }
        seen.keys.retainAll(files.mapTo(HashSet()) { it.documentId })
        var waiting = false
        // 令牌更换后重新建立发送连接。
        val transport = sender?.takeIf { senderToken == token }
            ?: TelegramSender(context, token, ::checkActive, report = {}, connectionRetry = testConnectionRetry ?: connectionRetry())
                .also { sender = it; senderToken = token }
        status = null
        trace = "文件 ${files.size} 个，分享 ${shared.size} 个，接收方 ${targets.size} 个"
        // 用户主动分享的录音已经写完，最先发送；全部接收方处理完后删除副本。
        for (file in shared) {
            val fileTargets = targetsOf(file)
            for (target in fileTargets) {
                checkActive()
                trace = "正在发送分享的录音"
                deliver(db, transport, file, target)
            }
            if (fileTargets.none { pending(db, file, telegramChannelKey(it)) }) SharedRecordings.remove(context, file)
        }
        for (file in files.sortedBy { it.recordedAt }) {
            checkActive()
            val previous = seen[file.documentId]
            if (previous == null || previous.size != file.size || previous.modified != file.modified) {
                seen[file.documentId] = Observation(file.size, file.modified, clock)
                waiting = true
                continue
            }
            // 通话录音在通话期间持续写入：大小和修改时间都要稳定一段时间才发送。
            if (clock - previous.seenAt < stableMs || now - file.modified < stableMs) {
                waiting = true
                continue
            }
            for (target in targetsOf(file)) {
                checkActive()
                trace = "正在发送（${file.kind.label}）"
                deliver(db, transport, file, target)
            }
        }
        // 授权前已有的录音：早已写完，不需要等稳定；新录音处理完后每轮补一条，保证新录音随时能插队。
        val history = all.filter { it.modified < since }.sortedBy { it.recordedAt }
            .filter { file -> targetsOf(file).any { pending(db, file, telegramChannelKey(it)) } }
        backlog = history.size
        history.firstOrNull()?.let { file ->
            for (target in targetsOf(file)) {
                checkActive()
                trace = "正在补传历史录音（${file.kind.label}）"
                deliver(db, transport, file, target, history = true)
            }
            backlog = (history.size - 1).coerceAtLeast(0)
        }
        if (status == null) status = problem
        trace = if (waiting) "等待录音写完" else if (history.isNotEmpty()) "历史录音补传中" else "本轮完成"
        return if (waiting || history.size > 1) BUSY_DELAY_MS else IDLE_DELAY_MS
    }

    /** 这条录音对这个接收方还需要发送（没发过、换了内容，或失败次数未满）。 */
    private fun pending(db: SyncDbHelper, file: RecordingDocument, key: String): Boolean {
        val previous = db.recordingDelivery(file.documentId, key) ?: return true
        if (previous.size != file.size) return true
        return previous.state !in setOf("sent", "skipped") && previous.attempts < MAX_ATTEMPTS
    }

    private fun deliver(db: SyncDbHelper, transport: TelegramSender, file: RecordingDocument, target: String,
                        history: Boolean = false) {
        val key = telegramChannelKey(target)
        // 同一编号、同样大小视为同一条录音；修改时间可能被系统重写，不作为新版本依据。
        if (!pending(db, file, key)) return
        val attempt = db.beginRecordingDelivery(file, key)
        if (file.size > MAX_MEDIA_BYTES) {
            db.finishRecordingDelivery(file.documentId, key, "skipped", "超过 49.5 MiB，请在录音机里手动分享", refundAttempt = true)
            return
        }
        val time = Instant.ofEpochMilli(file.recordedAt).atZone(ZoneId.systemDefault()).toLocalDateTime()
        val caption = formatMediaCaption(time, source = if (history) "${file.kind.label}（历史补传）" else file.kind.label,
            resend = attempt > 1)
        var notDelivered = false
        try {
            transport.sendDocument(target, file.name, caption, file.size,
                definitelyNotDelivered = { notDelivered = true }, galleryOriginal = true) {
                try {
                    if (file.uri.scheme == LockedRecordings.SCHEME) LockedRecordings.open(context, file.uri)
                    else context.contentResolver.openInputStream(file.uri) ?: throw IOException()
                } catch (_: IOException) {
                    throw MediaFailure("无法读取录音", code = "MEDIA-READ")
                }
            }
            db.finishRecordingDelivery(file.documentId, key, "sent")
        } catch (failure: MediaFailure) {
            if (failure.status == "skip" || failure.code == "MEDIA-SIZE") {
                db.finishRecordingDelivery(file.documentId, key, "skipped", failure.diagnostic, refundAttempt = true)
            } else {
                db.finishRecordingDelivery(file.documentId, key, "unconfirmed", failure.diagnostic, refundAttempt = notDelivered)
                if (failure.scope != FailureScope.ITEM) status = "录音接收方暂时不可用：${failure.reason}"
            }
        } catch (unknown: DeliveryUnconfirmed) {
            db.finishRecordingDelivery(file.documentId, key, "unconfirmed", unknown.diagnostic)
        } catch (interrupted: InterruptedException) {
            db.finishRecordingDelivery(file.documentId, key, "unconfirmed", "发送被中断", refundAttempt = notDelivered)
            throw interrupted
        } catch (error: IOException) {
            db.finishRecordingDelivery(file.documentId, key, "unconfirmed", "[NET-IO] ${error.javaClass.simpleName}",
                refundAttempt = notDelivered)
            status = "网络不可用，录音稍后自动发送"
        }
    }
}
