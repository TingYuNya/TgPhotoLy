package com.local.tgphotosync

import android.content.Context
import android.database.Cursor as SqlCursor
import android.database.sqlite.SQLiteDatabase
import android.util.Base64
import org.json.JSONObject
import java.io.IOException
import java.io.Serializable
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** A bounded page of local diagnostics. Raw database text is never placed in the export. */
internal object DeveloperUploadLog {
    private const val PAGE_SIZE = 30
    private const val PAGE_LOOKAHEAD = PAGE_SIZE + 1
    private val positions = compareBy<Cursor>({ it.time }, { it.source }, { it.row }, { it.member })

    data class Cursor internal constructor(
        internal val time: Long,
        internal val source: Int,
        internal val row: Long,
        internal val member: Long
    ) : Serializable

    data class Entry(
        val scope: String,
        val mediaRef: String,
        val status: String,
        val stage: String,
        val eventAtMs: Long?,
        val errorCode: String?,
        val httpStatus: Int?,
        val networkCode: String?,
        val mediaKind: String?,
        val origin: String?,
        val mediaFirstObservationsMs: Map<String, Long> = emptyMap()
    ) {
        internal fun json() = JSONObject()
            .put("scope", scope)
            .put("media_ref", mediaRef)
            .put("media_kind", mediaKind ?: JSONObject.NULL)
            .put("origin", origin ?: JSONObject.NULL)
            .put("status", status)
            .put("stage", stage)
            .put("event_at_ms", eventAtMs ?: JSONObject.NULL)
            .apply {
                errorCode?.let { put("error_code", it) }
                httpStatus?.let { put("http_status", it) }
                networkCode?.let { put("network_code", it) }
                if (mediaFirstObservationsMs.isNotEmpty()) {
                    put("media_first_observations_ms", JSONObject(mediaFirstObservationsMs))
                }
            }
    }

    data class Page(val entries: List<Entry>, val next: Cursor?) {
        val hasMore: Boolean get() = next != null
        val text: String get() = entries.joinToString("\n") { it.json().toString() }
    }

    private enum class Source {
        ALBUM_RESULT, ALBUM_OBSERVATIONS, ALBUM_PENDING, ALBUM_EVENT, RECORDING_EVENT, RECORDING_PENDING
    }

    private data class Query(val sql: String, val args: List<String>)

    fun read(context: Context, before: Cursor? = null): Page {
        val mac = referenceMac(context)
        val rows = buildList {
            SyncDbHelper(context).use { helper ->
                addAll(readSources(helper.readableDatabase, mac,
                    sourceQuery(before, Source.ALBUM_RESULT, "sync_log", "updated_at", "log_id",
                        fields = """media_id, log_scope, status, 'result', substr(detail, 1, 384), NULL, NULL, NULL""",
                        where = "status IN ('ok','skip','fail') AND NOT (status='fail' AND detail IS '手动停止')"),
                    sourceQuery(before, Source.ALBUM_OBSERVATIONS, "media_trace", "discovered_ms", "rowid",
                        fields = """media_id, log_scope, 'observed', 'first_observations', NULL, NULL, NULL, NULL,
                            added_ms, discovered_ms, readable_ms, request_ms, receipt_ms, image, origin"""),
                    sourceQuery(before, Source.ALBUM_PENDING,
                        "pending_delivery p LEFT JOIN pending_archive_members m ON m.delivery_id=p.id",
                        "p.updated_at", "p.id", "COALESCE(m.rowid, 0)",
                        fields = """COALESCE(m.media_id, p.media_id), p.log_scope, 'pending',
                            CASE WHEN p.divider=1 THEN 'date_divider' WHEN m.rowid IS NOT NULL THEN 'archive_checkpoint'
                                ELSE 'delivery_checkpoint' END, substr(p.diagnostic, 1, 384), NULL, NULL, NULL"""),
                    eventQuery(before, Source.ALBUM_EVENT)
                ))
            }
            RecordingJournal(context).use { helper ->
                addAll(readSources(helper.readableDatabase, mac,
                    eventQuery(before, Source.RECORDING_EVENT),
                    sourceQuery(before, Source.RECORDING_PENDING, "receipts", "COALESCE(pending_at, 0)", "rowid",
                        fields = """id, 'recording', 'pending', 'delivery_checkpoint', NULL,
                            pending_code, pending_http, pending_network""", where = "state='pending'")
                ))
            }
        }.sortedWith(compareBy(positions.reversed()) { it.first })
        val page = rows.take(PAGE_SIZE)
        return Page(page.map { it.second }, page.lastOrNull()?.first?.takeIf { rows.size > PAGE_SIZE })
    }

