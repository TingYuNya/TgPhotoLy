/*
 * Copyright (C) 2026 TingYuNya
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.local.tgphotosync

import android.app.Notification
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.core.app.NotificationCompat

/**
 * 统一构建前台常驻进度通知与 Android 16+ 实时更新胶囊（Promoted Ongoing），
 * 并按需节流刷新桌面小组件（仅在用户添加了小组件时发送广播）。
 * 锁屏严格采用 VISIBILITY_SECRET，不暴露任何锁屏文案或操作按钮。
 */
internal object LiveCapsuleNotifier {
    private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
    private const val WIDGET_PROVIDER_CLASS = "com.local.tgphotosync.widget.TgPhotoLyWidgetProvider"
    private const val WIDGET_THROTTLE_MS = 1_500L
    private val widgetLock = Any()
    private var lastWidgetUpdateAt = 0L

    fun buildSyncNotification(
        context: Context,
        channelId: String,
        title: String,
        contentText: String?,
        openIntent: PendingIntent,
        pauseIntent: PendingIntent,
        waitingForHistory: Boolean,
        endHistoryIntent: PendingIntent?,
        startedAtWallMs: Long,
        progressCurrent: Int,
        progressMax: Int,
        indeterminate: Boolean,
        shortCriticalText: String?
    ): Notification {
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_tgphotoly)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setSilent(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentTitle(title)
            .setContentIntent(openIntent)
            // 严格遵守锁屏隐私：锁屏上完全不显示通知内容或任何操作按钮。
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .apply {
                if (!contentText.isNullOrBlank()) {
                    setContentText(contentText)
                    setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
                }
                if (startedAtWallMs > 0L) {
                    setShowWhen(true)
                    setWhen(startedAtWallMs)
                    setUsesChronometer(true)
                } else {
                    setUsesChronometer(false)
                }
                if (indeterminate) {
                    setProgress(0, 0, true)
                } else if (progressMax > 0) {
                    setProgress(progressMax, progressCurrent.coerceIn(0, progressMax), false)
                }
                if (waitingForHistory && endHistoryIntent != null) {
                    addAction(0, context.getString(R.string.sync_notice_end_history_action), endHistoryIntent)
                }
                addAction(0, context.getString(R.string.dashboard_pause), pauseIntent)
            }

        return buildWithPromotedOngoing(context, builder, shortCriticalText)
    }

    fun notifyWidgets(context: Context, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        synchronized(widgetLock) {
            if (!force && now - lastWidgetUpdateAt < WIDGET_THROTTLE_MS) return
            lastWidgetUpdateAt = now
        }
        runCatching {
            val appContext = context.applicationContext
            val manager = AppWidgetManager.getInstance(appContext) ?: return
            val component = ComponentName(appContext, WIDGET_PROVIDER_CLASS)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isNotEmpty()) {
                appContext.sendBroadcast(
                    Intent(AppWidgetManager.ACTION_APPWIDGET_UPDATE).apply {
                        setComponent(component)
                        putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
                    }
                )
            }
        }
    }

    private fun buildWithPromotedOngoing(
        context: Context,
        builder: NotificationCompat.Builder,
        shortCriticalText: String?
    ): Notification {
        if (Build.VERSION.SDK_INT >= 36) {
            builder.addExtras(Bundle().apply {
                putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
            })
            if (!shortCriticalText.isNullOrBlank()) {
                runCatching { invokeShortCriticalText(builder, shortCriticalText) }
            }
        }
        val built = builder.build()
        if (Build.VERSION.SDK_INT >= 36 && !shortCriticalText.isNullOrBlank()) {
            return runCatching {
                val recovered = Notification.Builder.recoverBuilder(context, built)
                invokeShortCriticalText(recovered, shortCriticalText)
                recovered.build()
            }.getOrDefault(built)
        }
        return built
    }

    private fun invokeShortCriticalText(target: Any, text: String) {
        val cls = target.javaClass
        val method = runCatching { cls.getMethod("setShortCriticalText", String::class.java) }.getOrNull()
            ?: runCatching { cls.getMethod("setShortCriticalText", CharSequence::class.java) }.getOrNull()
            ?: return
        method.invoke(target, text)
    }
}
