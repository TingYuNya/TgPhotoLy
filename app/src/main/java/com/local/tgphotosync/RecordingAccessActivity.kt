package com.local.tgphotosync

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import rikka.shizuku.Shizuku

/**
 * 录音授权引导页。用大白话分三步说明，系统文件夹页面预先定位到录音文件夹；
 * 选错时说明原因并可重选，成功后自动为对应接收窗口开启录音来源。
 */
internal class RecordingAccessActivity : AppCompatActivity() {
    companion object {
        private const val EXTRA_SLOT = "slot"

        fun intent(context: Context, slot: LiveRouteSlot): Intent =
            Intent(context, RecordingAccessActivity::class.java).putExtra(EXTRA_SLOT, slot.name)
    }

    private lateinit var slot: LiveRouteSlot
    private lateinit var status: TextView
    private lateinit var go: Button
    private lateinit var done: Button
    private lateinit var lockedSteps: TextView
    private lateinit var lockedStatus: TextView
    private lateinit var lockedAction: Button
    private lateinit var lockedOff: Button
    private val permissionResult = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code != LockedRecordings.PERMISSION_REQUEST) return@OnRequestPermissionResultListener
        runOnUiThread {
            if (result != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                lockedStatus.renderFieldFeedback(getString(R.string.locked_permission_denied), FieldFeedback.ERROR)
            }
            renderLocked()
        }
    }
    private val binderChanged = Shizuku.OnBinderReceivedListener { runOnUiThread { renderLocked() } }
    private val binderDead = Shizuku.OnBinderDeadListener { runOnUiThread { renderLocked() } }

    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val tree = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || tree == null) {
            show(getString(R.string.recording_access_cancelled), FieldFeedback.ERROR)
            return@registerForActivityResult
        }
        when (val choice = RecordingAccess.judge(tree)) {
            is RecordingAccess.Choice.Rejected -> show(choice.reason, FieldFeedback.ERROR)
            RecordingAccess.Choice.Recommended -> accept(tree)
            is RecordingAccess.Choice.Partial -> confirm(R.string.recording_access_partial_title,
                getString(R.string.recording_access_partial, choice.missing), tree)
            RecordingAccess.Choice.Unusual -> confirm(R.string.recording_access_unusual_title,
                getString(R.string.recording_access_unusual, RecordingAccess.label(tree)), tree)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Appearance.applyThemeOverlay(this)
        slot = intent.getStringExtra(EXTRA_SLOT)?.let { name -> LiveRouteSlot.entries.firstOrNull { it.name == name } }
            ?: LiveRouteSlot.FIRST
        setContentView(R.layout.activity_recording_access)
        GlassWindowHelper.enableEdgeToEdge(this)
        bindPageNavigation(R.id.btnRecordingAccessBack, R.id.recordingAccessScrollContent)
        status = findViewById(R.id.recordingAccessStatus)
        go = findViewById(R.id.btnRecordingAccessGo)
        done = findViewById(R.id.btnRecordingAccessDone)
        go.setOnClickListener { openPicker() }
        lockedSteps = findViewById(R.id.lockedSteps)
        lockedStatus = findViewById(R.id.lockedStatus)
        lockedAction = findViewById(R.id.btnLockedAction)
        lockedOff = findViewById(R.id.btnLockedOff)
        lockedAction.setOnClickListener { lockedNext() }
        lockedOff.setOnClickListener {
            LockedRecordings.setEnabled(this, false)
            lockedStatus.renderFieldFeedback(getString(R.string.locked_disabled), FieldFeedback.INFO)
            renderLocked()
        }
        Shizuku.addRequestPermissionResultListener(permissionResult)
        Shizuku.addBinderReceivedListener(binderChanged)
        Shizuku.addBinderDeadListener(binderDead)
        done.setOnClickListener {
            setResult(Activity.RESULT_OK)
            finish()
        }
        when (RecordingAccess.state(this)) {
            RecordingAccessState.READY -> {
                show(getString(R.string.recording_access_already, RecordingAccess.label(RecordingAccess.folder(this))),
                    FieldFeedback.SUCCESS)
                go.setText(R.string.recording_access_retry)
            }
            RecordingAccessState.LOST -> show(getString(R.string.recording_access_lost), FieldFeedback.ERROR)
            RecordingAccessState.NONE -> Unit
        }
    }

    override fun onResume() {
        super.onResume()
        renderLocked()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionResult)
        Shizuku.removeBinderReceivedListener(binderChanged)
        Shizuku.removeBinderDeadListener(binderDead)
        super.onDestroy()
    }

    /** 按 Shizuku 的准备情况显示当前这一步该做什么。 */
    private fun renderLocked() {
        if (isFinishing || isDestroyed) return
        val state = LockedRecordings.state(this)
        val enabled = LockedRecordings.enabled(this)
        val (steps, action) = when (state) {
            LockedRecordingState.NOT_INSTALLED -> R.string.locked_step_install to R.string.locked_action_install
            LockedRecordingState.NOT_RUNNING -> R.string.locked_step_start to R.string.locked_action_open
            LockedRecordingState.TOO_OLD -> R.string.locked_step_too_old to R.string.locked_action_install
            LockedRecordingState.NO_PERMISSION -> R.string.locked_step_permission to R.string.locked_action_permission
            LockedRecordingState.READY -> (if (enabled) R.string.locked_step_ready else R.string.locked_step_enable) to
                R.string.locked_action_enable
        }
        lockedSteps.setText(steps)
        lockedAction.setText(action)
        lockedAction.isVisible = !(state == LockedRecordingState.READY && enabled)
        lockedOff.isVisible = enabled
    }

    private fun lockedNext() {
        when (LockedRecordings.state(this)) {
            LockedRecordingState.NOT_INSTALLED, LockedRecordingState.TOO_OLD ->
                openExternal(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")))
            LockedRecordingState.NOT_RUNNING ->
                openExternal(packageManager.getLaunchIntentForPackage(LockedRecordings.SHIZUKU_PACKAGE))
            LockedRecordingState.NO_PERMISSION -> try {
                Shizuku.requestPermission(LockedRecordings.PERMISSION_REQUEST)
            } catch (_: RuntimeException) {
                renderLocked()
            }
            LockedRecordingState.READY -> {
                if (RecordingAccess.state(this) != RecordingAccessState.READY) {
                    lockedStatus.renderFieldFeedback(getString(R.string.locked_need_folder), FieldFeedback.ERROR)
                } else if (LockedRecordings.setEnabled(this, true)) {
                    lockedStatus.renderFieldFeedback(getString(R.string.locked_enabled), FieldFeedback.SUCCESS)
                }
                renderLocked()
            }
        }
    }

    private fun openExternal(target: Intent?) {
        try {
            startActivity(target ?: throw ActivityNotFoundException())
        } catch (_: ActivityNotFoundException) {
            lockedStatus.renderFieldFeedback(getString(R.string.locked_open_failed), FieldFeedback.ERROR)
        }
    }

    private fun openPicker() {
        try {
            picker.launch(RecordingAccess.pickerIntent())
        } catch (_: ActivityNotFoundException) {
            show(getString(R.string.recording_access_picker_missing), FieldFeedback.ERROR)
        }
    }

    private fun confirm(title: Int, message: String, tree: Uri) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setPositiveButton(R.string.recording_access_retry) { _, _ -> openPicker() }
            .setNegativeButton(R.string.recording_access_use_anyway) { _, _ -> accept(tree) }
            .show()
    }

    private fun accept(tree: Uri) {
        val problem = RecordingAccess.save(this, tree)
        if (problem != null) {
            show(problem, FieldFeedback.ERROR)
            go.setText(R.string.recording_access_retry)
            return
        }
        if (!RecordingAccess.setEnabled(this, slot, true)) {
            show(getString(R.string.sources_save_failed), FieldFeedback.ERROR)
            return
        }
        val ready = RealtimeSyncSettings.recordingTargets(this).isNotEmpty()
        show(getString(if (ready) R.string.recording_access_success else R.string.recording_access_success_no_target),
            FieldFeedback.SUCCESS)
        go.isVisible = false
        done.isVisible = true
    }

    private fun show(message: String, tone: FieldFeedback) {
        status.renderFieldFeedback(message, tone)
    }
}
