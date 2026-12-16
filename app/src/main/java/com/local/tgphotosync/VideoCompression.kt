package com.local.tgphotosync

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import androidx.media3.common.MediaItem as Media3Item

/**
 * 超限视频的压缩规则（用户 2026-12-15 确认）：
 * 不超过机器人上限的视频保持原件；超限视频压到 720p；单个文件装不下的留待分卷；超过 60 分钟转手动。
 */
internal object VideoCompressPolicy {
    const val SHORT_SIDE = 720
    const val MAX_DURATION_MS = 60 * 60_000L
    const val VIDEO_BITRATE_CAP = 2_500_000
    const val VIDEO_BITRATE_FLOOR = 1_500_000
    const val AUDIO_BITRATE_ALLOWANCE = 160_000
    // 为封装、关键帧和码率波动预留约 3 MiB。
    private const val BUDGET_BYTES = MAX_MEDIA_BYTES - 3L * 1024 * 1024

    /** 仅供离线测试把小样片当作超限视频；正式运行始终等于 Telegram 机器人上限。 */
    @Volatile internal var oversizeThreshold = MAX_MEDIA_BYTES

    fun applies(item: MediaItem) = !item.image && item.size > oversizeThreshold

    sealed interface Plan
    data class SingleFile(val videoBitrate: Int) : Plan
    object NeedsVolumes : Plan
    object TooLong : Plan

    fun plan(durationMs: Long): Plan {
        if (durationMs <= 0L || durationMs > MAX_DURATION_MS) return TooLong
        val bitsPerSecond = BUDGET_BYTES * 8.0 / (durationMs / 1000.0) - AUDIO_BITRATE_ALLOWANCE
        if (bitsPerSecond < VIDEO_BITRATE_FLOOR) return NeedsVolumes
        return SingleFile(minOf(bitsPerSecond.toLong(), VIDEO_BITRATE_CAP.toLong()).toInt())
    }

    /** 按显示方向等比缩小，短边不超过 720，不放大；宽高取偶数以满足编码器。返回 null 表示保持原尺寸。 */
    fun outputSize(width: Int, height: Int, rotation: Int): Pair<Int, Int>? {
        if (width <= 0 || height <= 0) return null
        val (w, h) = if (rotation % 180 != 0) height to width else width to height
        val shortSide = minOf(w, h)
        if (shortSide <= SHORT_SIDE) return null
        val scale = SHORT_SIDE.toDouble() / shortSide
        fun even(value: Double) = (Math.round(value / 2.0) * 2).toInt().coerceAtLeast(2)
        return even(w * scale) to even(h * scale)
    }

    /** 发往 Telegram 的文件名：保留原名，标明 720p 压缩版。 */
    fun outputName(original: String): String = original.substringBeforeLast('.', original) + ".720p.mp4"
}

internal enum class CompressStage { WAITING_CONDITIONS, QUEUED, RUNNING, READY, UNAVAILABLE }

internal data class CompressStatus(
    val stage: CompressStage,
    val progress: Int = 0,
    val file: File? = null,
    val reason: String? = null
) {
    /** 队首说明。压缩期间同一接收方的其他照片照常发送。 */
    fun describe(): String = when (stage) {
        CompressStage.WAITING_CONDITIONS -> "超限视频等待充电并连接 Wi-Fi 后压缩，其他照片照常发送"
        CompressStage.QUEUED -> "超限视频排队等待压缩，其他照片照常发送"
        CompressStage.RUNNING -> "正在压缩超限视频（$progress%），其他照片照常发送"
        CompressStage.READY -> "压缩版已就绪"
        CompressStage.UNAVAILABLE -> reason ?: "无法压缩"
    }
}

/**
 * 压缩车间：独立的低优先级线程，同一时间只压一个视频，不占用任何发送通道。
 * 压好的文件按「原件编号 + 大小 + 修改时间」命名并放在应用私有目录，服务重启后仍可认出，
 * 原件一旦变化就对应新的文件名，不会把旧压缩版当成新原件发送。
 */
@OptIn(UnstableApi::class)
internal object VideoCompressWorkshop {
    private const val DIR = "video-compress"
    private const val PREFS = "video_compress"
    private const val KEY_IDLE_ONLY = "charging_wifi_only"
    private const val RECHECK_MS = 30_000L
    private const val KEEP_MS = 3 * 24 * 60 * 60_000L
    private const val MAX_CACHE_BYTES = 256L * 1024 * 1024
    private const val PRUNE_INTERVAL_MS = 10 * 60_000L
    private const val CANCEL_WAIT_MS = 5_000L
    private const val MAX_TRANSCODE_MS = 10 * 60_000L
    private const val STALL_TIMEOUT_MS = 3 * 60_000L

