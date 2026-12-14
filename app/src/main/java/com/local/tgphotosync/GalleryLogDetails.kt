package com.local.tgphotosync

import android.content.Context
import java.text.DateFormat
import java.util.Date

private val unsafeText = Regex("""[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]""")
private val privateText = Regex("""\d+:[A-Za-z0-9_-]+|@[A-Za-z0-9_]+|-100\d+""")

internal fun galleryLogName(name: String?): String? = name?.substringAfterLast('/')?.substringAfterLast('\\')
    ?.replace(unsafeText, " ")?.replace(privateText, "•••")?.trim()?.take(160)?.takeIf { it.isNotEmpty() }

internal fun Context.galleryQueueMessage(scope: LogMediaScope, state: SyncSnapshot): String? {
    if (scope != LogMediaScope.REALTIME || !state.running || state.mode != SyncMode.REALTIME_ONLY) return null
    val message = state.queueHeadReason ?: state.displayDetail
    if (state.backfillCount <= 0) return message
    return message + "\n" + getString(R.string.trace_backfill, state.backfillCount)
}

// 旧日志含服务端文字和历史错误原文。界面、无障碍朗读和确认弹窗都只用已识别的分类。
internal fun Context.galleryLogReason(status: String, detail: String?): String {
    if (status == "ok") return getString(R.string.sync_log_uploaded)
    val raw = detail.orEmpty().take(512)
    val issue = UploadIssue.fromLegacyDetail(raw)
    val code = issue.code ?: return when (raw) {
        "手动停止" -> raw
        "无法打开媒体", "无法打开媒体，原文件可能已移动或移除", "无法读取媒体" -> "无法读取原文件，请在相册中检查能否打开。"
        "空文件" -> "读取到空文件，请等原件保存完成。"
        else -> getString(if (status == "pending") R.string.records_pending_unknown_reason else R.string.failure_no_reason)
    }
    if (code == "MEDIA-SIZE" && status == "skip") return getString(R.string.transfer_oversized_reason)
    val network = TelegramNetworkIssue.entries.firstOrNull { it.code == code || it.code == issue.network }
    val cause = when (code) {
        "MEDIA-CORRUPT" -> "文件结构异常，可能已损坏。请在相册中打开原件，必要时重新保存。"
        "MEDIA-INCOMPLETE" -> "文件内容不完整，可能还没写完。请等保存完成后检查原件。"
        "MEDIA-REINDEX" -> "疑似系统重新登记的旧文件，不自动发送。可在历史相册核对。"
        "MEDIA-DUPLICATE" -> "同一接收方已确认收到相同原件，已跳过重复发送。"
        "MEDIA-LATE" -> "发现时，同一接收方已开始发送排在它后面的文件。为保持顺序，已跳过此件。"
        "SEND-LIMIT" -> "首发和一次补发机会已用完，仍无法确认送达。请到原会话核对是否收到。"
        "MEDIA-CHANGED" -> "原件在读取期间或两次发送之间发生变化，请检查保存后的文件。"
        "MEDIA-READ" -> "无法读取原件，请检查文件是否已移动、被删除或仍在保存。"
        "MEDIA-EMPTY" -> "读取到空文件，请等原件保存完成。"
        "MEDIA-PERMISSION" -> "没有读取原件的权限，请检查相册授权。"
        "MEDIA-STAGE" -> "无法暂存原件，请检查手机剩余空间。"
        "MEDIA-SIZE" -> "文件超过机器人自动同步的大小上限。"
        "MEDIA-INDEX" -> "暂时无法读取相册目录，请检查存储和相册权限。"
        "TARGET-MISSING" -> "没有可用的接收目标，请核对转发方向。"
        "NET-BODY" -> "上传中断，未能完整发送文件。请检查网络。"
        "SEND-SCHEDULED" -> "Telegram 暂未提供可核验的消息编号，请到原会话核对。"
        "SEND-UNKNOWN" -> when {
            network != null -> network.detail + "。尚未确认送达。"
            raw.startsWith("[SEND-UNKNOWN] [MEDIA-CHANGED]") -> "[MEDIA-CHANGED] 未确认送达，原件已变化。请到原会话核对。"
            "文档大小" in raw -> "回执中的文件大小不符，请到原会话核对。"
            "选定的会话" in raw -> "回执中的接收会话不符，请到原会话核对。"
            "消息类型" in raw -> "回执中的消息类型或原件信息不符，请到原会话核对。"
            issue.http in 500..599 -> "服务或网关异常，未能确认是否送达。"
            else -> "未收到匹配的回执，请到原会话核对是否收到。"
        }
        "TG-400", "HTTP-400" -> when {
            "文字格式" in raw -> "Telegram 无法解析消息格式，请检查同步说明。"
            "空文件" in raw -> "Telegram 拒绝了空文件，请检查相册原件。"
            else -> "Telegram 拒绝了请求，请检查接收目标、发帖权限和文件。"
        }
        "TG-401", "HTTP-401" -> "机器人令牌未通过验证，请检查令牌。"
        "TG-403", "HTTP-403" -> "机器人无权发送消息，请核对接收方和发帖权限。"
        "TG-413", "HTTP-413" -> "Telegram 拒绝了此文件大小。"
        "TG-429", "HTTP-429" -> "Telegram 限制了发送频率，请稍后再试。"
        else -> network?.let { return it.detail } ?: "请求未成功，请检查网络和转发设置。"
    }
    val prefix = if (issue.failureStage(raw) == UploadLogStage.DIVIDER) "日期分隔线发送失败。" else ""
    return "[$code] $prefix$cause" + (issue.http?.let { "（HTTP $it）" } ?: "")
}

