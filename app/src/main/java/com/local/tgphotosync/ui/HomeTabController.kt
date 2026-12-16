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

package com.local.tgphotosync.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.AttrRes
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.local.tgphotosync.BackgroundAccessReminder
import com.local.tgphotosync.BackgroundAccessState
import com.local.tgphotosync.BackgroundHealthActivity
import com.local.tgphotosync.ForwardingRoutes
import com.local.tgphotosync.GlassWindowHelper
import com.local.tgphotosync.HomeSessionCounts
import com.local.tgphotosync.HomeTransferAlerts
import com.local.tgphotosync.LiveForwardRoutes
import com.local.tgphotosync.LiveRouteSlot
import com.local.tgphotosync.LogMediaScope
import com.local.tgphotosync.MainActivity
import com.local.tgphotosync.R
import com.local.tgphotosync.RealtimePhotoSourceControls
import com.local.tgphotosync.RealtimeSyncSettings
import com.local.tgphotosync.RecordingAccess
import com.local.tgphotosync.RecordingAccessActivity
import com.local.tgphotosync.recordingSummary
import com.local.tgphotosync.RecordingAccessState
import com.local.tgphotosync.RecordingRelay
import com.local.tgphotosync.SyncConfig
import com.local.tgphotosync.SyncContinuity
import com.local.tgphotosync.SyncDbHelper
import com.local.tgphotosync.SyncService
import com.local.tgphotosync.SyncSnapshot
import com.local.tgphotosync.SyncStatusIndicator
import com.local.tgphotosync.TelegramNodeKind
import com.local.tgphotosync.TelegramRouteMode
import com.local.tgphotosync.TelegramRouteSettings
import com.local.tgphotosync.TransferAlert
import com.local.tgphotosync.forwardingTargetLabel
import java.text.NumberFormat
import java.util.concurrent.Executor
import kotlin.math.abs

