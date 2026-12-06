package com.local.tgphotosync

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Offline report used by instrumentation to assert redaction and receipt recovery. */
internal object ReceiptDiagnosticReport {
    data class Report(val text: String, val scopes: List<LogMediaScope>)

    private val scopeOrder = listOf(LogMediaScope.REALTIME, LogMediaScope.HISTORY, LogMediaScope.LEGACY)
    private val clock = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.ROOT)
    private val httpStatus = Regex("""\bHTTP ([1-5][0-9]{2})\b""")
    private val failurePrefix = Regex("""^\[([A-Z]+-[A-Z0-9]{2,12})\](?=\s|$)""")
    private val serverFailure = Regex("""(?:TG|HTTP)-[45][0-9]{2}""")
    private val localFailures = mapOf(
        "MEDIA-CHANGED" to "读取期间媒体内容或索引发生变化",
        "MEDIA-PERMISSION" to "系统未允许读取媒体",
        "MEDIA-READ" to "无法读取媒体文件",
        "MEDIA-EMPTY" to "读取到的文件为空",
        "MEDIA-STAGE" to "本机暂存文件失败",
        "MEDIA-SIZE" to "文件超过发送大小限制",
        "NET-BODY" to "请求体多次未完整写出",
        "TARGET-MISSING" to "此项没有对应的发送目标"
    )

    private fun label(scope: LogMediaScope) = when (scope) {
        LogMediaScope.REALTIME -> "实时"
        LogMediaScope.HISTORY -> "历史"
        LogMediaScope.LEGACY -> "旧版"
    }

    fun read(context: Context): Report {
        val counts = mutableMapOf<LogMediaScope, Long>()
        val attempts = mutableListOf<String>()
        val now = System.currentTimeMillis()
        val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        val version = PackageInfoCompat.getLongVersionCode(packageInfo)
        val state = SyncService.snapshot
        val task = when {
            !state.running -> "已停止"
            state.mode == SyncMode.HISTORY_ONLY -> "历史同步中"
            state.mode == SyncMode.REALTIME_ONLY -> "实时同步中"
            else -> "同步中"
        }
        val text = StringBuilder("TgPhotoLy 回执诊断 v1 · 应用版本 ${packageInfo.versionName} · 版本码 $version · Android API ${Build.VERSION.SDK_INT}\n")
        text.append("生成时刻 ${at(now)} · $task")
        if (state.running) {
            text.append(if (state.connectionWait == null) " · 未记录网络等待" else " · 正在等待网络")
        }
        text.append("\n")
        SyncDbHelper(context).use { helper ->
            val db = helper.readableDatabase
            // 同一条查询读取数量和样本，避免新回执在两者之间落库。
            db.rawQuery("""
                WITH totals AS (SELECT log_scope, COUNT(*) AS n FROM pending_delivery GROUP BY log_scope),
                recent AS (SELECT * FROM pending_delivery ORDER BY id DESC LIMIT 5)
                SELECT totals.log_scope, totals.n, p.id, p.updated_at, p.divider, p.media_id LIKE 'archive:%',
                       substr(p.diagnostic, 1, 512), t.discovered_ms, t.readable_ms, t.request_ms, t.receipt_ms
                FROM totals LEFT JOIN recent p ON p.log_scope = totals.log_scope
                LEFT JOIN media_trace t ON t.media_id = p.media_id AND t.log_scope = p.log_scope
                    AND p.divider = 0 AND p.media_id NOT LIKE 'archive:%'
                ORDER BY p.id DESC
            """.trimIndent(), null).use { cursor ->
                while (cursor.moveToNext()) {
                    val scope = LogMediaScope.fromStored(cursor.getString(0))
                    counts[scope] = cursor.getLong(1)
                    if (cursor.isNull(2)) continue
                    val divider = cursor.getInt(4) != 0
                    val archive = cursor.getInt(5) != 0
                    val kind = when {
                        divider -> "日期分隔线"
                        archive -> "旧版归档"
                        else -> "媒体文件"
                    }
                    attempts += buildString {
                        val recordedAt = cursor.time(3)
                        append("#${attempts.size + 1} · ${label(scope)} · $kind · 记录于 ${at(recordedAt)} · 距今 ${interval(recordedAt, now)}\n")
                        append("  ").append(reason(cursor.getString(6)))
                        if (divider || archive) append("\n  媒体阶段不适用")
                        else append("\n  媒体首次记录：应用发现 ${at(cursor.time(7))} · 可读 ${at(cursor.time(8))}" +
                            " · 开始请求 ${at(cursor.time(9))} · 官方回执 ${at(cursor.time(10))}")
                    }
                }
            }
            text.append(scopeOrder.joinToString(" · ") { "${label(it)} ${counts[it] ?: 0} 条" })
            if (attempts.isEmpty()) text.append("\n没有待核对的发送记录。")
            else {
                if (state.running) text.append("\n运行中可能包含正在等待回执的请求。")
                text.append("\n若暂停后仍有记录，可从本报告打开「查看待核对发送」，到原会话核对文件。已收到就确认收到，确认未收到才允许重试，随后重新开启原同步任务。")
                text.append("\n最近待核对发送（最多 5 条）\n").append(attempts.joinToString("\n"))
            }
            text.append("\n\n最近实时媒体时间线（可跨会话）\n")
            val successful = traceSamples(db, true)
            val unconfirmed = traceSamples(db, false)
            if (successful.isEmpty() && unconfirmed.isEmpty()) {
                text.append("没有可用的实时阶段记录，无法倒推旧版本的延迟。")
            } else {
                text.append("有官方回执与无官方回执各取最近 2 项。首次阶段之间可能包含排队、暂停和多次尝试；只发现的文件也可能被规则暂缓。\n")
                text.append((successful + unconfirmed).joinToString("\n"))
            }
            text.append("\n\n最近失败记录（最多 3 条）")
            db.rawQuery("""SELECT log_scope, updated_at, substr(detail, 1, 256) FROM media_records
                WHERE status = 'fail' ORDER BY updated_at DESC, rowid DESC LIMIT 3""", null).use { cursor ->
                if (cursor.count == 0) text.append("\n没有记录为失败的媒体。")
                while (cursor.moveToNext()) {
                    val scope = LogMediaScope.fromStored(cursor.getString(0))
                    text.append("\n${label(scope)} · ${at(cursor.time(1))} · ${failureReason(cursor.getString(2))}")
                }
            }
        }
        return Report(text.toString(), scopeOrder.filter { (counts[it] ?: 0) > 0 })
    }

    private fun traceSamples(db: SQLiteDatabase, completed: Boolean): List<String> {
        val condition = if (completed) "receipt_ms IS NOT NULL" else "receipt_ms IS NULL"
        val sort = if (completed) "receipt_ms" else "discovered_ms"
        val query = """SELECT added_ms, discovered_ms, readable_ms, request_ms, receipt_ms
            FROM media_trace WHERE log_scope = 'realtime' AND $condition
            ORDER BY $sort DESC, rowid DESC LIMIT 2"""
        return db.rawQuery(query, null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val added = cursor.time(0)
                    val discovered = cursor.time(1)
                    val readable = cursor.time(2)
                    val started = cursor.time(3)
                    val receipt = cursor.time(4)
                    val state = if (completed) "已收到官方回执" else "无官方回执记录"
                    val number = size + 1
                    add(buildString {
                        append("$state #$number\n")
                        append("  系统入库（估算） ${at(added)} · 应用发现 ${at(discovered)} · 可读 ${at(readable)}" +
                            " · 开始请求 ${at(started)} · 官方回执 ${at(receipt)}\n")
                        append("  入库→发现 ${interval(added, discovered)} · 发现→可读 ${interval(discovered, readable)}" +
                            " · 可读→开始请求 ${interval(readable, started)} · 开始请求→官方回执 ${interval(started, receipt)}")
                    })
                }
            }
        }
    }

    internal fun reason(raw: String?): String {
        val http = raw?.let { httpStatus.find(it)?.groupValues?.get(1)?.toIntOrNull() }
        if (raw?.startsWith("[SEND-SCHEDULED] ") == true) {
            return "[SEND-SCHEDULED] Telegram 回执的消息编号为 0，暂无法确认送达" +
                (http?.let { " · HTTP $it" } ?: "")
        }
        val network = TelegramNetworkIssue.entries.firstOrNull { raw?.contains("[${it.code}]") == true }
        val cause = when {
            network != null -> network.detail
            raw.isNullOrBlank() -> "未保存具体原因"
            raw.contains("同步停止") -> "等待回执期间同步停止"
            http != null && http >= 500 -> "服务或网关异常"
            http != null -> "响应未能确认送达"
            raw.contains("未收到有效的 HTTP") -> "没有有效的 HTTP 状态或回执"
            else -> "已有待核对记录，具体原因未分类"
        }
        return "[SEND-UNKNOWN] $cause" + (http?.let { " · HTTP $it" } ?: "")
    }

    internal fun failureReason(raw: String?): String {
        val code = raw?.let { failurePrefix.find(it)?.groupValues?.get(1) }
            ?: return "未记录可识别的错误码"
        localFailures[code]?.let { return "[$code] $it" }
        if (!serverFailure.matches(code)) return "未记录可识别的错误码"
        val cause = when (code.substringAfter('-').toInt()) {
            400 -> "发送请求未通过检查"
            401 -> "凭据未通过验证"
            403 -> "请求被拒绝，请核对机器人在目标会话的权限"
            404 -> "请求的资源不存在"
            413 -> "请求体超过限制"
            429 -> "请求已受限流"
            in 500..599 -> "服务或网关返回错误"
            else -> "请求未被接受"
        }
        val http = httpStatus.find(raw.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        return "[$code] $cause" + (http?.let { " · HTTP $it" } ?: "")
    }

    private fun Cursor.time(index: Int): Long? =
        if (isNull(index)) null else getLong(index).takeIf { it > 0 }

    private fun at(time: Long?): String = time?.let {
        clock.format(Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()))
    } ?: "未记录"

    internal fun interval(from: Long?, to: Long?): String {
        if (from == null || to == null || from <= 0 || to <= 0) return "未记录"
        if (to < from) return "时钟顺序异常"
        val ms = to - from
        val seconds = ms / 1000
        return when {
            seconds >= 3600 -> "${seconds / 3600}小时${seconds % 3600 / 60}分${seconds % 60}秒"
            seconds >= 60 -> "${seconds / 60}分${seconds % 60}秒"
            seconds > 0 -> "${seconds}秒"
            else -> "${ms}毫秒"
        }
    }
}
