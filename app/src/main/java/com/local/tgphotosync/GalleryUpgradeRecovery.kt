package com.local.tgphotosync

import android.database.sqlite.SQLiteDatabase

/** v18 已明确记录说明格式被拒绝。只给原来获准的目标重新排队，保留旧日志。由升级事务调用。 */
internal fun recoverRejectedGalleryCaptions(db: SQLiteDatabase) {
    val reason = "Telegram 无法解析消息的文字格式，请检查同步说明后重试"
    val known = arrayOf(200, 400).map { "[TG-400] 媒体上传失败（HTTP $it，Telegram 400）：$reason" }.toTypedArray()
    db.execSQL("""CREATE TEMP TABLE caption_retry_v19 (
        media_id TEXT NOT NULL, channel_key TEXT NOT NULL, PRIMARY KEY(media_id,channel_key))""")
    try {
        db.execSQL("""INSERT INTO caption_retry_v19
            SELECT f.media_id,f.channel_key FROM gallery_target_failure f
            JOIN gallery_target_delivery t ON t.media_id=f.media_id AND t.channel_key=f.channel_key
            JOIN media_records m ON m.media_id=f.media_id
            WHERE f.detail IN (?,?) AND t.confirmed_at IS NULL AND m.status='fail' AND m.log_scope='realtime'
            AND NOT EXISTS(SELECT 1 FROM pending_delivery p WHERE p.media_id=f.media_id)
            AND NOT EXISTS(SELECT 1 FROM pending_archive_members a WHERE a.media_id=f.media_id)""", known)
        db.execSQL("""DELETE FROM gallery_target_failure WHERE EXISTS(SELECT 1 FROM caption_retry_v19 c
            WHERE c.media_id=gallery_target_failure.media_id AND c.channel_key=gallery_target_failure.channel_key)""")
        // 更新为 retry 会触发旧版的整项清理。仍有其他目标的失败时必须保留 fail。
        db.execSQL("""UPDATE media_records SET status='retry' WHERE status='fail' AND detail IN (?,?)
            AND media_id IN (SELECT media_id FROM caption_retry_v19)
            AND NOT EXISTS(SELECT 1 FROM gallery_target_failure f WHERE f.media_id=media_records.media_id)""", known)
    } finally {
        db.execSQL("DROP TABLE caption_retry_v19")
    }
}
