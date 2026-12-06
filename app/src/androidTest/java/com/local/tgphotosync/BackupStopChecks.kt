package com.local.tgphotosync

import android.app.Instrumentation
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings

/** 由离线模拟器控制通知授权，验证系统停用后不启动请求，保留不明回执。 */
internal fun checkBackupStop(test: Instrumentation, output: Bundle, noNotice: Boolean) {
    val ctx = test.targetContext
    check(Build.HARDWARE == "ranchu" && ctx.packageName.endsWith(".preview"))
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    SyncContinuity.ensureSyncNotificationChannel(ctx)
    check(SyncContinuity.canShowSyncNotification(ctx) != noNotice)
    val token = "42:OnlyForOfflineFixtureStopCheck"
    check(ForwardingRoutes.saveBotToken(ctx, token, history = false))
    check(RealtimeSyncSettings.setTarget(ctx, "-1000000123456", token))
    check(RealtimeSyncSettings.setEnabled(ctx, true))
    val requests = java.util.concurrent.atomic.AtomicInteger()
    interceptOfflineTelegram { _, _, _ -> requests.incrementAndGet() }
    val intent = Intent(ctx, SyncService::class.java).setAction(SyncService.ACTION_START_REALTIME)
    fun waitUntil(predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 15_000L
        while (!predicate()) {
            check(SystemClock.elapsedRealtime() < end) { SyncService.snapshot.displayStatus }
            Thread.sleep(60)
        }
    }
    SyncDbHelper(ctx).use { db ->
        val pending = db.beginPendingDelivery("audit-pending", "audit.jpg", "-1000000123456", "2026-01-01",
            false, LogMediaScope.REALTIME, numericTarget = true)
        try {
            ctx.startForegroundService(intent)
            if (noNotice) {
                waitUntil { SyncService.snapshot.status == ctx.getString(R.string.sync_notice_required) }
            } else {
                waitUntil { SyncService.snapshot.running && SyncService.snapshot.scanComplete }
                val field = SyncService::class.java.getDeclaredField("activeService").apply { isAccessible = true }
                val service = field.get(null) as BackupForegroundService
                test.runOnMainSync { service.onTimeout(1, 1) }
                waitUntil { !SyncService.snapshot.running }
            }
            check(!SyncService.snapshot.running && requests.get() == 0)
            check(db.readableDatabase.rawQuery("SELECT 1 FROM pending_delivery WHERE id=?",
                arrayOf(pending.toString())).use { it.moveToFirst() })
            check(SyncContinuity.restoreMode(ctx) == null)
            output.putString(if (noNotice) "notification_denied" else "service_timeout", "PASS")
        } finally {
            ctx.stopService(intent)
        }
    }
}
