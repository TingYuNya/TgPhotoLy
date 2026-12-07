package com.local.tgphotosync

import android.content.Context
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import android.widget.Toast

internal fun liveRouteEditBlocked(context: Context): Boolean {
    val state = SyncService.snapshot
    return (state.running && state.mode != SyncMode.HISTORY_ONLY) || HomeRecordingSync.isActive(context)
}

private fun sourceFeedback(root: View, message: Int, tone: FieldFeedback) {
    val feedback = root.findViewById<TextView>(R.id.tvRealtimeSourcesStatus)
    if (feedback != null) feedback.renderFieldFeedback(root.context.getString(message), tone)
    else if (tone == FieldFeedback.ERROR) Toast.makeText(root.context, message, Toast.LENGTH_SHORT).show()
}

private fun CheckBox.applyChipText(baseLabel: CharSequence, checked: Boolean, chipStyle: Boolean) {
    if (!chipStyle) return
    val target = if (checked) "✓ $baseLabel" else baseLabel.toString()
    if (text.toString() != target) text = target
}

internal class RealtimePhotoSourceControls(
    private val root: View,
    private val slot: LiveRouteSlot = LiveRouteSlot.FIRST,
    private val onChange: () -> Unit = {},
    private val chipStyle: Boolean = false
) {
    private val context = root.context
    private val boxes = mapOf(
        PhotoOrigin.CAMERA to root.findViewById<CheckBox>(R.id.cbRealtimeSourceCamera),
        PhotoOrigin.SCREENSHOT to root.findViewById<CheckBox>(R.id.cbRealtimeSourceScreenshot),
        PhotoOrigin.DOWNLOAD to root.findViewById<CheckBox>(R.id.cbRealtimeSourceDownload),
        PhotoOrigin.OTHER to root.findViewById<CheckBox>(R.id.cbRealtimeSourceOther)
    )
    private val baseLabels = boxes.mapValues { (_, box) -> box.text.toString() }

    init {
        boxes.forEach { (origin, box) -> box.setOnClickListener { changeSource(origin, box.isChecked) } }
    }

    fun reload() {
        val saved = LiveForwardRoutes.photoSources(context, slot)
        boxes.forEach { (origin, box) ->
            val selected = origin in saved
            box.isChecked = selected
            box.applyChipText(baseLabels.getValue(origin), selected, chipStyle)
        }
    }

    private fun changeSource(origin: PhotoOrigin, checked: Boolean) {
        val saved = LiveForwardRoutes.photoSources(context, slot)
        val next = if (checked) saved + origin else saved - origin
        val error = when {
            liveRouteEditBlocked(context) -> R.string.live_route_edit_while_running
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
}

internal class HomeRecordingSourceControls(
    private val root: View,
    private val slot: LiveRouteSlot = LiveRouteSlot.FIRST,
    private val onChange: () -> Unit = {},
    private val chipStyle: Boolean = false
) {
    private val context = root.context
    private val boxes = mapOf(
        HomeRecordingOrigin.CALL to root.findViewById<CheckBox>(R.id.cbHomeRecordingCall),
        HomeRecordingOrigin.QQ to root.findViewById<CheckBox>(R.id.cbHomeRecordingQq),
        HomeRecordingOrigin.WECHAT to root.findViewById<CheckBox>(R.id.cbHomeRecordingWechat),
        HomeRecordingOrigin.RECORDER to root.findViewById<CheckBox>(R.id.cbHomeRecordingRecorder),
        HomeRecordingOrigin.OTHER to root.findViewById<CheckBox>(R.id.cbHomeRecordingOther)
    )
    private val baseLabels = boxes.mapValues { (_, box) -> box.text.toString() }

    init {
        boxes.forEach { (origin, box) ->
            box.setOnClickListener { changeSource(origin, box.isChecked) }
        }
    }

    fun reload() {
        val saved = LiveForwardRoutes.recordingSources(context, slot)
        boxes.forEach { (origin, box) ->
            val selected = origin in saved
            box.isChecked = selected
            box.applyChipText(baseLabels.getValue(origin), selected, chipStyle)
        }
    }

    private fun changeSource(origin: HomeRecordingOrigin, checked: Boolean) {
        val saved = LiveForwardRoutes.recordingSources(context, slot)
        val next = if (checked) saved + origin else saved - origin
        val error = when {
            liveRouteEditBlocked(context) -> R.string.live_route_edit_while_running
            !LiveForwardRoutes.setRecordingSources(context, slot, next) -> R.string.sources_save_failed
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
}
