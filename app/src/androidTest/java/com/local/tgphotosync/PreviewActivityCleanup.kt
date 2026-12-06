package com.local.tgphotosync

import android.app.Activity
import android.app.Instrumentation
import android.os.SystemClock

/** Let the disposable task finish before instrumentation kills its hosting process. */
internal fun Instrumentation.finishPreviewTask(activity: Activity?) {
    if (activity == null) return
    runOnMainSync { if (!activity.isDestroyed) activity.finishAndRemoveTask() }
    val deadline = SystemClock.elapsedRealtime() + 10_000L
    while (true) {
        var destroyed = false
        runOnMainSync { destroyed = activity.isDestroyed }
        if (destroyed) return
        check(SystemClock.elapsedRealtime() < deadline) { "测试页面没有完成关闭" }
        SystemClock.sleep(50)
    }
}
