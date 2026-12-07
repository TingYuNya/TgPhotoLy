package com.local.tgphotosync

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import java.security.MessageDigest
import java.util.Locale

internal class TelegramRateGate(context: Context) {
    private val state by lazy {
        synchronized(sharedLock) {
            sharedState ?: RateState(context.applicationContext).also { sharedState = it }
        }
    }

    fun awaitAvailability(target: String, checkActive: () -> Unit) =
        awaitAvailability(state, "channel_" + hashTarget(target), checkActive)

    fun serverWaitRemainingMs(): Long = synchronized(state) {
        (state.globalDeadline - SystemClock.elapsedRealtime()).coerceIn(0L, MAX_RATE_WAIT_MS)
    }

    private fun awaitAvailability(gate: RateState, key: String, checkActive: () -> Unit) {
        while (true) {
            checkActive()
            val delay = synchronized(gate) { gate.remaining(key) }
            if (delay <= 0L) return
            Thread.sleep(minOf(delay, WAIT_SLICE_MS))
        }
    }

    fun awaitTurn(
        target: String,
        beforeTransmit: () -> Unit = {},
        definitelyNotDelivered: () -> Unit = {},
        checkActive: () -> Unit
    ) {
        val key = "channel_" + hashTarget(target)
        val gate = state
        while (true) {
            awaitAvailability(gate, key, checkActive)
            // SQLite 记录可能较慢。建连和落盘均完成后再确定实际发送时刻。
            beforeTransmit()
            var reserved = false
            try {
                synchronized(gate) {
                    checkActive()
                    if (gate.remaining(key) <= 0L) {
                        gate.save(key, SystemClock.elapsedRealtime() + MIN_INTERVAL_MS)
                        gate.channels[key] = SystemClock.elapsedRealtime() + MIN_INTERVAL_MS
                        reserved = true
                    }
                }
                if (reserved) return
            } finally {
                // 另一频道刚触发 429 或被暂停，尚未打开请求体，可安全清除记录。
                if (!reserved) definitelyNotDelivered()
            }
        }
    }

    fun deferAll(seconds: Int) {
        val gate = state
        synchronized(gate) {
            val clamped = seconds.coerceIn(1, MAX_RATE_WAIT_SECONDS)
            val until = SystemClock.elapsedRealtime() + clamped.toLong() * 1000L
            if (until > gate.globalDeadline) {
                gate.globalDeadline = until
                gate.save(GLOBAL_KEY, until)
            }
        }
    }

    private class RateState(context: Context) {
        private val prefs = context.getSharedPreferences("tg_sync_rate", Context.MODE_PRIVATE)
        private val boot = try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (_: SecurityException) {
            -1
        }
        private val initializedAt = SystemClock.elapsedRealtime()
        val channels = HashMap<String, Long>()
        var globalDeadline = restore(GLOBAL_KEY)

        init {
            if (prefs.contains("wall")) {
                // 旧版使用一个截止时间同时维护限频与 429，因此接续时按全局冷却处理。
                val legacy = restore("")
                globalDeadline = maxOf(globalDeadline, legacy, initializedAt + MIN_INTERVAL_MS)
                val edit = prefs.edit().remove("elapsed").remove("wall").remove("boot")
                putDeadline(edit, GLOBAL_KEY, globalDeadline)
                check(edit.commit()) { "无法接续 Telegram 请求限频" }
            }
        }

        fun restoreChannel(key: String): Long {
            if (!prefs.contains("${key}wall")) return 0L
            // 进程被停止时，旧请求可能晚于保存截止值的一瞬才真正发出。
            return maxOf(restore(key), initializedAt + MIN_INTERVAL_MS)
        }

        fun remaining(key: String): Long =
            (maxOf(channels.getOrPut(key) { restoreChannel(key) }, globalDeadline) - SystemClock.elapsedRealtime())
                .coerceAtMost(MAX_RATE_WAIT_MS)

        fun save(key: String, until: Long) {
            val edit = prefs.edit()
            putDeadline(edit, key, until)
            check(edit.commit()) { "无法保存 Telegram 请求限频" }
        }

        private fun putDeadline(edit: SharedPreferences.Editor, key: String, until: Long) {
            val remaining = (until - SystemClock.elapsedRealtime()).coerceIn(0L, MAX_RATE_WAIT_MS)
            edit.putLong("${key}elapsed", until)
                .putLong("${key}wall", System.currentTimeMillis() + remaining)
                .putInt("${key}boot", boot)
        }

        private fun restore(key: String): Long {
            val wall = prefs.getLong("${key}wall", 0L)
            if (wall == 0L) return 0L
            val nowElapsed = SystemClock.elapsedRealtime()
            val restored = if (boot >= 0 && prefs.getInt("${key}boot", -2) == boot) {
                prefs.getLong("${key}elapsed", 0L)
            } else {
                val nowWall = System.currentTimeMillis()
                val remaining = if (wall <= nowWall) 0L else minOf(wall - nowWall, MAX_RATE_WAIT_MS)
                nowElapsed + remaining
            }
            return restored.coerceAtMost(nowElapsed + MAX_RATE_WAIT_MS)
        }
    }

    internal companion object {
        const val MAX_RATE_WAIT_SECONDS = 3600
        private const val MAX_RATE_WAIT_MS = MAX_RATE_WAIT_SECONDS * 1000L
        private const val WAIT_SLICE_MS = 1000L
        private const val MIN_INTERVAL_MS = 3050L
        private const val GLOBAL_KEY = "global_"
        private val sharedLock = Any()
        private var sharedState: RateState? = null

        private fun hashTarget(target: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(target.trim().lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) } + "_"
    }
}
