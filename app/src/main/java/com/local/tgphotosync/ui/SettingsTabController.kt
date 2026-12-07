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
import android.os.Build
import android.os.Bundle
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import com.local.tgphotosync.AdvancedToolsGate
import com.local.tgphotosync.Appearance
import com.local.tgphotosync.BackgroundAccessState
import com.local.tgphotosync.BackgroundHealthActivity
import com.local.tgphotosync.CustomizeActivity
import com.local.tgphotosync.GalleryAttachmentAccess
import com.local.tgphotosync.HomeRealtimeTargetControl
import com.local.tgphotosync.LargeFileActivity
import com.local.tgphotosync.LiveRouteSlot
import com.local.tgphotosync.MainActivity
import com.local.tgphotosync.MotionPhotoDelivery
import com.local.tgphotosync.R
import com.local.tgphotosync.SyncContinuity
import com.local.tgphotosync.SyncService
import com.local.tgphotosync.TelegramNetworkActivity
import com.local.tgphotosync.bindLiveRouteSettings

internal class SettingsTabController(
    private val activity: AppCompatActivity,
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

    private val btnMediaLocation: Button = activity.findViewById(R.id.btnMediaLocation)
    private val resumeAfterBoot: SwitchCompat = activity.findViewById(R.id.swResumeAfterBoot)
    private val backgroundStatus: TextView = activity.findViewById(R.id.tvBackgroundStatus)
    private val btnContact: View = activity.findViewById(R.id.btnContact)
    private val contactLinks: View = activity.findViewById(R.id.drawerContactLinks)
    private var updatingBootSwitch = false

    init {
        homeTargets = bindLiveRouteSettings(activity, activity.findViewById(R.id.realtimeRouteCards), hasUnsavedTokenDraft) {
            homeTargets.values.forEach { it.reload() }
            onRoutesSaved()
        }

        activity.findViewById<View>(R.id.mediaLocationSettings).isVisible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        btnMediaLocation.setOnClickListener { onManageMediaLocation() }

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
        bindNavigationEntries()
        bindPermissionControls()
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

    private fun bindNavigationEntries() {
        activity.findViewById<View>(R.id.btnSettingsBotToken).setOnClickListener { onNavigate(AppPage.BOT_TOKEN) }
        activity.findViewById<View>(R.id.btnRealtimeSettings).setOnClickListener {
            onHideKeyboardAndTokens()
            onNavigate(AppPage.SETTINGS)
        }
        activity.findViewById<View>(R.id.btnSettingsCustomize).setOnClickListener {
            activity.startActivity(Intent(activity, CustomizeActivity::class.java))
        }
        activity.findViewById<View>(R.id.btnSettingsAdvanced).setOnClickListener {
            AdvancedToolsGate.open(activity) { onNavigate(AppPage.ADVANCED) }
        }
        activity.findViewById<View>(R.id.btnAdvancedLargeFile).setOnClickListener {
            AdvancedToolsGate.open(activity) { activity.startActivity(LargeFileActivity.intent(activity)) }
        }
        activity.findViewById<View>(R.id.btnLockAdvanced).setOnClickListener {
            AdvancedToolsGate.lock()
            onAdvancedLocked()
        }
        activity.findViewById<View>(R.id.btnAdvancedTelegramNetwork).setOnClickListener {
            activity.startActivity(Intent(activity, TelegramNetworkActivity::class.java))
        }
        activity.findViewById<View>(R.id.btnAdvancedPermissions).setOnClickListener { onNavigate(AppPage.PERMISSIONS) }
        activity.findViewById<View>(R.id.btnSettingsGuides).setOnClickListener { onNavigate(AppPage.GUIDES) }
        activity.findViewById<View>(R.id.btnSettingsDisclaimer).setOnClickListener { onNavigate(AppPage.DISCLAIMER) }
        activity.findViewById<View>(R.id.btnUserGuide).setOnClickListener { onOpenTokenGuide() }
        activity.findViewById<View>(R.id.btnDeveloperGuide).setOnClickListener { onNavigate(AppPage.DEV_GUIDE) }
        ViewCompat.setAccessibilityHeading(activity.findViewById(R.id.tokenGuideHeading), true)
        activity.findViewById<View>(R.id.btnGuideBotFather).setOnClickListener {
            SafeIntents.openExternalUrl(activity, "https://t.me/BotFather")
        }
        activity.findViewById<View>(R.id.btnGuideReturnToToken).setOnClickListener { onReturnToTokenField() }

        val appVersion = runCatching {
            activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()
        }.getOrDefault("")
        activity.findViewById<TextView>(R.id.drawerVersion).text = activity.getString(R.string.drawer_version, appVersion)
    }

    private fun bindPermissionControls() {
        syncBootSwitch()
        resumeAfterBoot.setOnCheckedChangeListener { _, enabled ->
            if (updatingBootSwitch) return@setOnCheckedChangeListener
            if (!SyncContinuity.setEnabled(activity, enabled)) {
                Toast.makeText(activity, R.string.background_optout_write_failed, Toast.LENGTH_LONG).show()
                syncBootSwitch()
            }
            onBootSwitchChanged()
        }
        activity.findViewById<View>(R.id.btnBackgroundBatterySettings).setOnClickListener {
            SafeIntents.openBatteryOptimization(activity)
        }
        activity.findViewById<View>(R.id.btnBackgroundHealth).setOnClickListener {
            onHideKeyboardAndTokens()
            activity.startActivity(
                Intent(activity, BackgroundHealthActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }
        activity.findViewById<View>(R.id.btnMediaPermissions).setOnClickListener {
            SafeIntents.openAppDetails(activity)
        }
        activity.findViewById<View>(R.id.btnNotificationSettings).setOnClickListener {
            SafeIntents.openAppNotifications(activity)
        }
        activity.findViewById<View>(R.id.btnSyncNoticeSettings).setOnClickListener {
            SyncContinuity.ensureSyncNotificationChannel(activity)
            SafeIntents.openChannelNotifications(activity, SyncService.CHANNEL)
        }
        activity.findViewById<View>(R.id.tvRedmiBackgroundHelp).isVisible =
            Build.MANUFACTURER.equals("xiaomi", ignoreCase = true) ||
                Build.BRAND.equals("redmi", ignoreCase = true) ||
                Build.BRAND.equals("poco", ignoreCase = true)
    }

    fun bindContacts(initiallyExpanded: Boolean) {
        fun render(expanded: Boolean) {
            contactLinks.isVisible = expanded
            btnContact.isActivated = expanded
            ViewCompat.setStateDescription(
                btnContact,
                activity.getString(if (expanded) R.string.contact_expanded else R.string.contact_collapsed)
            )
        }
        render(initiallyExpanded)
        btnContact.setOnClickListener {
            val expand = !btnContact.isActivated
            TransitionManager.beginDelayedTransition(contactLinks.parent as ViewGroup, AutoTransition().setDuration(140L))
            render(expand)
        }
        activity.findViewById<View>(R.id.btnContactTelegram).setOnClickListener {
            SafeIntents.openExternalUrl(activity, "https://t.me/lanyuan")
        }
        activity.findViewById<View>(R.id.btnContactX).setOnClickListener {
            SafeIntents.openExternalUrl(activity, "https://x.com/seaskyfor")
        }
    }

    fun saveState(outState: Bundle) {
        outState.putBoolean("contactsExpanded", btnContact.isActivated)
    }

    fun syncBootSwitch() {
        val enabled = SyncContinuity.isEnabled(activity)
        if (resumeAfterBoot.isChecked == enabled) return
        updatingBootSwitch = true
        resumeAfterBoot.isChecked = enabled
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
        val guide = activity.findViewById<ScrollView>(R.id.helpScreen)
        guide.post { guide.scrollTo(0, 0) }
    }

    fun render(syncRunning: Boolean, permissionsVisible: Boolean) {
        btnMediaLocation.isEnabled = !isWaitingForPermission()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val label = activity.getString(
                if (MainActivity.hasPhotoLocationAccess(activity)) R.string.settings_media_location_granted
                else R.string.settings_manage_media_location
            )
            if (btnMediaLocation.text.toString() != label) btnMediaLocation.text = label
        }
        if (permissionsVisible) updateBackgroundStatus(syncRunning)
    }

    fun updateBackgroundStatus(syncRunning: Boolean) {
        val label = activity.getString(
            when {
                !resumeAfterBoot.isChecked -> R.string.background_resume_off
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
        if (backgroundStatus.text.toString() != label) backgroundStatus.text = label
    }

    override fun close() {
        homeTargets.values.forEach { it.close() }
    }
}
