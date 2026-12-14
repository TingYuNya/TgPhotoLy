package com.local.tgphotosync

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

internal enum class UploadLogStage(val value: String) {
    RESULT("result"), FIRST_OBSERVATIONS("first_observations"), DISCOVERED("discovered"), READABLE("readable"),
    REQUEST("request_started"), BODY("request_body"), RESPONSE("telegram_response"), RECEIPT("official_receipt"),
    CHECKPOINT("delivery_checkpoint"),
    DIVIDER("date_divider"), ARCHIVE("archive_checkpoint"), CONNECT("connecting"),
    READ_RETRY("read_retry"), MANUAL_RETRY("manual_retry"), QUEUED_RETRY("queued_retry")
}

internal data class UploadIssue private constructor(val code: String?, val http: Int?, val network: String?) {
    // 只识别发送端自产的固定前缀。旧记录无法区分请求类型时保留通用阶段。
    fun failureStage(detail: String?): UploadLogStage = when {
        code != null && detail?.startsWith("[$code] 分割线发送失败（HTTP ") == true -> UploadLogStage.DIVIDER
        code != null && detail?.startsWith("[$code] 媒体上传失败（HTTP ") == true -> UploadLogStage.RESPONSE
        code == "NET-BODY" -> UploadLogStage.BODY
        else -> UploadLogStage.RESULT
    }

    companion object {
        private val networkCodes = TelegramNetworkIssue.entries.mapTo(hashSetOf()) { it.code }
        private val localCodes = networkCodes + setOf(
            "MEDIA-CHANGED", "MEDIA-PERMISSION", "MEDIA-READ", "MEDIA-EMPTY", "MEDIA-STAGE", "MEDIA-SIZE",
            "MEDIA-INDEX", "TARGET-MISSING", "SEND-UNKNOWN", "SEND-SCHEDULED", "NET-BODY",
            "SEND-LIMIT", "MEDIA-LATE", "MEDIA-CORRUPT", "MEDIA-INCOMPLETE", "MEDIA-REINDEX", "MEDIA-DUPLICATE"
        )
        private val serverCode = Regex("(?:TG|HTTP)-[45][0-9]{2}")
        private val prefix = Regex("""^\[([A-Z]+-[A-Z0-9]{2,12})\](?=\s|$)""")
        private val pendingNetwork = Regex("""^\[SEND-UNKNOWN\] \[([A-Z]+-[A-Z0-9]{2,12})\]""")
        private val http = Regex("""[（(]HTTP ([1-5][0-9]{2})(?=[，,）)])""")

        fun of(code: String?, http: Int? = null, network: String? = null): UploadIssue =
            UploadIssue(code?.takeIf { it in localCodes || serverCode.matches(it) },
                http?.takeIf { it in 100..599 }, network?.takeIf { it in networkCodes })

        fun fromLegacyDetail(detail: String?): UploadIssue {
            if (detail == null) return of(null)
            val code = prefix.find(detail)?.groupValues?.get(1)
            val httpStatus = http.find(detail)?.groupValues?.get(1)?.toIntOrNull()
            return of(code, httpStatus?.takeIf {
                code == "SEND-UNKNOWN" || code == "SEND-SCHEDULED" || (code != null && serverCode.matches(code))
            }, pendingNetwork.find(detail)?.groupValues?.get(1))
        }
    }
}

internal fun createDeveloperUploadEvents(db: SQLiteDatabase) {
    db.execSQL("""CREATE TABLE IF NOT EXISTS developer_upload_events (
        id INTEGER PRIMARY KEY, media_id TEXT NOT NULL, scope TEXT NOT NULL,
        status TEXT NOT NULL, stage TEXT NOT NULL, event_at INTEGER NOT NULL,
        error_code TEXT, http_status INTEGER, network_code TEXT
    )""")
    db.execSQL("CREATE INDEX IF NOT EXISTS developer_upload_events_time ON developer_upload_events(event_at, id)")
}

/** 只轮换辅助事件；回执、断点和本次发送计数单独持久化。 */
internal fun limitUploadEvents(db: SQLiteDatabase) {
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS retention_upload_events AFTER INSERT ON developer_upload_events
        WHEN NEW.id % 256 = 0 BEGIN DELETE FROM developer_upload_events WHERE id <= NEW.id - 8192; END""")
    db.execSQL("DELETE FROM developer_upload_events WHERE id <= (SELECT MAX(id) FROM developer_upload_events) - 8192")
}

internal fun SQLiteDatabase.insertUploadEvent(
    mediaId: String, scope: String, status: String, stage: UploadLogStage,
    issue: UploadIssue = UploadIssue.of(null), at: Long = System.currentTimeMillis()
) {
    insertOrThrow("developer_upload_events", null, ContentValues().apply {
        put("media_id", mediaId)
        put("scope", scope)
        put("status", status)
        put("stage", stage.value)
        put("event_at", at)
        put("error_code", issue.code)
        put("http_status", issue.http)
        put("network_code", issue.network)
    })
}
