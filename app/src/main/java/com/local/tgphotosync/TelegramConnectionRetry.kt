package com.local.tgphotosync

import android.os.SystemClock
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.SSLException
import kotlin.concurrent.withLock

internal enum class TelegramNetworkIssue(val code: String, private val reason: String) {
    OFFLINE("NET-OFFLINE", "手机当前未连接网络，请开启 Wi-Fi 或移动数据"),
    DNS("NET-DNS", "无法解析 Telegram 地址，请检查当前网络能否访问 api.telegram.org"),
    TIMEOUT("NET-TIMEOUT", "Telegram 请求超时，请检查当前网络能否访问 Telegram"),
    TLS("NET-TLS", "Telegram 安全连接失败，请检查手机时间和当前网络"),
    CONNECT("NET-CONNECT", "无法连接 Telegram 官方接口，请检查当前网络"),
    IO("NET-IO", "与 Telegram 的网络连接中断或未能读取回执，请检查当前网络");

    val detail: String get() = "[$code] $reason"

    companion object {
        fun from(error: IOException): TelegramNetworkIssue = when (error) {
            is TelegramRouteFailure -> from(error.underlying)
            is UnknownHostException -> DNS
            is SocketTimeoutException -> TIMEOUT
            is SSLException -> TLS
            is ConnectException, is NoRouteToHostException -> CONNECT
            else -> IO
        }

        fun describe(error: IOException): String {
            val underlying = if (error is TelegramRouteFailure) error.underlying else error
            if (underlying is BuiltinProxyUnavailableException) {
                val base = "[NET-PROXY] ${underlying.message}"
                if (error !is TelegramRouteFailure) return base
                val routes = error.attempts.joinToString(" → ") { if (it == TelegramRoute.NODE) "配置节点" else "手机直连" }
                return "$base（已尝试：$routes）"
            }
            val issue = from(error)
            if (error !is TelegramRouteFailure) return issue.detail
            val routes = error.attempts.joinToString(" → ") { if (it == TelegramRoute.NODE) "配置节点" else "手机直连" }
            val reason = if (error.attempts.last() == TelegramRoute.NODE && issue == DNS) {
                "[${issue.code}] 无法解析节点主机名，请检查节点地址及手机网络"
            } else issue.detail
            return "$reason（已尝试：$routes）"
        }
    }
}

// 同一个同步任务共享连接冷却。等待结束后，由一个发送通道先尝试恢复连接。
internal class TelegramConnectionRetry(
    private val onWaitChanged: (String?) -> Unit,
    private val hasNetwork: () -> Boolean = { true },
    private val now: () -> Long = SystemClock::elapsedRealtime
) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val notifyLock = Any()
    private var retryDelayMs = 0L
    private var retryAt = 0L
    private var probing = false
    private var waitSeq = 0L
    private var deliveredSeq = 0L
    private var currentWaitMessage: String? = null

    fun networkAvailable(): Boolean = hasNetwork()

    fun connect(checkActive: () -> Unit, onFailure: (String) -> Unit = {}, attempt: () -> Unit): Boolean {
        val probe = awaitAttempt(checkActive)
        try {
            val issue = if (!hasNetwork()) {
                TelegramNetworkIssue.OFFLINE.detail
            } else try {
                attempt()
                null
            } catch (error: IOException) {
                TelegramNetworkIssue.describe(error)
            }
            checkActive()
            var notifyChange = false
            lock.withLock {
                if (issue == null) {
                    if (retryDelayMs != 0L) {
                        retryDelayMs = 0L
                        waitSeq++
                        currentWaitMessage = null
                        notifyChange = true
                        changed.signalAll()
                    }
                } else if (probe || retryDelayMs == 0L) {
                    retryDelayMs = (retryDelayMs * 2).coerceIn(5_000L, 60_000L)
                    retryAt = now() + retryDelayMs
                    waitSeq++
                    currentWaitMessage = "$issue。${retryDelayMs / 1000} 秒后将自动重试。"
                    notifyChange = true
                }
            }
            // 在释放内部锁后按顺序串行投递外层状态监听，避免锁顺序反转死锁和并发乱序覆盖。
            if (notifyChange) deliverWaitState()
            if (issue != null) onFailure(issue)
            return issue == null
        } finally {
            if (probe) lock.withLock {
                probing = false
                changed.signalAll()
            }
        }
    }

    // 连接已建立但请求体中途断开时调用。指定退避时长，之后由一个通道先重试。
    fun reportFailure(issue: String, delayMs: Long) {
        val notifyChange = lock.withLock {
            val delay = delayMs.coerceIn(1_000L, 60_000L)
            if (retryDelayMs != 0L && retryAt - now() >= delay) return@withLock false
            retryDelayMs = delay
            retryAt = now() + delay
            waitSeq++
            currentWaitMessage = "$issue。${delay / 1000} 秒后将自动重试。"
            true
        }
        if (notifyChange) deliverWaitState()
    }

    private fun deliverWaitState() {
        synchronized(notifyLock) {
            while (true) {
                val message: String?
                lock.withLock {
                    if (deliveredSeq == waitSeq) return
                    deliveredSeq = waitSeq
                    message = currentWaitMessage
                }
                onWaitChanged(message)
            }
        }
    }

    fun retryNow() = lock.withLock {
        if (retryDelayMs != 0L) {
            retryAt = now()
            changed.signalAll()
        }
    }

    private fun awaitAttempt(checkActive: () -> Unit): Boolean {
        while (true) lock.withLock {
            checkActive()
            if (retryDelayMs == 0L) return false
            val remaining = retryAt - now()
            if (!probing && remaining <= 0L) {
                probing = true
                return true
            }
            changed.await(if (probing) 1_000L else minOf(remaining, 1_000L), TimeUnit.MILLISECONDS)
        }
    }
}
