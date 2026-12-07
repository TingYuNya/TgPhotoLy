package com.local.tgphotosync

import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity

internal fun bindLiveRouteSettings(
    activity: AppCompatActivity,
    root: View,
    hasUnsavedTokenDraft: () -> Boolean = { false },
    onSaved: () -> Unit
): Map<LiveRouteSlot, HomeRealtimeTargetControl> {
    root.findViewById<View>(R.id.btnLiveRecordingCaptionSettings).setOnClickListener {
        RecordingCaptionSettings.show(activity)
    }
    return mapOf(
        LiveRouteSlot.FIRST to HomeRealtimeTargetControl(activity, root.findViewById(R.id.realtimeTargetCard),
            LiveRouteSlot.FIRST, hasUnsavedTokenDraft, onSaved),
        LiveRouteSlot.SECOND to HomeRealtimeTargetControl(activity, root.findViewById(R.id.secondRealtimeTargetCard),
            LiveRouteSlot.SECOND, hasUnsavedTokenDraft, onSaved)
    )
}

internal class RealtimeSettingsActivity : AppCompatActivity() {
    private lateinit var routes: Map<LiveRouteSlot, HomeRealtimeTargetControl>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(false)
        Appearance.applyThemeOverlay(this)
        setContentView(R.layout.activity_realtime_settings)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            findViewById<View>(android.R.id.content).importantForContentCapture =
                View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        GlassWindowHelper.enableEdgeToEdge(this)
        bindPageNavigation(R.id.btnRealtimeBack, R.id.realtimeScrollContent)
        routes = bindLiveRouteSettings(this, findViewById(R.id.realtimeRouteCards)) {
            routes.values.forEach { it.reload() }
        }
    }

    override fun onResume() {
        super.onResume()
        routes.values.forEach { it.reload() }
    }

    override fun onPause() {
        routes.values.forEach { it.cancel() }
        super.onPause()
    }

    override fun onDestroy() {
        routes.values.forEach { it.close() }
        super.onDestroy()
    }
}
