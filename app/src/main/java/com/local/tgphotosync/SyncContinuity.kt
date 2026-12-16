package com.local.tgphotosync

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import androidx.core.content.ContextCompat

internal enum class SyncMode(val storedValue: String) {
    HISTORY_ONLY("history_only"),
    REALTIME_ONLY("realtime_only"),
    COMBINED("combined");

    fun startupConfig(context: Context, restoring: Boolean): SyncConfig {
        if (this != REALTIME_ONLY) {
            val config = ForwardingRoutes.activeConfig(context)
            if (this == HISTORY_ONLY) {
                require(config.unified || config.channels.keys.any { it != "default" }) {
                    context.getString(R.string.forwarding_history_year_required)
                }
            }
            return config
        }
        require(RealtimeSyncSettings.load(context).enabled) { context.getString(R.string.realtime_sync_paused) }
        return RealtimeSyncSettings.activeConfig(context, restoring)
    }
}

internal object SyncContinuity {
    enum class NotificationStatus { READY, APP_DISABLED, CHANNEL_DISABLED, UNAVAILABLE }

    private const val PREFS_NAME = "tg_sync_background"
    private const val KEY_ENABLED = "resume_after_reboot"
    private const val KEY_ACTIVE_BOOT = "active_boot_count"
    private const val KEY_ACTIVE_MODE = "active_session_mode"
    private const val KEY_HISTORY_PASS = "unfinished_history_pass"
    private const val KEY_LIVE_AUTHORIZATION = "active_live_photo_configuration"
    private const val KEY_DEFERRED_BOOT = "deferred_boot"
    private const val UNKNOWN_BOOT = -1

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    internal fun bootCount(context: Context) = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, UNKNOWN_BOOT)
    }.getOrDefault(UNKNOWN_BOOT)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun wasArmed(context: Context): Boolean = prefs(context).getInt(KEY_ACTIVE_BOOT, UNKNOWN_BOOT) >= 0 &&
        !bootReceiverDisabled(context)

    fun setEnabled(context: Context, enabled: Boolean): Boolean {
        if (!enabled) {
            val cleared = prefs(context).edit().putBoolean(KEY_ENABLED, false)
                .remove(KEY_ACTIVE_BOOT).remove(KEY_DEFERRED_BOOT).commit()
            return cleared || disableBootReceiver(context)
        }
        val settings = prefs(context)
        val wasEnabled = settings.getBoolean(KEY_ENABLED, false)
        val edit = settings.edit().putBoolean(KEY_ENABLED, true).remove(KEY_ACTIVE_BOOT).remove(KEY_DEFERRED_BOOT)
        if (SyncService.snapshot.running) {
            val currentBoot = bootCount(context)
            if (currentBoot >= 0) {
                if (saveActiveBoot(context, edit.putInt(KEY_ACTIVE_BOOT, currentBoot))) return true
                if (settings.edit().putBoolean(KEY_ENABLED, true).remove(KEY_ACTIVE_BOOT).commit()) return true
                settings.edit().putBoolean(KEY_ENABLED, wasEnabled).remove(KEY_ACTIVE_BOOT).commit()
                return false
            }
        }
        if (edit.commit()) return true
        settings.edit().putBoolean(KEY_ENABLED, wasEnabled).commit()
        return false
    }

    fun restoreMode(context: Context, legacyBoot: Boolean = false): SyncMode? = try {
        val stored = prefs(context).getString(KEY_ACTIVE_MODE, null)
        // 旧版本只有开机续传标记，运行时始终是历史与实时组合模式。
        if (stored == null && legacyBoot) SyncMode.COMBINED
        else SyncMode.entries.firstOrNull { it.storedValue == stored }
    } catch (_: ClassCastException) {
        null
    }

    fun unfinishedHistory(context: Context): String? = prefs(context).getString(KEY_HISTORY_PASS, null)

    private fun liveAuthorization(context: Context): String {
        val first = RealtimeSyncSettings.load(context)
        val inherited = if (first.useHistory || first.historyChoice == null)
            runCatching { ForwardingRoutes.activeConfig(context).channels.toSortedMap() }.getOrNull()
        else null
        return mediaIndexEpoch(listOf(first.revision,
            ForwardingRoutes.credentialRevision(context, history = false), inherited).joinToString("\n"))
    }

    fun mayRestoreLiveAuthorization(context: Context): Boolean {
        val saved = prefs(context).getString(KEY_LIVE_AUTHORIZATION, null)
        return if (saved != null) saved == liveAuthorization(context)
        else !RealtimeSyncSettings.editedSinceDualRouteUpgrade(context)
    }

    fun historyResumeIssue(context: Context): String? {
        val binding = unfinishedHistory(context) ?: return null
        val config = try { SyncMode.HISTORY_ONLY.startupConfig(context, restoring = true) }
        catch (_: IllegalArgumentException) { return "上次历史相册同步尚未完成，请先核验历史转发方向。" }
        val rules = try { SyncRulesStore.load(context) }
        catch (_: IllegalStateException) { return context.getString(R.string.dashboard_rules_invalid) }
        return if (historyPassBinding(config, rules) == binding) null
            else "上次历史相册同步尚未完成，配置已变化。请从历史相册页面重新开始。"
    }

    fun historyPassBinding(config: SyncConfig, rules: SyncRules): String = mediaIndexEpoch(
        listOf(config.token, config.unified, config.channels.toSortedMap(),
            rules.copy(yearMedia = rules.yearMedia.toSortedMap())).joinToString("\n")
    )

    fun recordHistoryCompleted(context: Context): Boolean =
        prefs(context).edit().remove(KEY_HISTORY_PASS).commit()

    fun recordStarted(context: Context, mode: SyncMode, historyBinding: String? = null): Boolean {
        val settings = prefs(context)
        fun edit() = settings.edit().putString(KEY_ACTIVE_MODE, mode.storedValue).remove(KEY_DEFERRED_BOOT).apply {
            if (historyBinding != null) putString(KEY_HISTORY_PASS, historyBinding)
            if (mode == SyncMode.HISTORY_ONLY) remove(KEY_LIVE_AUTHORIZATION)
            else putString(KEY_LIVE_AUTHORIZATION, liveAuthorization(context))
        }
        val currentBoot = if (isEnabled(context)) bootCount(context) else UNKNOWN_BOOT
        if (currentBoot >= 0 && saveActiveBoot(context, edit().putInt(KEY_ACTIVE_BOOT, currentBoot))) return true
        // 即使关闭开机续传，Android 还可能在回收服务后以空 intent 恢复它。
        return edit().remove(KEY_ACTIVE_BOOT).commit()
    }

    fun recordPaused(context: Context): Boolean {
        // 停止已同意的开机续传时，先确保状态落盘，再停止服务。
        val settings = prefs(context)
        if (!settings.contains(KEY_ACTIVE_BOOT) && !settings.contains(KEY_ACTIVE_MODE) &&
            !settings.contains(KEY_DEFERRED_BOOT)) return true
        return settings.edit().remove(KEY_ACTIVE_BOOT).remove(KEY_ACTIVE_MODE)
            .remove(KEY_LIVE_AUTHORIZATION).remove(KEY_DEFERRED_BOOT).commit() || disableBootReceiver(context)
    }

    private fun saveActiveBoot(context: Context, edit: SharedPreferences.Editor): Boolean {
        // 确认落盘后才显示已就绪。写入失败时避免沿用可能过期的旧启动记录。
        if (edit.commit() && (!bootReceiverDisabled(context) ||
                setBootReceiverState(context, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT))) return true
        if (!prefs(context).edit().remove(KEY_ACTIVE_BOOT).commit()) disableBootReceiver(context)
        return false
    }

    private fun bootReceiverDisabled(context: Context): Boolean = try {
        val receiver = ComponentName(context, SyncBootReceiver::class.java)
        val state = context.packageManager.getComponentEnabledSetting(receiver)
        state != PackageManager.COMPONENT_ENABLED_STATE_DEFAULT &&
            state != PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    } catch (_: IllegalArgumentException) {
        true
    } catch (_: SecurityException) {
        true
    }

    private fun disableBootReceiver(context: Context): Boolean =
        setBootReceiverState(context, PackageManager.COMPONENT_ENABLED_STATE_DISABLED)

    private fun setBootReceiverState(context: Context, state: Int): Boolean = try {
        val receiver = ComponentName(context, SyncBootReceiver::class.java)
        val flags = PackageManager.DONT_KILL_APP or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) PackageManager.SYNCHRONOUS else 0)
        context.packageManager.setComponentEnabledSetting(receiver, state, flags)
        true
    } catch (_: SecurityException) {
        false
    }

    fun ensureSyncNotificationChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(SyncService.CHANNEL, context.getString(R.string.background_health_channel_name),
                NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
        )
    }

    fun notificationStatus(context: Context): NotificationStatus {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return NotificationStatus.UNAVAILABLE
        if (!manager.areNotificationsEnabled()) return NotificationStatus.APP_DISABLED
        val channel = manager.getNotificationChannel(SyncService.CHANNEL) ?: return NotificationStatus.UNAVAILABLE
        return if (channel.importance == NotificationManager.IMPORTANCE_NONE) NotificationStatus.CHANNEL_DISABLED
            else NotificationStatus.READY
    }

    fun canShowSyncNotification(context: Context): Boolean = notificationStatus(context) == NotificationStatus.READY

    fun noticeRequirementMet(context: Context): Boolean = canShowSyncNotification(context)

    fun isBackgroundRestricted(context: Context): Boolean? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted
        } else null

    fun mayResumeAfterBoot(context: Context): Boolean {
        if (context.getSystemService(UserManager::class.java)?.isUserUnlocked != true) return false
        if (!isEnabled(context) || bootReceiverDisabled(context)) return false
        val activeBoot = prefs(context).getInt(KEY_ACTIVE_BOOT, UNKNOWN_BOOT)
        if (activeBoot < 0) return false
        // Android 15 也会在应用解除强行停止时补发广播，当前开机周期内不要借此重启同步。
        return bootCount(context) > activeBoot
    }

    fun deferBootResume(context: Context) {
        if (mayResumeAfterBoot(context)) {
            prefs(context).edit().putInt(KEY_DEFERRED_BOOT, bootCount(context)).apply()
        }
    }

    fun hasDeferredBoot(context: Context): Boolean {
        val deferredBoot = prefs(context).getInt(KEY_DEFERRED_BOOT, UNKNOWN_BOOT)
        return deferredBoot >= 0 && deferredBoot == bootCount(context) && mayResumeAfterBoot(context)
    }

    fun retryDeferredBootFromForeground(context: Context) {
        if (!SyncService.snapshot.running && hasDeferredBoot(context)) {
            tryResumeAfterBoot(context)
        }
    }

    internal fun hasUnavailableToken(context: Context, mode: SyncMode): Boolean = when (mode) {
        SyncMode.HISTORY_ONLY -> ForwardingRoutes.botTokenState(context, history = true) is BotTokenVault.OpenResult.Unavailable
        SyncMode.REALTIME_ONLY -> ForwardingRoutes.botTokenState(context, history = false) is BotTokenVault.OpenResult.Unavailable
        SyncMode.COMBINED -> ForwardingRoutes.botTokenState(context, history = true) is BotTokenVault.OpenResult.Unavailable ||
            ForwardingRoutes.botTokenState(context, history = false) is BotTokenVault.OpenResult.Unavailable
    }

    fun tryResumeAfterBoot(context: Context) {
        if (!mayResumeAfterBoot(context)) return
        if (!MainActivity.hasFullMediaAccess(context) || !noticeRequirementMet(context) ||
            isBackgroundRestricted(context) == true) {
            BackgroundAccessReminder.check(context)
            deferBootResume(context)
            return
        }
        val mode = restoreMode(context, legacyBoot = true)
        if (mode == null) {
            recordPaused(context)
            return
        }
        if (hasUnavailableToken(context, mode)) {
            deferBootResume(context)
            return
        }
        try {
            mode.startupConfig(context, restoring = true)
            SyncRulesStore.load(context)
        } catch (_: IllegalArgumentException) {
            if (hasUnavailableToken(context, mode)) deferBootResume(context) else recordPaused(context)
            return
        } catch (_: IllegalStateException) {
            recordPaused(context)
            return
        }
        try {
            ContextCompat.startForegroundService(
                context, Intent(context, SyncService::class.java).setAction(SyncService.ACTION_RESUME_AFTER_BOOT)
            )
        } catch (_: IllegalStateException) {
            deferBootResume(context)
        } catch (_: SecurityException) {
            deferBootResume(context)
        }
    }
}

internal class SyncBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            if (Build.VERSION.SDK_INT >= 35 && context.applicationInfo.targetSdkVersion >= 35) {
                // Android 15 起，目标版本 35 的 dataSync 前台服务须在允许的入口恢复。
                SyncContinuity.deferBootResume(context)
                if (SyncContinuity.hasDeferredBoot(context)) BackupResumeReminder.schedule(context)
                return
            }
            SyncContinuity.tryResumeAfterBoot(context)
        }
    }
}
