package com.local.tgphotosync

import android.content.Context
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal class HomeRealtimeTargetControl(
    private val activity: AppCompatActivity,
    root: View,
    private val slot: LiveRouteSlot,
    private val hasUnsavedTokenDraft: () -> Boolean = { false },
    private val onSaved: () -> Unit = {}
) {
    data class FieldDraft(
        var text: String? = null,
        var savedDisplay: String? = null,
        var sourcesExpanded: Boolean = false
    )

    class Draft : ViewModel() {
        val fields = LiveRouteSlot.entries.associateWith { FieldDraft() }
    }

    private data class Revision(val route: Long, val credential: Long, val recording: Long)

    private val first = slot == LiveRouteSlot.FIRST
    val windowName: String = activity.getString(if (first) R.string.live_route_first else R.string.live_route_second)
    private val input = root.findViewById<EditText>(R.id.etHomeRealtimeTarget)
    private val confirm = root.findViewById<Button>(R.id.btnHomeRealtimeTarget)
    private val status = root.findViewById<TextView>(R.id.tvHomeRealtimeTargetStatus)
    private val inherited = root.findViewById<TextView>(R.id.tvHomeHistoryRoute)
    private val useHistory = root.findViewById<Button>(R.id.btnRealtimeUseHistory)
    private val reset = root.findViewById<Button>(R.id.btnRealtimeResetTarget)
    private val discard = root.findViewById<Button>(R.id.btnLiveRouteDiscardDraft)
    private val sources = root.findViewById<View>(R.id.liveRouteSources)
    private val toggleSources = root.findViewById<Button>(R.id.btnLiveRouteSources)
    private val photoSources = RealtimePhotoSourceControls(sources, slot, ::onSourcesSaved)
    private val recordingSources = HomeRecordingSourceControls(sources, slot, ::onSourcesSaved)
    private val draft = ViewModelProvider(activity)[Draft::class.java].fields.getValue(slot)
    private val executor = Executors.newSingleThreadExecutor()
    private var request: Future<*>? = null
    private var dialog: AlertDialog? = null
    private var generation = 0
    private var replacingInput = false
    private var savedDisplay = ""

    init {
        root.isSaveFromParentEnabled = false
        if (!first) {
            input.id = R.id.etSecondRealtimeTarget
            confirm.id = R.id.btnSecondRealtimeTarget
            status.id = R.id.tvSecondRealtimeTargetStatus
        }
        root.findViewById<TextView>(R.id.liveRouteWindowName).text =
            if (first) activity.getString(R.string.live_routes_title) else windowName
        val label = root.findViewById<TextView>(R.id.liveRouteTargetLabel)
        label.setText(if (first) R.string.live_route_first_target else R.string.live_route_second_target)
        label.labelFor = input.id
        confirm.contentDescription = activity.getString(
            if (first) R.string.live_route_first_verify else R.string.live_route_second_verify
        )
        toggleSources.setOnClickListener {
            draft.sourcesExpanded = !draft.sourcesExpanded
            renderSources()
        }
        discard.setOnClickListener { discardDraft() }
        useHistory.setOnClickListener { confirmUseHistory() }
        reset.setOnClickListener { confirmReset() }
        confirm.setOnClickListener { verify() }
        input.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            verify()
            true
        }
        input.doAfterTextChanged {
            if (replacingInput) return@doAfterTextChanged
            cancel()
            draft.text = it.toString().takeIf { value -> value.trim() != savedDisplay }
            renderIdleStatus()
        }
        reload()
    }

    private fun onSourcesSaved() {
        renderSources()
        onSaved()
    }

    private fun replaceInput(value: String) {
        if (input.text.toString() == value) return
        replacingInput = true
        input.setText(value)
        input.setSelection(input.length())
        replacingInput = false
    }

    private fun verifiedHistory(): SyncConfig? =
        runCatching { RealtimeSyncSettings.verifiedHistoryForRealtime(activity) }.getOrNull()

    private fun dedicatedTarget(route: RealtimeOptions): String? =
        route.dedicatedTarget(if (first) runCatching { ForwardingRoutes.activeConfig(activity) }.getOrNull() else null)

    fun reload() {
        val route = RealtimeSyncSettings.load(activity, slot)
        val token = ForwardingRoutes.botToken(activity)
        val history = if (first) verifiedHistory() else null
        val current = dedicatedTarget(route)
        savedDisplay = current?.let { route.displayAddress ?: it }.orEmpty()
        if (draft.savedDisplay != null && draft.savedDisplay != savedDisplay) {
            cancel()
            draft.text = null
        }
        draft.savedDisplay = savedDisplay
        replaceInput(draft.text ?: savedDisplay)
        val validBot = runCatching { ForwardingRoutes.usableToken(activity, token) }.isSuccess && !hasUnsavedTokenDraft()
        val usesHistory = route.useHistory && validBot && route.allowsHistory(token, restoring = false) && history != null
        when {
            !route.useHistory -> inherited.renderFieldFeedback(null)
            !usesHistory ->
                inherited.renderFieldFeedback(activity.getString(R.string.realtime_history_unavailable), FieldFeedback.ERROR)
            else -> inherited.renderFieldFeedback(activity.describeRealtimeHistory(requireNotNull(history), limit = 2),
                FieldFeedback.SUCCESS)
        }
        useHistory.isVisible = history != null && !usesHistory
        reset.isVisible = route.target != null || route.useHistory
        photoSources.reload()
        recordingSources.reload()
        renderSources()
        if (!isCheckingOrReviewing()) renderIdleStatus(route, token, current)
    }

    private fun renderSources() {
        sources.isVisible = draft.sourcesExpanded
        val photos = LiveForwardRoutes.photoSources(activity, slot).size
        val audio = LiveForwardRoutes.recordingSources(activity, slot).size
        val label = if (sources.isVisible) R.string.live_route_sources_close else R.string.live_route_sources_open
        toggleSources.text = activity.getString(label, photos, audio)
    }

    private fun renderIdleStatus(
        route: RealtimeOptions = RealtimeSyncSettings.load(activity, slot),
        token: String = ForwardingRoutes.botToken(activity),
        current: String? = dedicatedTarget(route)
    ) {
        val value = input.text.toString().trim()
        val savedLabel = current?.let { activity.forwardingTargetLabel(route.displayAddress, it, route.targetTitle) }.orEmpty()
        val hasAudio = LiveForwardRoutes.recordingSources(activity, slot).isNotEmpty()
        val rejected = ForwardingRoutes.credentialRejection(activity, token)
        val problem = when {
            !first && value.isEmpty() && current == null && !hasPendingChangedInput() -> {
                val noSources = LiveForwardRoutes.photoSources(activity, slot).isEmpty() && !hasAudio
                activity.getString(if (noSources) R.string.live_route_second_empty else R.string.realtime_target_required)
            }
            hasUnsavedTokenDraft() -> activity.getString(R.string.home_target_save_token_first)
            runCatching { SyncConfig.validateToken(token) }.isFailure -> activity.getString(R.string.realtime_need_bot)
            rejected != null -> rejected
            value.isNotEmpty() && normalizeHomeRealtimeTarget(value) == null -> activity.getString(R.string.home_target_invalid)
            hasPendingChangedInput() && value.isEmpty() ->
                activity.getString(R.string.start_guard_realtime_cleared, savedLabel)
            hasPendingChangedInput() -> activity.getString(R.string.home_target_confirm_first)
            route.useHistory && hasAudio -> activity.getString(R.string.live_route_audio_requires_target)
            value.isEmpty() && !route.useHistory -> activity.getString(R.string.home_target_required_field)
            current != null && route.needsVerification(token) -> activity.getString(R.string.realtime_current_reverify, savedLabel)
            else -> ""
        }
        val verified = current != null && !route.useHistory && value == savedDisplay && problem.isEmpty()
        input.showFieldCheck(verified)
        discard.isVisible = hasPendingChangedInput()
        when {
            verified -> showStatus(activity.getString(R.string.realtime_current_explicit, savedLabel), FieldFeedback.SUCCESS)
            problem == activity.getString(R.string.live_route_second_empty) -> showStatus(problem)
            else -> showStatus(problem, FieldFeedback.ERROR)
        }
    }

    fun isCheckingOrReviewing(): Boolean = request != null || dialog?.isShowing == true

    fun hasPendingChangedInput(): Boolean = draft.text != null

    fun discardDraft() {
        cancel()
        draft.text = null
        replaceInput(savedDisplay)
        renderIdleStatus()
    }

    fun focusTarget() {
        input.post {
            if (!input.isShown || !input.requestFocus()) return@post
            input.setSelection(input.length())
            activity.getSystemService(InputMethodManager::class.java).showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun showStatus(message: String, tone: FieldFeedback = FieldFeedback.INFO) =
        status.renderFieldFeedback(message, tone)

    fun cancel() {
        generation++
        val wasChecking = isCheckingOrReviewing()
        request?.cancel(true)
        request = null
        dialog?.dismiss()
        dialog = null
        confirm.isEnabled = true
        if (wasChecking) renderIdleStatus()
    }

    fun close() {
        cancel()
        executor.shutdownNow()
    }

    private fun revision() = Revision(
        RealtimeSyncSettings.currentRevision(activity),
        ForwardingRoutes.credentialRevision(activity, history = false),
        LiveForwardRoutes.recordingRevision(activity)
    )

    private fun readyToEdit(): Boolean {
        if (!liveRouteEditBlocked(activity)) return true
        showStatus(activity.getString(R.string.live_route_edit_while_running), FieldFeedback.ERROR)
        return false
    }

    private fun verify() {
        if (request != null || !readyToEdit()) return
        val address = normalizeHomeRealtimeTarget(input.text.toString())
        if (address == null) {
            showStatus(activity.getString(R.string.home_target_invalid), FieldFeedback.ERROR)
            return
        }
        replaceInput(if (address.startsWith('@')) "t.me/${address.drop(1)}" else address)
        draft.text = input.text.toString().takeIf { it != savedDisplay }
        discard.isVisible = hasPendingChangedInput()
        if (hasUnsavedTokenDraft()) {
            showStatus(activity.getString(R.string.home_target_save_token_first), FieldFeedback.ERROR)
            return
        }
        val previous = revision()
        val rawToken = ForwardingRoutes.botToken(activity)
        val token = try {
            ForwardingRoutes.usableToken(activity, rawToken)
        } catch (error: IllegalArgumentException) {
            showStatus(error.message ?: activity.getString(R.string.realtime_need_bot), FieldFeedback.ERROR)
            return
        }
        activity.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
        input.clearFocus()
        val check = ++generation
        confirm.isEnabled = false
        input.showFieldCheck(false)
        showStatus(activity.getString(R.string.realtime_checking))
        request = executor.submit {
            val result = checkHomeRealtimeTarget(activity, token, address) { Thread.currentThread().isInterrupted }
            if (result is RealtimeTargetCheckResult.Rejected) {
                result.credentialError?.let { ForwardingRoutes.recordRejectedCredential(activity, token, it) }
            }
            activity.runOnUiThread {
                if (check != generation || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                request = null
                confirm.isEnabled = true
                when {
                    revision() != previous -> showStale()
                    result is RealtimeTargetCheckResult.Verified -> review(result.target, token, previous)
                    result is RealtimeTargetCheckResult.Rejected -> showStatus(result.reason, FieldFeedback.ERROR)
                }
            }
        }
    }

    private fun review(target: RealtimeTarget, token: String, previous: Revision) {
        val id = target.chatId.toString()
        val address = target.homeDisplayAddress()
        val other = RealtimeSyncSettings.load(activity, if (first) LiveRouteSlot.SECOND else LiveRouteSlot.FIRST)
        val sameTarget = other.target == id && !other.needsVerification(token) ||
            !first && other.useHistory && verifiedHistory()?.channels?.containsValue(id) == true
        showStatus(activity.getString(R.string.realtime_check_verified))
        val confirmation = AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.live_route_review_title, windowName))
            .setMessage(buildString {
                append(activity.getString(R.string.home_target_review_message, activity.forwardingTargetDetails(target)))
                if (sameTarget) append("\n\n").append(activity.getString(R.string.live_route_review_match))
                if (target.kind == RealtimeTargetKind.GROUP)
                    append("\n\n").append(activity.getString(R.string.realtime_group_media_permissions))
            })
            .setNegativeButton(R.string.cancel_action) { _, _ -> showReviewCancelled() }
            .setOnCancelListener { showReviewCancelled() }
            .setPositiveButton(R.string.realtime_save_target) { _, _ ->
                when {
                    revision() != previous || hasUnsavedTokenDraft() -> showStale()
                    !readyToEdit() -> Unit
                    !RealtimeSyncSettings.setTarget(
                        activity, id, token, address, slot, previous.route, previous.credential, targetTitle = target.title
                    ) ->
                        showStatus(activity.getString(R.string.realtime_target_save_failed), FieldFeedback.ERROR)
                    else -> saved(R.string.realtime_target_saved)
                }
            }
        showDialog(confirmation)
    }

    fun confirmUseHistory() {
        if (!first || !readyToEdit()) return
        val previous = revision()
        val previousHistoryCredential = ForwardingRoutes.credentialRevision(activity, history = true)
        val history = verifiedHistory()
        if (history == null || hasUnsavedTokenDraft()) {
            showStatus(activity.getString(R.string.realtime_history_save_failed), FieldFeedback.ERROR)
            return
        }
        showDialog(AlertDialog.Builder(activity)
            .setTitle(R.string.realtime_use_history_title)
            .setMessage(activity.getString(R.string.realtime_use_history_confirm, activity.describeRealtimeHistory(history)))
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(R.string.realtime_use_history_save) { _, _ ->
                when {
                    revision() != previous || hasUnsavedTokenDraft() || verifiedHistory() != history ||
                        ForwardingRoutes.credentialRevision(activity, history = true) != previousHistoryCredential -> showStale()
                    !readyToEdit() -> Unit
                    RealtimeSyncSettings.useHistory(activity) -> saved(R.string.realtime_history_saved)
                    else -> showStatus(activity.getString(R.string.realtime_history_save_failed), FieldFeedback.ERROR)
                }
            })
    }

    private fun confirmReset() {
        if (!readyToEdit()) return
        val previous = revision()
        showDialog(AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.live_route_clear_title, windowName))
            .setMessage(R.string.live_route_clear_message)
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(R.string.live_route_clear) { _, _ ->
                when {
                    revision() != previous -> showStale()
                    !readyToEdit() -> Unit
                    RealtimeSyncSettings.setTarget(activity, null, slot = slot, expectedRevision = previous.route,
                        expectedCredentialRevision = previous.credential) -> saved(R.string.realtime_target_reset)
                    else -> showStatus(activity.getString(R.string.realtime_target_save_failed), FieldFeedback.ERROR)
                }
            })
    }

    private fun showDialog(builder: AlertDialog.Builder) {
        dialog?.dismiss()
        val confirmation = builder.create()
        dialog = confirmation
        confirmation.setOnDismissListener { if (dialog === confirmation) dialog = null }
        confirmation.show()
    }

    private fun saved(message: Int) {
        draft.text = null
        draft.savedDisplay = null
        dialog?.dismiss()
        reload()
        onSaved()
        showStatus(activity.getString(message), FieldFeedback.SUCCESS)
    }

    private fun showStale() = showStatus(activity.getString(R.string.realtime_check_stale), FieldFeedback.ERROR)

    private fun showReviewCancelled() =
        showStatus(activity.getString(R.string.home_target_review_cancelled), FieldFeedback.ERROR)
}

