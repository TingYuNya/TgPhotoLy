package com.local.tgphotosync

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.ViewModel
import com.local.tgphotosync.ui.AppNavigator
import com.local.tgphotosync.ui.AppPage
import com.local.tgphotosync.ui.HistoryTabController
import com.local.tgphotosync.ui.HomeTabController
import com.local.tgphotosync.ui.PageVisit
import com.local.tgphotosync.ui.SafeIntents
import com.local.tgphotosync.ui.SettingsTabController
import com.local.tgphotosync.ui.SyncStartGuard
import com.local.tgphotosync.ui.SyncStateObserver
import com.local.tgphotosync.ui.TokenSettingsController
import com.local.tgphotosync.widget.TgPhotoLyWidgetProvider
import java.util.concurrent.Executors

internal class SyncSettingsDraft : ViewModel() {
    var token: String? = null
    var historyToken: String? = null
}

/**
 * Modularized host Activity (L-3, S-1, S-8):
 * Delegates navigation, token management, Live/History/Settings tabs, and event-driven
 * SyncService snapshot observation to dedicated controllers under com.local.tgphotosync.ui.
 */
class MainActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences(SyncConfig.PREFS_NAME, MODE_PRIVATE) }
    private val diagnosticsExecutor = Executors.newSingleThreadExecutor()

    private lateinit var navigator: AppNavigator
    private lateinit var stateObserver: SyncStateObserver
    private lateinit var tokens: TokenSettingsController
    private lateinit var homeTab: HomeTabController
    private lateinit var historyTab: HistoryTabController
    private lateinit var settingsTab: SettingsTabController
    private lateinit var startGuard: SyncStartGuard
    private lateinit var recordScreen: SyncRecordsScreen
    private lateinit var homeAudio: HomeAudioActions

    private var hasConfig = false
    private var configIssue: String? = null
    private var realtimeConfigIssue: String? = null
    private var waitingForPermission = false
    private var pendingRealtimeOnly = false
    private var wasRunning = false

    private val mediaPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasFullMediaAccess(this)) {
            requestNotificationAndStart()
        } else {
            waitingForPermission = false
            pendingRealtimeOnly = false
            homeTab.refreshBackgroundAccess(force = true)
            refreshUi()
            startGuard.showMediaAccessDialog()
        }
    }

    private val mediaLocationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) toast(R.string.settings_media_location_denied)
        refreshUi()
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startSync() else showNotificationRequired()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // S-1: Prevent tokens, channel names, filenames, and logs from leaking to Recents thumbnails.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(false)
        Appearance.applyThemeOverlay(this)

        homeAudio = HomeAudioActions(
            this, savedInstanceState, ::homePhotosRunning, ::startHomeSelection,
            { openRealtimeTargetSettings(LiveRouteSlot.FIRST) }
        ) {
            homeTab.reloadSources()
            stateObserver.notifyLocalChange()
        }

        setContentView(R.layout.activity_main)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            findViewById<View>(android.R.id.content).importantForContentCapture =
                View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        GlassWindowHelper.enableEdgeToEdge(this)
        GlassWindowHelper.applyMainInsets(
            findViewById(R.id.mainContentRoot),
            findViewById(R.id.mainHeaderContainer),
            findViewById(R.id.mainPageContainer),
            findViewById(R.id.bottomNavBar)
        )

        refreshConfig()
        initControllers(savedInstanceState)

        SyncContinuity.ensureSyncNotificationChannel(this)
        waitingForPermission = savedInstanceState?.getBoolean("permissionPending") ?: false
        pendingRealtimeOnly = savedInstanceState?.getBoolean("pendingRealtimeOnly") ?: false
        homeTab.restoreState(savedInstanceState)
        navigator.restore(savedInstanceState)
        handleNavigationIntent(intent)
    }

    private fun initControllers(savedInstanceState: Bundle?) {
        tokens = TokenSettingsController(
            activity = this,
            isWaitingForPermission = { waitingForPermission },
            onDraftChanged = { realtimeOnly ->
                if (!realtimeOnly) historyTab.refreshForwarding()
                refreshUi()
            },
            onTokenSaved = {
                refreshConfig()
                settingsTab.reloadTargets()
                historyTab.refreshForwarding()
                homeTab.renderWindowsSummary()
                refreshUi()
            },
            onOpenTokenGuide = { origin -> openTokenGuide(origin) }
        )

        homeTab = HomeTabController(
            activity = this,
            executor = diagnosticsExecutor,
            onRealtimeButtonClick = ::onRealtimeCtaClick,
            onOpenWindowSettings = { slot ->
                if (slot != null) openRealtimeTargetSettings(slot) else navigator.showPage(AppPage.SETTINGS)
            },
            onOpenRecords = { failures, pending ->
                navigator.showPage(AppPage.RECORDS, failures = failures, pending = pending, logScope = LogMediaScope.REALTIME)
            },
            onOpenTransferLog = ::openTransferLog,
            onSourcesChanged = {
                homeTab.renderWindowsSummary()
                refreshUi()
            },
            isWaitingForPermission = { waitingForPermission },
            isAudioAwaitingPermission = { homeAudio.awaitingPermission() },
            realtimeConfigIssue = { realtimeConfigIssue }
        )

        historyTab = HistoryTabController(
            activity = this,
            historyNeedsSave = { tokens.historyNeedsSave },
            hasConfig = { hasConfig },
            configIssue = { configIssue },
            isWaitingForPermission = { waitingForPermission },
            onStartHistory = { validateAndRequestPermissions(realtimeOnly = false) },
            onOpenHistoryRecords = { failures -> openHistoryRecords(failures = failures) },
            onForwardingSaved = {
                refreshConfig()
                settingsTab.reloadTargets()
                homeTab.renderWindowsSummary()
            },
            onStateChanged = ::refreshUi
        )

        settingsTab = SettingsTabController(
            activity = this,
            hasUnsavedTokenDraft = ::hasUnsavedTokenDraft,
            isWaitingForPermission = { waitingForPermission },
            hasAnyConfig = { running ->
                running || (hasConfig && !tokens.historyNeedsSave) || (realtimeConfigIssue == null && !tokens.needsSave)
            },
            backgroundAccess = { homeTab.backgroundAccess },
            onRoutesSaved = {
                refreshConfig()
                homeTab.renderWindowsSummary()
                refreshUi()
            },
            onManageMediaLocation = ::manageMediaLocationPermission,
            onBootSwitchChanged = {
                homeTab.refreshBackgroundAccess(force = true)
                settingsTab.updateBackgroundStatus(SyncService.snapshot.running)
            },
            onNavigate = { page -> navigator.showPage(page) },
            onOpenTokenGuide = { openTokenGuide() },
            onReturnToTokenField = ::returnToTokenField,
            onAdvancedLocked = {
                navigator.removeAdvancedFromStack()
                navigator.navigateUp()
            },
            onHideKeyboardAndTokens = {
                hideKeyboard()
                tokens.showToken(false)
            }
        )
        settingsTab.bindContacts(savedInstanceState?.getBoolean("contactsExpanded") == true)

        startGuard = SyncStartGuard(
            activity = this,
            workerExecutor = diagnosticsExecutor,
            tokens = tokens,
            homeTargets = { settingsTab.homeTargets },
            hasUnsavedHistoryRoutes = { historyTab.forwardingForm.hasUnsavedHistoryRoutes() },
            configIssues = { configIssue to realtimeConfigIssue },
            refreshConfig = ::refreshConfig,
            openPage = { page -> navigator.showPage(page, scanOverview = false) },
            openSettingsForToken = ::openSettingsForToken,
            openForwardingSettings = ::openForwardingSettings,
            openRealtimeTargetSettings = ::openRealtimeTargetSettings,
            onStateChanged = ::refreshUi
        )

        recordScreen = SyncRecordsScreen(
            activity = this,
            root = findViewById(R.id.recordsScreen),
            onPendingReviewChanged = { homeTab.transferAlerts.refresh() },
            onScopeChanged = ::updateLiveRecordingLogButtons
        )
        val recordsRoot = findViewById<View>(R.id.recordsScreen)
        recordsRoot.findViewById<View>(R.id.btnReviewLiveRecordingReceipt)
            .setOnClickListener { homeAudio.reviewPending() }
        recordsRoot.findViewById<View>(R.id.btnLiveRecordingFailureLog)
            .setOnClickListener { showRecordingFailureLog(this, diagnosticsExecutor, live = true) }

        navigator = AppNavigator(
            activity = this,
            canLeaveCurrentPage = { !historyTab.forwardingForm.isSaving },
            onPageRendered = ::onPageRendered
        )

        stateObserver = SyncStateObserver(this) { state ->
            homeTab.refreshBackgroundAccess()
            refreshUi(state)
        }
    }

    private fun onPageRendered(visit: PageVisit, @Suppress("UNUSED_PARAMETER") previousPage: AppPage?, scanOverview: Boolean) {
        val page = visit.page
        if (page == AppPage.HELP) {
            findViewById<Button>(R.id.btnGuideReturnToToken).setText(
                when (navigator.tokenGuideOrigin) {
                    AppPage.OVERVIEW -> R.string.token_guide_return_history
                    AppPage.BOT_TOKEN -> R.string.token_guide_return_realtime
                    else -> R.string.token_guide_go_to_field
                }
            )
        }
        if (page != AppPage.SETTINGS) settingsTab.cancelTargets()
        if (page != AppPage.BOT_TOKEN) {
            tokens.showToken(false)
            hideKeyboard()
        }
        if (page != AppPage.OVERVIEW) tokens.showHistoryToken(false)
        if (page == AppPage.BOT_TOKEN) tokens.renderTokenFeedback(realtimeOnly = true)
        if (page == AppPage.OVERVIEW) tokens.renderTokenFeedback(realtimeOnly = false)
        if (page == AppPage.HOME) homeTab.reloadSources()
        if (page == AppPage.HOME || page == AppPage.SETTINGS) {
            refreshConfig()
            settingsTab.reloadTargets()
            homeTab.renderWindowsSummary()
        }
        if (page == AppPage.RECORDS) {
            updateLiveRecordingLogButtons(visit.logScope)
            recordScreen.show(failures = visit.failures, pending = visit.pending, scope = visit.logScope)
        }
        if (page == AppPage.OVERVIEW && scanOverview && !SyncService.snapshot.running) {
            historyTab.scanMediaCounts()
        }
        refreshUi()
    }

    private fun updateLiveRecordingLogButtons(scope: LogMediaScope) {
        val show = scope == LogMediaScope.REALTIME
        val recordsRoot = findViewById<View>(R.id.recordsScreen)
        recordsRoot.findViewById<View>(R.id.liveRecordingLogActions).isVisible = show
        recordsRoot.findViewById<View>(R.id.btnReviewLiveRecordingReceipt).isVisible = show
        recordsRoot.findViewById<View>(R.id.btnLiveRecordingFailureLog).isVisible = show
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        GlassWindowHelper.dismissKeyboardOnOutsideTap(this, ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        homeAudio.saveState(outState)
        navigator.saveState(outState)
        homeTab.saveState(outState)
        settingsTab.saveState(outState)
        outState.putBoolean("permissionPending", waitingForPermission)
        outState.putBoolean("pendingRealtimeOnly", pendingRealtimeOnly)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNavigationIntent(intent)
    }

    private fun handleNavigationIntent(intent: Intent?) {
        val rawWidgetToggle = intent?.getBooleanExtra(EXTRA_WIDGET_TOGGLE_REALTIME, false) == true
        val widgetNonce = intent?.getStringExtra(EXTRA_WIDGET_NONCE)
        intent?.removeExtra(EXTRA_WIDGET_TOGGLE_REALTIME)
        intent?.removeExtra(EXTRA_WIDGET_NONCE)
        val widgetToggle = rawWidgetToggle && TgPhotoLyWidgetProvider.consumeToggleNonce(this, widgetNonce)
        when {
            intent?.getBooleanExtra(EXTRA_OPEN_HOME, false) == true -> {
                intent.removeExtra(EXTRA_OPEN_HOME)
                navigator.goHome()
                if (widgetToggle && !homePhotosRunning() && !HomeRecordingSync.isActive(this)) {
                    onRealtimeCtaClick()
                    TgPhotoLyWidgetProvider.requestUpdate(this)
                }
            }
            intent?.getBooleanExtra(SyncService.EXTRA_REJECTED_TARGET, false) == true -> {
                val realtime = intent.getStringExtra(SyncService.EXTRA_LOG_SCOPE) == LogMediaScope.REALTIME.name
                intent.removeExtra(SyncService.EXTRA_REJECTED_TARGET)
                intent.removeExtra(SyncService.EXTRA_SHOW_LOG)
                intent.removeExtra(SyncService.EXTRA_LOG_SCOPE)
                if (realtime && !RealtimeSyncSettings.load(this).useHistory) openRealtimeTargetSettings(LiveRouteSlot.FIRST)
                else openForwardingSettings()
            }
            intent?.getBooleanExtra(SyncService.EXTRA_REJECTED_TOKEN, false) == true -> {
                val realtime = intent.getStringExtra(SyncService.EXTRA_LOG_SCOPE) != LogMediaScope.HISTORY.name
                intent.removeExtra(SyncService.EXTRA_REJECTED_TOKEN)
                intent.removeExtra(SyncService.EXTRA_LOG_SCOPE)
                intent.removeExtra(SyncService.EXTRA_SHOW_LOG)
                val token = if (realtime) tokens.savedToken else tokens.savedHistoryToken
                val reason = ForwardingRoutes.credentialRejection(this, token)
                if (reason != null) openSettingsForToken(realtime, reason, error = true)
                else navigator.showPage(if (realtime) AppPage.BOT_TOKEN else AppPage.OVERVIEW, scanOverview = false)
            }
            intent?.getBooleanExtra(SyncService.EXTRA_SHOW_LOG, false) == true -> {
                intent.removeExtra(SyncService.EXTRA_SHOW_LOG)
                val scope = LogMediaScope.entries.firstOrNull { it.name == intent.getStringExtra(SyncService.EXTRA_LOG_SCOPE) }
                    ?: LogMediaScope.REALTIME
                val pending = intent.getBooleanExtra(SyncService.EXTRA_LOG_PENDING, false)
                intent.removeExtra(SyncService.EXTRA_LOG_SCOPE)
                intent.removeExtra(SyncService.EXTRA_LOG_PENDING)
                navigator.showPage(AppPage.RECORDS, failures = !pending, pending = pending, logScope = scope)
            }
        }
    }

    private fun openForwardingSettings() {
        navigator.showPage(AppPage.OVERVIEW, scanOverview = false)
        hideKeyboard()
        tokens.showToken(false)
        historyTab.openForwardingDrawer()
    }

    private fun openHistoryRecords(failures: Boolean = false, pending: Boolean = false) {
        navigator.showPage(AppPage.RECORDS, failures = failures, pending = pending, logScope = LogMediaScope.HISTORY)
    }

    private fun openRealtimeTargetSettings(slot: LiveRouteSlot) {
        navigator.showPage(AppPage.SETTINGS)
        settingsTab.focusTarget(slot)
    }

    private fun openTransferLog(alert: TransferAlert) {
        val pending = alert.status == "pending"
        when (val scope = alert.source.galleryScope) {
            LogMediaScope.HISTORY, LogMediaScope.REALTIME, LogMediaScope.LEGACY -> {
                navigator.showPage(AppPage.RECORDS, pending = pending, logScope = scope)
                if (!pending) recordScreen.showTransferResult(alert.status, scope)
            }
            null -> {
                val live = alert.source == TransferAlertSource.LIVE_AUDIO
                val recording = alert.recording
                when {
                    recording == null -> showRecordingFailureLog(this, diagnosticsExecutor, live)
                    live -> homeAudio.reviewPending(recording)
                    else -> startActivity(RecordingActivity.pendingIntent(this, recording))
                }
            }
        }
    }

    private fun openTokenGuide(source: AppPage? = null) {
        navigator.showPage(AppPage.HELP, guideOrigin = source)
        settingsTab.scrollHelpToTop()
    }

    private fun returnToTokenField() {
        val page = navigator.tokenGuideOrigin ?: AppPage.OVERVIEW
        if (navigator.tokenGuideOrigin != null) navigator.navigateUp()
        else navigator.showPage(page, scanOverview = false)
        tokens.focusField(realtimeOnly = page != AppPage.OVERVIEW) {
            historyTab.openTokenDrawer()
        }
    }

    private fun openSettingsForToken(realtimeOnly: Boolean, message: String, error: Boolean = false) {
        navigator.showPage(if (realtimeOnly) AppPage.BOT_TOKEN else AppPage.OVERVIEW, scanOverview = false)
        tokens.setSettingsMessage(message, error = error, realtimeOnly = realtimeOnly)
        tokens.focusField(realtimeOnly) { historyTab.openTokenDrawer() }
    }

    internal fun hasUnsavedTokenDraft(): Boolean = tokens.needsSave

    private fun refreshConfig() {
        configIssue = try {
            SyncMode.HISTORY_ONLY.startupConfig(this, restoring = false)
            null
        } catch (error: IllegalArgumentException) {
            error.message ?: getString(R.string.dashboard_need_config)
        }
        hasConfig = configIssue == null
        realtimeConfigIssue = try {
            RealtimeSyncSettings.activeConfig(this)
            null
        } catch (error: IllegalArgumentException) {
            error.message ?: getString(R.string.home_target_configure)
        }
    }

    private fun onRealtimeCtaClick() {
        when {
            HomeRecordingSync.isActive(this) -> {
                homeAudio.stop()
                if (homePhotosRunning()) toggleRealtimeSync()
                stateObserver.notifyLocalChange()
            }
            homePhotosRunning() -> toggleRealtimeSync()
            else -> requestHomeStart()
        }
    }

    private fun homePhotosRunning(): Boolean = SyncService.snapshot.let {
        it.running && it.mode != SyncMode.HISTORY_ONLY
    }

    private fun modeAlreadyRunning(realtime: Boolean): Boolean = SyncService.snapshot.let {
        it.running && if (realtime) it.mode != SyncMode.HISTORY_ONLY else it.mode != SyncMode.REALTIME_ONLY
    }

    private fun startWithPhotos(): Boolean = homeTab.hasSelectedPhotos() &&
        (LiveForwardRoutes.photoRoutes(this).hasConfiguredRoute || LiveForwardRoutes.recordingRoutes(this).isEmpty())

    private fun requestHomeStart() {
        if (!startGuard.checkRealtimeTargetDrafts()) return
        val photo = LiveForwardRoutes.photoRoutes(this)
        val audio = LiveForwardRoutes.recordingSnapshot(this)
        val missing = (photo.unverifiedSlots + audio.unverifiedSlots).sortedBy { it.ordinal }
        fun proceed() {
            if (audio.routes.isNotEmpty() || (!homeTab.hasSelectedPhotos() && HomeRecordingSync.selected(this).isNotEmpty()))
                homeAudio.prepareStart()
            else startHomeSelection()
        }
        if (missing.isNotEmpty() && (photo.hasConfiguredRoute || audio.routes.isNotEmpty())) {
            val slots = missing.joinToString("、") { (it.ordinal + 1).toString() }
            AlertDialog.Builder(this)
                .setTitle(R.string.home_partial_routes_title)
                .setMessage(getString(R.string.home_partial_routes_message, slots))
                .setNegativeButton(R.string.start_guard_go_settings) { _, _ -> openRealtimeTargetSettings(LiveRouteSlot.FIRST) }
                .setPositiveButton(R.string.home_partial_routes_start) { _, _ -> proceed() }
                .show()
        } else {
            proceed()
        }
    }

    private fun startHomeSelection() {
        if (homeTab.preparingSession || !startGuard.checkRealtimeTargetDrafts()) return
        if (!homeTab.hasSelectedPhotos() && HomeRecordingSync.selected(this).isEmpty()) {
            toast(R.string.home_no_sources)
            return
        }
        homeTab.beginSessionAndStart(
            onReady = {
                if (startGuard.checkRealtimeTargetDrafts()) {
                    if (startWithPhotos()) toggleRealtimeSync()
                    else if (HomeRecordingSync.selected(this).isNotEmpty()) homeAudio.start()
                }
            },
            onFinished = { stateObserver.notifyLocalChange() }
        )
    }

    private fun toggleRealtimeSync() {
        if (waitingForPermission) return
        val state = SyncService.snapshot
        if (!state.running || state.mode == SyncMode.HISTORY_ONLY) {
            validateAndRequestPermissions(realtimeOnly = true)
            return
        }
        if (!RealtimeSyncSettings.setEnabled(this, false)) {
            toast(R.string.realtime_switch_save_failed)
            return
        }
        SyncService.pauseRealtime(this)
        stateObserver.notifyLocalChange()
    }

    private fun validateAndRequestPermissions(realtimeOnly: Boolean = false) {
        if (waitingForPermission || modeAlreadyRunning(realtimeOnly)) return
        if (!startGuard.checkStartGuard(realtimeOnly)) return
        if (hasPartialMediaAccess(this)) {
            homeTab.refreshBackgroundAccess(force = true)
            refreshUi()
            startGuard.showMediaAccessDialog()
            return
        }
        pendingRealtimeOnly = realtimeOnly
        waitingForPermission = true
        refreshUi()
        if (hasFullMediaAccess(this)) {
            requestNotificationAndStart()
        } else {
            mediaPermissions.launch(
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
                        Manifest.permission.READ_MEDIA_IMAGES,
                        Manifest.permission.READ_MEDIA_VIDEO,
                        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                    )
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                        Manifest.permission.READ_MEDIA_IMAGES,
                        Manifest.permission.READ_MEDIA_VIDEO
                    )
                    else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
                }
            )
        }
    }

    private fun manageMediaLocationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || waitingForPermission) return
        if (!hasFullMediaAccess(this)) {
            toast(R.string.settings_media_location_photos_first)
            SafeIntents.openAppDetails(this)
        } else if (hasPhotoLocationAccess(this) ||
            (prefs.getBoolean(PREF_MEDIA_LOCATION_REQUESTED, false) &&
                !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_MEDIA_LOCATION))
        ) {
            SafeIntents.openAppDetails(this)
        } else {
            prefs.edit().putBoolean(PREF_MEDIA_LOCATION_REQUESTED, true).apply()
            mediaLocationPermission.launch(Manifest.permission.ACCESS_MEDIA_LOCATION)
        }
    }

    private fun requestNotificationAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean("notification_permission_requested", false)
        ) {
            prefs.edit().putBoolean("notification_permission_requested", true).apply()
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startSync()
        }
    }

    private fun startSync() {
        waitingForPermission = false
        val realtimeOnly = pendingRealtimeOnly
        pendingRealtimeOnly = false
        if (!SyncContinuity.canShowSyncNotification(this)) {
            showNotificationRequired()
            return
        }
        if (!hasFullMediaAccess(this)) {
            homeTab.refreshBackgroundAccess(force = true)
            refreshUi()
            startGuard.showMediaAccessDialog()
            return
        }
        if (!startGuard.checkStartGuard(realtimeOnly)) {
            refreshUi()
            return
        }
        if (!modeAlreadyRunning(realtimeOnly)) {
            if (realtimeOnly && !RealtimeSyncSettings.setEnabled(this, true)) {
                toast(R.string.realtime_switch_save_failed)
                homeTab.refreshBackgroundAccess(force = true)
                refreshUi()
                return
            }
            try {
                val service = Intent(this, SyncService::class.java)
                if (realtimeOnly) service.action = SyncService.ACTION_START_REALTIME
                ContextCompat.startForegroundService(this, service)
                if (realtimeOnly && LiveForwardRoutes.recordingRoutes(this).isNotEmpty() && !HomeRecordingSync.isActive(this))
                    homeAudio.start()
            } catch (_: IllegalStateException) {
                toast(R.string.sync_start_unavailable)
            }
        }
        homeTab.refreshBackgroundAccess(force = true)
        stateObserver.notifyLocalChange()
    }

    private fun showNotificationRequired() {
        waitingForPermission = false
        pendingRealtimeOnly = false
        homeTab.refreshBackgroundAccess(force = true)
        refreshUi()
        startGuard.showNotificationRequired()
    }

    private fun refreshUi(state: SyncSnapshot = SyncService.snapshot) {
        val editable = !state.running && !waitingForPermission
        tokens.updateEditable(editable)
        if (state.running != wasRunning) {
            wasRunning = state.running
            tokens.onSyncRunningChanged(state.running)
            TgPhotoLyWidgetProvider.requestUpdate(this)
            if (!state.running && navigator.currentPage == AppPage.OVERVIEW) {
                historyTab.scanMediaCounts()
            }
        }
        homeTab.render(state, isHomeVisible = navigator.currentPage == AppPage.HOME)
        historyTab.render(state, isOverviewVisible = navigator.currentPage == AppPage.OVERVIEW)
        settingsTab.render(state.running, permissionsVisible = navigator.currentPage == AppPage.PERMISSIONS)
    }

    private fun hideKeyboard() {
        val focused = currentFocus ?: return
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(focused.windowToken, 0)
        focused.clearFocus()
    }

    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    override fun onResume() {
        super.onResume()
        BackupResumeReminder.dismiss(this)
        HomeRecordingSync.ensureResumed(this)
        SyncContinuity.retryDeferredBootFromForeground(this)
        settingsTab.syncBootSwitch()
        refreshConfig()
        settingsTab.reloadTargets()
        homeTab.onResume()
        startGuard.dismissIfMediaGranted()
        stateObserver.start()
        if (navigator.currentPage == AppPage.OVERVIEW && !SyncService.snapshot.running) {
            historyTab.scanMediaCounts()
        }
    }

    override fun onPause() {
        homeTab.onPause()
        stateObserver.stop()
        settingsTab.cancelTargets()
        tokens.hideAllTokens()
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !SyncService.snapshot.running && !HomeRecordingSync.isActive(this)) {
            ForwardingRoutes.clearDecryptedCache()
        }
    }

    override fun onDestroy() {
        startGuard.dismiss()
        stateObserver.stop()
        homeAudio.close()
        diagnosticsExecutor.shutdownNow()
        historyTab.close()
        settingsTab.close()
        recordScreen.close()
        super.onDestroy()
    }

    companion object {
        internal const val EXTRA_OPEN_HOME = "com.local.tgphotosync.OPEN_HOME"
        internal const val EXTRA_WIDGET_TOGGLE_REALTIME = "com.local.tgphotosync.WIDGET_TOGGLE_REALTIME"
        internal const val EXTRA_WIDGET_NONCE = "com.local.tgphotosync.WIDGET_NONCE"
        private const val PREF_MEDIA_LOCATION_REQUESTED = "media_location_permission_requested"

        fun hasPhotoLocationAccess(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_MEDIA_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

        fun hasPartialMediaAccess(context: Context): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                !hasFullMediaAccess(context) &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) ==
                PackageManager.PERMISSION_GRANTED

        fun hasFullMediaAccess(context: Context): Boolean {
            fun granted(permission: String) =
                ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                granted(Manifest.permission.READ_MEDIA_IMAGES) && granted(Manifest.permission.READ_MEDIA_VIDEO)
            } else {
                granted(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
    }
}
