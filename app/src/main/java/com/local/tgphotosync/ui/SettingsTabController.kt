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

import android.animation.ValueAnimator
import android.content.Intent
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import com.local.tgphotosync.AdvancedToolsGate
import com.local.tgphotosync.Appearance
import com.local.tgphotosync.BackgroundAccessState
import com.local.tgphotosync.BackgroundHealthActivity
import com.local.tgphotosync.CustomizeActivity
import com.local.tgphotosync.ForwardingRoutes
import com.local.tgphotosync.GalleryAttachmentAccess
import com.local.tgphotosync.GlassWindowHelper
import com.local.tgphotosync.HomeRealtimeTargetControl
import com.local.tgphotosync.LargeFileActivity
import com.local.tgphotosync.LauncherIconStyle
import com.local.tgphotosync.LiveRouteSlot
import com.local.tgphotosync.MainActivity
import com.local.tgphotosync.MotionPhotoDelivery
import com.local.tgphotosync.R
import com.local.tgphotosync.SyncContinuity
import com.local.tgphotosync.SyncService
import com.local.tgphotosync.TelegramNetworkActivity
import com.local.tgphotosync.bindLiveRouteSettings
import java.util.concurrent.ExecutorService

internal class SettingsTabController(
    private val activity: AppCompatActivity,
    private val workerExecutor: ExecutorService,
    private val hasUnsavedTokenDraft: () -> Boolean,
    private val isWaitingForPermission: () -> Boolean,
    private val hasAnyConfig: (syncRunning: Boolean) -> Boolean,
    private val backgroundAccess: () -> BackgroundAccessState?,
    private val onRoutesSaved: () -> Unit,
    private val onManageMediaLocation: () -> Unit,
    private val onBootSwitchChanged: () -> Unit,
    private val onNavigate: (AppPage) -> Unit,
    private val onOpenTokenGuide: () -> Unit,
    private val onReturnToTokenField: () -> Unit,
    private val onAdvancedLocked: () -> Unit,
    private val onHideKeyboardAndTokens: () -> Unit
) : AutoCloseable {

    lateinit var homeTargets: Map<LiveRouteSlot, HomeRealtimeTargetControl>
        private set
    val firstTarget: HomeRealtimeTargetControl get() = homeTargets.getValue(LiveRouteSlot.FIRST)

    private val tokenStatusPill: TextView = activity.findViewById(R.id.settingsBotTokenStatus)
    private var btnMediaLocation: Button? = null
    private var resumeAfterBoot: SwitchCompat? = null
    private var backgroundStatus: TextView? = null
    private var updatingBootSwitch = false

    private val appVersion: String = runCatching {
        activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()
    }.getOrDefault("")

    init {
        homeTargets = bindLiveRouteSettings(
            activity,
            activity.findViewById(R.id.realtimeRouteCards),
            hasUnsavedTokenDraft,
            workerExecutor
        ) {
            homeTargets.values.forEach { it.reload() }
            onRoutesSaved()
        }

        activity.findViewById<SwitchCompat>(R.id.swNativeMotionPhotos).apply {
            isChecked = MotionPhotoDelivery.nativeEnabled(activity)
            setOnCheckedChangeListener { _, enabled -> MotionPhotoDelivery.setNative(activity, enabled) }
        }
        activity.findViewById<SwitchCompat>(R.id.swOriginalAttachment).apply {
            isVisible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            isChecked = GalleryAttachmentAccess.current(activity).original
            setOnCheckedChangeListener { _, enabled ->
                GalleryAttachmentAccess.select(activity, enabled)
                if (enabled && !MainActivity.hasPhotoLocationAccess(activity)) onManageMediaLocation()
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            activity.findViewById<TextView>(R.id.attachmentPrivacyHelp).setText(R.string.attachment_privacy_legacy)
        }

        bindAppearanceControls()
        bindSettingsEntries()
        renderTokenStatus()
    }

    private fun bindAppearanceControls() {
        val current = Appearance.current(activity)
        // Theme selection lives exclusively inside the Settings tab (no top-right pill anywhere).
        val themeButtons = mapOf(
            Appearance.FLAG to activity.findViewById<Button>(R.id.btnSettingsThemeFlag),
            Appearance.LIGHT to activity.findViewById<Button>(R.id.btnSettingsThemeLight),
            Appearance.DARK to activity.findViewById<Button>(R.id.btnSettingsThemeDark)
        )
        themeButtons.forEach { (appearance, button) ->
            button.isSelected = appearance == current
            button.setOnClickListener {
                if (appearance != current) {
                    button.isEnabled = false
                    appearance.select(activity)
                }
            }
        }
    }

    private fun bindSettingsEntries() {
        activity.findViewById<View>(R.id.btnSettingsBotToken).setOnClickListener { onNavigate(AppPage.BOT_TOKEN) }
        activity.findViewById<View>(R.id.btnRealtimeSettings).setOnClickListener {
            onHideKeyboardAndTokens()
            onNavigate(AppPage.SETTINGS)
        }
        activity.findViewById<View>(R.id.btnSettingsAppIcon).setOnClickListener { chooseAppIcon() }
        activity.findViewById<View>(R.id.btnSettingsCustomize).setOnClickListener {
            activity.startActivity(Intent(activity, CustomizeActivity::class.java))
        }
        activity.findViewById<View>(R.id.btnSettingsBackgroundHealth).setOnClickListener {
            onHideKeyboardAndTokens()
            activity.startActivity(
                Intent(activity, BackgroundHealthActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }
        activity.findViewById<View>(R.id.btnSettingsGuides).setOnClickListener { onNavigate(AppPage.GUIDES) }
        activity.findViewById<View>(R.id.btnSettingsAbout).setOnClickListener { onNavigate(AppPage.ABOUT) }
        activity.findViewById<View>(R.id.btnSettingsDisclaimer).setOnClickListener { onNavigate(AppPage.DISCLAIMER) }
        activity.findViewById<View>(R.id.btnSettingsAdvanced).setOnClickListener {
            AdvancedToolsGate.open(activity) { onNavigate(AppPage.ADVANCED) }
        }
        activity.findViewById<TextView>(R.id.drawerVersion).text = activity.getString(R.string.drawer_version, appVersion)
    }

    /** Called lazily by AppNavigator the first time a secondary ViewStub subpage is inflated. */
    fun onSubpageInflated(page: AppPage, root: View) {
        when (page) {
            AppPage.ADVANCED -> bindAdvancedPage(root)
            AppPage.PERMISSIONS -> bindPermissionsPage(root)
            AppPage.GUIDES -> bindGuidesLandingPage(root)
            AppPage.HELP -> bindHelpPage(root)
            AppPage.ABOUT -> bindAboutPage(root)
            else -> Unit
        }
    }

    private fun bindAdvancedPage(root: View) {
        root.findViewById<View>(R.id.btnAdvancedTelegramNetwork).setOnClickListener {
            activity.startActivity(Intent(activity, TelegramNetworkActivity::class.java))
        }
        root.findViewById<View>(R.id.btnAdvancedPermissions).setOnClickListener { onNavigate(AppPage.PERMISSIONS) }
        root.findViewById<View>(R.id.btnAdvancedLargeFile).setOnClickListener {
            AdvancedToolsGate.open(activity) { activity.startActivity(LargeFileActivity.intent(activity)) }
        }
        root.findViewById<View>(R.id.btnLockAdvanced).setOnClickListener {
            AdvancedToolsGate.lock()
            onAdvancedLocked()
        }
    }

    private fun bindPermissionsPage(root: View) {
        val mediaLocBtn = root.findViewById<Button>(R.id.btnMediaLocation)
        val bootSwitch = root.findViewById<SwitchCompat>(R.id.swResumeAfterBoot)
        val bgStatus = root.findViewById<TextView>(R.id.tvBackgroundStatus)
        btnMediaLocation = mediaLocBtn
        resumeAfterBoot = bootSwitch
        backgroundStatus = bgStatus

        root.findViewById<View>(R.id.mediaLocationSettings).isVisible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        mediaLocBtn.setOnClickListener { onManageMediaLocation() }
        syncBootSwitch()
        bootSwitch.setOnCheckedChangeListener { _, enabled ->
            if (updatingBootSwitch) return@setOnCheckedChangeListener
            if (!SyncContinuity.setEnabled(activity, enabled)) {
                Toast.makeText(activity, R.string.background_optout_write_failed, Toast.LENGTH_LONG).show()
                syncBootSwitch()
            }
            onBootSwitchChanged()
        }
        root.findViewById<View>(R.id.btnBackgroundBatterySettings).setOnClickListener {
            SafeIntents.openBatteryOptimization(activity)
        }
        root.findViewById<View>(R.id.btnBackgroundHealth).setOnClickListener {
            onHideKeyboardAndTokens()
            activity.startActivity(
                Intent(activity, BackgroundHealthActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }
        root.findViewById<View>(R.id.btnMediaPermissions).setOnClickListener {
            SafeIntents.openAppDetails(activity)
        }
        root.findViewById<View>(R.id.btnNotificationSettings).setOnClickListener {
            SafeIntents.openAppNotifications(activity)
        }
        root.findViewById<View>(R.id.btnSyncNoticeSettings).setOnClickListener {
            SyncContinuity.ensureSyncNotificationChannel(activity)
            SafeIntents.openChannelNotifications(activity, SyncService.CHANNEL)
        }
        root.findViewById<View>(R.id.tvRedmiBackgroundHelp).isVisible =
            Build.MANUFACTURER.equals("xiaomi", ignoreCase = true) ||
                Build.BRAND.equals("redmi", ignoreCase = true) ||
                Build.BRAND.equals("poco", ignoreCase = true)
    }

    private fun bindGuidesLandingPage(root: View) {
        root.findViewById<View>(R.id.btnUserGuide).setOnClickListener { onOpenTokenGuide() }
        root.findViewById<View>(R.id.btnDeveloperGuide).setOnClickListener { onNavigate(AppPage.DEV_GUIDE) }
    }

    private fun bindHelpPage(root: View) {
        ViewCompat.setAccessibilityHeading(root.findViewById(R.id.tokenGuideHeading), true)
        root.findViewById<View>(R.id.btnGuideBotFather).setOnClickListener {
            SafeIntents.openExternalUrl(activity, "https://t.me/BotFather")
        }
        root.findViewById<View>(R.id.btnGuideReturnToToken).setOnClickListener { onReturnToTokenField() }
    }

    private fun bindAboutPage(root: View) {
        root.findViewById<TextView>(R.id.tvAboutVersion).text = activity.getString(R.string.drawer_version, appVersion)

        val upstreamAvatar = root.findViewById<View>(R.id.btnAboutUpstreamAvatar)
        val upstreamCard = root.findViewById<View>(R.id.aboutUpstreamCard)
        val openUpstream: (View) -> Unit = { view ->
            GlassWindowHelper.tapFeedback(view)
            SafeIntents.openExternalUrl(activity, UPSTREAM_REPO_URL)
        }
        attachBouncyTap(upstreamAvatar)
        upstreamAvatar.setOnClickListener(openUpstream)
        upstreamCard.setOnClickListener(openUpstream)

        val refactorAvatar = root.findViewById<View>(R.id.btnAboutRefactorAvatar)
        val refactorCard = root.findViewById<View>(R.id.aboutRefactorCard)
        val openRefactor: (View) -> Unit = { view ->
            GlassWindowHelper.tapFeedback(view)
            SafeIntents.openExternalUrl(activity, FORK_REPO_URL)
        }
        attachBouncyTap(refactorAvatar)
        refactorAvatar.setOnClickListener(openRefactor)
        refactorCard.setOnClickListener(openRefactor)

        root.findViewById<View>(R.id.btnAboutDisclaimer).setOnClickListener {
            onNavigate(AppPage.DISCLAIMER)
        }
    }

    private fun attachBouncyTap(target: View) {
        target.setOnTouchListener { view, event ->
            if (ValueAnimator.areAnimatorsEnabled()) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        view.animate().cancel()
                        view.animate().scaleX(0.90f).scaleY(0.90f).setDuration(85L)
                            .setInterpolator(DecelerateInterpolator()).start()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        view.animate().cancel()
                        view.animate().scaleX(1f).scaleY(1f).setDuration(260L)
                            .setInterpolator(OvershootInterpolator(1.7f)).start()
                    }
                }
            }
            false
        }
    }

    // 设置 → 应用图标：在经典鸣门卷与盾牌之间切换桌面启动图标。
    private fun chooseAppIcon() {
        val styles = listOf(
            LauncherIconStyle.CLASSIC to activity.getString(R.string.app_icon_classic),
            LauncherIconStyle.SHIELD to activity.getString(R.string.app_icon_shield)
        )
        val current = LauncherIconStyle.current(activity)
        val checked = styles.indexOfFirst { it.first == current }.coerceAtLeast(0)
        AlertDialog.Builder(activity)
            .setTitle(R.string.app_icon_title)
            .setSingleChoiceItems(styles.map { it.second }.toTypedArray(), checked) { dialog, which ->
                val picked = styles[which].first
                dialog.dismiss()
                if (picked != current) {
                    LauncherIconStyle.apply(activity, picked)
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.app_icon_switched, styles[which].second),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton(R.string.cancel_action, null)
            .show()
    }

    fun renderTokenStatus() {
        val ready = ForwardingRoutes.botToken(activity).isNotEmpty()
        tokenStatusPill.setText(if (ready) R.string.settings_token_ready else R.string.settings_token_missing)
        tokenStatusPill.setTextColor(activity.getColor(if (ready) R.color.app_success else R.color.app_danger))
    }

    fun syncBootSwitch() {
        val bootSwitch = resumeAfterBoot ?: return
        val enabled = SyncContinuity.isEnabled(activity)
        if (bootSwitch.isChecked == enabled) return
        updatingBootSwitch = true
        bootSwitch.isChecked = enabled
        updatingBootSwitch = false
    }

    fun reloadTargets() {
        homeTargets.values.forEach { it.reload() }
    }

    fun cancelTargets() {
        homeTargets.values.forEach { it.cancel() }
    }

    fun focusTarget(slot: LiveRouteSlot) {
        homeTargets.getValue(slot).focusTarget()
    }

    fun scrollHelpToTop() {
        val guide = activity.findViewById<ScrollView>(R.id.helpScreen) ?: return
        guide.post { guide.scrollTo(0, 0) }
    }

    fun render(syncRunning: Boolean, permissionsVisible: Boolean) {
        btnMediaLocation?.let { mediaBtn ->
            mediaBtn.isEnabled = !isWaitingForPermission()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val label = activity.getString(
                    if (MainActivity.hasPhotoLocationAccess(activity)) R.string.settings_media_location_granted
                    else R.string.settings_manage_media_location
                )
                if (mediaBtn.text.toString() != label) mediaBtn.text = label
            }
        }
        if (permissionsVisible) updateBackgroundStatus(syncRunning)
    }

    fun updateBackgroundStatus(syncRunning: Boolean) {
        val statusView = backgroundStatus ?: return
        val bootChecked = resumeAfterBoot?.isChecked ?: SyncContinuity.isEnabled(activity)
        val label = activity.getString(
            when {
                !bootChecked -> R.string.background_resume_off
                !hasAnyConfig(syncRunning) -> R.string.background_resume_needs_config
                !MainActivity.hasFullMediaAccess(activity) -> R.string.background_resume_needs_media
                !SyncContinuity.noticeRequirementMet(activity) -> R.string.background_resume_needs_notification
                backgroundAccess()?.backgroundRestricted == true -> R.string.overview_background_resume_restricted
                syncRunning && SyncContinuity.wasArmed(activity) -> R.string.background_resume_ready
                syncRunning -> R.string.background_resume_unavailable
                SyncContinuity.hasDeferredBoot(activity) -> R.string.background_resume_deferred
                else -> R.string.background_resume_waiting
            }
        )
        if (statusView.text.toString() != label) statusView.text = label
    }

    override fun close() {
        homeTargets.values.forEach { it.close() }
    }

    private companion object {
        const val UPSTREAM_REPO_URL = "https://github.com/ill520/TgPhotoLy"
        const val FORK_REPO_URL = "https://github.com/TingYuNya/TgPhotoLy"
    }
}
