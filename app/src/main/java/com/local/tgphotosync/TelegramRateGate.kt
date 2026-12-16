package com.local.tgphotosync

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal const val MAX_RATE_WAIT_SECONDS = 3600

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
            Thread.sleep(minOf(delay, SLEEP_SLICE_MS))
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
                        val until = SystemClock.elapsedRealtime() + MIN_INTERVAL_MS
                        gate.save(key, until)
                        gate.channels[key] = until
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
        val clampedSeconds = seconds.coerceIn(1, MAX_RATE_WAIT_SECONDS)
        val gate = state
        synchronized(gate) {
            val now = SystemClock.elapsedRealtime()
            val until = now + clampedSeconds.toLong() * 1000L
            val current = gate.globalDeadline.coerceAtMost(now + MAX_RATE_WAIT_MS)
            if (until > current) {
                gate.globalDeadline = until
                gate.save(GLOBAL_KEY, until)
            } else {
                gate.globalDeadline = current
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
                val maxAllowed = initializedAt + MAX_RATE_WAIT_MS
                globalDeadline = maxOf(globalDeadline, legacy, initializedAt + MIN_INTERVAL_MS).coerceAtMost(maxAllowed)
                val edit = prefs.edit().remove("elapsed").remove("wall").remove("boot")
                putDeadline(edit, GLOBAL_KEY, globalDeadline)
                check(edit.commit()) { "无法接续 Telegram 请求限频" }
            }
        }

        fun restoreChannel(key: String): Long {
            if (!prefs.contains("${key}wall")) return 0L
            // 进程被停止时，旧请求可能晚于保存截止值的一瞬才真正发出。
            return maxOf(restore(key), initializedAt + MIN_INTERVAL_MS).coerceAtMost(initializedAt + MAX_RATE_WAIT_MS)
        }

        fun remaining(key: String): Long {
            val now = SystemClock.elapsedRealtime()
            val channelDeadline = channels.getOrPut(key) { restoreChannel(key) }
            return (maxOf(channelDeadline, globalDeadline) - now).coerceAtMost(MAX_RATE_WAIT_MS)
        }

        fun save(key: String, until: Long) {
            val edit = prefs.edit()
            putDeadline(edit, key, until)
            check(edit.commit()) { "无法保存 Telegram 请求限频" }
        }

        private fun putDeadline(edit: SharedPreferences.Editor, key: String, until: Long) {
            val now = SystemClock.elapsedRealtime()
            val remaining = (until - now).coerceIn(0L, MAX_RATE_WAIT_MS)
            val clampedUntil = now + remaining
            edit.putLong("${key}elapsed", clampedUntil)
                .putLong("${key}wall", System.currentTimeMillis() + remaining)
                .putInt("${key}boot", boot)
        }

        private fun restore(key: String): Long {
            val wall = prefs.getLong("${key}wall", 0L)
            if (wall == 0L) return 0L
            val now = SystemClock.elapsedRealtime()
            val restored = if (boot >= 0 && prefs.getInt("${key}boot", -2) == boot) {
                prefs.getLong("${key}elapsed", 0L)
            } else {
                now + (wall - System.currentTimeMillis()).coerceAtLeast(0L)
            }
            return restored.coerceAtMost(now + MAX_RATE_WAIT_MS)
        }
    }

    private companion object {
        const val MIN_INTERVAL_MS = 3050L
        const val SLEEP_SLICE_MS = 1_000L
        const val MAX_RATE_WAIT_MS = MAX_RATE_WAIT_SECONDS * 1000L
        const val MAX_HASH_CACHE_ENTRIES = 64
        const val GLOBAL_KEY = "global_"
        val sharedLock = Any()
        var sharedState: RateState? = null
        val targetHashCache = ConcurrentHashMap<String, String>()

        fun hashTarget(target: String): String {
            val normalized = target.trim().lowercase(Locale.ROOT)
            targetHashCache[normalized]?.let { return it }
            val hashed = MessageDigest.getInstance("SHA-256")
                .digest(normalized.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) } + "_"
            if (targetHashCache.size < MAX_HASH_CACHE_ENTRIES) {
                targetHashCache.putIfAbsent(normalized, hashed)
            }
            return hashed
        }
    }
}
