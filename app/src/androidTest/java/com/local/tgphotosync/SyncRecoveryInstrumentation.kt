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
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        scenario = arguments?.getString("case")
        fixturePrefix = arguments?.getString("fixture")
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
                    check(db.version == 18)
                    check(db.rawQuery("SELECT status FROM media_records WHERE media_id='upgrade-audit-old'", null)
                        .use { it.moveToFirst() && it.getString(0) == "ok" })
                    check(db.rawQuery("SELECT numeric_target FROM pending_delivery WHERE media_id='upgrade-audit-pending'", null)
                        .use { it.moveToFirst() && it.getInt(0) == 1 })
                }
                output.putString("installed_upgrade", "PASS")
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario in setOf("recording-authorization", "recording-stop-arm", "recording-stop-verify",
                    "gallery-review", "recording-audit", "recording-folders", "recording-folder-probe")) {
                when (scenario) {
                    "recording-authorization" -> checkRecordingAuthorization(targetContext, output)
                    "recording-stop-arm", "recording-stop-verify" ->
                        checkRecordingSystemStop(targetContext, output, arm = scenario == "recording-stop-arm")
                    "gallery-review" -> {
                        runGalleryReviewChecks(targetContext)
                        output.putString("gallery_review", "PASS")
                    }
                    "recording-audit" -> {
                        val isolated = RecoveryTestContext(targetContext)
                        try { checkRecordingAudit(isolated, output) } finally { isolated.cleanUp() }
                    }
                    // 手工验收用：只读报告真实授权文件夹里识别到的录音，不发送、不修改。
                    "recording-folder-probe" -> output.putString("recording_folder_probe",
                        RecordingFolders.folders(targetContext).joinToString { RecordingFolders.label(it) } + " → " +
                        RecordingLibrary.entries(targetContext).joinToString { e ->
                            "${e.file.name}:${e.origin}/${e.homeOrigin}:${if (RecordingLibrary.inFolder(e.file)) "文件夹" else "媒体库"}" })
                    "recording-folders" -> {
                        val isolated = RecoveryTestContext(targetContext)
                        try { checkRecordingFolders(isolated, output) } finally { isolated.cleanUp() }
                    }
                }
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
            if (scenario == "motion-photo-realtime") {
                checkRealtimeMotionPhoto(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "photo-attachment-privacy") {
                checkPhotoAttachmentPrivacy(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "realtime-sources") {
                checkRealtimeSources(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "realtime-sources-all" || scenario == "source-revocation") {
                checkRealtimeSourcesAll(this, output, revokeCamera = scenario == "source-revocation")
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "realtime-divider-rejected") {
                checkRealtimeDividerRejected(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "realtime-receipt-recovery") {
                checkRealtimeReceiptRecovery(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "gallery-item-retry") {
                checkGalleryItemRetry(this, output)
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
            if (scenario == "recording-pipeline") {
                checkRecordingPipeline(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "home-recording-live") {
                checkHomeRecordingLive(this, output)
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "historical-recording-config") {
                val isolated = RecoveryTestContext(targetContext)
                try { checkHistoricalRecordingConfig(isolated, output) } finally { isolated.cleanUp() }
                finish(Activity.RESULT_OK, output)
                return
            }
            if (scenario == "recording-parts") {
                val isolated = RecoveryTestContext(targetContext)
                try { checkRecordingParts(isolated, output) } finally { isolated.cleanUp() }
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
                "photo_target_ledger" to ::checkPhotoTargetLedger,
                "media_trace" to ::checkMediaTrace,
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
