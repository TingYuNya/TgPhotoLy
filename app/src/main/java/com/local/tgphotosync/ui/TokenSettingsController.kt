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

import android.graphics.Rect
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModelProvider
import com.local.tgphotosync.FieldFeedback
import com.local.tgphotosync.ForwardingRoutes
import com.local.tgphotosync.GlassWindowHelper
import com.local.tgphotosync.R
import com.local.tgphotosync.SyncConfig
import com.local.tgphotosync.SyncService
import com.local.tgphotosync.SyncSettingsDraft
import com.local.tgphotosync.renderFieldFeedback

internal class TokenSettingsController(
    private val activity: AppCompatActivity,
    private val isWaitingForPermission: () -> Boolean,
    private val onDraftChanged: (realtimeOnly: Boolean) -> Unit,
    private val onTokenSaved: (realtimeOnly: Boolean) -> Unit,
    private val onOpenTokenGuide: (origin: AppPage) -> Unit
) {
    val etToken: EditText = activity.findViewById(R.id.etToken)
    val etHistoryToken: EditText = activity.findViewById(R.id.etHistoryToken)
    private val btnSave: Button = activity.findViewById(R.id.btnSaveSettings)
    private val btnToggleToken: ImageButton = activity.findViewById(R.id.btnToggleToken)
    private val settingsMessage: TextView = activity.findViewById(R.id.settingsMessage)
    private val btnSaveHistoryToken: Button = activity.findViewById(R.id.btnSaveHistoryToken)
    private val btnToggleHistoryToken: ImageButton = activity.findViewById(R.id.btnToggleHistoryToken)
    private val historyTokenMessage: TextView = activity.findViewById(R.id.historyTokenMessage)
    private val historyTokenBadge: TextView = activity.findViewById(R.id.tvHistoryTokenBadge)
    private val historyTokenDrawer: View = activity.findViewById(R.id.historyTokenDrawer)

    private val draft: SyncSettingsDraft = ViewModelProvider(activity)[SyncSettingsDraft::class.java]
    var savedToken: String = ForwardingRoutes.botToken(activity)
        private set
    var savedHistoryToken: String = ForwardingRoutes.historyBotToken(activity)
        private set
    var needsSave: Boolean = false
        private set
    val historyNeedsSave: Boolean get() = draft.historyToken.orEmpty().trim() != savedHistoryToken

    private var tokenVisible = false
    private var historyTokenVisible = false

    init {
        etToken.setText(draft.token ?: savedToken)
        etHistoryToken.setText(draft.historyToken ?: savedHistoryToken)
        refreshDraft()

        btnSave.setOnClickListener {
            GlassWindowHelper.tapFeedback(it)
            saveSettings(realtimeOnly = true)
        }
        btnToggleToken.setOnClickListener { showToken(!tokenVisible) }
        btnSaveHistoryToken.setOnClickListener {
            GlassWindowHelper.tapFeedback(it)
            saveSettings(realtimeOnly = false)
        }
        btnToggleHistoryToken.setOnClickListener { showHistoryToken(!historyTokenVisible) }

        activity.findViewById<View>(R.id.btnRealtimeTokenGuide).setOnClickListener {
            onOpenTokenGuide(AppPage.BOT_TOKEN)
        }
        activity.findViewById<View>(R.id.btnHistoryTokenGuide).setOnClickListener {
            onOpenTokenGuide(AppPage.OVERVIEW)
        }

        etToken.doAfterTextChanged { onDraftEdited(realtimeOnly = true) }
        etHistoryToken.doAfterTextChanged { onDraftEdited(realtimeOnly = false) }
        etToken.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            saveSettings(realtimeOnly = true)
            true
        }
        etHistoryToken.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            saveSettings(realtimeOnly = false)
            true
        }
        updateHistoryTokenBadge()
    }

    fun refreshDraft() {
        draft.token = etToken.text.toString()
        needsSave = draft.token?.trim() != savedToken
        draft.historyToken = etHistoryToken.text.toString()
        updateHistoryTokenBadge()
    }

    private fun onDraftEdited(realtimeOnly: Boolean) {
        refreshDraft()
        renderTokenFeedback(realtimeOnly)
        onDraftChanged(realtimeOnly)
    }

    fun updateHistoryTokenBadge() {
        val text = etHistoryToken.text.toString().trim()
        val hasValidSaved = savedHistoryToken.isNotBlank() &&
            runCatching { ForwardingRoutes.usableToken(activity, savedHistoryToken) }.isSuccess
        val badgeText = when {
            historyNeedsSave -> R.string.history_tile_token_unsaved
            hasValidSaved && text.isNotBlank() -> R.string.history_tile_token_ready
            else -> R.string.history_tile_token_missing
        }
        historyTokenBadge.setText(badgeText)
    }

    fun renderTokenFeedback(realtimeOnly: Boolean = true) {
        val input = if (realtimeOnly) etToken else etHistoryToken
        val status = if (realtimeOnly) settingsMessage else historyTokenMessage
        val text = input.text.toString().trim()
        val rejected = ForwardingRoutes.credentialRejection(activity, text)
        if (rejected != null) {
            status.renderFieldFeedback(rejected, FieldFeedback.ERROR)
            return
        }
        val valid = runCatching { SyncConfig.validateToken(text) }.isSuccess
        val unsaved = if (realtimeOnly) needsSave else historyNeedsSave
        val message = when {
            text.isEmpty() -> R.string.token_field_empty
            !valid -> R.string.token_field_invalid
            unsaved -> R.string.token_field_valid_draft
            else -> R.string.token_field_valid_saved
        }
        status.renderFieldFeedback(
            activity.getString(message),
            if (valid) FieldFeedback.SUCCESS else FieldFeedback.ERROR
        )
    }

    fun saveSettings(quiet: Boolean = false, realtimeOnly: Boolean = true): Boolean {
        if (SyncService.snapshot.running || isWaitingForPermission()) return false
        val input = if (realtimeOnly) etToken else etHistoryToken
        val token = try {
            ForwardingRoutes.usableToken(activity, input.text.toString())
        } catch (_: IllegalArgumentException) {
            renderTokenFeedback(realtimeOnly)
            return false
        }
        if (!ForwardingRoutes.saveBotToken(activity, token, history = !realtimeOnly)) {
            setSettingsMessage(activity.getString(R.string.forwarding_token_save_error), error = true, realtimeOnly = realtimeOnly)
            return false
        }
        if (realtimeOnly) savedToken = token else savedHistoryToken = token
        refreshDraft()
        showToken(false)
        showHistoryToken(false)
        hideKeyboard()
        renderTokenFeedback(realtimeOnly)
        onTokenSaved(realtimeOnly)
        if (quiet) Toast.makeText(activity, R.string.start_guard_token_saved_notice, Toast.LENGTH_LONG).show()
        return true
    }

    fun setSettingsMessage(message: String, error: Boolean = false, realtimeOnly: Boolean = true) {
        val status = if (realtimeOnly) settingsMessage else historyTokenMessage
        status.renderFieldFeedback(message, if (error) FieldFeedback.ERROR else FieldFeedback.INFO)
    }

    fun showToken(show: Boolean) {
        if (show == tokenVisible) return
        tokenVisible = show
        val position = etToken.selectionEnd.coerceAtLeast(0)
        etToken.transformationMethod = if (show) null else PasswordTransformationMethod.getInstance()
        etToken.setSelection(position.coerceAtMost(etToken.length()))
        btnToggleToken.isActivated = show
        btnToggleToken.contentDescription = activity.getString(if (show) R.string.token_mask_action else R.string.token_reveal_action)
        updateTokenWindowSecurity()
    }

    fun showHistoryToken(show: Boolean) {
        if (show == historyTokenVisible) return
        historyTokenVisible = show
        val position = etHistoryToken.selectionEnd.coerceAtLeast(0)
        etHistoryToken.transformationMethod = if (show) null else PasswordTransformationMethod.getInstance()
        etHistoryToken.setSelection(position.coerceAtMost(etHistoryToken.length()))
        btnToggleHistoryToken.isActivated = show
        btnToggleHistoryToken.contentDescription = activity.getString(if (show) R.string.token_mask_action else R.string.token_reveal_action)
        updateTokenWindowSecurity()
    }

    fun hideAllTokens() {
        showToken(false)
        showHistoryToken(false)
    }

    fun focusField(realtimeOnly: Boolean, ensureDrawerVisible: () -> Unit = {}) {
        if (!realtimeOnly) {
            historyTokenDrawer.isVisible = true
            ensureDrawerVisible()
        }
        val input = if (realtimeOnly) etToken else etHistoryToken
        input.post {
            input.requestFocus()
            input.setSelection(input.length())
            input.requestRectangleOnScreen(Rect(0, 0, input.width, input.height), true)
        }
    }

    fun updateEditable(editable: Boolean) {
        if (etToken.isEnabled != editable) {
            etToken.isEnabled = editable
            if (!editable) showToken(false)
        }
        if (etHistoryToken.isEnabled != editable) {
            etHistoryToken.isEnabled = editable
            if (!editable) showHistoryToken(false)
        }
        btnSaveHistoryToken.isEnabled = editable
        btnToggleHistoryToken.isEnabled = editable
        btnSave.isEnabled = editable
        btnToggleToken.isEnabled = editable
    }

    fun onSyncRunningChanged(running: Boolean) {
        if (running) {
            setSettingsMessage(activity.getString(R.string.dashboard_settings_locked), realtimeOnly = true)
            setSettingsMessage(activity.getString(R.string.dashboard_settings_locked), realtimeOnly = false)
        } else {
            renderTokenFeedback(realtimeOnly = true)
            renderTokenFeedback(realtimeOnly = false)
        }
    }

    // 令牌以明文显示时禁止截屏，最近任务缩略图也不会留下令牌。
    private fun updateTokenWindowSecurity() {
        if (tokenVisible || historyTokenVisible) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun hideKeyboard() {
        val focused = activity.currentFocus ?: return
        activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(focused.windowToken, 0)
        focused.clearFocus()
    }
}