internal fun isExplicitTelegramAddress(input: String): Boolean {
    val normalized = normalizeHomeRealtimeTarget(input) ?: return false
    return normalized.toLongOrNull() != null || input.startsWith('@') ||
        input.startsWith("t.me/", ignoreCase = true) || input.startsWith("https://", ignoreCase = true)
}

internal fun Context.describeRealtimeHistory(config: SyncConfig, limit: Int = Int.MAX_VALUE): String {
    val saved = ForwardingRoutes.load(this)
    fun describe(year: String, id: String): String {
        val target = if (config.unified) saved?.unified else saved?.years?.get(year)
        return if (target != null && target.chatId.toString() == id) forwardingTargetLabel(target.homeDisplayAddress(), id, target.title)
        else forwardingTargetLabel(id, id)
    }
    if (config.unified) {
        return getString(R.string.realtime_history_unified, describe("default", config.channels.getValue("default")))
    }
    val rules = config.channels.toSortedMap()
    val lines = rules.entries.take(limit).map { (year, target) ->
        val label = if (year == "default") getString(R.string.forwarding_default) else year
        getString(R.string.realtime_history_row, label, describe(year, target))
    }
    val rest = rules.size - lines.size
    return (listOf(getString(R.string.realtime_history_years)) + lines +
        if (rest > 0) listOf(getString(R.string.realtime_history_remaining, rest)) else emptyList()).joinToString("\n")
}
