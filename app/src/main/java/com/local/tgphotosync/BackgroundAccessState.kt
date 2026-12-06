package com.local.tgphotosync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat

internal data class BackgroundAccessState(
    val backgroundRestricted: Boolean?,
    val batteryExempt: Boolean?,
    val fullMedia: Boolean,
    val notificationStatus: SyncContinuity.NotificationStatus,
    val resumeEnabled: Boolean,
    val powerSaving: Boolean?,
    val reminderChannelDisabled: Boolean,
    val manufacturerAutostartNeedsCheck: Boolean
) {
    companion object {
        fun read(context: Context): BackgroundAccessState {
            val power = context.getSystemService(PowerManager::class.java)
            val notifications = context.getSystemService(NotificationManager::class.java)
            return BackgroundAccessState(
                backgroundRestricted = SyncContinuity.isBackgroundRestricted(context),
                batteryExempt = power?.isIgnoringBatteryOptimizations(context.packageName),
                fullMedia = MainActivity.hasFullMediaAccess(context),
                notificationStatus = SyncContinuity.notificationStatus(context),
                resumeEnabled = SyncContinuity.isEnabled(context),
                powerSaving = power?.isPowerSaveMode,
                reminderChannelDisabled = notifications?.getNotificationChannel(BackgroundAccessReminder.CHANNEL)
                    ?.importance == NotificationManager.IMPORTANCE_NONE,
                manufacturerAutostartNeedsCheck = Build.MANUFACTURER.equals("xiaomi", ignoreCase = true) ||
                    Build.BRAND.equals("redmi", ignoreCase = true) || Build.BRAND.equals("poco", ignoreCase = true)
            )
        }
    }
}

internal object BackgroundAccessReminder {
    internal const val CHANNEL = "tg_photo_background_access"
    private const val ID = 1003
    private const val PREFS = "tg_background_access_reminder"
    private const val KEY_ISSUES = "notified_issues"
    private const val MIN_UPDATE_INTERVAL_MS = 5_000L
    private var nextUpdateAt = 0L

    private enum class Issue(@StringRes val text: Int) {
        RESTRICTED(R.string.background_access_reminder_restricted),
        MEDIA(R.string.background_access_reminder_media),
        SYNC_CHANNEL(R.string.background_access_reminder_sync_channel),
        BATTERY(R.string.background_access_reminder_battery)
    }

    @Synchronized
    fun check(context: Context, state: BackgroundAccessState = BackgroundAccessState.read(context)) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val lastIssues = prefs.getString(KEY_ISSUES, null)
        val issues = buildList {
            if (state.backgroundRestricted == true) add(Issue.RESTRICTED)
            if (!state.fullMedia) add(Issue.MEDIA)
            if (state.notificationStatus == SyncContinuity.NotificationStatus.CHANNEL_DISABLED) add(Issue.SYNC_CHANNEL)
            if (state.batteryExempt == false) add(Issue.BATTERY)
        }
        if (issues.isEmpty() || !manager.areNotificationsEnabled() || state.reminderChannelDisabled) {
            if (lastIssues != null) {
                manager.cancel(ID)
                prefs.edit().remove(KEY_ISSUES).apply()
            }
            return
        }
        val signature = issues.joinToString(",") { it.name }
        val now = SystemClock.elapsedRealtime()
        if (signature == lastIssues || now < nextUpdateAt) return

        val channel = NotificationChannel(
            CHANNEL, context.getString(R.string.background_access_reminder_channel), NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = context.getString(R.string.background_access_reminder_description)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
        val importance = manager.getNotificationChannel(CHANNEL)?.importance ?: return
        if (importance == NotificationManager.IMPORTANCE_NONE) return
        val intent = Intent(context, BackgroundHealthActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(context, ID, intent, PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSilent(true)
            .setContentTitle(context.getString(R.string.background_access_reminder_title,
                context.getString(R.string.app_name)))
            .setContentText(context.getString(issues.first().text))
            .setStyle(NotificationCompat.BigTextStyle().bigText(issues.joinToString("\n") { context.getString(it.text) }))
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        try {
            manager.notify(ID, notification)
            nextUpdateAt = now + MIN_UPDATE_INTERVAL_MS
            prefs.edit().putString(KEY_ISSUES, signature).apply()
        } catch (_: SecurityException) {
            // 授权状态可能在检查与提交之间变化。诊断页仍会显示缺项。
        }
    }
}
