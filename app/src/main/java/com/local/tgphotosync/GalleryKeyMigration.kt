package com.local.tgphotosync

import android.database.sqlite.SQLiteDatabase

private data class LegacyMediaRow(val name: String?, val updatedAt: Long)

internal fun SyncDbHelper.hasLegacyGalleryKeys(): Boolean {
    val query = listOf("media_records", "pending_delivery", "pending_archive_members").joinToString(" UNION ALL ") {
        "SELECT 1 FROM $it WHERE instr(media_id, '!') = 0"
    }
    return readableDatabase.rawQuery("$query LIMIT 1", null).use { it.moveToFirst() }
}

/** 老版本只在两个卷本轮恰好重号时保存卷名。缺少唯一匹配时保留原账本和待核对记录。 */
internal fun SyncDbHelper.reconcileGalleryKeys(
    scan: GalleryScan, baseline: RealtimeMediaBoundary.Snapshot?
): Set<String> {
    val db = writableDatabase
    db.beginTransaction()
    try {
        val held = migrateGalleryKeys(db, scan, baseline)
        db.setTransactionSuccessful()
        return held
    } finally {
        db.endTransaction()
    }
}

private fun migrateGalleryKeys(
    db: SQLiteDatabase, scan: GalleryScan, baseline: RealtimeMediaBoundary.Snapshot?
): Set<String> {
    val legacy = mutableMapOf<String, MutableList<LegacyMediaRow>>()
    db.rawQuery("""
        SELECT media_id, file_name, updated_at FROM media_records WHERE instr(media_id, '!') = 0
        UNION ALL SELECT media_id, file_name, updated_at FROM pending_delivery WHERE instr(media_id, '!') = 0
        UNION ALL SELECT m.media_id, m.file_name, d.updated_at FROM pending_archive_members m
            JOIN pending_delivery d ON d.id = m.delivery_id WHERE instr(m.media_id, '!') = 0
    """.trimIndent(), null).use { rows ->
        while (rows.moveToNext()) {
            val key = rows.getString(0)
            if (key.startsWith("img_") || key.startsWith("vid_")) {
                legacy.getOrPut(key, ::mutableListOf).add(LegacyMediaRow(rows.getString(1), rows.getLong(2)))
            }
        }
    }
    if (legacy.isEmpty()) return emptySet()
    val candidates = mutableMapOf<String, MutableList<MediaItem>>()
    for (item in scan.items) {
        if ('!' !in item.id) continue
        val scoped = item.id.substringBefore('!')
        val bare = scoped.substringBefore('@')
        if (scoped in legacy) candidates.getOrPut(scoped, ::mutableListOf).add(item)
        if (bare in legacy) candidates.getOrPut(bare, ::mutableListOf).add(item)
    }
    val held = mutableSetOf<String>()
    val renames = mutableMapOf<String, MediaItem>()
    for ((key, items) in candidates) {
        val claims = legacy.getValue(key)
        val earliest = claims.minOf { it.updatedAt } / 1000
        val latest = claims.maxOf { it.updatedAt } / 1000
        val possible = items.filter { item ->
            // 重建后已确证的新行与旧回执无关，即使数字行号已被复用。
            val oldEpoch = baseline?.canAssociateLegacy(item) == true
            val newlyPublished = !oldEpoch && baseline?.classify(item) == RealtimeMediaScope.LIVE
            !newlyPublished && ((item.added ?: 0) <= latest || claims.any { it.name == item.name })
        }
        val matching = possible.filter { item ->
            baseline?.canAssociateLegacy(item) == true && (item.added ?: 0) in 1..earliest &&
                claims.all { it.name == item.name }
        }
        val only = matching.singleOrNull()
        if (scan.complete && only != null && ('@' in key || baseline?.allOriginalVolumesOnline == true)) {
            renames[key] = only
        } else {
            possible.forEach { held.add(it.id) }
        }
    }
    if (renames.isEmpty()) return held

    // 单次批量改键，避免对几万行同步日志逐张全表扫描；事务期间临时表固定在同一连接。
    db.execSQL("CREATE TEMP TABLE IF NOT EXISTS gallery_key_moves (old_id TEXT PRIMARY KEY, new_id TEXT NOT NULL, name TEXT NOT NULL)")
    db.execSQL("CREATE INDEX IF NOT EXISTS temp.gallery_key_destination ON gallery_key_moves(new_id)")
    db.execSQL("DELETE FROM gallery_key_moves")
    db.compileStatement("INSERT INTO gallery_key_moves VALUES (?, ?, ?)").use { statement ->
        for ((old, item) in renames) {
            statement.bindString(1, old)
            statement.bindString(2, item.id)
            statement.bindString(3, item.name)
            statement.executeInsert()
        }
    }
    val conflicts = mutableSetOf<String>()
    db.rawQuery("""
        SELECT new_id FROM gallery_key_moves GROUP BY new_id HAVING COUNT(*) > 1
        UNION SELECT new_id FROM gallery_key_moves JOIN media_records ON media_id = new_id
        UNION SELECT new_id FROM gallery_key_moves JOIN pending_delivery ON media_id = new_id
        UNION SELECT new_id FROM gallery_key_moves JOIN pending_archive_members ON media_id = new_id
    """.trimIndent(), null).use { cursor -> while (cursor.moveToNext()) conflicts.add(cursor.getString(0)) }
    if (conflicts.isNotEmpty()) {
        held.addAll(conflicts)
        db.compileStatement("DELETE FROM gallery_key_moves WHERE new_id = ?").use { remove ->
            for (id in conflicts) {
                remove.bindString(1, id)
                remove.executeUpdateDelete()
            }
        }
    }
    for (table in listOf("media_records", "pending_delivery", "pending_archive_members", "sync_log")) {
        val sameName = if (table == "sync_log") " AND m.name = $table.file_name" else ""
        db.execSQL("""
            UPDATE $table SET media_id = (SELECT m.new_id FROM gallery_key_moves m WHERE m.old_id = $table.media_id)
            WHERE EXISTS (SELECT 1 FROM gallery_key_moves m WHERE m.old_id = $table.media_id $sameName)
        """.trimIndent())
    }
    db.execSQL("DELETE FROM gallery_key_moves")
    return held
}