private data class LiveAttempts(val first: Long?, val second: Long?, val lastIssue: String?)

// 只有日志明确绑定了接收方才能关联尝试。旧记录不能借用其他接收方或后来重试的时间。
private fun SyncDbHelper.liveAttempts(id: String, logId: Long?, pendingId: Long?, cutoff: Long): LiveAttempts? {
    val target = when {
        logId != null -> "SELECT alert_target_key FROM sync_log WHERE log_id=? AND media_id=? AND log_scope='realtime'"
        pendingId != null -> "SELECT channel_key FROM pending_delivery WHERE id=? AND media_id=? AND log_scope='realtime'"
        else -> return null
    }
    return readableDatabase.rawQuery("""SELECT first_request, second_request, last_issue
        FROM live_send_queue WHERE media_id=? AND channel_key=($target)""",
        arrayOf(id, (logId ?: pendingId).toString(), id)).use { rows ->
        if (!rows.moveToFirst()) return@use null
        fun time(index: Int) = rows.getLong(index).takeIf { it in 1..cutoff }
        LiveAttempts(time(0), time(1), UploadIssue.of(rows.getString(2)).code)
    }
}

internal fun SyncDbHelper.galleryTimeline(
    context: Context, id: String, scope: LogMediaScope, status: String, at: Long,
    logId: Long? = null, pendingId: Long? = null, issue: UploadIssue = UploadIssue.of(null)
): String = with(context) {
    val clock = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
    val unknown = getString(R.string.trace_unknown)
    // 待核对记录的时间是创建请求的时间，实际开始上传可能稍晚。
    val cutoff = if (pendingId == null) at else System.currentTimeMillis()
    fun stamp(time: Long?) = time?.takeIf { it in 1..cutoff }?.let { clock.format(Date(it)) } ?: unknown
    val trace = mediaTrace(id, scope)?.takeIf { it.discoveredMs in 1..at }
    val attempts = if (scope == LogMediaScope.REALTIME) liveAttempts(id, logId, pendingId, cutoff) else null
    buildList {
        when (status) {
            "skip" -> add(getString(R.string.trace_skip_time, stamp(at)))
            "fail" -> add(getString(R.string.trace_error_time, stamp(at)))
        }
        attempts?.first?.let { add(getString(R.string.trace_first_attempt, stamp(it))) }
        attempts?.second?.let { add(getString(R.string.trace_second_attempt, stamp(it))) }
        if (issue.code == "SEND-LIMIT" && attempts?.lastIssue != null && attempts.second != null) {
            add(getString(R.string.trace_last_issue, galleryLogReason("fail", "[" + attempts.lastIssue + "]")))
        }
        if (isNotEmpty()) add("")
        if (trace == null) {
            add(getString(R.string.trace_no_data))
            return@buildList
        }
        val origin = when (trace.origin) {
            PhotoOrigin.CAMERA -> R.string.origin_camera
            PhotoOrigin.SCREENSHOT -> R.string.origin_screenshot
            PhotoOrigin.DOWNLOAD -> R.string.origin_download
            PhotoOrigin.OTHER -> R.string.origin_other
            null -> R.string.trace_unknown
        }
        add(getString(R.string.trace_title))
        add(getString(R.string.trace_origin, getString(origin)))
        add(getString(R.string.trace_added, stamp(trace.publishedEstimateMs)))
        add(getString(R.string.trace_detected, stamp(trace.discoveredMs)))
        add(getString(R.string.trace_readable, stamp(trace.readableMs)))
        add(getString(R.string.trace_request, stamp(trace.requestMs)))
        add(getString(R.string.trace_receipt, stamp(trace.receiptMs)))
        if (trace.receiptMs != null && trace.receiptMs in 1..cutoff) add(getString(R.string.trace_receipt_hint))
    }.joinToString("\n")
}