    private val lock = Any()
    private val jobs = LinkedHashMap<String, Job>()
    private val worker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "TgPhotoLy-compress")
    }
    @Volatile private var appContext: Context? = null
    @Volatile private var listener: (() -> Unit)? = null
    @Volatile private var generation = 0L
    private var pumping = false
    private var recheckScheduled = false
    private var lastPruneAt = 0L

    /** 离线测试用：在开始压缩前等待放行，用来确定性地核对「压缩期间其他照片不被卡住」。 */
    @Volatile internal var testGate: CountDownLatch? = null

    private class Job(val key: String, val item: MediaItem, val generation: Long) {
        @Volatile var stage = CompressStage.QUEUED
        @Volatile var progress = 0
        @Volatile var reason: String? = null
        @Volatile var cancelled = false
    }

    private class Cancelled : Exception()
    private class TranscodeTimeout : Exception()

    fun idleOnly(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_IDLE_ONLY, true)

    fun setIdleOnly(context: Context, enabled: Boolean): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_IDLE_ONLY, enabled).commit()
            .also { saved ->
                if (saved && !enabled) {
                    synchronized(lock) {
                        if (appContext != null && listener != null && jobs.values.any {
                                it.stage == CompressStage.QUEUED || it.stage == CompressStage.WAITING_CONDITIONS
                            }
                        ) {
                            scheduleLocked()
                        }
                    }
                }
            }

    /** 同步服务启动时接入。只有服务运行期间才推进压缩，暂停同步即暂停压缩。 */
    fun attach(context: Context, onChange: () -> Unit) {
        val app = context.applicationContext
        synchronized(lock) {
            appContext = app
            listener = onChange
            generation++
        }
        worker.execute { prune(app, force = true) }
    }

    fun detach() {
        synchronized(lock) {
            listener = null
            generation++
            jobs.values.forEach { it.cancelled = true }
            jobs.clear()
        }
    }

    /** 查询并按需登记压缩任务。只由调度线程调用，开销仅为一次文件存在检查。 */
    fun status(context: Context, item: MediaItem): CompressStatus {
        val key = keyFor(item)
        val ready = readyFile(context, key)
        if (ready.isFile) return CompressStatus(CompressStage.READY, 100, ready)
        synchronized(lock) {
            val job = jobs.getOrPut(key) { Job(key, item, generation).also { scheduleLocked() } }
            if (job.stage == CompressStage.READY) {
                // 压缩文件已被清理：重新排队压缩，不能把缺失的文件当成已就绪。
                job.stage = CompressStage.QUEUED
                job.progress = 0
                scheduleLocked()
            }
            return CompressStatus(job.stage, job.progress, reason = job.reason)
        }
    }

    /** 压缩版已发给所有接收方或条目被跳过/移除后清理任务与缓存，原件始终留在相册。 */
    fun release(context: Context, item: MediaItem) {
        val key = keyFor(item)
        synchronized(lock) {
            jobs.remove(key)?.cancelled = true
        }
        readyFile(context, key).delete()
    }

    private fun scheduleLocked(delayMs: Long = 0L) {
        if (delayMs > 0L) {
            if (recheckScheduled) return
            recheckScheduled = true
            worker.schedule({
                synchronized(lock) { recheckScheduled = false }
                pump()
            }, delayMs, TimeUnit.MILLISECONDS)
            return
        }
        if (pumping) return
        pumping = true
        worker.execute(::pump)
    }

    private fun pump() {
        while (true) {
            var waiting = false
            val picked = synchronized(lock) {
                pumping = true
                val app = appContext
                val next = jobs.values.firstOrNull {
                    it.stage == CompressStage.QUEUED || it.stage == CompressStage.WAITING_CONDITIONS
                }
                if (app == null || listener == null || next == null) {
                    pumping = false
                    null
                } else if (!conditionsMet(app)) {
                    jobs.values.filter { it.stage == CompressStage.QUEUED }
                        .forEach { it.stage = CompressStage.WAITING_CONDITIONS }
                    pumping = false
                    scheduleLocked(RECHECK_MS)
                    waiting = true
                    null
                } else {
                    next.stage = CompressStage.RUNNING
                    next.progress = 0
                    app to next
                }
            }
            // 通知放在锁外，避免与同步服务的状态锁交叉持有。
            if (picked == null) {
                if (waiting) notifyChanged()
                return
            }
            val (context, job) = picked
            prune(context, force = false)
            notifyChanged()
            run(context, job)
            prune(context, force = true)
            notifyChanged()
        }
    }

    private fun run(context: Context, job: Job) {
        val part = File(directory(context), "${job.key}-${System.nanoTime()}.part.mp4")
        try {
            testGate?.let { gate -> check(gate.await(60, TimeUnit.SECONDS)) { "测试压缩闸门未放行" } }
            if (job.cancelled) throw Cancelled()
            val info = MediaMetadataRetriever().run {
                try {
                    setDataSource(context, job.item.uri)
                    fun number(key: Int) = extractMetadata(key)?.toLongOrNull() ?: 0L
                    Triple(number(MediaMetadataRetriever.METADATA_KEY_DURATION),
                        number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt() to
                            number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt(),
                        number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION).toInt())
                } finally {
                    release()
                }
            }
            when (val plan = VideoCompressPolicy.plan(info.first)) {
                VideoCompressPolicy.TooLong -> finish(job, CompressStage.UNAVAILABLE,
                    if (info.first <= 0L) "无法读取视频时长，未压缩" else "视频超过 60 分钟，请手动发送")
                VideoCompressPolicy.NeedsVolumes -> finish(job, CompressStage.UNAVAILABLE,
                    "视频较长，压缩后单个文件仍超过上限，请手动发送")
                is VideoCompressPolicy.SingleFile -> {
                    part.delete()
                    transcode(context, job, plan.videoBitrate,
                        VideoCompressPolicy.outputSize(info.second.first, info.second.second, info.third), part)
                    if (job.cancelled) throw Cancelled()
                    val size = part.length()
                    when {
                        size <= 0L -> finish(job, CompressStage.UNAVAILABLE, "压缩没有产出文件，请手动发送")
                        size > MAX_MEDIA_BYTES -> finish(job, CompressStage.UNAVAILABLE, "压缩后仍超过上限，请手动发送")
                        !part.renameTo(readyFile(context, job.key)) ->
                            finish(job, CompressStage.UNAVAILABLE, "无法保存压缩文件，请检查手机剩余空间")
                        else -> finish(job, CompressStage.READY, null)
                    }
                }
            }
        } catch (_: Cancelled) {
            // 暂停或服务结束：下次启动重新压缩，已发送的内容不受影响。
        } catch (_: TranscodeTimeout) {
            finish(job, CompressStage.UNAVAILABLE, "视频压缩超时，请手动发送")
        } catch (_: InterruptedException) {
            // 与暂停相同处理：不保留中断标记，压缩线程继续服务后续任务。
        } catch (error: Exception) {
            finish(job, CompressStage.UNAVAILABLE, "压缩失败（${error.javaClass.simpleName}），请手动发送")
        } finally {
            part.delete()
        }
    }

    private fun finish(job: Job, stage: CompressStage, reason: String?) {
        synchronized(lock) {
            job.stage = stage
            job.reason = reason
            if (stage == CompressStage.READY) job.progress = 100
        }
    }

    private fun transcode(context: Context, job: Job, bitrate: Int, size: Pair<Int, Int>?, output: File) {
        val thread = HandlerThread("TgPhotoLy-transformer").apply { start() }
        val handler = Handler(thread.looper)
        val done = CountDownLatch(1)
        val failure = AtomicReference<ExportException?>(null)
        val transformerRef = AtomicReference<Transformer?>(null)
        var activeCleaned = false

        fun cancelTransformerSync() {
            if (activeCleaned) return
            activeCleaned = true
            val stopped = CountDownLatch(1)
            val posted = handler.post {
                try {
                    transformerRef.getAndSet(null)?.cancel()
                } catch (_: RuntimeException) {
                } finally {
                    stopped.countDown()
                }
            }
            if (posted) {
                try {
                    stopped.await(CANCEL_WAIT_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }

        try {
            val effects = size?.let { (width, height) ->
                Effects(emptyList(), listOf(Presentation.createForWidthAndHeight(width, height, Presentation.LAYOUT_SCALE_TO_FIT)))
            } ?: Effects.EMPTY
            val edited = EditedMediaItem.Builder(Media3Item.fromUri(job.item.uri)).setEffects(effects).build()
            // HDR 视频转成普通画面，避免 H.264 编码后偏色。
            val composition = Composition.Builder(EditedMediaItemSequence(listOf(edited)))
                .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL).build()
            handler.post {
                try {
                    val created = Transformer.Builder(context)
                        .setLooper(thread.looper)
                        .setVideoMimeType(MimeTypes.VIDEO_H264)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .setEncoderFactory(DefaultEncoderFactory.Builder(context)
                            .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate).build())
                            .build())
                        .addListener(object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                done.countDown()
                            }

                            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                                failure.set(exportException)
                                done.countDown()
                            }
                        })
                        .build()
                    transformerRef.set(created)
                    created.start(composition, output.absolutePath)
                } catch (error: RuntimeException) {
                    failure.set(ExportException.createForUnexpected(error))
                    done.countDown()
                }
            }
            val holder = ProgressHolder()
            val startedAt = SystemClock.elapsedRealtime()
            var lastProgressAt = startedAt
            var lastObservedProgress = -1
            while (!done.await(1, TimeUnit.SECONDS)) {
                val now = SystemClock.elapsedRealtime()
                if (job.cancelled || job.generation != generation) {
                    job.cancelled = true
                    cancelTransformerSync()
                    throw Cancelled()
                }
                if (now - startedAt >= MAX_TRANSCODE_MS ||
                    (lastObservedProgress >= 0 && now - lastProgressAt >= STALL_TIMEOUT_MS)
                ) {
                    cancelTransformerSync()
                    throw TranscodeTimeout()
                }
                handler.post {
                    val active = transformerRef.get() ?: return@post
                    if (active.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                        val current = holder.progress
                        if (current != job.progress) {
                            job.progress = current
                            notifyChanged()
                        }
                    }
                }
                val currentProgress = job.progress
                if (currentProgress != lastObservedProgress) {
                    lastObservedProgress = currentProgress
                    lastProgressAt = now
                }
            }
            failure.get()?.let { throw it }
        } catch (interrupted: InterruptedException) {
            job.cancelled = true
            cancelTransformerSync()
            throw interrupted
        } finally {
            if (!activeCleaned) {
                val cleared = CountDownLatch(1)
                if (handler.post {
                        transformerRef.set(null)
                        cleared.countDown()
                    }
                ) {
                    try {
                        cleared.await(CANCEL_WAIT_MS, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            }
            thread.quitSafely()
            try {
                thread.join(1_000L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun conditionsMet(context: Context): Boolean {
        if (!idleOnly(context)) return true
        val battery = ContextCompat.registerReceiver(context, null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        val plugged = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val unmetered = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
        return plugged && unmetered
    }

    private fun notifyChanged() {
        try { listener?.invoke() } catch (_: RuntimeException) { }
    }

    private fun prune(context: Context, force: Boolean) {
        val elapsed = SystemClock.elapsedRealtime()
        if (!force && elapsed - lastPruneAt < PRUNE_INTERVAL_MS) return
        lastPruneAt = elapsed
        val now = System.currentTimeMillis()
        // 清理旧版本留在 filesDir 中的压缩缓存目录。
        val legacyDir = File(context.filesDir, DIR)
        if (legacyDir.isDirectory) {
            legacyDir.listFiles()?.forEach { it.delete() }
            legacyDir.delete()
        }
        val dir = directory(context)
        val kept = ArrayList<File>()
        var totalBytes = 0L
        dir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            if (file.name.endsWith(".part.mp4") || now - file.lastModified() > KEEP_MS) {
                file.delete()
            } else {
                kept.add(file)
                totalBytes += file.length()
            }
        }
        if (totalBytes > MAX_CACHE_BYTES) {
            kept.sortBy { it.lastModified() }
            for (file in kept) {
                if (totalBytes <= MAX_CACHE_BYTES) break
                val size = file.length()
                if (file.delete()) totalBytes -= size
            }
        }
    }

    private fun directory(context: Context) = File(context.cacheDir, DIR).apply { mkdirs() }

    private fun readyFile(context: Context, key: String) = File(directory(context), "$key.mp4")

    private fun keyFor(item: MediaItem): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("${item.id}|${item.size}|${item.modified}".toByteArray(Charsets.UTF_8))
        return digest.take(16).joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
    }
}
