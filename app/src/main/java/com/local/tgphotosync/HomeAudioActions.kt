package com.local.tgphotosync

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import java.util.concurrent.Executors

/** 主页只控制用户选定的新增录音。历史录音由原录音机页面显式开启。 */
internal class HomeAudioActions(
    private val activity: MainActivity,
    savedState: Bundle?,
    private val photoRunning: () -> Boolean,
    private val startSelected: () -> Unit,
    private val openRealtimeTarget: () -> Unit,
    private val refresh: () -> Unit
) {
    private var permissionRoute = savedState?.getString("homeAudioPermissionRoute")
    private var authorizedStart = savedState?.getString("homeAudioAuthorizedStart")
    private var receipt: RecordingReceipt? = null
    private var pendingTargets = emptySet<String>()
    private var receiptLookupRunning = false
    private var nextReceiptLookup = 0L
    private var afterReceiptLookup: ((RecordingReceipt?) -> Unit)? = null
    private val permission = activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val route = permissionRoute ?: return@registerForActivityResult
        permissionRoute = null
        proceed(askPermission = false, expectedRoute = route)
        refresh()
    }

    fun saveState(out: Bundle) {
        out.putString("homeAudioPermissionRoute", permissionRoute)
        out.putString("homeAudioAuthorizedStart", authorizedStart)
    }
    fun awaitingPermission() = permissionRoute != null || afterReceiptLookup != null

    fun prepareStart() {
        authorizedStart = null
        readReceipt { waiting ->
            val targets = runCatching { LiveForwardRoutes.recordingSnapshot(activity).routes.keys }.getOrDefault(emptySet())
            if (waiting == null || targets.isNotEmpty() && targets.any { it !in pendingTargets })
                proceed(askPermission = true)
            else showReview(waiting)
        }
    }

    fun refreshPending() = readReceipt()

    fun hasPendingReceipt(): Boolean = receipt != null

    fun reviewPending(expected: RecordingReceipt? = null) {
        if (HomeRecordingSync.isActive(activity)) {
            notice("请先暂停实时录音，再核对发送结果。")
            return
        }
        if (expected == null) {
            readReceipt { waiting ->
                if (waiting == null) notice("没有待核对的实时录音。") else showReview(waiting)
            }
            return
        }
        io.execute {
            val result = runCatching {
                RecordingJournal(activity.applicationContext, live = true).use { it.pending(expected.id, expected.target) }
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                val waiting = result.getOrNull()
                when {
                    !HomeRecordingSync.canReview(activity) -> notice("请先暂停实时录音，再核对发送结果。")
                    result.isFailure -> notice("暂时无法读取录音发送记录，请稍后重试。")
                    waiting != expected -> notice("没有待核对的实时录音。")
                    else -> showReview(waiting)
                }
            }
        }
    }

    private fun readReceipt(after: ((RecordingReceipt?) -> Unit)? = null) {
        if (!HomeRecordingSync.canReview(activity)) {
            if (after != null && !HomeRecordingSync.isActive(activity)) notice("录音正在停止，请稍后再试。")
            return
        }
        if (after != null) {
            if (afterReceiptLookup != null) return
            afterReceiptLookup = after
        } else if (HomeRecordingSync.progress(activity) == null || SystemClock.elapsedRealtime() < nextReceiptLookup) {
            return
        }
        if (receiptLookupRunning) return
        receiptLookupRunning = true
        nextReceiptLookup = SystemClock.elapsedRealtime() + 1_500L
        io.execute {
            val before = HomeRecordingSync.progress(activity)
            val result = runCatching {
                RecordingJournal(activity, live = true).use {
                    HomeRecordingSync.refreshCount(activity, it)
                    it.pending() to it.pendingTargets()
                }
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                val next = afterReceiptLookup
                val previous = receipt
                afterReceiptLookup = null
                receiptLookupRunning = false
                if (HomeRecordingSync.canReview(activity)) {
                    result.onSuccess { (waiting, targets) ->
                        receipt = waiting
                        pendingTargets = targets
                        next?.invoke(waiting)
                    }.onFailure {
                        if (next != null) notice("暂时无法读取录音发送记录，请稍后重试。")
                    }
                }
                if (next != null || previous != receipt || before != HomeRecordingSync.progress(activity)) refresh()
            }
        }
    }

    private fun showReview(waiting: RecordingReceipt) {
        val kind = if (waiting.id.startsWith("part:")) "这个录音分片" else "这条录音"
        val target = activity.savedForwardingTargetLabel(waiting.target)
        AlertDialog.Builder(activity).setTitle("核对录音发送")
            .setMessage("请先到 Telegram 接收会话（$target）核对$kind：\n「${waiting.name}」\n\n如果会话里没有，选择「未收到」即可允许下次重试。")
            .setNeutralButton(R.string.cancel_action, null)
            .setNegativeButton("未收到") { _, _ -> resolve(waiting, received = false) }
            .setPositiveButton("已收到") { _, _ -> resolve(waiting, received = true) }
            .show()
    }

    private fun resolve(waiting: RecordingReceipt, received: Boolean) {
        io.execute {
            val saved = runCatching {
                synchronized(HomeRecordingSync) {
                    if (!HomeRecordingSync.canReview(activity)) return@synchronized false
                    RecordingJournal(activity, live = true).use { journal ->
                        if (journal.pending(waiting.id, waiting.target) != waiting) return@use false
                        journal.resolve(waiting.id, waiting.target, received)
                        HomeRecordingSync.refreshCount(activity, journal)
                        true
                    }
                }
            }.getOrDefault(false)
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (saved) {
                    receipt = null
                    notice(if (received) "已标记为收到。" else "已允许重试。再次开启实时同步后将继续发送。")
                } else notice("暂时无法保存核对结果，请重新核对后再试。")
                nextReceiptLookup = 0L
                refreshPending()
                refresh()
            }
        }
    }

    fun changeSource(origin: HomeRecordingOrigin, checked: Boolean) {
        val current = LiveForwardRoutes.recordingSources(activity, LiveRouteSlot.FIRST)
        save(if (checked) current + origin else current - origin)
        refresh()
    }

    private fun proceed(askPermission: Boolean, expectedRoute: String? = null) {
        if (permissionRoute != null) return
        SyncContinuity.ensureSyncNotificationChannel(activity)
        if (RecordingSettings.prefs(activity).contains("session")) {
            setup(R.string.home_audio_history_busy)
            return
        }
        val route = runCatching { RecordingConsent.liveRoute(activity) }.getOrNull()
        if (route == null) {
            AlertDialog.Builder(activity).setMessage(R.string.home_audio_target_needed)
                .setNegativeButton(R.string.cancel_action, null)
                .setPositiveButton(R.string.nav_settings) { _, _ -> openRealtimeTarget() }.show()
            return
        }
        if (expectedRoute != null && expectedRoute != route.key) {
            notice("录音方向或来源已变化，请重新确认后开启实时同步。")
            return
        }
        val missing = buildList {
            if (!RecordingLibrary.granted(activity)) add(RecordingLibrary.permission)
            if (Build.VERSION.SDK_INT >= 33 &&
                activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty() && askPermission) {
            permissionRoute = route.key
            permission.launch(missing.toTypedArray())
            return
        }
        if (missing.isNotEmpty() || !SyncContinuity.canShowSyncNotification(activity)) {
            val audioMissing = !RecordingLibrary.granted(activity)
            val intent = if (audioMissing) Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", activity.packageName, null))
            else Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, SyncService.CHANNEL)
            AlertDialog.Builder(activity)
                .setMessage(if (audioMissing) R.string.home_audio_access_needed else R.string.home_audio_notice_needed)
                .setNegativeButton(R.string.cancel_action, null)
                .setPositiveButton(R.string.nav_settings) { _, _ -> activity.startActivity(intent) }.show()
            return
        }
        authorizedStart = route.key
        startSelected()
    }

    private fun setup(reason: Int) {
        AlertDialog.Builder(activity).setMessage(reason)
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(R.string.home_audio_open_setup) { _, _ ->
                activity.startActivity(Intent(activity, RecordingActivity::class.java))
            }.show()
    }

    private fun save(next: Set<HomeRecordingOrigin>): Boolean =
        HomeRecordingSync.setSelected(activity, next).also {
            if (!it) Toast.makeText(activity, R.string.sources_save_failed, Toast.LENGTH_LONG).show()
        }

    fun start() {
        val route = authorizedStart ?: return
        authorizedStart = null
        perform { HomeRecordingSync.start(activity, route) }
    }
    fun stop() {
        if (HomeRecordingSync.isActive(activity)) perform { HomeRecordingSync.stop(activity) }
    }

    private fun perform(action: () -> Unit) {
        try {
            action()
        } catch (failure: RuntimeException) {
            Toast.makeText(activity, failure.localizedMessage ?: activity.getString(R.string.sync_start_unavailable),
                Toast.LENGTH_LONG).show()
        }
    }

    private fun notice(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()

    private companion object {
        val io = Executors.newSingleThreadExecutor()
    }
}
