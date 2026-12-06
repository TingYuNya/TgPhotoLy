package com.local.tgphotosync

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import java.io.File
import java.util.UUID

private fun recordingTestDevice(context: Context) {
    check(context.packageName.endsWith(".preview") && Build.HARDWARE == "ranchu" && Build.VERSION.SDK_INT >= 30)
    check(Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
}

internal fun checkRecordingAuthorization(context: Context, result: Bundle) {
    recordingTestDevice(context)
    val id = UUID.randomUUID().toString()
    val directory = File(context.cacheDir, "consent-$id")
    check(directory.mkdir())
    val fixture = object : ContextWrapper(context) {
        var failPause = false
        override fun getNoBackupFilesDir() = directory
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val real = super.getSharedPreferences("consent-${id}-$name", mode)
            if (!failPause || name != "recorder_sync") return real
            return object : SharedPreferences by real {
                override fun edit(): SharedPreferences.Editor {
                    val staged = real.edit()
                    // The production pause chains remove/putString/commit. None of its writes reach disk.
                    return object : SharedPreferences.Editor by staged {
                        override fun remove(key: String?): SharedPreferences.Editor = this
                        override fun putString(key: String?, value: String?): SharedPreferences.Editor = this
                        override fun commit() = false
                    }
                }
            }
        }
    }
    try {
        val token = "731055101:OnlyForOfflineConsent" + id.replace("-", "")
        val a = "-1000000000131"
        val b = "-1000000000132"
        check(ForwardingRoutes.saveBotToken(fixture, token, false))
        check(RealtimeSyncSettings.setTarget(fixture, a, token))
        check(LiveForwardRoutes.setRecordingSources(fixture, LiveRouteSlot.FIRST, setOf(HomeRecordingOrigin.QQ)))
        val prefs = RecordingSettings.prefs(fixture)
        val run = UUID.randomUUID().toString()
        val route = RecordingConsent.liveRoute(fixture)
        check(RecordingConsent.grant(fixture, run, prefs.edit().putString("home_session", run)
            .putInt("home_session_boot", SyncContinuity.bootCount(fixture)), route))
        check(HomeRecordingSync.mayRun(fixture, run))
        check(RealtimeSyncSettings.setTarget(fixture, b, token))
        check(RealtimeSyncSettings.setTarget(fixture, a, token))
        check(!HomeRecordingSync.mayRun(fixture, run) && HomeRecordingSync.session(fixture) == null)
        result.putString("recording_frozen_route", "PASS: changing A to B and back revoked the original run before service recovery")

        val history = UUID.randomUUID().toString()
        check(RecordingConsent.grant(fixture, history, prefs.edit().putString("session", history)))
        fixture.failPause = true
        check(!RecordingService.paused(fixture, "测试暂停"))
        fixture.failPause = false
        check(prefs.getString("session", null) == history) // fault really left the old job on disk
        check(!RecordingConsent.allowProcess(fixture, history) && directory.listFiles().orEmpty().isEmpty())
        check(RecordingService.paused(fixture, "清理测试"))
        result.putString("recording_failed_pause", "PASS: failed writes left the old session but revoked the process and removed its separate disk grant")

        val ticket = UUID.randomUUID().toString()
        check(RecordingConsent.mayRecoverExit(ticket, ApplicationExitInfo.REASON_LOW_MEMORY, ticket.toByteArray()))
        for (reason in listOf(ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_UNKNOWN, null))
            check(!RecordingConsent.mayRecoverExit(ticket, reason, ticket.toByteArray()))
        check(!RecordingConsent.mayRecoverExit(ticket, ApplicationExitInfo.REASON_LOW_MEMORY, id.toByteArray()))
        result.putString("recording_exit_policy", "PASS: only a matching OS memory-reclamation record can resume in the same boot")
    } finally {
        listOf("recorder_sync", "tg_realtime_sync", SyncConfig.PREFS_NAME).forEach {
            context.deleteSharedPreferences("consent-${id}-$it")
        }
        directory.deleteRecursively()
    }
}

/** The host runs stop-app while the arm invocation is still alive, then launches the verify invocation. */
internal fun checkRecordingSystemStop(context: Context, output: Bundle, arm: Boolean) {
    recordingTestDevice(context)
    val prefs = RecordingSettings.prefs(context)
    if (arm) {
        check(!prefs.contains("session") && HomeRecordingSync.session(context) == null)
        val run = UUID.randomUUID().toString()
        check(RecordingConsent.grant(context, run, prefs.edit().putString("session", run)))
        Thread.sleep(90_000)
        error("测试主机未在等待期间从系统停止应用")
    }
    val previous = context.getSystemService(ActivityManager::class.java)
        .getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()
    check(previous?.reason == ApplicationExitInfo.REASON_USER_REQUESTED) { "最近一次退出并非系统用户停止：${previous?.reason}" }
    val run = checkNotNull(prefs.getString("session", null))
    check(!RecordingConsent.allowProcess(context, run))
    RecordingService.resume(context)
    check(!prefs.contains("session") && RecordingService.activeSession == null)
    output.putString("recording_system_stop", "PASS: system stop reason observed, previous consent revoked, reopening did not launch the service")
}
