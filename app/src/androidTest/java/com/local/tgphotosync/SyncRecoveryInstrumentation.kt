package com.local.tgphotosync

import android.app.Activity
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.provider.Settings
import java.io.File
import java.util.UUID

/** 通过 am instrument 运行；所有 SQLite 和偏好文件使用本次测试的独立前缀。 */
class SyncRecoveryInstrumentation : Instrumentation() {
    private var scenario: String? = null
    private var fixturePrefix: String? = null
    private var screen: String? = null
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        scenario = arguments?.getString("case")
        fixturePrefix = arguments?.getString("fixture")
        screen = arguments?.getString("screen")
        start()
    }

    override fun onStart() {
        val output = Bundle()
        try {
            check(targetContext.packageName == "com.local.tgphotosync.preview")
            if (scenario == "live-forward-routes") {
                checkLiveForwardRoutes(targetContext, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "live-route-ui") {
                checkLiveRouteUi(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "home-transfer-alerts") {
                checkTransferAlerts(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "advanced-tools-handoff" || scenario == "advanced-tools-handoff-relaunch") {
                checkAdvancedToolsHandoff(this, output, relaunch = scenario == "advanced-tools-handoff-relaunch")
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "seed-retired-provider" || scenario == "retired-provider-cleanup") {
                checkRetiredProviderCleanup(targetContext, output, seed = scenario == "seed-retired-provider")
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "notice-denied" || scenario == "budget-timeout") {
                checkBackupStop(this, output, noNotice = scenario == "notice-denied")
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "verify-installed-upgrade") {
                check(android.os.Build.HARDWARE == "ranchu")
                SyncDbHelper(targetContext).use { store ->
                    val db = store.writableDatabase
                    check(db.version == 23)
                    check(db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='recording_deliveries'", null)
                        .use { it.moveToFirst() }) { "升级后缺少录音发送记录表" }
                    check(db.rawQuery("PRAGMA table_info(live_send_queue)", null).use { columns ->
                        generateSequence { if (columns.moveToNext()) columns.getString(1) else null }.any { it == "compress_deferred" }
                    }) { "升级后缺少压缩让路标记列" }
                    check(db.rawQuery("SELECT status FROM media_records WHERE media_id='upgrade-audit-old'", null)
                        .use { it.moveToFirst() && it.getString(0) == "ok" })
                    check(db.rawQuery("SELECT numeric_target FROM pending_delivery WHERE media_id='upgrade-audit-pending'", null)
                        .use { it.moveToFirst() && it.getInt(0) == 1 })
                }
                output.putString("installed_upgrade", "PASS")
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "launcher-icon") {
                checkLauncherIcon(targetContext, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "gallery-review") {
                runGalleryReviewChecks(targetContext)
                output.putString("gallery_review", "PASS")
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "security-boundaries") {
                val isolated = RecoveryTestContext(targetContext)
                try { checkSecurityBoundaries(isolated, output) } finally { isolated.cleanUp() }
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "network-health") {
                checkNetworkHealth(targetContext, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "telegram-routes") {
                val isolated = RecoveryTestContext(targetContext)
                try {
                    checkTelegramRoutes(isolated, output)
                } finally {
                    isolated.cleanUp()
                }
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "motion-photo") {
                val isolated = RecoveryTestContext(targetContext)
                try { checkMotionPhotos(isolated, context.assets, output) } finally { isolated.cleanUp() }
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "gallery-integrity-flow") {
                checkGalleryIntegrityFlow(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "gallery-integrity") {
                val isolated = RecoveryTestContext(targetContext)
                try { runGalleryIntegrityChecks(isolated, context.assets, output) } finally { isolated.cleanUp() }
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "motion-photo-realtime") {
                checkRealtimeMotionPhoto(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "photo-attachment-privacy") {
                checkGalleryRetryOriginal(output)
                checkPhotoAttachmentPrivacy(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "realtime-sources") {
                checkRealtimeSources(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario in setOf("realtime-sources-all", "source-revocation", "gallery-locked")) {
                checkRealtimeSourcesAll(this, output, revokeCamera = scenario == "source-revocation", locked = scenario == "gallery-locked")
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "open-screen") {
                // 手动查看页面用：打开指定页面停留一段时间以便截图，不在离线全套里。
                val screen = screen.orEmpty()
                check(screen in setOf("TdlibActivity", "RecordingAccessActivity", "ClashProxyActivity", "TelegramNetworkActivity"))
                startActivitySync(android.content.Intent(targetContext, Class.forName("com.local.tgphotosync.$screen"))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                Thread.sleep(20_000)
                output.putString("open_screen", "PASS: 已打开 $screen")
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "tdlib-engine") {
                checkTdlibEngine(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "clash-proxy") {
                checkClashProxy(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "recording-shizuku-live") {
                checkRecordingShizukuLive(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "recording-locked") {
                checkRecordingLocked(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "recording-sync") {
                checkRecordingSync(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "video-compress") {
                checkVideoCompress(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "realtime-divider-rejected") {
                checkRealtimeDividerRejected(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "realtime-receipt-recovery" || scenario == "bounded-live-retry") {
                checkRealtimeReceiptRecovery(this, output, exhaustRetry = scenario == "bounded-live-retry")
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "gallery-item-retry") {
                checkGalleryItemRetry(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "gallery-changed-after-timeout" || scenario == "gallery-changed-while-running") {
                checkRealtimeReceiptRecovery(this, output, changedOriginal = true,
                    changeWhileRunning = scenario == "gallery-changed-while-running")
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "history-wait-notice") {
                checkHistoryWaitNotice(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "dual-gallery-history" || scenario == "gallery-history-resume") {
                checkDualGalleryHistory(this, output, resumeHistory = scenario == "gallery-history-resume")
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "developer-upload-log") {
                val isolated = RecoveryTestContext(targetContext)
                try { checkDeveloperUploadLog(isolated, output) } finally { isolated.cleanUp() }
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "media-sources" || scenario == "receipt-diagnostics") {
                val isolated = RecoveryTestContext(targetContext)
                try {
                    if (scenario == "receipt-diagnostics") checkReceiptDiagnostics(isolated, output)
                    else checkMediaOrigins(isolated, output)
                } finally {
                    isolated.cleanUp()
                }
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "appearance") {
                checkAppearance(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "home-sync-counts") {
                checkHomeSyncCounts(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "history-year-routing") {
                checkHistoryTransfers(this, requireNotNull(fixturePrefix), output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario in setOf("realtime-pipeline", "realtime-without-notification", "realtime-locked")) {
                checkRealtimePipeline(this, output, scenario == "realtime-without-notification",
                    locked = scenario == "realtime-locked")
                finish(Activity.RESULT_OK, output)
                return
            }
            require(scenario == "default") { "请显式指定有效的离线测试场景，本次收到 $scenario" }
            val cases = listOf<Pair<String, (RecoveryTestContext) -> Unit>>(
                "queue" to ::checkQueueRecovery,
                "live_queue_storage" to ::checkLiveGalleryQueueStorage,
                "photo_target_ledger" to ::checkPhotoTargetLedger,
                "media_trace" to ::checkMediaTrace,
                "gallery_log_details" to ::checkGalleryLogDetails,
                "gallery" to ::checkGalleryRecovery,
                "boot" to ::checkDeferredBoot,
                "credentials" to ::checkCredentials,
                "history_years" to ::checkHistoryRoutes
            )
            for ((name, verify) in cases) {
                val isolated = RecoveryTestContext(targetContext)
                try {
                    verify(isolated)
                    output.putString(name, "PASS")
                } finally {
                    isolated.cleanUp()
                }
            }
            finish(Activity.RESULT_OK, output)
        } catch (problem: Throwable) {
            output.putString("failure", problem.stackTraceToString())
            finish(Activity.RESULT_CANCELED, output)
        }
    }

    private fun checkDeferredBoot(context: RecoveryTestContext) {
        val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
        check(boot > 0)
        val previousBoot = context.getSharedPreferences("tg_sync_background", Context.MODE_PRIVATE)
        check(previousBoot.edit().putBoolean("resume_after_reboot", true)
            .putInt("active_boot_count", boot - 1).putString("active_session_mode", "history_only").commit())
        val legacy = context.getSharedPreferences(SyncConfig.PREFS_NAME, Context.MODE_PRIVATE)
        check(legacy.edit().putString(SyncConfig.KEY_TOKEN, "1:" + UUID.randomUUID())
            .putString(SyncConfig.KEY_CHANNEL_MAP, "2025=-10010001").commit())
        SyncContinuity.ensureSyncNotificationChannel(context)
        SyncContinuity.tryResumeAfterBoot(context)
        check(context.starts == 1 && SyncContinuity.hasDeferredBoot(context))
        check(SyncContinuity.restoreMode(context) == SyncMode.HISTORY_ONLY)
        context.rejectStart = false
        SyncContinuity.retryDeferredBootFromForeground(context)
        check(context.starts == 2)
        check(SyncContinuity.recordStarted(context, SyncMode.HISTORY_ONLY))
        check(!SyncContinuity.hasDeferredBoot(context))
        check(SyncContinuity.recordPaused(context))
        SyncContinuity.retryDeferredBootFromForeground(context)
        check(!SyncContinuity.wasArmed(context) && context.starts == 2)
    }

    private fun checkCredentials(context: Context) {
        val token = "1:" + UUID.randomUUID()
        val replacement = "1:" + UUID.randomUUID()
        check(ForwardingRoutes.saveBotToken(context, token, history = false))
        val revision = ForwardingRoutes.credentialRevision(context, history = false)
        ForwardingRoutes.recordRejectedCredential(context, token)
        check(runCatching { ForwardingRoutes.usableToken(context, token) }.isFailure)
        check(ForwardingRoutes.saveBotToken(context, replacement, history = false))
        check(ForwardingRoutes.credentialRevision(context, history = false) > revision)
        check(ForwardingRoutes.usableToken(context, replacement) == replacement)
        // 令牌只以密文落盘；旧版明文在首次读取后被改写为密文。
        val prefs = context.getSharedPreferences(SyncConfig.PREFS_NAME, Context.MODE_PRIVATE)
        val sealed = prefs.getString(SyncConfig.KEY_TOKEN, null).orEmpty()
        check(BotTokenVault.isSealed(sealed) && replacement !in sealed && replacement.substringAfter(':') !in sealed)
        check(ForwardingRoutes.botToken(context) == replacement)
        val legacy = "1:" + UUID.randomUUID()
        check(prefs.edit().putString(SyncConfig.KEY_HISTORY_TOKEN, legacy).commit())
        check(ForwardingRoutes.historyBotToken(context) == legacy)
        val migrated = prefs.getString(SyncConfig.KEY_HISTORY_TOKEN, null).orEmpty()
        check(BotTokenVault.isSealed(migrated) && legacy.substringAfter(':') !in migrated)
        check(ForwardingRoutes.historyBotToken(context) == legacy)
        // 密文损坏时视为未设置，不崩溃。
        check(prefs.edit().putString(SyncConfig.KEY_HISTORY_TOKEN, "tgv1:AAAA").commit())
        check(ForwardingRoutes.historyBotToken(context) == "")
    }
}

internal class RecoveryTestContext(base: Context) : ContextWrapper(base) {
    private val prefix = "recovery-test-" + UUID.randomUUID() + "-"
    private val preferences = mutableSetOf<String>()
    private val databases = mutableSetOf<String>()
    var starts = 0
        private set
    var rejectStart = true

    override fun getApplicationContext(): Context = this
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        val scoped = prefix + name
        preferences.add(scoped)
        return baseContext.getSharedPreferences(scoped, mode)
    }

    private fun database(name: String): String = (prefix + name).also(databases::add)
    override fun getDatabasePath(name: String): File = baseContext.getDatabasePath(database(name))
    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
        baseContext.openOrCreateDatabase(database(name), mode, factory)
    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
        errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
        baseContext.openOrCreateDatabase(database(name), mode, factory, errorHandler)
    override fun deleteDatabase(name: String): Boolean = baseContext.deleteDatabase(database(name))
    override fun startForegroundService(service: Intent): ComponentName? {
        starts++
        if (rejectStart) throw IllegalStateException("模拟系统暂缓后台启动")
        return service.component
    }

    fun cleanUp() {
        preferences.forEach(baseContext::deleteSharedPreferences)
        databases.forEach(baseContext::deleteDatabase)
    }
}
