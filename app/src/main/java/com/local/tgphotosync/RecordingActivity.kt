package com.local.tgphotosync

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.method.PasswordTransformationMethod
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.Executors

internal class HistoricalRecordingDraft : ViewModel() {
    var token: String? = null
}

internal class RecordingActivity : AppCompatActivity() {
    private val prefs by lazy { RecordingSettings.prefs(this) }
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var address: EditText
    private lateinit var tokenInput: EditText
    private lateinit var tokenEye: ImageButton
    private val draft by lazy { ViewModelProvider(this)[HistoricalRecordingDraft::class.java] }
    private var tokenRevealed = false
    private var workStatus: Int? = null
    private val working get() = workStatus != null
    private var reading = false
    private var pending: RecordingReceipt? = null
    private var noticeAsked = false
    private var requestedPending: Pair<String, String>? = null
    private val poll = object : Runnable {
        override fun run() { render(); readLog(); main.postDelayed(this, 2000) }
    }

    private val sourceBoxes = mutableMapOf<RecordingOrigin, CheckBox>()
    private val audioPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // 用户此前选择了「不再询问」时系统直接返回拒绝，只能去系统设置中允许。
        if (!granted && !shouldShowRequestPermissionRationale(RecordingLibrary.permission)) {
            AlertDialog.Builder(this).setMessage(R.string.recording_access_settings).setNegativeButton("取消", null)
                .setPositiveButton("打开设置") { _, _ ->
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                }.show()
        }
        render()
    }
    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree == null) return@registerForActivityResult
        if (locked()) { message(getString(R.string.recording_folder_locked)); return@registerForActivityResult }
        message(RecordingFolders.add(this, tree) ?: getString(R.string.recording_folder_added, RecordingFolders.label(tree)))
        render()
    }
    private val notifyPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startDialog() else notificationHelp()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(false)
        setContentView(R.layout.activity_recordings)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            findViewById<View>(android.R.id.content).importantForContentCapture =
                View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        GlassWindowHelper.enableEdgeToEdge(this)
        bindPageNavigation(R.id.recordingHome, R.id.recordingContent)
        ViewCompat.setAccessibilityHeading(label(R.id.recordingRecentTitle), true)
        SyncContinuity.ensureSyncNotificationChannel(this)
        val pendingId = intent.getStringExtra(PENDING_ID)
        val pendingTarget = intent.getStringExtra(PENDING_TARGET)
        if (savedInstanceState == null && pendingId != null && pendingTarget != null) {
            requestedPending = pendingId to pendingTarget
        }
        address = findViewById(R.id.recordingAddress)
        tokenInput = findViewById(R.id.recordingToken)
        tokenEye = findViewById(R.id.recordingToggleToken)
        address.setText(HistoricalRecordingSettings.savedDestination(this)?.address.orEmpty())
        tokenInput.setText(draft.token ?: HistoricalRecordingSettings.storedToken(this))
        tokenInput.doAfterTextChanged {
            draft.token = it.toString()
            render()
        }
        address.doAfterTextChanged { render() }
        tokenEye.setOnClickListener { showToken(!tokenRevealed) }
        button(R.id.recordingSaveToken).setOnClickListener { saveToken() }
        tokenInput.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            saveToken()
            true
        }
        button(R.id.recordingFolder).setOnClickListener { audioPermission.launch(RecordingLibrary.permission) }
        button(R.id.recordingFolderAdd).setOnClickListener {
            if (locked()) message(getString(R.string.recording_folder_locked))
            else try { folderPicker.launch(RecordingFolders.suggestedLocation()) } catch (_: android.content.ActivityNotFoundException) {
                message(getString(R.string.recording_folder_picker_missing))
            }
        }
        button(R.id.recordingFolderRemove).setOnClickListener { removeFolder() }
        button(R.id.recordingCaptionSettings).setOnClickListener { RecordingCaptionSettings.show(this) }
        sourceBoxes[RecordingOrigin.CALL] = findViewById(R.id.recordingSourceCall)
        sourceBoxes[RecordingOrigin.CHAT] = findViewById(R.id.recordingSourceChat)
        sourceBoxes[RecordingOrigin.RECORDER] = findViewById(R.id.recordingSourceRecorder)
        sourceBoxes[RecordingOrigin.DOWNLOAD] = findViewById(R.id.recordingSourceDownload)
        sourceBoxes[RecordingOrigin.OTHER] = findViewById(R.id.recordingSourceOther)
        sourceBoxes.forEach { (origin, box) -> box.setOnClickListener { changeSource(origin, box.isChecked) } }
        button(R.id.recordingVerify).setOnClickListener { verify() }
        button(R.id.recordingToggle).setOnClickListener {
            if (prefs.contains("session")) {
                val saved = RecordingService.paused(this, getString(R.string.recording_paused))
                if (!saved) message(getString(R.string.recording_pause_save_failed))
                render()
            } else startDialog()
        }
        button(R.id.recordingResolve).setOnClickListener {
            pending?.let(::reviewPending)
        }
        button(R.id.recordingRetry).setOnClickListener { updateJournal { it.retryFailures() } }
        button(R.id.recordingFailureLog).setOnClickListener { showRecordingFailureLog(this, io, live = false) }
    }

    private fun reviewPending(row: RecordingReceipt) {
        val label = savedForwardingTargetLabel(row.target)
        AlertDialog.Builder(this).setTitle("核对发送结果").setMessage("请查看 Telegram 接收目标 $label 中是否已有「${row.name}」。")
            .setNeutralButton("取消", null)
            .setPositiveButton("已收到") { _, _ -> updateJournal { it.resolve(row.id, row.target, true) } }
            .setNegativeButton("未收到，允许重试") { _, _ -> updateJournal { it.resolve(row.id, row.target, false) } }.show()
    }

    private fun button(id: Int) = findViewById<Button>(id)
    private fun label(id: Int) = findViewById<TextView>(id)
    private fun TextView.display(value: String) {
        if (text.toString() != value) text = value
    }
    private fun historyLocked() = prefs.contains("session") ||
        (RecordingService.activeSession != null && !HomeRecordingSync.isActive(this))
    private fun locked() = historyLocked() || HomeRecordingSync.isActive(this)
    private fun message(text: String) = AlertDialog.Builder(this).setMessage(text).setPositiveButton("知道了", null).show()

    private fun tokenDraftChanged() = tokenInput.text.toString().trim() != HistoricalRecordingSettings.storedToken(this)

    private fun showToken(show: Boolean) {
        if (show == tokenRevealed) return
        if (show) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        tokenRevealed = show
        val cursor = tokenInput.selectionEnd.coerceAtLeast(0)
        tokenInput.transformationMethod = if (show) null else PasswordTransformationMethod.getInstance()
        tokenInput.setSelection(cursor.coerceAtMost(tokenInput.length()))
        tokenEye.isActivated = show
        tokenEye.contentDescription = getString(if (show) R.string.token_mask_action else R.string.token_reveal_action)
        if (!show) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun hideKeyboard() {
        val focused = currentFocus ?: return
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(focused.windowToken, 0)
        focused.clearFocus()
    }

    private fun saveToken() {
        if (historyLocked() || working) return
        val raw = tokenInput.text.toString().trim()
        val validated = try { ForwardingRoutes.usableToken(this, raw) } catch (error: IllegalArgumentException) {
            tokenInput.error = error.message ?: getString(R.string.token_field_invalid)
            return
        }
        if (!HistoricalRecordingSettings.saveToken(this, validated)) {
            message(getString(R.string.recording_token_save_failed))
            return
        }
        if (tokenInput.text.toString() != validated) tokenInput.setText(validated)
        tokenInput.error = null
        draft.token = null
        showToken(false)
        hideKeyboard()
        render()
    }

    private fun verify() {
        if (historyLocked() || working) return
        if (tokenDraftChanged()) {
            message(getString(R.string.recording_token_unsaved))
            return
        }
        val token = try { HistoricalRecordingSettings.token(this) } catch (error: IllegalArgumentException) {
            message(error.message ?: getString(R.string.recording_need_token))
            return
        }
        val input = address.text.toString().trim()
        if (normalizeHomeRealtimeTarget(input) == null) {
            address.error = getString(R.string.recording_invalid_target)
            return
        }
        showToken(false)
        hideKeyboard()
        val revision = HistoricalRecordingSettings.revision(this)
        workStatus = R.string.recording_checking
        render()
        io.execute {
            val result = try { checkHomeRealtimeTarget(this, token, input) { Thread.currentThread().isInterrupted } }
                catch (_: Exception) { RealtimeTargetCheckResult.Rejected(getString(R.string.recording_target_check_error)) }
            if (result is RealtimeTargetCheckResult.Rejected) {
                result.credentialError?.let { ForwardingRoutes.recordRejectedCredential(this, token, it) }
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                workStatus = null
                render()
                when (result) {
                    is RealtimeTargetCheckResult.Rejected -> message(result.reason)
                    is RealtimeTargetCheckResult.Verified -> confirmTarget(result.target, token, revision)
                }
            }
        }
    }

    private fun confirmTarget(target: RealtimeTarget, token: String, revision: Long) {
        val destination = target.homeDisplayAddress()
        AlertDialog.Builder(this).setTitle(R.string.recording_target_review_title)
            .setMessage(forwardingTargetDetails(target))
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(R.string.recording_target_save) { _, _ ->
                when {
                    historyLocked() || tokenDraftChanged() || HistoricalRecordingSettings.revision(this) != revision ->
                        message(getString(R.string.recording_target_stale))
                    !HistoricalRecordingSettings.saveTarget(this, target, token, revision) ->
                        message(getString(R.string.recording_target_save_failed))
                    else -> address.setText(destination)
                }
                render()
            }.show()
    }

    private fun addressMatches(saved: HistoricalRecordingSettings.Destination?): Boolean {
        val entered = normalizeHomeRealtimeTarget(address.text.toString()) ?: return false
        return saved != null && (entered == saved.id || entered == normalizeHomeRealtimeTarget(saved.address))
    }

    private fun removeFolder() {
        val folders = RecordingFolders.folders(this)
        if (folders.isEmpty()) return
        AlertDialog.Builder(this).setTitle(R.string.recording_folder_remove_title)
            .setItems(folders.map(RecordingFolders::label).toTypedArray()) { _, index ->
                val tree = folders[index]
                when {
                    locked() -> message(getString(R.string.recording_folder_locked))
                    !RecordingFolders.remove(this, tree) -> message(getString(R.string.recording_folder_save_failed))
                    else -> message(getString(R.string.recording_folder_removed, RecordingFolders.label(tree)))
                }
                render()
            }.setNegativeButton(R.string.cancel_action, null).show()
    }

    private fun changeSource(origin: RecordingOrigin, checked: Boolean) {
        val next = RecordingSources.load(this).let { if (checked) it + origin else it - origin }
        when {
            historyLocked() -> Unit
            next.isEmpty() -> message(getString(R.string.sources_need_one))
            !RecordingSources.save(this, next) -> message(getString(R.string.sources_save_failed))
        }
        render()
    }

    private fun startDialog() {
        if (working || locked()) return
        if (tokenDraftChanged()) { message(getString(R.string.recording_token_unsaved)); return }
        if (!RecordingLibrary.granted(this)) { message(getString(R.string.recording_access_missing)); return }
        val sources = RecordingSources.load(this)
        if (sources.isEmpty()) { message(getString(R.string.sources_need_one)); return }
        val dest = try { HistoricalRecordingSettings.target(this) } catch (error: IllegalArgumentException) {
            message(error.message ?: getString(R.string.recording_recheck)); return
        }
        val saved = HistoricalRecordingSettings.savedDestination(this)
        if (!addressMatches(saved)) { message(getString(R.string.recording_confirm_draft)); return }
        if (pending != null) { message("请先点「核对发送结果」，确认上一条录音是否已收到。"); return }
        if (!SyncContinuity.canShowSyncNotification(this)) {
            if (Build.VERSION.SDK_INT >= 33 && !noticeAsked &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                noticeAsked = true
                notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else notificationHelp()
            return
        }
        val revision = HistoricalRecordingSettings.revision(this)
        showToken(false)
        hideKeyboard()
        workStatus = R.string.recording_inventory_loading
        render()
        io.execute {
            val inventory = runCatching { RecordingLibrary.historicalInventory(this, sources, previewOnly = true) }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                workStatus = null
                render()
                inventory.onSuccess {
                    if (it.counts.values.all { count -> count == 0 }) message(getString(R.string.recording_inventory_empty))
                    else chooseFiles(sources, dest, revision, it)
                }
                    .onFailure { message(getString(R.string.recording_inventory_error)) }
            }
        }
    }

    private fun chooseFiles(sources: Set<RecordingOrigin>, dest: String, revision: Long, inventory: HistoricalRecordingInventory) {
        val choices = inventory.choices
        val labels = choices.map {
            val size = if (it.size >= 0) android.text.format.Formatter.formatFileSize(this, it.size) else "大小未知"
            val date = if (it.modified > 0) java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it.modified)) else "日期未知"
            "${it.name}\n${originLabel(it.origin)} · ${it.volume} · $size · $date"
        }.toTypedArray()
        val ids = mutableSetOf<String>()
        val dialog = AlertDialog.Builder(this).setTitle(R.string.recording_choose_files)
            .setMultiChoiceItems(labels, BooleanArray(labels.size)) { dialog, position, checked ->
                if (checked) ids.add(choices[position].id) else ids.remove(choices[position].id)
                (dialog as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = ids.isNotEmpty()
            }.setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(R.string.recording_review_selection) { _, _ ->
                workStatus = R.string.recording_fingerprint_loading
                render()
                io.execute {
                    val selected = runCatching { inventory.select(this, ids, false) }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        workStatus = null
                        render()
                        selected.onSuccess { confirmStart(sources, dest, revision, it) }.onFailure { e ->
                            message(if (e is RecordingProblem) e.message.orEmpty() else getString(R.string.recording_inventory_error))
                        }
                    }
                }
            }.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
    }

    private fun confirmStart(sources: Set<RecordingOrigin>, dest: String, revision: Long, inventory: HistoricalRecordingInventory) {
        val summary = RecordingOrigin.entries.filter { it in sources }
            .joinToString("、") { getString(R.string.recording_source_count, originLabel(it), inventory.counts[it] ?: 0) }
        val saved = HistoricalRecordingSettings.savedDestination(this)?.takeIf { it.id == dest }
        val onlineOnly = CheckBox(this).apply { setText(R.string.recording_offline_policy) }
        AlertDialog.Builder(this).setTitle(R.string.recording_start_title)
            .setMessage(getString(R.string.recording_start_summary, summary,
                forwardingTargetLabel(saved?.address, dest, saved?.title)))
            .setView(onlineOnly)
            .setNegativeButton(R.string.cancel_action, null).setPositiveButton(R.string.recording_start) { _, _ ->
                if (locked() || !RecordingLibrary.granted(this) || RecordingSources.load(this) != sources || tokenDraftChanged() ||
                    HistoricalRecordingSettings.revision(this) != revision || !addressMatches(saved) ||
                    runCatching { HistoricalRecordingSettings.target(this) }.getOrNull() != dest) {
                    message(getString(R.string.recording_config_changed))
                    return@setPositiveButton
                }
                startInventory(inventory.withOfflinePolicy(onlineOnly.isChecked), dest, revision)
            }.show()
    }

    private fun startInventory(inventory: HistoricalRecordingInventory, dest: String, revision: Long) {
        workStatus = R.string.recording_starting
        render()
        io.execute {
            val result = runCatching {
                RecordingService.startHistory(this, inventory, expectedTarget = dest, expectedRevision = revision)
            }
            if (result.isSuccess) releaseLegacyFolder()
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                workStatus = null
                render()
                result.onFailure { error ->
                    val explanation = when (error) {
                        is RecordingProblem, is IllegalArgumentException -> error.message
                        else -> null
                    }
                    message(explanation ?: getString(R.string.recording_start_error))
                }
            }
        }
    }

    private fun originLabel(origin: RecordingOrigin) = getString(when (origin) {
        RecordingOrigin.CALL -> R.string.recording_origin_call
        RecordingOrigin.CHAT -> R.string.recording_origin_chat
        RecordingOrigin.RECORDER -> R.string.recording_origin_recorder
        RecordingOrigin.DOWNLOAD -> R.string.recording_origin_download
        RecordingOrigin.OTHER -> R.string.recording_origin_other
    })

    /** 旧版保存的单个文件夹授权已不再使用，开启新方式时归还给系统。 */
    private fun releaseLegacyFolder() {
        val tree = prefs.getString("tree", null)?.let(Uri::parse) ?: return
        try {
            contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) { /* 授权可能已被系统撤回 */ }
        prefs.edit().remove("tree").apply()
    }

    private fun notificationHelp() {
        AlertDialog.Builder(this).setMessage("请在系统设置中打开本应用及「相册同步」频道的通知，以便查看和暂停后台录音同步。")
            .setNegativeButton("取消", null).setPositiveButton("打开设置") { _, _ ->
                startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            }.show()
    }

    private fun render() {
        val running = prefs.contains("session")
        val homeActive = HomeRecordingSync.isActive(this)
        val editable = !historyLocked() && !working
        val saved = HistoricalRecordingSettings.savedDestination(this)
        val enteredAddress = address.text.toString().trim()
        val enteredToken = tokenInput.text.toString().trim()
        val tokenChanged = tokenDraftChanged()
        val tokenRejection = ForwardingRoutes.credentialRejection(this, enteredToken)
        val validTokenFormat = runCatching { SyncConfig.validateToken(enteredToken) }.isSuccess
        val tokenFeedback = when {
            tokenRejection != null -> tokenRejection
            enteredToken.isEmpty() -> getString(R.string.recording_need_token)
            !validTokenFormat -> getString(R.string.token_field_invalid)
            tokenChanged -> getString(R.string.recording_token_unsaved)
            else -> getString(R.string.token_field_valid_saved)
        }
        label(R.id.recordingTokenStatus).renderFieldFeedback(tokenFeedback,
            if (validTokenFormat && tokenRejection == null) FieldFeedback.INFO else FieldFeedback.ERROR)
        val granted = RecordingLibrary.granted(this)
        label(R.id.recordingPath).display(getString(if (granted) R.string.recording_access_granted else R.string.recording_access_missing))
        button(R.id.recordingFolder).isVisible = !granted
        val folders = RecordingFolders.folders(this)
        label(R.id.recordingFolders).display(if (folders.isEmpty()) getString(R.string.recording_folders_none)
            else getString(R.string.recording_folders_list, folders.joinToString("\n") { "• " + RecordingFolders.label(it) }))
        button(R.id.recordingFolderAdd).isEnabled = editable && !homeActive
        button(R.id.recordingFolderRemove).isVisible = folders.isNotEmpty()
        button(R.id.recordingFolderRemove).isEnabled = editable && !homeActive
        val sources = RecordingSources.load(this)
        sourceBoxes.forEach { (origin, box) ->
            box.isChecked = origin in sources
            box.isEnabled = editable
        }
        val feedback = label(R.id.recordingVerified)
        when {
            workStatus == R.string.recording_checking -> feedback.renderFieldFeedback(getString(R.string.recording_checking))
            enteredAddress.isEmpty() && saved == null -> feedback.renderFieldFeedback(getString(R.string.recording_empty_target))
            enteredAddress.isEmpty() -> feedback.renderFieldFeedback(getString(R.string.recording_clear_draft), FieldFeedback.ERROR)
            normalizeHomeRealtimeTarget(enteredAddress) == null ->
                feedback.renderFieldFeedback(getString(R.string.recording_invalid_target), FieldFeedback.ERROR)
            !addressMatches(saved) -> feedback.renderFieldFeedback(getString(R.string.recording_confirm_draft))
            !tokenChanged && saved != null && runCatching { HistoricalRecordingSettings.target(this) }.isSuccess ->
                feedback.renderFieldFeedback(getString(R.string.recording_verified_target,
                    forwardingTargetLabel(saved.address, saved.id, saved.title)), FieldFeedback.SUCCESS)
            else -> feedback.renderFieldFeedback(getString(R.string.recording_recheck), FieldFeedback.ERROR)
        }
        tokenInput.isEnabled = editable
        tokenEye.isEnabled = editable && enteredToken.isNotEmpty()
        button(R.id.recordingSaveToken).isEnabled = editable && tokenChanged && enteredToken.isNotEmpty()
        address.isEnabled = editable
        button(R.id.recordingVerify).isEnabled = editable
        button(R.id.recordingToggle).isEnabled = running || (editable && !homeActive)
        button(R.id.recordingToggle).display(getString(if (running) R.string.recording_pause else R.string.recording_start))
        val operation = workStatus?.takeUnless { it == R.string.recording_checking }
        label(R.id.recordingStatus).display(when {
            running -> RecordingService.progress.ifBlank { getString(R.string.recording_starting) }
            homeActive -> getString(R.string.recording_home_active)
            operation != null -> getString(operation)
            else -> prefs.getString("status", getString(R.string.recording_not_started)).orEmpty()
        })
        button(R.id.recordingResolve).isEnabled = editable
        button(R.id.recordingRetry).isEnabled = editable
    }

    private fun readLog() {
        if (reading || working) return
        reading = true
        val review = requestedPending
        requestedPending = null
        io.execute {
            val result = runCatching {
                RecordingJournal(this).use {
                    val held = if (review == null) it.pending() else it.pending(review.first, review.second)
                    Triple(held, it.recent(), it.hasFailures())
                }
            }
            runOnUiThread {
                reading = false
                if (isDestroyed || isFinishing) return@runOnUiThread
                result.onSuccess { (held, rows, failed) ->
                    pending = held
                    button(R.id.recordingResolve).isVisible = held != null
                    button(R.id.recordingRetry).isVisible = failed
                    val log = if (rows.isEmpty()) "还没有录音同步记录。" else rows.joinToString("\n") {
                        val state = when (it.state) {
                            "sent" -> "已同步"
                            "skip" -> "已跳过"
                            "legacy_reviewed" -> "旧回执已转入核对"
                            "legacy_duplicate" -> "旧版去重记录"
                            "pending" -> "待核对"
                            "retry" -> "待重试"
                            "changed" -> "需重新确认"
                            else -> "失败"
                        }
                        "$state · ${it.name} · ${savedForwardingTargetLabel(it.target)}  ${it.detail}".trimEnd()
                    }
                    label(R.id.recordingLog).display(log)
                    if (review != null) {
                        when {
                            held == null -> message(getString(R.string.recording_pending_unavailable))
                            locked() -> message(getString(R.string.recording_pending_pause_first))
                            else -> reviewPending(held)
                        }
                    }
                }.onFailure { label(R.id.recordingLog).display("无法读取记录，请检查可用空间。") }
            }
        }
    }

    private fun updateJournal(block: (RecordingJournal) -> Unit) {
        if (locked()) return
        io.execute {
            val result = runCatching { RecordingJournal(this).use(block) }
            runOnUiThread {
                if (!isDestroyed && !isFinishing) {
                    if (result.isFailure) message("记录未保存，请重试。")
                    readLog()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (prefs.contains("session") && RecordingService.activeSession == null) RecordingService.resume(this)
        poll.run()
    }
    override fun onPause() {
        showToken(false)
        main.removeCallbacks(poll)
        super.onPause()
    }
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        GlassWindowHelper.dismissKeyboardOnOutsideTap(this, ev)
        return super.dispatchTouchEvent(ev)
    }
    override fun onDestroy() { io.shutdownNow(); super.onDestroy() }

    companion object {
        private const val PENDING_ID = "recording_pending_id"
        private const val PENDING_TARGET = "recording_pending_target"

        fun pendingIntent(context: Context, receipt: RecordingReceipt) = Intent(context, RecordingActivity::class.java)
            .putExtra(PENDING_ID, receipt.id).putExtra(PENDING_TARGET, receipt.target)
    }
}
