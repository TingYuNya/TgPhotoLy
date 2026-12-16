package com.local.tgphotosync

import android.os.SystemClock
import java.io.Closeable
import java.net.SocketTimeoutException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/** HttpURLConnection 的 readTimeout 不限制阻塞的请求体写入。只在本次发送真正开始后计时。 */
internal class GalleryTransferTimeout(
    private val connection: HttpsURLConnection, private val inactivityMs: Long, private val totalMs: Long
) : Closeable {
    private val started = SystemClock.elapsedRealtime()
    private var lastProgress = started
    @Volatile var expirationReason: String? = null
        private set
    private var closed = false
    private var timer: ScheduledFuture<*>

    init {
        synchronized(this) {
            timer = schedule(minOf(inactivityMs, totalMs))
        }
    }

    @Synchronized fun checkDeadline() {
        expireIfDue(SystemClock.elapsedRealtime())?.let { throw SocketTimeoutException(it) }
    }

    @Synchronized fun progressed() {
        val now = SystemClock.elapsedRealtime()
        expireIfDue(now)?.let { throw SocketTimeoutException(it) }
        lastProgress = now
    }

    private fun schedule(delayMs: Long): ScheduledFuture<*> =
        scheduler.schedule(::checkProgress, delayMs, TimeUnit.MILLISECONDS)

    @Synchronized private fun checkProgress() {
        if (closed) return
        val now = SystemClock.elapsedRealtime()
        if (expireIfDue(now) == null) {
            timer = schedule(minOf(inactivityMs - (now - lastProgress), totalMs - (now - started)))
        }
    }

    private fun expireIfDue(now: Long): String? {
        expirationReason?.let { return it }
        val reason = when {
            now - started >= totalMs -> "单次传输已到总时限"
            now - lastProgress >= inactivityMs -> "传输连续无进展"
            else -> return null
        }
        expirationReason = reason
        // disconnect 的实际实现由系统提供，通过统一有界断连池执行，不阻塞定时器也不无限建线程。
        NetworkCancelExecutor.executeDisconnect(Runnable {
            try { connection.disconnect() } catch (_: RuntimeException) { /* 连接可能同时被暂停或关闭。 */ }
        })
        return reason
    }

    @Synchronized override fun close() {
        closed = true
        timer.cancel(false)
    }

    private companion object {
        val scheduler = ScheduledThreadPoolExecutor(1) { run ->
            Thread(run, "gallery-request-progress").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
}
