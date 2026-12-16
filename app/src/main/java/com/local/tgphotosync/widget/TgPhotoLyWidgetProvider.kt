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
package com.local.tgphotosync.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import com.local.tgphotosync.HomeSessionCounts
import com.local.tgphotosync.MainActivity
import com.local.tgphotosync.R
import com.local.tgphotosync.RealtimeSyncSettings
import com.local.tgphotosync.SyncDbHelper
import com.local.tgphotosync.SyncService
import com.local.tgphotosync.recordingSummary
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.NumberFormat
import java.util.concurrent.Executors

/**
 * Resizable 2x2 Compact & 4x2 Wide Q-Bouncy Blue-Pink-White Home Screen App Widget.
 * - Pure badge-free ceramic Narutomaki icon: Warm Rose-Pink when Running, Calm Sky-Blue when Paused.
 * - Adapts automatically between 2x2 compact and 4x2 wide layouts when minWidth >= 250dp.
 * - Safe FLAG_IMMUTABLE PendingIntents: pause runs via an internal non-exported receiver, while
 *   starting sync opens MainActivity with a 128-bit single-use nonce so permission/config guards
 *   and foreground-service start run cleanly in compliance with Android 12+ restrictions.
 */
class TgPhotoLyWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        if (appWidgetIds.isEmpty()) return
        val pending = goAsync()
        val appContext = context.applicationContext
        worker.execute {
            try {
                updateWidgetsNow(appContext, appWidgetManager, appWidgetIds)
            } finally {
                pending.finish()
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        val pending = goAsync()
        val appContext = context.applicationContext
        val optionsCopy = Bundle(newOptions)
        worker.execute {
            try {
                updateWidgetsNow(appContext, appWidgetManager, intArrayOf(appWidgetId), mapOf(appWidgetId to optionsCopy))
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val WIDE_THRESHOLD_DP = 250
        private const val NONCE_PREFS = "tgphotoly_widget_nonce"
        private const val KEY_NONCE = "toggle_nonce"
        private val nonceLock = Any()
        private val secureRandom = SecureRandom()
        private val worker = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "TgPhotoLy-widget").apply { isDaemon = true }
        }

        internal fun issueToggleNonce(context: Context): String {
            val bytes = ByteArray(16)
            secureRandom.nextBytes(bytes)
            val nonce = bytes.joinToString("") { "%02x".format(it) }
            synchronized(nonceLock) {
                context.applicationContext
                    .getSharedPreferences(NONCE_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_NONCE, nonce)
                    .commit()
            }
            return nonce
        }

        internal fun consumeToggleNonce(context: Context, candidate: String?): Boolean {
            if (candidate.isNullOrBlank()) return false
            synchronized(nonceLock) {
                val prefs = context.applicationContext.getSharedPreferences(NONCE_PREFS, Context.MODE_PRIVATE)
                val stored = prefs.getString(KEY_NONCE, null) ?: return false
                val matches = MessageDigest.isEqual(
                    stored.toByteArray(Charsets.UTF_8),
                    candidate.toByteArray(Charsets.UTF_8)
                )
                if (matches) {
                    prefs.edit().remove(KEY_NONCE).commit()
                }
                return matches
            }
        }

        internal fun requestUpdate(context: Context) {
            runCatching {
                val appContext = context.applicationContext
                val manager = AppWidgetManager.getInstance(appContext) ?: return
                val component = ComponentName(appContext, TgPhotoLyWidgetProvider::class.java)
                val ids = manager.getAppWidgetIds(component)
                if (ids.isEmpty()) return
                worker.execute {
                    runCatching { updateWidgetsNow(appContext, manager, ids) }
                }
            }
        }

        private fun updateWidgetsNow(
            context: Context,
            manager: AppWidgetManager,
            ids: IntArray,
            optionsOverride: Map<Int, Bundle> = emptyMap()
        ) {
            val snapshot = SyncService.snapshot
            val running = snapshot.realtimeStartedAtElapsedMs != null
            val totals = runCatching { HomeSessionCounts(context).read() }.getOrNull() ?: HomeSessionCounts.Totals()
            val recordingsSent = runCatching { SyncDbHelper.shared(context).recordingSummary().sent.toLong() }.getOrDefault(0L)
            val totalCount = totals.photos + totals.videos + recordingsSent
            val nf = NumberFormat.getIntegerInstance()
            val toggleNonce = if (running) null else issueToggleNonce(context)

            for (id in ids) {
                val options = optionsOverride[id] ?: runCatching { manager.getAppWidgetOptions(id) }.getOrNull()
                val minWidthDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 110) ?: 110
                val wide = minWidthDp >= WIDE_THRESHOLD_DP
                val views = buildViews(context, wide, running, totals, recordingsSent, totalCount, nf, toggleNonce)
                manager.updateAppWidget(id, views)
            }
        }

        private fun buildViews(
            context: Context,
            wide: Boolean,
            running: Boolean,
            totals: HomeSessionCounts.Totals,
            recordingsSent: Long,
            totalCount: Long,
            nf: NumberFormat,
            toggleNonce: String?
        ): RemoteViews {
            val layoutId = if (wide) R.layout.widget_sync_wide else R.layout.widget_sync_compact
            val views = RemoteViews(context.packageName, layoutId)

            val narutomakiRes = if (running) {
                R.drawable.ic_widget_narutomaki_running
            } else {
                R.drawable.ic_widget_narutomaki_paused
            }
            views.setImageViewResource(R.id.widgetNarutomakiBtn, narutomakiRes)

            val statusPillBg = if (running) R.drawable.widget_pill_running else R.drawable.widget_pill_paused
            val statusInk = ContextCompat.getColor(
                context,
                if (running) R.color.widget_pink_ink else R.color.widget_sky_ink
            )
            views.setInt(R.id.widgetStatusPill, "setBackgroundResource", statusPillBg)
            views.setTextColor(R.id.widgetStatusPill, statusInk)
            views.setTextViewText(
                R.id.widgetStatusPill,
                context.getString(if (running) R.string.widget_status_running else R.string.widget_status_paused)
            )

            val subtitleText = context.getString(
                if (running) R.string.widget_dual_running else R.string.widget_paused_hint
            )
            views.setTextViewText(R.id.widgetSubtitle, subtitleText)

            if (wide) {
                views.setTextViewText(
                    R.id.widgetWideTitle,
                    context.getString(R.string.widget_protected_wide, nf.format(totalCount))
                )
                views.setTextViewText(
                    R.id.widgetPhotoCount,
                    context.getString(R.string.widget_count_photos, nf.format(totals.photos + totals.videos))
                )
                views.setTextViewText(
                    R.id.widgetAudioCount,
                    context.getString(R.string.widget_count_audio, nf.format(recordingsSent))
                )
            } else {
                views.setTextViewText(R.id.widgetTotalCount, nf.format(totalCount))
            }

            // Card tap opens MainActivity Home tab
            val openHomeIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_HOME, true)
            }
            val openPending = PendingIntent.getActivity(
                context,
                1001,
                openHomeIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widgetRoot, openPending)

            // Narutomaki tap: pause directly via non-exported receiver when running, or open MainActivity to start safely
            val togglePending = if (running) {
                PendingIntent.getBroadcast(
                    context,
                    1002,
                    Intent(context, TgPhotoLyWidgetPauseReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            } else {
                val startIntent = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(MainActivity.EXTRA_OPEN_HOME, true)
                    putExtra(MainActivity.EXTRA_WIDGET_TOGGLE_REALTIME, true)
                    if (!toggleNonce.isNullOrEmpty()) putExtra(MainActivity.EXTRA_WIDGET_NONCE, toggleNonce)
                }
                PendingIntent.getActivity(
                    context,
                    1003,
                    startIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            views.setOnClickPendingIntent(R.id.widgetNarutomakiBtn, togglePending)
            return views
        }
    }
}

/**
 * Internal non-exported receiver to pause active realtime sync cleanly from Home Screen Widgets.
 */
class TgPhotoLyWidgetPauseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val appContext = context.applicationContext
        runCatching {
            if (RealtimeSyncSettings.setEnabled(appContext, false)) {
                SyncService.pauseRealtime(appContext)
            }
        }
        TgPhotoLyWidgetProvider.requestUpdate(appContext)
    }
}
