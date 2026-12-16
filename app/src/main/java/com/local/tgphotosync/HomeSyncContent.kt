package com.local.tgphotosync

import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal fun liveRouteEditBlocked(): Boolean {
    val state = SyncService.snapshot
    return state.running && state.mode != SyncMode.HISTORY_ONLY
}

private fun sourceFeedback(root: View, message: Int, tone: FieldFeedback) {
    val feedback = root.findViewById<TextView>(R.id.tvRealtimeSourcesStatus)
    if (feedback != null) feedback.renderFieldFeedback(root.context.getString(message), tone)
    else if (tone == FieldFeedback.ERROR) Toast.makeText(root.context, message, Toast.LENGTH_SHORT).show()
}

internal class RealtimePhotoSourceControls(
    private val root: View,
    private val slot: LiveRouteSlot = LiveRouteSlot.FIRST,
    private val onChange: () -> Unit = {},
    executor: Executor? = null
) {
    private val executor: Executor = executor ?: defaultDbExecutor
    private val context = root.context
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val boxes = mapOf(
        PhotoOrigin.CAMERA to root.findViewById<CheckBox>(R.id.cbRealtimeSourceCamera),
        PhotoOrigin.SCREENSHOT to root.findViewById<CheckBox>(R.id.cbRealtimeSourceScreenshot),
        PhotoOrigin.DOWNLOAD to root.findViewById<CheckBox>(R.id.cbRealtimeSourceDownload),
        PhotoOrigin.OTHER to root.findViewById<CheckBox>(R.id.cbRealtimeSourceOther)
    )

    // 录音来源与照片来源分开保存；只有主页显示录音状态行与授权快捷入口。
    private val recordingBox: CheckBox? = root.findViewById(R.id.cbRealtimeSourceRecording)
    private val recordingStatus: TextView? = root.findViewById(R.id.tvRecordingSourceStatus)
    private val recordingGuideButton: View? = root.findViewById(R.id.btnHomeRecordingGuide)
    private val loadingSummary = AtomicBoolean(false)
    @Volatile private var cachedRecordingSent = 0

    init {
        boxes.forEach { (origin, box) -> box.setOnClickListener { changeSource(origin, box.isChecked) } }
        recordingBox?.setOnClickListener { changeRecording(recordingBox.isChecked) }
        recordingStatus?.setOnClickListener {
            if (RecordingAccess.state(context) != RecordingAccessState.READY) openRecordingGuide()
        }
        recordingGuideButton?.setOnClickListener { openRecordingGuide() }
    }

    fun reload() {
        val saved = LiveForwardRoutes.photoSources(context, slot)
        boxes.forEach { (origin, box) -> box.isChecked = origin in saved }
        recordingBox?.isChecked = RecordingAccess.enabled(context, slot)
        renderRecordingStatus(refreshDb = true)
    }

    private fun openRecordingGuide() {
        context.startActivity(RecordingAccessActivity.intent(context, slot))
    }

    private fun changeRecording(checked: Boolean) {
        // 未授权或授权失效时先进入引导页，授权成功后由引导页开启录音来源。
        if (checked && RecordingAccess.state(context) != RecordingAccessState.READY) {
            reload()
            openRecordingGuide()
            return
        }
        val saved = RecordingAccess.setEnabled(context, slot, checked)
        reload()
        if (!saved) {
            sourceFeedback(root, R.string.sources_save_failed, FieldFeedback.ERROR)
            return
        }
        sourceFeedback(root, R.string.realtime_sources_saved, FieldFeedback.SUCCESS)
        onChange()
    }

    private fun renderRecordingStatus(refreshDb: Boolean) {
        val view = recordingStatus ?: return
        val enabled = RecordingAccess.anyEnabled(context)
        val state = RecordingAccess.state(context)
        val problem = RecordingRelay.status
        val sent = cachedRecordingSent
        val text = when {
            !enabled -> null
            state != RecordingAccessState.READY -> context.getString(R.string.recording_status_lost)
            problem != null -> context.getString(R.string.recording_status_problem, problem)
            RecordingRelay.backlog > 0 -> context.getString(R.string.recording_status_backfill, sent, RecordingRelay.backlog)
            else -> context.getString(R.string.recording_status_ready, sent)
        }
        view.isVisible = text != null
        if (text != null && view.text.toString() != text) view.text = text
        view.setTextColor(context.getColor(if (enabled && state != RecordingAccessState.READY) R.color.app_danger else R.color.app_muted))

        if (refreshDb && enabled && state == RecordingAccessState.READY && problem == null) {
            refreshRecordingSummaryAsync()
        }
    }

    private fun refreshRecordingSummaryAsync() {
        if (!loadingSummary.compareAndSet(false, true)) return
        executor.execute {
            val latestSent = runCatching { SyncDbHelper.shared(appContext).recordingSummary().sent }.getOrNull()
            mainHandler.post {
                loadingSummary.set(false)
                if (latestSent != null && latestSent != cachedRecordingSent) {
                    cachedRecordingSent = latestSent
                    if (root.isAttachedToWindow) renderRecordingStatus(refreshDb = false)
                }
            }
        }
    }

    private fun changeSource(origin: PhotoOrigin, checked: Boolean) {
        val saved = LiveForwardRoutes.photoSources(context, slot)
        val next = if (checked) saved + origin else saved - origin
        val error = when {
            liveRouteEditBlocked() -> R.string.live_route_edit_while_running
            !LiveForwardRoutes.setPhotoSources(context, slot, next) -> R.string.sources_save_failed
            else -> null
        }
        reload()
        if (error != null) {
            sourceFeedback(root, error, FieldFeedback.ERROR)
            return
        }
        sourceFeedback(root, R.string.realtime_sources_saved, FieldFeedback.SUCCESS)
        onChange()
    }

    private companion object {
        val defaultDbExecutor: Executor by lazy {
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "TgPhotoLy-home-sources").apply { isDaemon = true }
            }
        }
    }
}
