/*
 * Copyright 2026 TingYuNya
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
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
        contentText: String,
        publicText: String,
        openIntent: PendingIntent,
        pauseIntent: PendingIntent,
        waitingForHistory: Boolean,
        endHistoryIntent: PendingIntent?,
        startedAtWallMs: Long,
        progressCurrent: Int,
        progressMax: Int,
        indeterminate: Boolean,
        shortCriticalText: String
    ): Notification {
        fun base(privateVersion: Boolean): NotificationCompat.Builder =
            NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_stat_tgphotoly)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setSilent(true)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentTitle(title)
                .setContentIntent(openIntent)
                .apply {
                    if (privateVersion && startedAtWallMs > 0L) {
                        setShowWhen(true)
                        setWhen(startedAtWallMs)
                        setUsesChronometer(true)
                    } else {
                        setUsesChronometer(false)
                    }
                    if (privateVersion) {
                        if (indeterminate) {
                            setProgress(0, 0, true)
                        } else if (progressMax > 0) {
                            setProgress(progressMax, progressCurrent.coerceIn(0, progressMax), false)
                        }
                    }
                    if (waitingForHistory && endHistoryIntent != null) {
                        addAction(0, context.getString(R.string.sync_notice_end_history_action), endHistoryIntent)
                    }
                    addAction(0, context.getString(R.string.dashboard_pause), pauseIntent)
                }

        // 锁屏公开版本绝不暴露任何私密文件名、数量进度、频道名称或令牌信息。
        val publicNotice = base(privateVersion = false)
            .setContentText(publicText)
            .build()

        val privateBuilder = base(privateVersion = true)
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setPublicVersion(publicNotice)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)

        return buildWithPromotedOngoing(context, privateBuilder, shortCriticalText)
    }

    fun buildRecordingNotification(
        context: Context,
        channelId: String,
        title: String,
        contentText: String,
        publicTitle: String,
        publicText: String,
        openIntent: PendingIntent,
        pauseIntent: PendingIntent,
        startedAtWallMs: Long,
        shortCriticalText: String
    ): Notification {
        val publicNotice = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_tgphotoly)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentTitle(publicTitle)
            .setContentText(publicText)
            .setContentIntent(openIntent)
            .addAction(0, "暂停", pauseIntent)
            .setSilent(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

        val privateBuilder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_tgphotoly)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(openIntent)
            .addAction(0, "暂停", pauseIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotice)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setOngoing(true)
            .apply {
                if (startedAtWallMs > 0L) {
                    setShowWhen(true)
                    setWhen(startedAtWallMs)
                    setUsesChronometer(true)
                }
            }

        return buildWithPromotedOngoing(context, privateBuilder, shortCriticalText)
    }

    fun buildRecordingCheckingNotification(
        context: Context,
        channelId: String,
        title: String
    ): Notification {
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_tgphotoly)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentTitle(title)
            .setProgress(0, 0, true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setSilent(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        return buildWithPromotedOngoing(context, builder, "核对录音")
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
