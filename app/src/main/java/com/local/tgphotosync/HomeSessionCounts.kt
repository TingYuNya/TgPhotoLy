package com.local.tgphotosync

import android.content.Context
import android.database.sqlite.SQLiteDatabase

/** Watermarks from the explicit home start keep stats across service restarts and source changes. */
internal class HomeSessionCounts(context: Context) {
    data class Totals(val photos: Long = 0, val videos: Long = 0, val recordings: Int = 0)
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("home_session_counts", Context.MODE_PRIVATE)
    private var lastAlbum = -1L
    private var lastAudio = -1L
    @Volatile var totals = Totals()
        private set

    private fun albumHead(db: SQLiteDatabase) = db.rawQuery(
        "SELECT COALESCE(MAX(log_id), 0) FROM sync_log", null
    ).use { it.moveToFirst(); it.getLong(0) }

    // Calls to begin and read are serialized on the activity's background executor.
    fun begin() {
        val album = SyncDbHelper(app).use { albumHead(it.readableDatabase) }
        val audio = RecordingJournal(app, live = true).use { it.latestEventId() }
        check(prefs.edit().putLong("album", album).putLong("audio", audio).commit())
        lastAlbum = album
        lastAudio = audio
        totals = Totals()
    }

    fun read(): Totals? {
        if (!prefs.contains("album") || !prefs.contains("audio")) return null
        var updated = totals
        SyncDbHelper(app).use { helper ->
            val db = helper.readableDatabase
            val head = albumHead(db)
            if (head != lastAlbum) {
                val args = arrayOf(prefs.getLong("album", 0).toString(), head.toString())
                db.rawQuery("""SELECT COUNT(DISTINCT CASE WHEN media_id GLOB 'img_*' THEN media_id END),
                    COUNT(DISTINCT CASE WHEN media_id GLOB 'vid_*' THEN media_id END) FROM sync_log
                    WHERE log_id > ? AND log_id <= ? AND log_scope='realtime' AND status='ok'""", args).use {
                    it.moveToFirst()
                    updated = updated.copy(photos = it.getLong(0), videos = it.getLong(1))
                }
                lastAlbum = head
                totals = updated
            }
        }
        RecordingJournal(app, live = true).use { journal ->
            val head = journal.latestEventId()
            if (lastAudio != head) {
                updated = updated.copy(recordings = journal.sentParentsAfter(prefs.getLong("audio", 0)))
                lastAudio = head
                totals = updated
            }
        }
        return totals
    }
}
