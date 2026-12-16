package com.local.tgphotosync

import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal class ForwardingForm(
    private val activity: AppCompatActivity,
    private val root: View,
    private val tokenDraftIssue: () -> String?,
    private val onSaved: () -> Unit,
    sharedWorker: ExecutorService? = null
) : DefaultLifecycleObserver {
    internal data class DraftTarget(val input: String = "", val personalLookup: Boolean = false)
    internal data class DraftRow(val year: String = "", val target: DraftTarget = DraftTarget(), val fallback: Boolean = false)
    internal data class Draft(
        val mode: ForwardingMode, val rows: List<DraftRow>, val unified: DraftTarget
    )
    internal class DraftState : ViewModel() {
        var draft: Draft? = null
        var confirmed: Draft? = null
    }

    private data class TargetField(val input: EditText, val lookup: CheckBox, val feedback: TextView) {
        fun draft() = DraftTarget(input.text.toString().trim(), lookup.isChecked)
    }

    private data class YearRow(
        val view: View, val year: EditText, val feedback: TextView, val target: TargetField, val fallback: Boolean
    ) {
        fun draft() = DraftRow(if (fallback) "default" else year.text.toString().trim(), target.draft(), fallback)
    }

    private class Verification(
        val options: ForwardingOptions, val baseline: ForwardingOptions?,
        val legacy: Map<String, String>, val token: String
    )

    private enum class SaveResult { SAVED, BUSY, STALE, FAILED }
    private class ValidationFailure(
        message: String, val route: String? = null, val reason: String? = null
    ) : Exception(message)

    private val ownsWorker = sharedWorker == null
    private val worker: ExecutorService = sharedWorker ?: Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TgPhotoLy-forwarding").apply { isDaemon = true }
    }
    private val yearRows = mutableListOf<YearRow>()
    private val checkedRoutes = mutableSetOf<String>()
    private var rejectedRoute: Pair<String, String>? = null
    private var displayedToken = ForwardingRoutes.historyBotToken(activity)
    private var displayedDraftIssue = tokenDraftIssue()
    private var task: Future<*>? = null
    private var generation = 0
    private var saving = false
    val isSaving: Boolean get() = saving
    private var pending: Verification? = null
    private var prompt: AlertDialog? = null
    private val draftState: DraftState
    private val modes: RadioGroup
    private val yearPanel: View
    private val yearColumns: View
    private val yearContainer: LinearLayout
    private val emptyYears: View
    private val unifiedPanel: View
    private val unified: TargetField
    private val addYear: Button
    private val addDefault: Button
    private val verify: Button
    private val save: Button
    private val cancel: Button
    private val progress: View
    private val tokenNotice: TextView
    private val status: TextView
    private val preview: TextView
    private val savingBackGuard = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = Unit
    }

    init {
        activity.lifecycle.addObserver(this)
        activity.onBackPressedDispatcher.addCallback(activity, savingBackGuard)
        draftState = ViewModelProvider(activity)[DraftState::class.java]
        modes = findViewById(R.id.rgForwardingMode)
        yearPanel = findViewById(R.id.forwardingYearPanel)
        yearColumns = findViewById(R.id.forwardingYearColumns)
        yearContainer = findViewById(R.id.forwardingYearRows)
        emptyYears = findViewById(R.id.forwardingEmptyYears)
        unifiedPanel = findViewById(R.id.forwardingUnifiedPanel)
        unified = TargetField(findViewById(R.id.etForwardingUnifiedTarget), findViewById(R.id.cbForwardingUnifiedLookup),
            findViewById(R.id.tvForwardingUnifiedFeedback))
        addYear = findViewById(R.id.btnForwardingAddYear)
        addDefault = findViewById(R.id.btnForwardingAddDefault)
        verify = findViewById(R.id.btnForwardingVerify)
        save = findViewById(R.id.btnForwardingSave)
        cancel = findViewById(R.id.btnForwardingCancel)
        progress = findViewById(R.id.forwardingProgress)
        tokenNotice = findViewById(R.id.tvForwardingTokenNotice)
        status = findViewById(R.id.tvForwardingStatus)
        preview = findViewById(R.id.tvForwardingPreview)

        val stored = ForwardingRoutes.load(activity)
        val initial = initialDraft(stored)
        if (draftState.draft == null) draftState.confirmed = initial
        val draft = draftState.draft ?: initial
        modes.check(if (draft.mode == ForwardingMode.UNIFIED) R.id.rbForwardingUnified else R.id.rbForwardingByYear)
        draft.rows.forEach(::addRow)
        bindTarget(unified, draft.unified)
        modes.setOnCheckedChangeListener { _, _ -> invalidateVerification() }
        addYear.setOnClickListener {
            addRow(DraftRow()).year.requestFocus()
            invalidateVerification()
        }
        addDefault.setOnClickListener {
            if (yearRows.none { it.fallback }) {
                addRow(DraftRow(fallback = true)).target.input.requestFocus()
                invalidateVerification()
            }
        }
        verify.setOnClickListener { verifyDraft() }
        save.setOnClickListener { pending?.let(::confirmSave) }
        cancel.setOnClickListener {
            invalidateVerification()
            setStatus(getString(R.string.forwarding_verification_cancelled))
        }
        render()
    }

    fun hasUnsavedHistoryRoutes(): Boolean {
        val current = snapshotDraft()
        val confirmed = requireNotNull(draftState.confirmed)
        if (current.mode != confirmed.mode) return true
        if (current.mode == ForwardingMode.UNIFIED) return current.unified != confirmed.unified
        fun filled(draft: Draft) = draft.rows.filter { it.fallback || it.year.isNotEmpty() || it.target.input.isNotEmpty() }
        return filled(current) != filled(confirmed)
    }

    fun refresh() {
        val token = ForwardingRoutes.historyBotToken(activity)
        val issue = tokenDraftIssue()
        if ((token != displayedToken || issue != displayedDraftIssue) && !saving) {
            displayedToken = token
            displayedDraftIssue = issue
            invalidateVerification()
        } else {
            render()
        }
    }

    private fun <T : View> findViewById(id: Int): T = root.findViewById(id)

    private fun getString(@StringRes id: Int, vararg arguments: Any): String = activity.getString(id, *arguments)

    private fun historyTokenIssue(): String? = tokenDraftIssue() ?: runCatching {
        ForwardingRoutes.usableToken(activity, ForwardingRoutes.historyBotToken(activity))
    }.exceptionOrNull()?.message

    private fun editableAddress(target: RealtimeTarget): String =
        if (target.kind == RealtimeTargetKind.PERSON) target.chatId.toString() else target.homeDisplayAddress()

    private fun initialDraft(stored: ForwardingOptions?): Draft {
        val savedYears = stored?.years.orEmpty().mapValues { (_, target) -> editableAddress(target) }
        val years = if (stored == null) ForwardingRoutes.legacyDraft(activity) else savedYears
        val rows = years.entries.sortedBy { if (it.key == "default") "zz" else it.key }.map { (year, target) ->
            DraftRow(year, DraftTarget(target), fallback = year == "default")
        }
        return Draft(stored?.mode ?: ForwardingMode.BY_YEAR, rows.ifEmpty { listOf(DraftRow()) },
            DraftTarget(stored?.unified?.let(::editableAddress).orEmpty()))
    }

    private fun addRow(draft: DraftRow): YearRow {
        val view = activity.layoutInflater.inflate(R.layout.item_forwarding_route, yearContainer, false)
        val year = view.findViewById<EditText>(R.id.etForwardingYear)
        val field = TargetField(view.findViewById(R.id.etForwardingTarget), view.findViewById(R.id.cbForwardingLookup),
            view.findViewById(R.id.tvForwardingTargetFeedback))
        val row = YearRow(view, year, view.findViewById(R.id.tvForwardingYearFeedback), field, draft.fallback)
        year.isVisible = !draft.fallback
        view.findViewById<View>(R.id.tvForwardingDefaultYear).isVisible = draft.fallback
        year.setText(if (draft.fallback) "" else draft.year)
        year.doAfterTextChanged { invalidateVerification() }
        bindTarget(field, draft.target)
        view.findViewById<View>(R.id.btnForwardingDeleteRow).setOnClickListener {
            yearRows.remove(row)
            yearContainer.removeView(view)
            invalidateVerification()
        }
        val fallbackIndex = yearRows.indexOfFirst { it.fallback }
        if (draft.fallback || fallbackIndex < 0) {
            yearRows.add(row)
            yearContainer.addView(view)
        } else {
            yearRows.add(fallbackIndex, row)
            yearContainer.addView(view, fallbackIndex)
        }
        return row
    }

    private fun bindTarget(field: TargetField, draft: DraftTarget) {
        field.input.setText(draft.input)
        field.lookup.isVisible = isPersonalLookupAddress(draft.input)
        field.lookup.isChecked = draft.personalLookup && field.lookup.isVisible
        field.lookup.setOnCheckedChangeListener { _, _ -> invalidateVerification() }
        field.input.doAfterTextChanged {
            field.lookup.isChecked = false
            field.lookup.isVisible = isPersonalLookupAddress(it.toString())
            invalidateVerification()
        }
    }

    private fun isPersonalLookupAddress(input: String): Boolean =
        isExplicitTelegramAddress(input.trim()) && normalizeHomeRealtimeTarget(input)?.startsWith('@') == true

    private fun snapshotDraft() = Draft(
        if (modes.checkedRadioButtonId == R.id.rbForwardingUnified) ForwardingMode.UNIFIED else ForwardingMode.BY_YEAR,
        yearRows.map { it.draft() }, unified.draft()
    )

    private fun render() {
        val byYear = modes.checkedRadioButtonId != R.id.rbForwardingUnified
        yearPanel.isVisible = byYear
        unifiedPanel.isVisible = !byYear
        yearColumns.isVisible = yearRows.isNotEmpty()
        emptyYears.isVisible = yearRows.isEmpty()
        val working = task != null
        progress.isVisible = working
        cancel.isVisible = working && !saving
        preview.isVisible = pending != null
        save.isVisible = pending != null
        save.isEnabled = !working
        verify.isEnabled = !working
        addYear.isEnabled = !saving
        addDefault.isEnabled = !saving && yearRows.none { it.fallback }
        savingBackGuard.isEnabled = saving
        for (id in listOf(R.id.rbForwardingByYear, R.id.rbForwardingUnified)) {
            findViewById<View>(id).isEnabled = !saving
        }
        unified.input.isEnabled = !saving
        unified.lookup.isEnabled = !saving
        yearRows.forEach { row ->
            row.year.isEnabled = !saving
            row.target.input.isEnabled = !saving
            row.target.lookup.isEnabled = !saving
            row.view.findViewById<View>(R.id.btnForwardingDeleteRow).isEnabled = !saving
        }
        renderFieldChecks(byYear)
    }

    private fun renderFieldChecks(byYear: Boolean) {
        val tokenIssue = historyTokenIssue()
        tokenNotice.renderFieldFeedback(tokenIssue, FieldFeedback.ERROR)
        val saved = if (tokenIssue == null) runCatching { ForwardingRoutes.verifiedConfig(activity) }.getOrNull() else null
        val options = if (saved != null) ForwardingRoutes.load(activity) else null
        val verifiedRoutes = if (tokenIssue == null) checkedRoutes else emptySet()
        if (!byYear) {
            val savedTarget = saved?.takeIf { it.unified }?.channels?.get("default")
            renderTargetCheck(unified, "unified", savedTarget, options?.unified, verifiedRoutes)
            return
        }
        val yearValues = yearRows.map { it.draft().year }
        val occurrences = yearValues.groupingBy { it }.eachCount()
        yearRows.forEachIndexed { index, row ->
            val year = yearValues[index]
            val issue = when {
                row.fallback -> null
                !validYear(year) -> getString(R.string.forwarding_bad_year, index + 1)
                occurrences.getValue(year) > 1 -> getString(R.string.forwarding_duplicate_year, routeLabel(year))
                else -> null
            }
            row.year.showFieldCheck(!row.fallback && issue == null)
            row.feedback.renderFieldFeedback(issue, FieldFeedback.ERROR)
            val savedTarget = saved?.takeUnless { it.unified }?.channels?.get(year)
            renderTargetCheck(row.target, year.takeIf { issue == null }, savedTarget, options?.years?.get(year), verifiedRoutes)
        }
    }

    private fun renderTargetCheck(
        field: TargetField, route: String?, savedTarget: String?, savedInfo: RealtimeTarget?, verifiedRoutes: Set<String>
    ) {
        val input = field.draft().input
        val issue = when {
            input.isEmpty() -> getString(R.string.forwarding_field_target_empty)
            !isExplicitTelegramAddress(input) -> getString(R.string.realtime_field_format)
            route != null && rejectedRoute?.first == route -> rejectedRoute?.second
            else -> null
        }
        val matchesSaved = savedTarget != null && (input == savedTarget ||
            (savedInfo != null && savedInfo.chatId.toString() == savedTarget && input == editableAddress(savedInfo)))
        val verified = issue == null && route != null && (route in verifiedRoutes || matchesSaved)
        field.input.showFieldCheck(verified)
        when {
            issue != null -> field.feedback.renderFieldFeedback(issue, FieldFeedback.ERROR)
            !verified -> field.feedback.renderFieldFeedback(getString(R.string.forwarding_field_check_target))
            matchesSaved && savedInfo != null -> field.feedback.renderFieldFeedback(
                getString(R.string.realtime_current_explicit, activity.forwardingTargetLabel(
                    savedInfo.homeDisplayAddress(), savedInfo.chatId.toString(), savedInfo.title
                )),
                FieldFeedback.SUCCESS
            )
            else -> field.feedback.renderFieldFeedback(null)
        }
    }

    private fun invalidateVerification() {
        if (saving) return
        generation++
        task?.cancel(true)
        task = null
        prompt?.dismiss()
        pending = null
        checkedRoutes.clear()
        rejectedRoute = null
        preview.text = ""
        setStatus("")
        render()
    }

    private fun routeDrafts(draft: Draft): Map<String, DraftTarget> {
        if (draft.mode == ForwardingMode.UNIFIED) {
            require(draft.unified.input.isNotEmpty()) { getString(R.string.forwarding_unified_required) }
            require(isExplicitTelegramAddress(draft.unified.input)) { getString(R.string.realtime_field_format) }
            return mapOf("unified" to draft.unified)
        }
        val entries = linkedMapOf<String, DraftTarget>()
        draft.rows.forEachIndexed { index, row ->
            if (!row.fallback && row.year.isEmpty() && row.target.input.isEmpty()) return@forEachIndexed
            require(row.fallback || validYear(row.year)) {
                getString(R.string.forwarding_bad_year, index + 1)
            }
            require(row.target.input.isNotEmpty()) { getString(R.string.forwarding_target_required, routeLabel(row.year)) }
            require(isExplicitTelegramAddress(row.target.input)) {
                getString(R.string.forwarding_check_rejected, routeLabel(row.year), getString(R.string.realtime_field_format))
            }
            require(entries.put(row.year, row.target) == null) { getString(R.string.forwarding_duplicate_year, routeLabel(row.year)) }
        }
        return entries
    }

    private fun validYear(value: String): Boolean = YEAR.matches(value) && value != "0000"

    private fun verifyDraft() {
        if (task != null) return
        historyTokenIssue()?.let {
            setStatus(it, FieldFeedback.ERROR)
            return
        }
        if (SyncService.snapshot.running) {
            setStatus(getString(R.string.forwarding_pause_first), FieldFeedback.ERROR)
            return
        }
        val draft = snapshotDraft()
        val requested = try { routeDrafts(draft) } catch (error: IllegalArgumentException) {
            setStatus(error.message.orEmpty(), FieldFeedback.ERROR)
            return
        }
        val rawToken = ForwardingRoutes.historyBotToken(activity)
        val token = try {
            SyncConfig.validateToken(rawToken)
        } catch (_: IllegalArgumentException) {
            setStatus(getString(R.string.forwarding_history_bot_required), FieldFeedback.ERROR)
            return
        }
        val baseline = ForwardingRoutes.load(activity)
        val legacy = if (baseline == null) ForwardingRoutes.legacyDraft(activity) else emptyMap()
        dismissKeyboard()
        pending = null
        checkedRoutes.clear()
        rejectedRoute = null
        val request = ++generation
        setStatus(getString(R.string.forwarding_verifying))
        task = worker.submit {
            val result = runCatching {
                val checked = verifyTargets(token, requested, request)
                val candidate = when (draft.mode) {
                    ForwardingMode.BY_YEAR -> ForwardingOptions(draft.mode, checked, baseline?.unified)
                    ForwardingMode.UNIFIED ->
                        ForwardingOptions(draft.mode, baseline?.years.orEmpty(), checked.getValue("unified"))
                }
                Verification(candidate, baseline, legacy, token)
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed || request != generation) return@runOnUiThread
                task = null
                val draftIssue = tokenDraftIssue()
                if (ForwardingRoutes.historyBotToken(activity) != token || draftIssue != null) {
                    checkedRoutes.clear()
                    setStatus(draftIssue ?: getString(R.string.forwarding_stale), FieldFeedback.ERROR)
                    render()
                    return@runOnUiThread
                }
                result.onSuccess {
                    pending = it
                    preview.text = describe(it.options)
                    setStatus(getString(R.string.forwarding_verified), FieldFeedback.SUCCESS)
                    preview.post { preview.requestRectangleOnScreen(android.graphics.Rect(0, 0, preview.width, preview.height)) }
                }.onFailure { error ->
                    pending = null
                    val failure = error as? ValidationFailure
                    if (failure?.route != null && failure.reason != null) {
                        rejectedRoute = failure.route to failure.reason
                    }
                    setStatus(failure?.message ?: getString(R.string.forwarding_verification_failed), FieldFeedback.ERROR)
                }
                render()
            }
        }
        render()
    }

    private fun verifyTargets(
        token: String, requested: Map<String, DraftTarget>, request: Int
    ): Map<String, RealtimeTarget> {
        if (!SyncService.awaitStoppedForRules(10_000L)) throw ValidationFailure(getString(R.string.forwarding_pause_first))
        val cache = mutableMapOf<DraftTarget, RealtimeTarget>()
        var visited = 0
        return requested.mapValues { (year, target) ->
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val message = getString(R.string.forwarding_verifying_progress, ++visited, requested.size)
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed && request == generation) setStatus(message)
            }
            val key = target.copy(input = target.input.lowercase(Locale.ROOT))
            val checked = cache.getOrPut(key) {
                val address = requireNotNull(normalizeHomeRealtimeTarget(target.input))
                when (val result = checkForwardingTarget(activity, token, address, target.personalLookup) {
                    Thread.currentThread().isInterrupted || SyncService.snapshot.running
                }) {
                    is RealtimeTargetCheckResult.Verified -> result.target
                    is RealtimeTargetCheckResult.Rejected -> {
                        result.credentialError?.let { ForwardingRoutes.recordRejectedCredential(activity, token, it) }
                        throw ValidationFailure(
                            getString(R.string.forwarding_check_rejected, routeLabel(year), result.reason), year, result.reason
                        )
                    }
                }
            }
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed && request == generation &&
                    ForwardingRoutes.historyBotToken(activity) == token) {
                    checkedRoutes.add(year)
                    renderFieldChecks(modes.checkedRadioButtonId != R.id.rbForwardingUnified)
                }
            }
            checked
        }
    }

    private fun confirmSave(verification: Verification) {
        if (task != null || pending !== verification) return
        prompt?.dismiss()
        val message = getString(R.string.forwarding_confirm_body, describe(verification.options))
        val dialog = AlertDialog.Builder(activity).setTitle(R.string.forwarding_confirm_title).setMessage(message)
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(R.string.forwarding_save) { _, _ -> saveVerified(verification) }
            .create()
        prompt = dialog
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_NEGATIVE).requestFocus() }
        dialog.show()
    }

    private fun saveVerified(verification: Verification) {
        if (task != null || pending !== verification) return
        historyTokenIssue()?.let {
            setStatus(it, FieldFeedback.ERROR)
            return
        }
        if (SyncService.snapshot.running) {
            setStatus(getString(R.string.forwarding_pause_first), FieldFeedback.ERROR)
            return
        }
        saving = true
        val request = ++generation
        setStatus(getString(R.string.forwarding_saving))
        val context = activity.applicationContext
        task = worker.submit {
            val result = try {
                if (!SyncService.awaitStoppedForRules(10_000L)) SaveResult.BUSY
                else SyncService.withPausedSync {
                    when {
                        ForwardingRoutes.historyBotToken(context) != verification.token ||
                            ForwardingRoutes.load(context) != verification.baseline ||
                            (verification.baseline == null && ForwardingRoutes.legacyDraft(context) != verification.legacy) ->
                            SaveResult.STALE
                        ForwardingRoutes.save(context, verification.options, verification.token) -> SaveResult.SAVED
                        else -> SaveResult.FAILED
                    }
                } ?: SaveResult.BUSY
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                SaveResult.FAILED
            } catch (_: RuntimeException) {
                SaveResult.FAILED
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed || request != generation) return@runOnUiThread
                task = null
                saving = false
                if (result != SaveResult.BUSY) pending = null
                if (result == SaveResult.STALE) checkedRoutes.clear()
                setStatus(getString(when (result) {
                    SaveResult.SAVED -> R.string.forwarding_saved
                    SaveResult.BUSY -> R.string.forwarding_pause_first
                    SaveResult.STALE -> R.string.forwarding_stale
                    SaveResult.FAILED -> R.string.forwarding_save_error
                }), if (result == SaveResult.SAVED) FieldFeedback.SUCCESS else FieldFeedback.ERROR)
                render()
                if (result == SaveResult.SAVED) {
                    draftState.confirmed = snapshotDraft()
                    onSaved()
                }
            }
        }
        render()
    }

    private fun routeLabel(year: String): String = when (year) {
        "default" -> getString(R.string.forwarding_default)
        "unified" -> getString(R.string.forwarding_mode_unified)
        else -> getString(R.string.forwarding_year_label, year)
    }

    private fun describe(options: ForwardingOptions): String {
        if (options.mode == ForwardingMode.BY_YEAR && options.years.isEmpty()) {
            return getString(R.string.forwarding_no_years_selected)
        }
        val targets = if (options.mode == ForwardingMode.UNIFIED) mapOf("unified" to requireNotNull(options.unified))
            else options.years
        return targets.entries.joinToString("\n\n") { (year, target) ->
            val summary = getString(R.string.forwarding_verified_target, routeLabel(year), activity.forwardingTargetDetails(target))
            if (target.kind == RealtimeTargetKind.GROUP)
                summary + "\n" + getString(R.string.realtime_group_media_permissions) else summary
        }
    }

    private fun setStatus(message: String, tone: FieldFeedback = FieldFeedback.INFO) =
        status.renderFieldFeedback(message, tone)

    private fun dismissKeyboard() {
        activity.currentFocus?.let { view ->
            activity.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(view.windowToken, 0)
            view.clearFocus()
        }
    }

    override fun onDestroy(owner: LifecycleOwner) {
        if (activity.isChangingConfigurations && !saving) draftState.draft = snapshotDraft()
        prompt?.dismiss()
        task?.cancel(true)
        task = null
        if (ownsWorker) worker.shutdownNow()
    }

    private companion object { val YEAR = Regex("[0-9]{4}") }
}
