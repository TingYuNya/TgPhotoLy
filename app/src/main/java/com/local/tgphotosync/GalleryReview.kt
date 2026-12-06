package com.local.tgphotosync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import org.json.JSONArray

/** The selected file, its immutable revision and one verified recipient. No credential is stored here. */
internal data class GalleryReviewRequest(
    val mediaId: String, val name: String, val revision: String, val recipient: String, val scope: LogMediaScope
)

internal data class GalleryReviewDestination(val target: String, val binding: String)

internal fun galleryDestination(
    context: Context, item: MediaItem, scope: LogMediaScope, requestedBinding: String? = null
): GalleryReviewDestination? {
    val year = Instant.ofEpochSecond(item.modified).atZone(ZoneId.systemDefault()).year
    val rules = SyncRulesStore.load(context)
    val config: SyncConfig
    val targets: List<String>
    try {
        when (scope) {
            LogMediaScope.HISTORY -> {
                if (!rules.allows(year, item.image, item.screenshot)) return null
                config = ForwardingRoutes.verifiedConfig(context)
                targets = listOfNotNull(config.historyTarget(year))
            }
            LogMediaScope.REALTIME -> {
                if (!RealtimeSyncSettings.load(context).enabled || !rules.allows(year, item.image, screenshot = false)) return null
                config = RealtimeSyncSettings.activeConfig(context)
                targets = LiveForwardRoutes.photoRoutes(context).targetsFor(item.origin, year)
            }
            LogMediaScope.LEGACY -> return null
        }
    } catch (_: IllegalArgumentException) { return null }
    return targets.asSequence().filter { it.toLongOrNull() != null }
        .map { GalleryReviewDestination(it, galleryRecipientBinding(config.token, it)) }
        .firstOrNull { requestedBinding == null || it.binding == requestedBinding }
}

internal fun galleryRecipientBinding(token: String, target: String): String =
    mediaIndexEpoch(token + "\n" + target)

internal fun galleryRevisionDigest(item: MediaItem, access: GalleryAttachmentAccess): MessageDigest = MessageDigest.getInstance("SHA-256").apply {
    if (access.original) update("require-original\u0000".toByteArray(Charsets.US_ASCII))
    val fields = JSONArray().put(item.id).put(item.name).put(item.modified).put(item.size)
        .put(item.added).put(item.generationAdded).put(item.generationModified)
    update(fields.toString().toByteArray(Charsets.UTF_8))
    update(0.toByte())
}

internal fun MessageDigest.galleryHex(): String =
    digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

internal fun readGalleryRevision(context: Context, item: MediaItem, signal: CancellationSignal): String {
    val access = GalleryAttachmentAccess.current(context)
    val digest = galleryRevisionDigest(item, access)
    StableMediaReader(context).read(item, access) { input ->
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            signal.throwIfCanceled()
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            require(read > 0 && total <= MAX_MEDIA_BYTES) { "文件无法完整读取或超过发送上限。" }
            digest.update(buffer, 0, read)
        }
        require(total > 0) { "原文件为空，请等待相册保存完成。" }
    }
    return digest.galleryHex()
}

internal fun createGalleryReviewTables(db: SQLiteDatabase) {
    db.execSQL("""CREATE TABLE IF NOT EXISTS gallery_review_requests (
        media_id TEXT PRIMARY KEY, file_name TEXT NOT NULL, revision TEXT NOT NULL,
        recipient TEXT NOT NULL, log_scope TEXT NOT NULL CHECK(log_scope IN ('history','realtime')))""")
    db.execSQL("CREATE TABLE IF NOT EXISTS pending_gallery_revision (delivery_id INTEGER PRIMARY KEY, revision TEXT NOT NULL)")
    db.execSQL("CREATE TABLE IF NOT EXISTS gallery_receipt_revision (media_id TEXT PRIMARY KEY, revision TEXT NOT NULL)")
}

internal fun SyncDbHelper.galleryRequests(): Map<String, GalleryReviewRequest> = readableDatabase.rawQuery(
    "SELECT media_id,file_name,revision,recipient,log_scope FROM gallery_review_requests", null
).use { c -> buildMap {
    while (c.moveToNext()) put(c.getString(0), GalleryReviewRequest(c.getString(0), c.getString(1),
        c.getString(2), c.getString(3), LogMediaScope.fromStored(c.getString(4))))
} }

internal fun SyncDbHelper.receiptRevision(id: String, scope: LogMediaScope, time: Long): String? = readableDatabase.rawQuery(
    """SELECT r.revision FROM gallery_receipt_revision r JOIN media_records m USING(media_id)
        WHERE m.media_id=? AND m.status='ok' AND m.log_scope=? AND m.updated_at=?""",
    arrayOf(id, scope.storedValue, time.toString())
).use { c -> if (c.moveToFirst()) c.getString(0) else null }

/** Reject possible pending legacy aliases as well as the current row. A confirmed send takes priority over a request. */
internal fun SyncDbHelper.queueGalleryReview(request: GalleryReviewRequest, sentAt: Long?): Boolean {
    val db = writableDatabase
    db.beginTransaction()
    try {
        if (sentAt != null && receiptRevision(request.mediaId, request.scope, sentAt) != request.revision) return false
        val aliases = arrayOf(request.mediaId, request.mediaId.substringBefore('!'), request.mediaId.substringBefore('@'))
        val scopedPrefix = request.mediaId.substringBefore('!') + "!"
        val match = "(media_id IN (?,?,?) OR substr(media_id,1,length(?))=?)"
        val keys = aliases + arrayOf(scopedPrefix, scopedPrefix)
        val held = db.rawQuery("""SELECT media_id FROM pending_delivery WHERE $match
            UNION ALL SELECT media_id FROM pending_archive_members WHERE $match LIMIT 1""",
            keys + keys).use { it.moveToFirst() }
        if (held || (sentAt == null && db.rawQuery("SELECT 1 FROM media_records WHERE media_id=? AND status='ok'",
                arrayOf(request.mediaId)).use { it.moveToFirst() })) return false
        val values = ContentValues().apply {
            put("media_id", request.mediaId)
            put("file_name", request.name)
            put("revision", request.revision)
            put("recipient", request.recipient)
            put("log_scope", request.scope.storedValue)
        }
        val changed = db.insertWithOnConflict("gallery_review_requests", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L
        db.setTransactionSuccessful()
        return changed
    } finally { db.endTransaction() }
}

/** Finish the explicit request separately from the original media record and its successful receipt. */
internal fun SyncDbHelper.endGalleryRequest(request: GalleryReviewRequest, reason: String, status: String = "fail") {
    val db = writableDatabase
    db.beginTransaction()
    try {
        if (db.delete("gallery_review_requests", """media_id=? AND revision=? AND recipient=?
            AND NOT EXISTS (SELECT 1 FROM pending_delivery p WHERE p.media_id=gallery_review_requests.media_id)""",
                arrayOf(request.mediaId, request.revision, request.recipient)) == 1) {
            db.execSQL("""INSERT INTO sync_log(media_id,file_name,status,detail,updated_at,log_scope)
                VALUES(?,?,?,?,?,?)""", arrayOf(request.mediaId, request.name, status, reason,
                System.currentTimeMillis(), request.scope.storedValue))
        }
        db.setTransactionSuccessful()
    } finally { db.endTransaction() }
}
