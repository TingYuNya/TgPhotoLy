package com.local.tgphotosync

import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal fun bindLiveRouteSettings(
    activity: AppCompatActivity,
    root: View,
    hasUnsavedTokenDraft: () -> Boolean = { false },
    executor: ExecutorService? = null,
    onSaved: () -> Unit
): Map<LiveRouteSlot, HomeRealtimeTargetControl> {
    return mapOf(
        LiveRouteSlot.FIRST to HomeRealtimeTargetControl(activity, root.findViewById(R.id.realtimeTargetCard),
            LiveRouteSlot.FIRST, hasUnsavedTokenDraft, onSaved, executor),
        LiveRouteSlot.SECOND to HomeRealtimeTargetControl(activity, root.findViewById(R.id.secondRealtimeTargetCard),
            LiveRouteSlot.SECOND, hasUnsavedTokenDraft, onSaved, executor)
    )
}

internal class RealtimeSettingsActivity : AppCompatActivity() {
    private val worker: ExecutorService = ThreadPoolExecutor(
        1,
        1,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue()
    ) { runnable ->
        Thread(runnable, "TgPhotoLy-realtime-settings").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }
    private lateinit var routes: Map<LiveRouteSlot, HomeRealtimeTargetControl>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Appearance.applyThemeOverlay(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(false)
        setContentView(R.layout.activity_realtime_settings)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            findViewById<View>(android.R.id.content).importantForContentCapture =
                View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        GlassWindowHelper.enableEdgeToEdge(this)
        bindPageNavigation(R.id.btnRealtimeBack, R.id.realtimeScrollContent)
        routes = bindLiveRouteSettings(this, findViewById(R.id.realtimeRouteCards), executor = worker) {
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
        worker.shutdownNow()
        super.onDestroy()
    }
}
