package com.local.tgphotosync

import android.content.Context
import android.database.sqlite.SQLiteException
import java.util.UUID

internal enum class HomeRecordingOrigin { CALL, QQ, WECHAT, RECORDER, OTHER }

internal data class HomeRecordingProgress(val sessionId: String, val startedAtMs: Long, val sent: Int)

internal object HomeRecordingSync {
    private const val SESSION = "home_session"
    private const val SESSION_BOOT = "home_session_boot"
    private const val ROUTE = "home_recording_route"
    private const val STATUS = "home_status"
    private const val REQUESTED_AT = "home_requested_at"
    private const val COUNT_SESSION = "home_count_session"
    private const val COUNT_START = "home_count_start"
    private const val COUNT_FLOOR = "home_count_floor"
    private const val COUNT = "home_count"
    internal const val PAUSED = "实时录音已暂停。暂停期间新增的录音不会补发。暂停前尚未发现的录音可到历史录音页选择。"

    private data class Ready(val session: String, val markers: Map<HomeRecordingOrigin, String>)

    @Volatile private var ready: Ready? = null

    private fun markerKey(origin: HomeRecordingOrigin) = "home_source_${origin.name}"

    internal fun boundaryKey(origin: HomeRecordingOrigin) = "home_boundary_${origin.name}"

    internal fun session(context: Context): String? = RecordingSettings.prefs(context).getString(SESSION, null)

    internal fun markers(context: Context): Map<HomeRecordingOrigin, String> {
        val saved = RecordingSettings.prefs(context).all
        return HomeRecordingOrigin.entries.mapNotNull { origin ->
            (saved[markerKey(origin)] as? String)?.let { origin to it }
        }.toMap()
    }

    fun legacySelected(context: Context): Set<HomeRecordingOrigin> = markers(context).keys

    fun selected(context: Context): Set<HomeRecordingOrigin> =
        LiveForwardRoutes.recordingSources(context, LiveRouteSlot.FIRST) +
            LiveForwardRoutes.recordingSources(context, LiveRouteSlot.SECOND)

    fun setSelected(context: Context, sources: Set<HomeRecordingOrigin>): Boolean {
        val saved = LiveForwardRoutes.setRecordingSources(context, LiveRouteSlot.FIRST, sources)
        if (saved) settingsChanged(context)
        return saved
    }

    fun isActive(context: Context): Boolean = session(context) != null

    fun canReview(context: Context): Boolean = !isActive(context) && RecordingService.activeHomeSession == null

    fun progress(context: Context): HomeRecordingProgress? {
        val saved = RecordingSettings.prefs(context).all
        val active = saved[SESSION] as? String
        val counted = saved[COUNT_SESSION] as? String
        if (active != null && active != counted) {
            return HomeRecordingProgress(active, saved[REQUESTED_AT] as? Long ?: 0L, 0)
        }
        if (counted == null) return null
        return HomeRecordingProgress(counted, saved[COUNT_START] as? Long ?: 0L, saved[COUNT] as? Int ?: 0)
    }

    internal fun beginCounting(context: Context, run: String, journal: RecordingJournal, targets: Set<String>) {
        val prefs = RecordingSettings.prefs(context)
        if (prefs.getString(COUNT_SESSION, null) != run) {
            targets.forEach { journal.retryFailures(it) }
            val floor = journal.latestEventId()
            synchronized(this) {
                if (session(context) != run) throw InterruptedException()
                val startedAt = prefs.getLong(REQUESTED_AT, 0L).takeIf { it > 0 } ?: System.currentTimeMillis()
                if (!prefs.edit().putString(COUNT_SESSION, run).putLong(COUNT_START, startedAt)
                        .putLong(COUNT_FLOOR, floor).putInt(COUNT, 0).commit()) {
                    throw RecordingProblem("无法保存实时录音的本次进度，请检查手机剩余空间。")
                }
            }
        }
        refreshCount(context, journal)
    }

    internal fun refreshCount(context: Context, journal: RecordingJournal) {
        val prefs = RecordingSettings.prefs(context)
        val saved = prefs.all
        val counted = saved[COUNT_SESSION] as? String ?: return
        val floor = saved[COUNT_FLOOR] as? Long ?: return
        val count = try { journal.sentParentsAfter(floor) } catch (_: SQLiteException) { return }
        synchronized(this) {
            // The receipt log is durable. A concurrent recount may already have published a newer number.
            if (prefs.getString(COUNT_SESSION, null) == counted && count > prefs.getInt(COUNT, 0))
                prefs.edit().putInt(COUNT, count).apply()
        }
    }

    fun isReady(context: Context): Boolean {
        val run = session(context) ?: return false
        val current = ready ?: return false
        return current.session == run && current.markers == markers(context)
    }

    fun status(context: Context): String = if (isActive(context)) {
        if (!isReady(context)) "正在建立录音来源的新增范围，请稍候。"
        else RecordingService.progress.ifBlank { "正在监听新录音" }
    } else RecordingSettings.prefs(context).getString(STATUS, "").orEmpty()