    private fun eventQuery(before: Cursor?, source: Source) =
        sourceQuery(before, source, "developer_upload_events", "event_at", "id",
            fields = """media_id, scope, status, stage, NULL, error_code, http_status, network_code""")

    private fun sourceQuery(
        before: Cursor?, source: Source, from: String, time: String, row: String, member: String = "0",
        fields: String, where: String = "1"
    ): Query {
        val args = mutableListOf<String>()
        val filter = when {
            before == null -> "1"
            source.ordinal == before.source -> {
                args.addAll(listOf(before.time.toString(), before.row.toString(), before.member.toString()))
                "($time, $row, $member) < (CAST(? AS INTEGER), CAST(? AS INTEGER), CAST(? AS INTEGER))"
            }
            else -> {
                args += before.time.toString()
                val comparison = if (source.ordinal < before.source) "<=" else "<"
                "$time $comparison CAST(? AS INTEGER)"
            }
        }
        val missingObservations = if (source == Source.ALBUM_OBSERVATIONS) "" else ", NULL, NULL, NULL, NULL, NULL, NULL, NULL"
        val query = """SELECT $time AS sort_time, $row AS sort_row, $member AS sort_member, ${source.ordinal},
                $fields$missingObservations
            FROM $from WHERE ($where) AND ($filter)
            ORDER BY sort_time DESC, sort_row DESC, sort_member DESC LIMIT $PAGE_LOOKAHEAD"""
        return Query(query, args)
    }

    private fun readSources(db: SQLiteDatabase, mac: Mac, vararg sources: Query): List<Pair<Cursor, Entry>> {
        // One query per database keeps a receipt from appearing in both pending and resolved branches.
        val query = sources.joinToString(" UNION ALL ") { "SELECT * FROM (${it.sql})" }
        return db.rawQuery(query, sources.flatMap { it.args }.toTypedArray()).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val source = Source.entries[cursor.getInt(3)]
                    val position = Cursor(cursor.getLong(0), source.ordinal, cursor.getLong(1), cursor.getLong(2))
                    val scope = when (cursor.getString(5)) {
                        "history" -> "history"
                        "realtime" -> "realtime"
                        "recording" -> "recording"
                        else -> "legacy"
                    }
                    val rawDetail = cursor.getString(8)
                    val details = if (rawDetail != null) UploadIssue.fromLegacyDetail(rawDetail)
                        else UploadIssue.of(cursor.getString(9), cursor.number(10)?.toInt(), cursor.getString(11))
                    val kind = if (scope == "recording") "audio" else when (cursor.number(17)) {
                        1L -> "photo"
                        0L -> "video"
                        else -> null
                    }
                    val origin = cursor.getString(18)?.let { PhotoOrigin.of(it)?.key }
                    val observations = if (source != Source.ALBUM_OBSERVATIONS) emptyMap() else buildMap {
                        for ((offset, name) in observationFields.withIndex()) {
                            cursor.number(12 + offset)?.takeIf { it > 0 }?.let { put(name, it) }
                        }
                    }
                    val status = when (cursor.getString(6)) {
                        "ok", "sent" -> "success"
                        "skip" -> "skipped"
                        "fail" -> "failed"
                        "retry" -> "retry"
                        "pending" -> "pending_receipt"
                        else -> "observed"
                    }
                    val stageValue = cursor.getString(7)
                    val stage = if (stageValue == "result" && status == "failed") details.failureStage(rawDetail)
                        else UploadLogStage.entries.firstOrNull { it.value == stageValue } ?: UploadLogStage.RESULT
                    val itemKey = (if (scope == "recording") "audio:" else "album:") + cursor.getString(4)
                    val ref = Base64.encodeToString(mac.doFinal(itemKey.toByteArray()).copyOf(16),
                        Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
                    add(position to Entry(scope, ref, status, stage.value, position.time.takeIf { it > 0 },
                        details.code, details.http, details.network, kind, origin, observations))
                }
            }
        }
    }

    private fun SqlCursor.number(column: Int): Long? = if (isNull(column)) null else getLong(column)

    private val observationFields = listOf("media_store_added_estimate", "discovered", "readable",
        "request_started", "official_receipt")
    private val keyLock = Any()

    private fun referenceMac(context: Context): Mac {
        val key = synchronized(keyLock) {
            val preferences = context.getSharedPreferences("developer_upload_log", Context.MODE_PRIVATE)
            val stored = preferences.getString("media_reference_key", null)
            if (stored != null) Base64.decode(stored, Base64.NO_WRAP) else {
                ByteArray(32).also {
                    SecureRandom().nextBytes(it)
                    if (!preferences.edit().putString("media_reference_key", Base64.encodeToString(it, Base64.NO_WRAP)).commit()) {
                        throw IOException("Could not persist developer log reference key")
                    }
                }
            }
        }
        return Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
    }
}
