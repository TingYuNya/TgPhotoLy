package com.local.tgphotosync

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import org.json.JSONObject

internal fun checkGalleryRecovery(context: Context) {
    val primary = "external_primary"
    val card = "card-0001"
    val now = System.currentTimeMillis() / 1000
    fun photo(row: Int, volume: String, version: String, name: String, gen: Long = 1) = MediaItem(
        "img_$row@$volume!" + mediaIndexEpoch(version), Uri.parse("content://media/$volume/images/media/$row"),
        name, 15, now - 60, true, added = now - 60, generationAdded = gen
    )
    val initial = RealtimeMediaBoundary.Snapshot(now - 30, mapOf(
        primary to RealtimeMediaBoundary.VolumeCheckpoint("one", 5),
        card to RealtimeMediaBoundary.VolumeCheckpoint("two", 7)
    ), setOf(primary, card), true)

    // 三万条历史索引中，只把符合本次实时基准的新增候选交给 Kotlin。
    val window = checkNotNull(initial.selection(primary, "one"))
    SQLiteDatabase.create(null).use { db ->
        db.execSQL("CREATE TABLE photos(generation_added INTEGER, date_added INTEGER)")
        db.execSQL("""WITH RECURSIVE rows(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM rows WHERE n<30000)
            INSERT INTO photos SELECT 1,1 FROM rows""")
        db.execSQL("INSERT INTO photos VALUES(6,1)")
        db.rawQuery("SELECT COUNT(*) FROM photos WHERE ${window.sql}", window.args).use { rows ->
            check(rows.moveToFirst() && rows.getInt(0) == 1)
        }
        check(initial.selection(primary, "rebuilt") == null)
    }

    val sent = photo(1, primary, "one", "fixture-a.jpg")
    val pending = photo(2, card, "two", "fixture-b.jpg")
    val ambiguous = listOf(photo(3, primary, "one", "same.jpg"), photo(3, card, "two", "same.jpg"))
    val archiveMember = photo(4, primary, "one", "archive-item.jpg")
    val gallery = GalleryScan(listOf(sent, pending, archiveMember) + ambiguous, emptyList())
    SyncDbHelper(context).use { db ->
        db.markRecord("img_1", sent.name, "ok", scope = LogMediaScope.HISTORY)
        db.markRecord("img_3", "same.jpg", "ok", scope = LogMediaScope.HISTORY)
        val delivery = db.beginPendingDelivery("img_2@$card", pending.name, "test", "2000-03-01", false, LogMediaScope.HISTORY)
        val archive = db.beginPendingDelivery("archive:fixture", "legacy.zip", "archive-channel", "2000-03-01", false, LogMediaScope.HISTORY)
        db.writableDatabase.execSQL("INSERT INTO pending_archive_members VALUES (?, ?, ?)",
            arrayOf(archive, "img_4", archiveMember.name))
        val held = db.reconcileGalleryKeys(gallery, initial)
        check(held == ambiguous.map { it.id }.toSet())
        check(db.getDoneRecords()[sent.id] == "ok" && "img_1" !in db.getDoneRecords())
        check(db.getPendingDeliveryHolds().map { it.channelKey to it.mediaId }
            .containsAll(listOf("test" to pending.id, "archive-channel" to archiveMember.id)))
        check(db.resolvePendingDelivery(delivery, true) && db.resolvePendingDelivery(archive, true))
        check(db.getDoneRecords()[pending.id] == "ok" && db.getDoneRecords()[archiveMember.id] == "ok")
        check(db.getSyncLog(LogMediaScope.HISTORY, "ok").any { it.mediaId == sent.id })
        check(db.reconcileGalleryKeys(gallery, initial) == held)
        val unavailable = RealtimeMediaBoundary.Snapshot(now, mapOf(primary to
            RealtimeMediaBoundary.VolumeCheckpoint("one", 5)), setOf(primary), true, false)
        check(db.reconcileGalleryKeys(GalleryScan(listOf(ambiguous.first()), emptyList()), unavailable) == setOf(ambiguous.first().id))
    }

    val recovery = RealtimeMediaBoundary.Snapshot(now - 30, mapOf(
        primary to RealtimeMediaBoundary.VolumeCheckpoint("rebuilt", 100, recoveredAt = now),
        card to RealtimeMediaBoundary.VolumeCheckpoint("card-version", 4, recoveredAt = now, laterVolume = true, firstMount = true)
    ), setOf(primary, card), true)
    val reused = photo(1, primary, "rebuilt", sent.name, 10)
    check(recovery.classify(reused) == RealtimeMediaScope.UNVERIFIED && reused.id != sent.id)
    check(recovery.classify(sent) == RealtimeMediaScope.UNVERIFIED)
    check(recovery.classify(reused.copy(modified = now + 1, generationAdded = 101)) == RealtimeMediaScope.LIVE)
    check(recovery.classify(reused.copy(generationAdded = 101)) == RealtimeMediaScope.UNVERIFIED)
    check(recovery.classify(photo(8, card, "card-version", "old.jpg")) == RealtimeMediaScope.HISTORY)

    // 模拟设备索引变化：只改隔离偏好中的旧版号，使用系统当前版号完成真实捕获与持久化。
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && primary in MediaStore.getExternalVolumeNames(context)) {
        val version = requireNotNull(mediaIndexVersion(context, primary))
        val prefs = context.getSharedPreferences("tg_realtime_boundary", Context.MODE_PRIVATE)
        fun installOldVolume(volumes: JSONObject) {
            val saved = JSONObject().put("since_seconds", now - 86400).put("volumes", volumes)
            check(prefs.edit().putString("boundary_v1", saved.toString()).commit())
        }
        val previous = JSONObject().put("version", "fixture-$version").put("generation", 1)
        for (anchoredVolume in listOf(primary, "absent-card")) {
            installOldVolume(JSONObject().put(anchoredVolume, previous))
            RealtimeMediaBoundary.loadOrCapture(context).snapshot(context)
            val stored = JSONObject(prefs.getString("boundary_v1", null)!!).getJSONObject("volumes").getJSONObject(primary)
            check(stored.getString("version") == version && stored.getLong("recovered_at") > 0)
            val after = photo(5, primary, version, "later.jpg", stored.getLong("generation") + 1).copy(
                modified = now + 60, added = now + 60)
            check(RealtimeMediaBoundary.loadOrCapture(context).snapshot(context).classify(after) == RealtimeMediaScope.LIVE)
        }
    }
}