internal class HomeTabController(
    private val activity: MainActivity,
    private val executor: Executor,
    private val onRealtimeButtonClick: () -> Unit,
    private val onOpenWindowSettings: (LiveRouteSlot?) -> Unit,
    private val onOpenRecords: (failures: Boolean, pending: Boolean) -> Unit,
    private val onOpenTransferLog: (TransferAlert) -> Unit,
    private val onSourcesChanged: () -> Unit,
    private val isWaitingForPermission: () -> Boolean,
    private val realtimeConfigIssue: () -> String?
) {
    private val numberFormat = NumberFormat.getIntegerInstance()
    private val homeTotals = HomeSessionCounts(activity)
    private val skyInkColor = resolveThemeColor(activity, R.attr.tgSkyInk, R.color.app_sky_ink)
    private val pinkInkColor = resolveThemeColor(activity, R.attr.tgPinkInk, R.color.app_pink_ink)

    private val routeSubPill: TextView = activity.findViewById(R.id.tvRouteStatusChip)
    private val btnRealtime: Button = activity.findViewById(R.id.btnOverviewRealtime)
    private val btnNarutomaki: NarutomakiToggleView = activity.findViewById(R.id.btnLiveNarutomaki)
    private val heroWaveBg: HeroWaveView = activity.findViewById(R.id.liveHeroWaveBg)
    private val homeSyncIndicator: SyncStatusIndicator = activity.findViewById(R.id.homeSyncIndicator)
    private val tvSyncState: TextView = activity.findViewById(R.id.tvHomeSyncState)
    private val tvElapsed: TextView = activity.findViewById(R.id.tvHomeElapsed)
    private val tvHeroTotal: TextView = activity.findViewById(R.id.tvHomeHeroTotal)
    private val tvActiveWindowSummary: TextView = activity.findViewById(R.id.tvHomeActiveWindowSummary)
    private val btnHeroAlerts: TextView = activity.findViewById(R.id.btnHomeHeroAlerts)
    private val tvPhotoCount: TextView = activity.findViewById(R.id.tvHomePhotoCount)
    private val tvVideoCount: TextView = activity.findViewById(R.id.tvHomeVideoCount)
    private val tvAudioCount: TextView = activity.findViewById(R.id.tvHomeAudioCount)
    private val tvAudioSub: TextView = activity.findViewById(R.id.tvHomeAudioSub)
    private val sessionCounts: TextView = activity.findViewById(R.id.tvHomeSessionCounts)

    private val tvPhotoSourcesRatio: TextView = activity.findViewById(R.id.tvHomePhotoSourcesRatio)
    private val tvAudioSourcesRatio: TextView = activity.findViewById(R.id.tvHomeAudioSourcesRatio)
    private val tvLatestFile: TextView = activity.findViewById(R.id.tvHomeLatestFile)
    private val tvLatestTime: TextView = activity.findViewById(R.id.tvHomeLatestTime)

    private val tvWindow1Title: TextView = activity.findViewById(R.id.tvHomeWindow1Title)
    private val tvWindow1Sub: TextView = activity.findViewById(R.id.tvHomeWindow1Sub)
    private val tvWindow1Badge: TextView = activity.findViewById(R.id.tvHomeWindow1Badge)
    private val tvWindow2Title: TextView = activity.findViewById(R.id.tvHomeWindow2Title)
    private val tvWindow2Sub: TextView = activity.findViewById(R.id.tvHomeWindow2Sub)
    private val tvWindow2Badge: TextView = activity.findViewById(R.id.tvHomeWindow2Badge)
    private val tvEnabledSourcesCount: TextView = activity.findViewById(R.id.tvHomeEnabledSourcesCount)

    private val overviewBackgroundStatus: TextView = activity.findViewById(R.id.tvOverviewBackgroundStatus)
    private val overviewBackgroundDetails: TextView = activity.findViewById(R.id.tvOverviewBackgroundDetails)
    private val warningRoot: View = activity.findViewById(R.id.homeBackgroundWarning)
    private val warningExpanded: View = activity.findViewById(R.id.homeWarningExpanded)
    private val warningExpandButton: Button = activity.findViewById(R.id.btnHomeWarningExpand)
    private val warningTitle: TextView = activity.findViewById(R.id.tvHomeWarningTitle)
    private val warningReasons: TextView = activity.findViewById(R.id.tvHomeWarningReasons)
    private val backgroundAccessCard: View = activity.findViewById(R.id.homeBackgroundAccessCard)

    private val homeSyncContent: RealtimePhotoSourceControls
    val transferAlerts: HomeTransferAlerts

    var preparingSession: Boolean = false
        private set
    private var countingSession = false
    private var nextCountRead = 0L
    private var pendingCountCache = 0
    private var failedCountCache = 0
    private var recordingSentCache = 0L
    private var latestFileNameCache: String? = null
    private var readingAlertSummary = false
    private var nextAlertSummaryRead = 0L
    private var alertsResumed = false
    private var nextBackgroundCheckAt = 0L
    var backgroundAccess: BackgroundAccessState? = null
        private set
    private var shownWarningReasons: List<Int>? = null
    private var homeWarningCollapsed = true
    private var lastRunningVisual: Boolean? = null
    private var recordingAccessStateCache: RecordingAccessState? = null
    private var nextRecordingAccessReadAt = 0L

    init {
        val content = activity.findViewById<View>(R.id.homeSyncContent)
        homeSyncContent = RealtimePhotoSourceControls(
            root = content,
            slot = LiveRouteSlot.FIRST,
            onChange = {
                currentRecordingAccessState(force = true)
                renderEnabledSourceCount()
                onSourcesChanged()
            },
            executor = executor
        )
        transferAlerts = HomeTransferAlerts(activity, executor, onOpenTransferLog)

        val handleToggle: (View) -> Unit = { view ->
            GlassWindowHelper.tapFeedback(view)
            btnNarutomaki.playMochiPop()
            onRealtimeButtonClick()
        }
        btnRealtime.setOnClickListener(handleToggle)
        btnNarutomaki.setOnClickListener(handleToggle)

        btnHeroAlerts.setOnClickListener {
            onOpenRecords(failedCountCache > 0 && pendingCountCache == 0, pendingCountCache > 0)
        }
        activity.findViewById<View>(R.id.homeArchiveAudioTile).setOnClickListener {
            activity.startActivity(RecordingAccessActivity.intent(activity, LiveRouteSlot.FIRST))
        }
        activity.findViewById<View>(R.id.homeLatestDeliveryBar).setOnClickListener {
            onOpenRecords(false, false)
        }
        activity.findViewById<View>(R.id.btnHomeLiveRouteSettings).setOnClickListener {
            onOpenWindowSettings(null)
        }
        activity.findViewById<View>(R.id.homeHeroActiveWindowBox).setOnClickListener {
            onOpenWindowSettings(LiveRouteSlot.FIRST)
        }
        activity.findViewById<View>(R.id.homeWindow1Row).setOnClickListener {
            onOpenWindowSettings(LiveRouteSlot.FIRST)
        }
        activity.findViewById<View>(R.id.homeWindow2Row).setOnClickListener {
            onOpenWindowSettings(LiveRouteSlot.SECOND)
        }
        for (id in listOf(R.id.btnOverviewBackgroundHealth, R.id.btnHomeWarningSettings)) {
            activity.findViewById<View>(id).setOnClickListener {
                activity.startActivity(
                    Intent(activity, BackgroundHealthActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                )
            }
        }
        bindHomeWarningActions()
        applyWarningCollapsedState(collapsed = true, animate = false)
    }

    fun restoreState(savedInstanceState: Bundle?) {
        val collapsed = savedInstanceState?.getBoolean("homeWarningCollapsed", true) ?: true
        applyWarningCollapsedState(collapsed, animate = false)
    }

    fun saveState(outState: Bundle) {
        outState.putBoolean("homeWarningCollapsed", homeWarningCollapsed)
    }

    fun onResume() {
        alertsResumed = true
        nextCountRead = 0L
        nextAlertSummaryRead = 0L
        reloadSources()
        renderWindowsSummary()
        refreshBackgroundAccess(force = true)
        transferAlerts.startObserving()
    }

    fun onPause() {
        alertsResumed = false
        transferAlerts.stopObserving()
    }

    fun reloadSources() {
        currentRecordingAccessState(force = true)
        homeSyncContent.reload()
        renderEnabledSourceCount()
    }

    fun beginSessionAndStart(onReady: () -> Unit, onFinished: () -> Unit) {
        if (preparingSession) return
        preparingSession = true
        onFinished()
        executor.execute {
            val ready = runCatching { homeTotals.begin() }.isSuccess
            activity.runOnUiThread {
                if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                preparingSession = false
                if (!ready) Toast.makeText(activity, R.string.home_session_storage_error, Toast.LENGTH_LONG).show()
                else onReady()
                onFinished()
            }
        }
    }

    fun render(state: SyncSnapshot, isHomeVisible: Boolean) {
        if (!isHomeVisible) return
        val startedAt = state.realtimeStartedAtElapsedMs
        val running = startedAt != null
        val canTap = !preparingSession && !isWaitingForPermission()

        btnRealtime.isEnabled = canTap
        btnRealtime.isActivated = running
        btnNarutomaki.isEnabled = canTap
        homeSyncIndicator.setRunning(running)

        val runningChanged = lastRunningVisual != running
        val shouldAnimateVisual = lastRunningVisual != null && runningChanged
        lastRunningVisual = running
        btnNarutomaki.setRunning(running, animate = shouldAnimateVisual)
        heroWaveBg.setPaused(!running, animate = shouldAnimateVisual)

        // Running = Warm Rose-Pink status pill / Paused = Calm Sky-Blue status pill
        val needsConfig = !running && realtimeConfigIssue() != null
        if (runningChanged) {
            tvSyncState.setBackgroundResource(
                if (running) R.drawable.status_pill_running else R.drawable.status_pill_paused
            )
            tvSyncState.setTextColor(if (running) pinkInkColor else skyInkColor)
        }
        tvSyncState.updateText(
            activity.getString(
                when {
                    running -> R.string.hero_status_running_pill
                    needsConfig -> R.string.hero_status_needs_config_pill
                    else -> R.string.hero_status_paused_pill
                }
            )
        )
        renderHeroSubPill(running, needsConfig)

        val elapsed = startedAt?.let { ((SystemClock.elapsedRealtime() - it) / 1_000L).coerceAtLeast(0L) }
        tvElapsed.updateText(activity.getString(R.string.hero_footer_uptime))
        if (elapsed == null) {
            btnRealtime.updateText(activity.getString(R.string.overview_realtime_start))
        } else {
            val hours = elapsed / 3_600
            val mins = elapsed / 60 % 60
            val secs = elapsed % 60
            // Keep exact 2-line format ("暂停同步\n已开启 HH:MM:SS") verified by HomeSyncCountChecks.
            val label = activity.getString(R.string.overview_realtime_pause)
            val text = label + "\n" + activity.getString(R.string.overview_realtime_elapsed, hours, mins, secs)
            if (!text.contentEquals(btnRealtime.text)) {
                btnRealtime.text = SpannableString(text).apply {
                    setSpan(RelativeSizeSpan(0.84f), label.length + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }

        renderSessionTotals(homeTotals.totals)
        if (running && nextCountRead == Long.MAX_VALUE) nextCountRead = 0L
        if (!countingSession && SystemClock.elapsedRealtime() >= nextCountRead) {
            countingSession = true
            nextCountRead = if (running) SystemClock.elapsedRealtime() + 1_000L else Long.MAX_VALUE
            executor.execute {
                val counts = runCatching { homeTotals.read() }.getOrNull()
                activity.runOnUiThread {
                    countingSession = false
                    if (!activity.isDestroyed && !activity.isFinishing && counts != null) {
                        renderSessionTotals(counts)
                    }
                }
            }
        }

        renderAlertSummaryLink(state)
        renderEnabledSourceCount()
        if (alertsResumed) {
            transferAlerts.refresh()
            refreshAlertCounts()
        }
    }

    private fun renderHeroSubPill(running: Boolean, needsConfig: Boolean) {
        val text = when {
            running -> {
                val net = TelegramRouteSettings(activity)
                val mode = runCatching { net.read().mode }.getOrDefault(TelegramRouteMode.DIRECT_ONLY)
                val builtin = mode != TelegramRouteMode.DIRECT_ONLY && runCatching { net.nodeKind() }.getOrNull() == TelegramNodeKind.BUILTIN
                val labelRes = when {
                    builtin -> R.string.route_chip_builtin
                    mode == TelegramRouteMode.DIRECT_ONLY -> R.string.route_chip_direct
                    mode == TelegramRouteMode.DIRECT_FIRST -> R.string.route_chip_direct_first
                    mode == TelegramRouteMode.NODE_FIRST -> R.string.route_chip_node_first
                    else -> R.string.route_chip_node_only
                }
                activity.getString(R.string.hero_subpill_running, activity.getString(labelRes))
            }
            needsConfig -> activity.getString(R.string.hero_subpill_needs_config)
            else -> activity.getString(R.string.hero_subpill_paused)
        }
        routeSubPill.updateText(text)
    }

    private fun renderSessionTotals(value: HomeSessionCounts.Totals) {
        val total = value.photos + value.videos + recordingSentCache
        tvHeroTotal.updateText(activity.getString(R.string.hero_protected_total, numberFormat.format(total)))
        tvPhotoCount.updateText(numberFormat.format(value.photos))
        tvVideoCount.updateText(activity.getString(R.string.home_archive_sub_photos, numberFormat.format(value.videos)))
        tvAudioCount.updateText(numberFormat.format(recordingSentCache))
        val audioState = currentRecordingAccessState()
        val audioEnabled = RecordingAccess.anyEnabled(activity)
        val audioSubText = when {
            audioEnabled && audioState == RecordingAccessState.READY && RecordingRelay.backlog > 0 ->
                activity.getString(R.string.home_archive_audio_backfill, RecordingRelay.backlog)
            audioEnabled && audioState == RecordingAccessState.READY ->
                activity.getString(R.string.home_archive_audio_ok)
            else -> activity.getString(R.string.home_archive_audio_unready)
        }
        tvAudioSub.updateText(audioSubText)
        // Exact 2-arg format verified by HomeSyncCountChecks: "本次已同步 X 张照片、Y 个视频"
        sessionCounts.updateText(
            activity.getString(
                R.string.home_session_counts,
                numberFormat.format(value.photos),
                numberFormat.format(value.videos)
            )
        )
    }

    private fun refreshAlertCounts() {
        val now = SystemClock.elapsedRealtime()
        if (readingAlertSummary || now < nextAlertSummaryRead) return
        readingAlertSummary = true
        nextAlertSummaryRead = now + 3_000L
        val app = activity.applicationContext
        executor.execute {
            val result = runCatching {
                val db = SyncDbHelper.shared(app)
                val pending = db.getPendingDeliveries(LogMediaScope.REALTIME, 0, 50).size
                val failures = db.getFailureCounts(LogMediaScope.REALTIME).failed
                val latest = db.getSyncLog(LogMediaScope.REALTIME, "ok", 0, 1).firstOrNull()?.fileName
                val recSent = db.recordingSummary().sent.toLong()
                SummaryResult(pending, failures, latest, recSent)
            }.getOrNull()
            activity.runOnUiThread {
                readingAlertSummary = false
                if (!activity.isDestroyed && !activity.isFinishing && result != null) {
                    pendingCountCache = result.pending
                    failedCountCache = result.failures
                    latestFileNameCache = result.latestFileName
                    recordingSentCache = result.recordingSent
                    renderAlertSummaryLink(SyncService.snapshot)
                    renderSessionTotals(homeTotals.totals)
                    renderLatestCapsule()
                }
            }
        }
    }

    private data class SummaryResult(
        val pending: Int,
        val failures: Int,
        val latestFileName: String?,
        val recordingSent: Long
    )

    private fun renderLatestCapsule() {
        val latest = latestFileNameCache
        tvLatestFile.updateText(latest ?: activity.getString(R.string.home_latest_idle))
        tvLatestTime.updateText(activity.getString(R.string.home_latest_view))
    }

    private fun renderAlertSummaryLink(state: SyncSnapshot) {
        val pending = maxOf(pendingCountCache, state.pendingReviewTargets)
        val failed = failedCountCache
        val text = when {
            pending > 0 && failed > 0 -> activity.getString(R.string.home_hero_alerts_summary, pending, failed)
            pending > 0 -> activity.getString(R.string.home_hero_pending_only, pending)
            failed > 0 -> activity.getString(R.string.home_hero_failed_only, failed)
            else -> activity.getString(R.string.home_hero_records_link)
        }
        btnHeroAlerts.updateText(text)
    }

    fun renderWindowsSummary() {
        val token = ForwardingRoutes.botToken(activity)
        val history = runCatching { ForwardingRoutes.activeConfig(activity) }.getOrNull()
        val w1 = renderWindowRow(LiveRouteSlot.FIRST, token, history, tvWindow1Title, tvWindow1Sub, tvWindow1Badge)
        val w2 = renderWindowRow(LiveRouteSlot.SECOND, token, null, tvWindow2Title, tvWindow2Sub, tvWindow2Badge)
        val activeSummary = when {
            w1 != null && w2 != null -> activity.getString(R.string.home_active_windows_multi, w1)
            w1 != null -> w1
            w2 != null -> w2
            else -> activity.getString(R.string.home_window_not_configured)
        }
        tvActiveWindowSummary.updateText(activeSummary)
    }

    private fun renderWindowRow(
        slot: LiveRouteSlot,
        token: String,
        history: SyncConfig?,
        titleView: TextView,
        subView: TextView,
        badgeView: TextView
    ): String? {
        val route = RealtimeSyncSettings.load(activity, slot)
        val photos = LiveForwardRoutes.photoSources(activity, slot)
        val audioEnabled = RecordingAccess.enabled(activity, slot)
        val dedicated = route.dedicatedTarget(history)
        val prefixRes = if (slot == LiveRouteSlot.FIRST) R.string.home_window_1_prefix else R.string.home_window_2_prefix

        val (titleText, subText, summaryName) = when {
            route.useHistory && slot == LiveRouteSlot.FIRST -> {
                val targetName = activity.getString(R.string.home_window_uses_history)
                val sub = if (route.allowsHistory(token, restoring = false)) {
                    history?.channels?.values?.firstOrNull()?.let { activity.forwardingTargetLabel(null, it, null) }
                        ?: targetName
                } else {
                    activity.getString(R.string.home_window_needs_reverify)
                }
                Triple(activity.getString(prefixRes, targetName), sub, sub)
            }
            dedicated != null -> {
                val friendly = activity.forwardingTargetLabel(route.displayAddress, dedicated, route.targetTitle)
                val sub = when {
                    route.needsVerification(token) -> activity.getString(R.string.home_window_needs_reverify)
                    !route.displayAddress.isNullOrBlank() && route.displayAddress != friendly -> route.displayAddress
                    else -> friendly
                }
                Triple(activity.getString(prefixRes, friendly), sub, route.displayAddress ?: friendly)
            }
            else -> {
                val emptyTitle = activity.getString(prefixRes, activity.getString(R.string.home_window_not_configured))
                val emptySub = activity.getString(
                    if (slot == LiveRouteSlot.FIRST) R.string.home_window_empty_hint
                    else R.string.home_window_optional_hint
                )
                Triple(emptyTitle, emptySub, null)
            }
        }

        val badgeRes = when {
            photos.isNotEmpty() && audioEnabled -> R.string.home_window_badge_photo_audio
            photos.isNotEmpty() -> R.string.home_window_badge_photo
            audioEnabled -> R.string.home_window_badge_audio
            else -> R.string.home_window_badge_idle
        }
        titleView.updateText(titleText)
        subView.updateText(subText)
        badgeView.updateText(activity.getString(badgeRes))
        return summaryName
    }

    private fun renderEnabledSourceCount() {
        val photoCount = LiveForwardRoutes.photoSources(activity, LiveRouteSlot.FIRST).size
        val recEnabled = RecordingAccess.enabled(activity, LiveRouteSlot.FIRST)
        val recReady = currentRecordingAccessState() == RecordingAccessState.READY
        tvPhotoSourcesRatio.updateText(activity.getString(R.string.home_sources_count_ratio, photoCount, 4))
        tvAudioSourcesRatio.updateText(
            activity.getString(
                if (recReady) R.string.home_sources_audio_state_ready else R.string.home_sources_audio_state_needed
            )
        )
        tvEnabledSourcesCount.updateText(
            activity.getString(R.string.home_sources_enabled_count, photoCount + if (recEnabled) 1 else 0)
        )
    }

    fun refreshBackgroundAccess(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now < nextBackgroundCheckAt) return
        nextBackgroundCheckAt = now + BACKGROUND_STATUS_INTERVAL_MS
        val access = BackgroundAccessState.read(activity)
        BackgroundAccessReminder.check(activity, access)
        val previous = backgroundAccess
        val reasons = backgroundWarningReasons(access)
        val previousReasons = shownWarningReasons
        if (access == previous && reasons == previousReasons) return
        shownWarningReasons = reasons
        backgroundAccess = access
        val warning = reasons.isNotEmpty()
        warningRoot.isVisible = warning
        if (warning) {
            backgroundAccessCard.isVisible = false
            val limited = access.backgroundRestricted == true || R.string.home_warning_media in reasons
            val heading = if (limited) R.string.home_warning_title else R.string.home_warning_notifications_title
            warningTitle.updateText(activity.getString(heading))
            warningExpandButton.updateText(activity.getString(heading))
            val visibleReasons = if (access.manufacturerAutostartNeedsCheck) reasons + R.string.home_warning_oem else reasons
            warningReasons.updateText(visibleReasons.joinToString("\n") { "• ${activity.getString(it)}" })
            return
        }
        val title = when {
            access.backgroundRestricted == null || access.batteryExempt == null -> R.string.overview_background_unknown
            access.batteryExempt == false || access.powerSaving == true -> R.string.overview_background_advice
            else -> R.string.overview_background_ready
        }
        val details = buildList {
            if (access.batteryExempt == false) add(R.string.overview_background_battery)
            if (access.powerSaving == true) add(R.string.overview_background_power_saving)
            if (!access.resumeEnabled) add(R.string.overview_background_boot)
            if (access.manufacturerAutostartNeedsCheck) add(R.string.overview_background_oem)
        }
        backgroundAccessCard.isVisible = details.isNotEmpty()
        overviewBackgroundStatus.updateText(activity.getString(title))
        overviewBackgroundDetails.isVisible = details.isNotEmpty()
        overviewBackgroundDetails.updateText(details.joinToString(" · ") { activity.getString(it) })
    }

    private fun backgroundWarningReasons(access: BackgroundAccessState): List<Int> = buildList {
        if (access.backgroundRestricted == true) add(R.string.home_warning_restricted)
        if (!access.fullMedia && hasSelectedPhotos()) add(R.string.home_warning_media)
        if (access.notificationStatus != SyncContinuity.NotificationStatus.READY)
            add(R.string.home_warning_notifications)
        if (access.reminderChannelDisabled) add(R.string.home_warning_reminders)
    }

    fun hasSelectedPhotos(): Boolean = LiveRouteSlot.entries.any {
        LiveForwardRoutes.photoSources(activity, it).isNotEmpty()
    }

    private fun bindHomeWarningActions() {
        val header = activity.findViewById<View>(R.id.homeWarningHeader)
        header.setOnClickListener {
            GlassWindowHelper.tapFeedback(it)
            applyWarningCollapsedState(collapsed = true, animate = true)
        }
        warningExpandButton.setOnClickListener {
            GlassWindowHelper.tapFeedback(it)
            applyWarningCollapsedState(collapsed = false, animate = true)
        }

        val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
        var startX = 0f
        var startY = 0f
        header.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    view.isPressed = true
                    view.parent.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(event.rawX - startX) > touchSlop || abs(event.rawY - startY) > touchSlop) {
                        view.isPressed = false
                    }
                }
                MotionEvent.ACTION_UP -> {
                    view.isPressed = false
                    view.parent.requestDisallowInterceptTouchEvent(false)
                    val horizontal = abs(event.rawX - startX)
                    val upward = startY - event.rawY
                    val tap = horizontal <= touchSlop && abs(upward) <= touchSlop
                    val swipeUp = upward > touchSlop * 3 && upward > horizontal
                    if (tap || swipeUp) view.performClick()
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    view.parent.requestDisallowInterceptTouchEvent(false)
                }
            }
            true
        }
    }

    private fun applyWarningCollapsedState(collapsed: Boolean, animate: Boolean) {
        if (animate && warningRoot.isShown) {
            TransitionManager.beginDelayedTransition(warningRoot.parent as ViewGroup, AutoTransition().setDuration(110L))
        }
        homeWarningCollapsed = collapsed
        warningExpanded.isVisible = !collapsed
        warningExpandButton.isVisible = collapsed
    }

    private fun resolveThemeColor(context: Context, @AttrRes attr: Int, fallbackRes: Int): Int {
        val out = TypedValue()
        return if (context.theme.resolveAttribute(attr, out, true)) {
            if (out.resourceId != 0) ContextCompat.getColor(context, out.resourceId) else out.data
        } else {
            ContextCompat.getColor(context, fallbackRes)
        }
    }

    private fun TextView.updateText(value: String) {
        if (text.toString() != value) text = value
    }

    private fun currentRecordingAccessState(force: Boolean = false): RecordingAccessState {
        val now = SystemClock.elapsedRealtime()
        val cached = recordingAccessStateCache
        if (!force && cached != null && now < nextRecordingAccessReadAt) return cached
        val latest = RecordingAccess.state(activity)
        recordingAccessStateCache = latest
        nextRecordingAccessReadAt = now + RECORDING_STATE_INTERVAL_MS
        return latest
    }

    private companion object {
        const val BACKGROUND_STATUS_INTERVAL_MS = 5_000L
        const val RECORDING_STATE_INTERVAL_MS = 5_000L
    }
}