    @Synchronized
    fun start(context: Context, expectedRoute: String? = null) {
        if (isActive(context)) return
        val prefs = RecordingSettings.prefs(context)
        require(!prefs.contains("session") && !RecordingService.historyStarting && RecordingService.activeSession == null) {
            "请先暂停录音机同步页里的任务，等它停止后再开启主页录音。"
        }
        require(selected(context).isNotEmpty()) { "请先勾选至少一种要实时同步的录音来源。" }
        require(RecordingLibrary.granted(context)) { "请先允许应用读取手机共享存储中的录音。" }
        val route = RecordingConsent.liveRoute(context)
        require(expectedRoute == null || expectedRoute == route.key) {
            "实时录音方向或来源已变化，请重新确认后开启。"
        }
        SyncContinuity.ensureSyncNotificationChannel(context)
        require(SyncContinuity.canShowSyncNotification(context)) { "请先允许同步通知，再开启主页实时录音。" }
        val run = UUID.randomUUID().toString()
        val boot = SyncContinuity.bootCount(context)
        check(boot >= 0) { "无法核对本次系统启动，请重试。" }
        val edit = prefs.edit()
        val before = markers(context)
        for (origin in HomeRecordingOrigin.entries) {
            if (origin in route.sources && origin !in before)
                edit.putString(markerKey(origin), UUID.randomUUID().toString())
            if (origin !in route.sources && origin in before)
                edit.remove(markerKey(origin)).remove(boundaryKey(origin))
        }
        try { HomeRecordingBoundary(context, run).mark(edit, route.sources, opening = true,
            resume = prefs.getString(ROUTE, null) == route.key) }
        catch (_: Exception) { error("无法核对录音库，实时录音尚未开启。") }
        edit.putString(SESSION, run).putLong(REQUESTED_AT, System.currentTimeMillis())
            .putInt(SESSION_BOOT, boot).putString(ROUTE, route.key).remove(STATUS)
        if (!RecordingConsent.grant(context, run, edit, route)) {
            prefs.edit().remove(SESSION).commit()
            error("无法保存实时录音任务，请检查手机剩余空间。")
        }
        try {
            RecordingService.launchHome(context)
        } catch (_: RuntimeException) {
            val reason = "系统未能开启实时录音，请检查通知权限并从主页重新开启。"
            finish(context, run, reason)
            error(reason)
        }
    }

    @Synchronized
    fun mayRun(context: Context, run: String): Boolean {
        val prefs = RecordingSettings.prefs(context)
        if (session(context) != run) return false
        val previous = prefs.getInt(SESSION_BOOT, -1)
        val now = SyncContinuity.bootCount(context)
        val route = runCatching { RecordingConsent.liveRoute(context) }.getOrNull()
        val sameRoute = route != null && RecordingConsent.sameLiveRoute(context, route)
        if (sameRoute && RecordingConsent.allowProcess(context, run) && previous >= 0 &&
            (previous == now || (now > previous && SyncContinuity.isEnabled(context) &&
                prefs.edit().putInt(SESSION_BOOT, now).commit()))) return true
        RecordingConsent.revoke(context, run)
        RecordingService.cancelRun(run)
        val reason = if (!sameRoute) "实时录音接收设置已变化，请确认目标后重新开启。"
            else "录音已停止。请从主页重新开启；暂停期间的录音可在历史录音页选择。"
        val edit = prefs.edit().remove(SESSION).remove(ROUTE).putString(STATUS, reason)
        markers(context).keys.forEach { edit.remove(boundaryKey(it)) }
        edit.commit()
        return false
    }

    @Synchronized
    fun ensureResumed(context: Context) {
        val run = session(context) ?: return
        if (!mayRun(context, run) || RecordingSettings.prefs(context).contains("session") || RecordingService.activeSession != null) return
        try {
            RecordingService.launchHome(context)
        } catch (_: RuntimeException) {
            finish(context, run, "系统未能恢复实时录音，请从主页重新开启。")
        }
    }

    @Synchronized
    fun stop(context: Context) {
        val run = session(context) ?: return
        val saved = finish(context, run, PAUSED)
        check(saved) {
            "无法保存实时录音的暂停状态，请检查手机剩余空间。"
        }
    }

    @Synchronized
    fun settingsChanged(context: Context) {
        val run = session(context) ?: return
        val route = runCatching { RecordingConsent.liveRoute(context) }.getOrNull()
        if (route == null || !RecordingConsent.sameLiveRoute(context, route))
            finish(context, run, "实时录音接收设置已变化，请重新确认后再开启。")
    }

    @Synchronized
    internal fun finish(context: Context, run: String, reason: String): Boolean {
        if (session(context) != run) return true
        val revoked = RecordingConsent.revoke(context, run)
        RecordingService.cancelRun(run)
        ready = null
        val prefs = RecordingSettings.prefs(context)
        val origins = markers(context).keys
        val edit = prefs.edit().remove(SESSION).putString(STATUS, reason)
        try { HomeRecordingBoundary(context, run).mark(edit, origins, opening = false, resume = true) }
        catch (_: Exception) {
            origins.forEach { edit.remove(boundaryKey(it)) }
            edit.putString(STATUS, "录音库暂不可读，已暂停。暂停前未发完的录音可在历史录音页重新确认。")
        }
        val saved = edit.commit()
        if (!saved) prefs.edit().remove(SESSION).putString(STATUS,
            "已停止本次发送，暂停状态未能写入。请检查手机存储后再试。").commit()
        return saved && revoked
    }

    internal fun current(context: Context, origin: HomeRecordingOrigin, marker: String): Boolean =
        RecordingSettings.prefs(context).getString(markerKey(origin), null) == marker

    @Synchronized
    internal fun saveBoundaries(context: Context, run: String, markers: Map<HomeRecordingOrigin, String>,
                                updates: Map<HomeRecordingOrigin, String>): Boolean {
        if (session(context) != run || this.markers(context) != markers) return false
        if (updates.isNotEmpty()) {
            val edit = RecordingSettings.prefs(context).edit()
            updates.forEach { (origin, value) -> edit.putString(boundaryKey(origin), value) }
            if (!edit.commit()) throw RecordingProblem("无法保存录音的新增范围，请检查手机剩余空间后再试。")
        }
        ready = Ready(run, markers)
        return true
    }

    internal fun clearReadiness(run: String) {
        if (ready?.session == run) ready = null
    }
}
