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

import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.local.tgphotosync.ForwardingRoutes
import com.local.tgphotosync.GalleryAttachmentAccess
import com.local.tgphotosync.HomeRealtimeTargetControl
import com.local.tgphotosync.LiveRouteSlot
import com.local.tgphotosync.MainActivity
import com.local.tgphotosync.R
import com.local.tgphotosync.RealtimeSyncSettings
import com.local.tgphotosync.SyncConfig
import com.local.tgphotosync.SyncContinuity
import com.local.tgphotosync.SyncRules
import com.local.tgphotosync.SyncRulesStore
import com.local.tgphotosync.SyncService
import com.local.tgphotosync.describeRules
import com.local.tgphotosync.forwardingTargetLabel
import java.util.concurrent.Executor

internal class SyncStartGuard(
    private val activity: AppCompatActivity,
    private val workerExecutor: Executor,
    private val tokens: TokenSettingsController,
    private val homeTargets: () -> Map<LiveRouteSlot, HomeRealtimeTargetControl>,
    private val hasUnsavedHistoryRoutes: () -> Boolean,
    private val configIssues: () -> Pair<String?, String?>,
    private val refreshConfig: () -> Unit,
    private val openPage: (AppPage) -> Unit,
    private val openSettingsForToken: (realtimeOnly: Boolean, message: String, error: Boolean) -> Unit,
    private val openForwardingSettings: () -> Unit,
    private val openRealtimeTargetSettings: (LiveRouteSlot) -> Unit,
    private val onStateChanged: () -> Unit
) {
    private var guardDialog: AlertDialog? = null
    var mediaPermissionDialogShowing: Boolean = false
        private set

    fun dismissIfMediaGranted() {
        if (mediaPermissionDialogShowing && MainActivity.hasFullMediaAccess(activity)) {
            guardDialog?.dismiss()
        }
    }

    fun dismiss() {
        guardDialog?.dismiss()
    }

    fun checkRealtimeTargetDrafts(): Boolean {
        val title = R.string.start_guard_realtime_title
        val targets = homeTargets()
        if (targets.values.any { it.isCheckingOrReviewing() }) {
            showGuardDialog(
                title,
                activity.getString(R.string.start_guard_realtime_checking),
                R.string.start_guard_understood,
                onPositive = {}
            )
            return false
        }
        val (slot, editor) = targets.entries.firstOrNull { it.value.hasPendingChangedInput() } ?: return true
        showGuardDialog(
            title,
            activity.getString(R.string.live_route_edit_pending, editor.windowName),
            R.string.start_guard_confirm_realtime,
            onPositive = { openRealtimeTargetSettings(slot) },
            neutralLabel = R.string.live_route_discard_draft,
            onNeutral = editor::discardDraft
        )
        return false
    }

    fun checkStartGuard(realtimeOnly: Boolean): Boolean {
        refreshConfig()
        val (configIssue, realtimeConfigIssue) = configIssues()
        val modeLabel = activity.getString(if (realtimeOnly) R.string.start_guard_mode_realtime else R.string.start_guard_mode_history)
        val title = if (realtimeOnly) R.string.start_guard_realtime_title else R.string.start_guard_history_title
        try {
            SyncRulesStore.load(activity)
        } catch (_: IllegalStateException) {
            showRulesRecovery(title)
            return false
        }
        if (realtimeOnly) SyncContinuity.historyResumeIssue(activity)?.let { reason ->
            showGuardDialog(
                title,
                reason,
                R.string.start_guard_mode_history,
                onPositive = { openPage(AppPage.OVERVIEW) }
            )
            return false
        }
        val access = GalleryAttachmentAccess.current(activity)
        if (MainActivity.hasFullMediaAccess(activity) && access.original && !access.locationGranted) {
            showGuardDialog(
                title,
                activity.getString(R.string.attachment_access_changed),
                R.string.start_guard_go_settings,
                onPositive = { openPage(AppPage.SETTINGS) }
            )
            return false
        }
        val input = if (realtimeOnly) tokens.etToken else tokens.etHistoryToken
        val savedForMode = if (realtimeOnly) tokens.savedToken else tokens.savedHistoryToken
        val tokenPage = activity.getString(if (realtimeOnly) R.string.token_page_realtime else R.string.token_page_history)
        ForwardingRoutes.credentialRejection(activity, input.text.toString().trim())?.let { reason ->
            showGuardDialog(
                title,
                reason,
                R.string.start_guard_go_settings,
                onPositive = { openSettingsForToken(realtimeOnly, reason, true) }
            )
            return false
        }
        if (if (realtimeOnly) tokens.needsSave else tokens.historyNeedsSave) {
            val edited = input.text.toString().trim()
            val tokenCheck = runCatching { SyncConfig.validateToken(edited) }
            when {
                edited.isEmpty() -> showGuardDialog(
                    title,
                    activity.getString(R.string.start_guard_token_unsaved_empty, modeLabel, tokenPage),
                    R.string.start_guard_go_settings,
                    onPositive = { openSettingsForToken(realtimeOnly, activity.getString(R.string.dashboard_save_before_start), true) }
                )
                tokenCheck.isFailure -> showGuardDialog(
                    title,
                    activity.getString(R.string.start_guard_token_unsaved_invalid, modeLabel, tokenPage),
                    R.string.start_guard_go_settings,
                    onPositive = {
                        openSettingsForToken(
                            realtimeOnly,
                            tokenCheck.exceptionOrNull()?.message ?: activity.getString(R.string.dashboard_save_before_start),
                            true
                        )
                    }
                )
                else -> showGuardDialog(
                    title,
                    activity.getString(R.string.start_guard_token_unsaved_valid, modeLabel, tokenPage),
                    R.string.start_guard_go_settings,
                    onPositive = { openSettingsForToken(realtimeOnly, activity.getString(R.string.dashboard_save_before_start), false) },
                    neutralLabel = R.string.start_guard_save_token_now,
                    onNeutral = { tokens.saveSettings(quiet = true, realtimeOnly = realtimeOnly) }
                )
            }
            return false
        }
        if (savedForMode.isBlank()) {
            showGuardDialog(
                title,
                activity.getString(R.string.start_guard_token_missing, modeLabel, tokenPage),
                R.string.start_guard_go_settings,
                onPositive = { openSettingsForToken(realtimeOnly, activity.getString(R.string.token_field_empty), true) }
            )
            return false
        }
        val savedTokenCheck = runCatching { SyncConfig.validateToken(savedForMode) }
        if (savedTokenCheck.isFailure) {
            val detail = savedTokenCheck.exceptionOrNull()?.message.orEmpty()
            showGuardDialog(
                title,
                activity.getString(R.string.start_guard_token_malformed, modeLabel, tokenPage),
                R.string.start_guard_go_settings,
                onPositive = { openSettingsForToken(realtimeOnly, detail, true) }
            )
            return false
        }
        if (realtimeOnly) {
            if (!checkRealtimeTargetDrafts()) return false
            if (realtimeConfigIssue != null) {
                val route = RealtimeSyncSettings.load(activity)
                val token = savedTokenCheck.getOrThrow()
                val history = runCatching { ForwardingRoutes.activeConfig(activity) }.getOrNull()
                val verifiedHistory = runCatching { RealtimeSyncSettings.verifiedHistoryForRealtime(activity) }.getOrNull()
                val dedicated = route.dedicatedTarget(history)
                when {
                    dedicated != null && route.needsVerification(token) -> showGuardDialog(
                        title,
                        activity.getString(
                            R.string.start_guard_realtime_stale,
                            activity.forwardingTargetLabel(route.displayAddress, dedicated, route.targetTitle)
                        ),
                        R.string.start_guard_reverify_realtime,
                        onPositive = { openRealtimeTargetSettings(LiveRouteSlot.FIRST) }
                    )
                    route.useHistory && !route.allowsHistory(token, restoring = false) -> showGuardDialog(
                        title,
                        activity.getString(R.string.start_guard_realtime_history_stale),
                        R.string.start_guard_go_forwarding,
                        onPositive = openForwardingSettings,
                        neutralLabel = R.string.start_guard_fill_realtime,
                        onNeutral = { openRealtimeTargetSettings(LiveRouteSlot.FIRST) }
                    )
                    route.useHistory -> showGuardDialog(
                        title,
                        realtimeConfigIssue,
                        R.string.start_guard_go_forwarding,
                        onPositive = openForwardingSettings,
                        neutralLabel = R.string.start_guard_fill_realtime,
                        onNeutral = { openRealtimeTargetSettings(LiveRouteSlot.FIRST) }
                    )
                    verifiedHistory != null -> showGuardDialog(
                        title,
                        activity.getString(R.string.start_guard_realtime_choose_or_history),
                        R.string.start_guard_fill_realtime,
                        onPositive = { openRealtimeTargetSettings(LiveRouteSlot.FIRST) },
                        neutralLabel = R.string.start_guard_use_history,
                        onNeutral = {
                            openPage(AppPage.SETTINGS)
                            homeTargets().getValue(LiveRouteSlot.FIRST).confirmUseHistory()
                        }
                    )
                    else -> showGuardDialog(
                        title,
                        activity.getString(R.string.start_guard_realtime_missing),
                        R.string.start_guard_fill_realtime,
                        onPositive = { openRealtimeTargetSettings(LiveRouteSlot.FIRST) }
                    )
                }
                return false
            }
        } else if (hasUnsavedHistoryRoutes()) {
            showGuardDialog(
                title,
                activity.getString(R.string.forwarding_history_unsaved),
                R.string.start_guard_go_forwarding,
                onPositive = openForwardingSettings
            )
            return false
        } else if (configIssue != null) {
            val message = if (realtimeConfigIssue == null) {
                activity.getString(R.string.start_guard_history_realtime_only, configIssue)
            } else {
                activity.getString(R.string.start_guard_history_missing, configIssue)
            }
            showGuardDialog(
                title,
                message,
                R.string.start_guard_go_forwarding,
                onPositive = openForwardingSettings
            )
            return false
        }
        return true
    }

    fun showMediaAccessDialog() {
        val message = if (MainActivity.hasPartialMediaAccess(activity)) R.string.media_permission_dialog_partial
        else R.string.media_permission_dialog_denied
        showGuardDialog(
            R.string.media_permission_dialog_title,
            activity.getString(message),
            R.string.media_permission_open_settings,
            onPositive = { SafeIntents.openAppDetails(activity) },
            isMediaPermissionDialog = true
        )
    }

    fun showNotificationRequired() {
        AlertDialog.Builder(activity)
            .setTitle(R.string.sync_notice_required)
            .setMessage(R.string.sync_notice_help)
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(R.string.sync_notice_settings) { _, _ ->
                if (SyncContinuity.notificationStatus(activity) == SyncContinuity.NotificationStatus.CHANNEL_DISABLED) {
                    SafeIntents.openChannelNotifications(activity, SyncService.CHANNEL)
                } else {
                    SafeIntents.openAppNotifications(activity)
                }
            }.show()
    }

    private fun showRulesRecovery(title: Int) {
        val previous = SyncRulesStore.previous(activity)
        val restored = previous ?: SyncRules()
        val message = activity.getString(
            if (previous == null) R.string.sync_rules_restore_default else R.string.sync_rules_restore_previous,
            describeRules(restored)
        )
        showGuardDialog(title, message, R.string.sync_rules_restore, onPositive = {
            val context = activity.applicationContext
            workerExecutor.execute {
                val saved = runCatching {
                    SyncService.withPausedSync {
                        if (previous == null) SyncRulesStore.saveIfUnchanged(context, null, restored)
                        else SyncRulesStore.rollback(context, expectedCurrent = null, expectedPrevious = previous) != null
                    } == true
                }.getOrDefault(false)
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    Toast.makeText(
                        activity,
                        if (saved) R.string.sync_rules_restored else R.string.sync_rules_restore_failed,
                        Toast.LENGTH_LONG
                    ).show()
                    if (saved) onStateChanged()
                }
            }
        })
    }

    private fun showGuardDialog(
        title: Int,
        message: String,
        positiveLabel: Int,
        onPositive: () -> Unit,
        neutralLabel: Int? = null,
        onNeutral: (() -> Unit)? = null,
        isMediaPermissionDialog: Boolean = false
    ) {
        guardDialog?.dismiss()
        val builder = AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(positiveLabel) { _, _ -> onPositive() }
        if (neutralLabel != null && onNeutral != null) {
            builder.setNeutralButton(neutralLabel) { _, _ -> onNeutral() }
        }
        val dialog = builder.create()
        guardDialog = dialog
        mediaPermissionDialogShowing = isMediaPermissionDialog
        dialog.setOnDismissListener {
            if (guardDialog === dialog) {
                guardDialog = null
                mediaPermissionDialogShowing = false
            }
        }
        dialog.show()
    }
}
