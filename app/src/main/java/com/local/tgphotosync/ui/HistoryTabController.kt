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
package com.local.tgphotosync.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Rect
import android.os.CancellationSignal
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import androidx.core.widget.ImageViewCompat
import com.local.tgphotosync.ForwardingForm
import com.local.tgphotosync.ForwardingMode
import com.local.tgphotosync.ForwardingRoutes
import com.local.tgphotosync.GalleryScanner
import com.local.tgphotosync.GlassWindowHelper
import com.local.tgphotosync.MainActivity
import com.local.tgphotosync.R
import com.local.tgphotosync.RealtimeMediaBoundary
import com.local.tgphotosync.RealtimeMediaScope
import com.local.tgphotosync.RecordingActivity
import com.local.tgphotosync.SyncContinuity
import com.local.tgphotosync.SyncDbHelper
import com.local.tgphotosync.SyncMode
import com.local.tgphotosync.SyncRulesStore
import com.local.tgphotosync.SyncService
import com.local.tgphotosync.SyncSnapshot
import com.local.tgphotosync.SyncStatusIndicator
import com.local.tgphotosync.galleryVolumeLabel
import com.local.tgphotosync.reconcileGalleryKeys
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.Executors

internal class HistoryTabController(
    private val activity: AppCompatActivity,
    private val historyNeedsSave: () -> Boolean,
    private val hasConfig: () -> Boolean,
    private val configIssue: () -> String?,
    private val isWaitingForPermission: () -> Boolean,
    private val onStartHistory: () -> Unit,
    private val onOpenHistoryRecords: (failures: Boolean) -> Unit,
    private val onForwardingSaved: () -> Unit,
    private val onStateChanged: () -> Unit
) : AutoCloseable {

    private data class GalleryCounts(
        val images: Int, val videos: Int, val scope: String,
        val uploaded: Int, val skipped: Int, val failed: Int, val filtered: Int, val historyTotal: Int
    )

    private val numberFormat = NumberFormat.getIntegerInstance()
    private val galleryExecutor = Executors.newSingleThreadExecutor()

    private val btnAlbumTab: Button = activity.findViewById(R.id.btnHistoryAlbumTab)
    private val btnAudioTab: Button = activity.findViewById(R.id.btnHistoryAudioTab)
    private val btnTokenDrawerTile: View = activity.findViewById(R.id.btnToggleHistoryTokenDrawer)
    private val btnForwardingTile: View = activity.findViewById(R.id.btnForwardingSettings)
    private val tvRouteBadge: TextView = activity.findViewById(R.id.tvHistoryRouteBadge)
    val historyTokenDrawer: View = activity.findViewById(R.id.historyTokenDrawer)
    val historyForwardingHost: View = activity.findViewById(R.id.historyForwardingHost)

    private val btnNarutomaki: NarutomakiToggleView = activity.findViewById(R.id.btnHistNarutomaki)
    private val heroWaveBg: HeroWaveView = activity.findViewById(R.id.histHeroWaveBg)
    private val btnStart: Button = activity.findViewById(R.id.btnStart)
    private val btnStop: Button = activity.findViewById(R.id.btnStop)
    private val btnEndHistoryPriority: View = activity.findViewById(R.id.btnEndHistoryPriority)
    private val syncStatusIndicator: SyncStatusIndicator = activity.findViewById(R.id.syncStatusIndicator)
    private val tvStats: TextView = activity.findViewById(R.id.tvStats)
    private val tvHistoryPercent: TextView = activity.findViewById(R.id.tvHistoryPercent)
    private val uploadValue: TextView = activity.findViewById(R.id.tvUploadValue)
    private val tvProgress: TextView = activity.findViewById(R.id.tvProgress)
    private val progressSummary: View = activity.findViewById(R.id.progressSummary)
    private val pendingCount: TextView = activity.findViewById(R.id.pendingCount)
    private val failedCount: TextView = activity.findViewById(R.id.failedCount)
    private val skippedCount: TextView = activity.findViewById(R.id.skippedCount)
    private val tvLog: TextView = activity.findViewById(R.id.tvLog)
    private val tvRuleFiltered: TextView = activity.findViewById(R.id.tvRuleFiltered)
    private val btnTargetQueue: View = activity.findViewById(R.id.btnTargetQueue)
    private val progressBar: ProgressBar = activity.findViewById(R.id.syncProgress)
    private val tvMediaCounts: TextView = activity.findViewById(R.id.tvMediaCounts)
    private val tvMediaScope: TextView = activity.findViewById(R.id.tvMediaScope)
    private val galleryMetrics: View = activity.findViewById(R.id.galleryMetrics)
    private val photoCount: TextView = activity.findViewById(R.id.photoCount)
    private val videoCount: TextView = activity.findViewById(R.id.videoCount)
    private val btnRefreshMediaCounts: Button = activity.findViewById(R.id.btnRefreshMediaCounts)

    val forwardingForm: ForwardingForm

    private var mediaScan: CancellationSignal? = null
    private var mediaCounts: GalleryCounts? = null
    private var mediaScanFailed = false
    private var lastHistoryRunning: Boolean? = null

    init {
        btnAlbumTab.isSelected = true
        btnAudioTab.isSelected = false
        btnAlbumTab.setOnClickListener { /* Already on history album tab */ }
        btnAudioTab.setOnClickListener {
            activity.startActivity(Intent(activity, RecordingActivity::class.java))
        }

        forwardingForm = ForwardingForm(
            activity,
            historyForwardingHost,
            tokenDraftIssue = { activity.getString(R.string.dashboard_save_before_start).takeIf { historyNeedsSave() } },
            onSaved = {
                mediaScan?.cancel()
                mediaScan = null
                mediaCounts = null
                onForwardingSaved()
                scanMediaCounts()
                updateRouteBadge()
                onStateChanged()
            }
        )

        btnTokenDrawerTile.setOnClickListener {
            val show = !historyTokenDrawer.isVisible
            historyTokenDrawer.isVisible = show
            btnTokenDrawerTile.isActivated = show
            if (show) {
                historyForwardingHost.isVisible = false
                btnForwardingTile.isActivated = false
                scrollToSection(historyTokenDrawer)
            }
        }
        btnForwardingTile.setOnClickListener {
            if (historyForwardingHost.isVisible) {
                historyForwardingHost.isVisible = false
                btnForwardingTile.isActivated = false
            } else {
                openForwardingDrawer()
            }
        }

        btnNarutomaki.setOnClickListener {
            GlassWindowHelper.tapFeedback(it)
            btnNarutomaki.playMochiPop()
            val state = SyncService.snapshot
            val historySession = state.running && state.mode != SyncMode.REALTIME_ONLY
            if (historySession) SyncService.pauseHistory(activity) else onStartHistory()
        }
        btnStart.setOnClickListener {
            GlassWindowHelper.tapFeedback(it)
            btnNarutomaki.playMochiPop()
            onStartHistory()
        }
        btnStop.setOnClickListener {
            GlassWindowHelper.tapFeedback(it)
            btnNarutomaki.playMochiPop()
            SyncService.pauseHistory(activity)
        }
        btnEndHistoryPriority.setOnClickListener { confirmEndHistoryPriority() }
        activity.findViewById<View>(R.id.btnFailureRecords).setOnClickListener {
            onOpenHistoryRecords(true)
        }
        activity.findViewById<View>(R.id.btnHistoryRecords).setOnClickListener {
            onOpenHistoryRecords(false)
        }
        btnRefreshMediaCounts.setOnClickListener { scanMediaCounts() }
        activity.findViewById<View>(R.id.btnOverviewPermissions).setOnClickListener {
            SafeIntents.openAppDetails(activity)
        }
        btnTargetQueue.setOnClickListener {
            val details = SyncService.snapshot.targetQueueDetails(activity)
                ?: activity.getString(R.string.transfer_target_queue_empty)
            AlertDialog.Builder(activity)
                .setTitle(R.string.transfer_target_queue)
                .setMessage(details)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
        updateRouteBadge()
    }

    fun openForwardingDrawer() {
        historyTokenDrawer.isVisible = false
        btnTokenDrawerTile.isActivated = false
        historyForwardingHost.isVisible = true
        btnForwardingTile.isActivated = true
        forwardingForm.refresh()
        scrollToSection(historyForwardingHost)
    }

    fun openTokenDrawer() {
        historyForwardingHost.isVisible = false
        btnForwardingTile.isActivated = false
        historyTokenDrawer.isVisible = true
        btnTokenDrawerTile.isActivated = true
        scrollToSection(historyTokenDrawer)
    }

    fun refreshForwarding() {
        forwardingForm.refresh()
        updateRouteBadge()
    }

    fun updateRouteBadge() {
        val verified = runCatching { ForwardingRoutes.verifiedConfig(activity) }.getOrNull()
        val saved = ForwardingRoutes.load(activity)
        val badgeText = when {
            verified == null || saved == null -> activity.getString(R.string.history_tile_route_missing)
            saved.mode == ForwardingMode.UNIFIED -> activity.getString(R.string.history_tile_route_unified)
            else -> activity.getString(R.string.history_tile_route_years, saved.years.size)
        }
        tvRouteBadge.updateText(badgeText)
    }

    fun render(state: SyncSnapshot, isOverviewVisible: Boolean) {
        val editable = !state.running && !isWaitingForPermission()
        val realtimeSession = state.running && state.mode == SyncMode.REALTIME_ONLY
        val historySession = state.running && !realtimeSession

        val animateToggle = lastHistoryRunning != null && lastHistoryRunning != historySession
        lastHistoryRunning = historySession
        btnNarutomaki.isEnabled = !isWaitingForPermission()
        btnNarutomaki.setRunning(historySession, animate = animateToggle)
        heroWaveBg.setPaused(!historySession, animate = animateToggle)

        btnStart.isVisible = !historySession
        btnStart.isEnabled = !isWaitingForPermission() && !historySession
        btnStart.updateText(
            activity.getString(
                if (hasConfig() && !historyNeedsSave()) R.string.overview_start_history
                else R.string.dashboard_configure
            )
        )
        btnStop.isVisible = historySession
        btnEndHistoryPriority.isVisible = isOverviewVisible &&
            ((editable && SyncContinuity.unfinishedHistory(activity) != null) || SyncService.realtimeWaitingForHistory)

        updateRouteBadge()

        val counts = if (state.scanned && historySession) {
            GalleryCounts(
                state.imageCount, state.videoCount, state.volumeSummary, state.uploaded, state.skipped,
                state.failed, state.filtered, state.total
            )
        } else {
            mediaCounts
        }
        val unknown = activity.getString(R.string.dashboard_unknown)
        val progressCounts = if (historySession && !state.scanned) null else counts
        val total = progressCounts?.historyTotal
        val uploaded = progressCounts?.uploaded
        val failed = progressCounts?.failed
        val skipped = progressCounts?.skipped
        val filtered = progressCounts?.filtered ?: 0
        val overviewNeedsConfig = (!hasConfig() || historyNeedsSave()) && !state.running
        val realtimeStopped = !state.running && state.mode == SyncMode.REALTIME_ONLY
        val status = when {
            overviewNeedsConfig -> activity.getString(R.string.dashboard_configure)
            realtimeStopped -> activity.getString(R.string.overview_history_idle)
            else -> state.displayStatus
        }
        val detail = when {
            overviewNeedsConfig && historyNeedsSave() -> activity.getString(R.string.dashboard_save_before_start)
            overviewNeedsConfig -> configIssue() ?: activity.getString(R.string.dashboard_need_config)
            realtimeStopped -> activity.getString(R.string.overview_history_waiting)
            else -> state.displayDetail
        }
        syncStatusIndicator.setRunning(historySession)
        val indColor = ContextCompat.getColor(
            activity,
            if (historySession) R.color.app_pink_accent else R.color.app_muted
        )
        ImageViewCompat.setImageTintList(syncStatusIndicator, ColorStateList.valueOf(indColor))

        tvStats.updateText(if (realtimeSession) activity.getString(R.string.history_realtime_in_progress) else status)
        val percentText = if (total != null && total > 0 && uploaded != null) {
            val pct = (uploaded.toDouble() * 100.0 / total.toDouble()).coerceIn(0.0, 100.0)
            activity.getString(R.string.history_percent_fmt, String.format(Locale.US, "%.1f", pct))
        } else ""
        tvHistoryPercent.updateText(percentText)

        uploadValue.updateText(activity.getString(R.string.history_hero_uploaded, formatCount(uploaded, unknown)))
        tvProgress.updateText(activity.getString(R.string.history_hero_sub, formatCount(total, unknown)))
        progressSummary.contentDescription =
            activity.getString(R.string.dashboard_progress_a11y, formatCount(uploaded, unknown), formatCount(total, unknown))
        activity.findViewById<View>(R.id.btnFailureRecords).contentDescription =
            activity.getString(R.string.dashboard_failures_a11y, formatCount(failed, unknown))
        pendingCount.updateText(
            formatCount(
                if (total == null || uploaded == null || skipped == null || failed == null) null
                else (total - uploaded - skipped - failed - filtered).coerceAtLeast(0),
                unknown
            )
        )
        failedCount.updateText(formatCount(failed, unknown))
        skippedCount.updateText(activity.getString(R.string.history_failed_skipped_tail, formatCount(skipped, unknown)))
        tvRuleFiltered.isVisible = filtered > 0
        if (filtered > 0) {
            tvRuleFiltered.updateText(activity.getString(R.string.dashboard_rule_filtered, numberFormat.format(filtered)))
        }
        tvLog.updateText(
            if (realtimeSession) activity.getString(R.string.overview_history_wait_for_realtime)
            else listOfNotNull(detail, state.queueHeadReason.takeIf { historySession }).distinct().joinToString("\n")
        )
        btnTargetQueue.isVisible = historySession && state.targetHeads.size > 1

        progressBar.isIndeterminate = historySession && !state.scanned
        progressBar.max = (total ?: 0).coerceAtLeast(1)
        progressBar.progress = uploaded ?: 0
        renderMediaCounts(counts)
    }

    private fun renderMediaCounts(counts: GalleryCounts?) {
        val hasAccess = MainActivity.hasFullMediaAccess(activity)
        val available = hasAccess && counts != null
        btnRefreshMediaCounts.isEnabled = hasAccess && mediaScan == null
        tvMediaCounts.updateText(
            when {
                !hasAccess -> activity.getString(R.string.media_full_access_required)
                mediaScan != null -> activity.getString(R.string.media_count_loading)
                mediaScanFailed -> activity.getString(R.string.media_count_error)
                !available -> activity.getString(R.string.media_count_unavailable)
                else -> ""
            }
        )
        tvMediaCounts.isVisible = tvMediaCounts.text.isNotEmpty()
        galleryMetrics.isVisible = available
        val unknown = activity.getString(R.string.dashboard_unknown)
        photoCount.updateText(formatCount(counts?.images, unknown))
        videoCount.updateText(formatCount(counts?.videos, unknown))
        tvMediaScope.isVisible = available && !counts?.scope.isNullOrEmpty()
        tvMediaScope.updateText(counts?.scope.orEmpty())
    }

    fun scanMediaCounts() {
        if (!MainActivity.hasFullMediaAccess(activity) || mediaScan != null) return
        if (SyncService.snapshot.running) {
            SyncService.requestGalleryScan()
            return
        }
        val signal = CancellationSignal()
        mediaScan = signal
        mediaScanFailed = false
        val context = activity.applicationContext
        galleryExecutor.execute {
            val summary = try {
                val result = GalleryScanner(context).scan(signal) { signal.throwIfCanceled() }
                val rules = SyncRulesStore.load(context)
                val history = try {
                    SyncMode.HISTORY_ONLY.startupConfig(context, restoring = false)
                } catch (_: IllegalArgumentException) {
                    null
                }
                val zone = ZoneId.systemDefault()
                val baseline = RealtimeMediaBoundary.load(context)?.snapshot(context)
                val (unmatched, states) = SyncDbHelper(context).use { db ->
                    db.reconcileGalleryKeys(result, baseline) to db.getDoneRecords()
                }
                var historyTotal = 0
                var uploaded = 0
                var skipped = 0
                var failed = 0
                var filtered = 0
                for (item in result.items) {
                    signal.throwIfCanceled()
                    if (item.id in unmatched) continue
                    if (baseline != null && baseline.classify(item) != RealtimeMediaScope.HISTORY) continue
                    val year = Instant.ofEpochSecond(item.modified).atZone(zone).year
                    if (history?.historyTarget(year) == null) continue
                    historyTotal++
                    when (states[item.id]) {
                        "ok" -> uploaded++
                        "skip" -> skipped++
                        "fail" -> failed++
                        else -> {
                            if (!rules.allows(year, item.image, item.screenshot)) filtered++
                        }
                    }
                }
                val scope = result.volumes.joinToString("\n") { volume ->
                    context.getString(R.string.media_count_volume, galleryVolumeLabel(volume.name), volume.images, volume.videos)
                }
                GalleryCounts(
                    result.volumes.sumOf { it.images },
                    result.volumes.sumOf { it.videos },
                    scope,
                    uploaded,
                    skipped,
                    failed,
                    filtered,
                    historyTotal
                )
            } catch (_: RuntimeException) {
                null
            }
            activity.runOnUiThread {
                if (!activity.isDestroyed && mediaScan === signal) {
                    mediaScan = null
                    mediaCounts = summary
                    mediaScanFailed = summary == null
                    onStateChanged()
                }
            }
        }
        onStateChanged()
    }

    private fun confirmEndHistoryPriority() {
        if (SyncService.realtimeWaitingForHistory) {
            AlertDialog.Builder(activity)
                .setTitle(R.string.end_history_priority)
                .setMessage(R.string.end_history_priority_running)
                .setNegativeButton(R.string.cancel_action, null)
                .setPositiveButton(R.string.end_history_priority) { _, _ ->
                    SyncService.endHistoryPriority(activity)
                    onStateChanged()
                }.show()
            return
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.end_history_priority)
            .setMessage(R.string.end_history_priority_confirm)
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(R.string.end_history_priority) { _, _ ->
                if (SyncService.withPausedSync { SyncContinuity.recordHistoryCompleted(activity) } != true) {
                    Toast.makeText(activity, R.string.end_history_priority_failed, Toast.LENGTH_LONG).show()
                }
                onStateChanged()
            }.show()
    }

    private fun scrollToSection(section: View) {
        fun reveal(view: View) {
            val height = (180 * activity.resources.displayMetrics.density).toInt().coerceAtMost(view.height)
            if (view.isShown) view.requestRectangleOnScreen(Rect(0, 0, view.width, height))
        }
        if (section.isLayoutRequested || !section.isLaidOut) section.doOnNextLayout(::reveal)
        else section.post { reveal(section) }
    }

    private fun formatCount(value: Int?, unknown: String): String = value?.let { numberFormat.format(it) } ?: unknown

    private fun TextView.updateText(value: String) {
        if (text.toString() != value) text = value
    }

    override fun close() {
        mediaScan?.cancel()
        galleryExecutor.shutdownNow()
    }
}
