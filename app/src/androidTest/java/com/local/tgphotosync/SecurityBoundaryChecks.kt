package com.local.tgphotosync

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import java.util.UUID

internal fun checkSecurityBoundaries(ctx: Context, result: Bundle) {
    check(ctx.packageName.endsWith(".preview") && Build.HARDWARE == "ranchu" && Build.VERSION.SDK_INT >= 30)
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    val resolver = ctx.contentResolver
    val folder = "Recordings/Tencent/MobileQQ/"
    val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val prefix = UUID.randomUUID().toString()
    val rows = mutableListOf<Uri>()
    fun create(name: String): Uri {
        val uri = checkNotNull(resolver.insert(collection, ContentValues().apply {
            put("_display_name", "$prefix-$name.wav")
            put("relative_path", folder)
            put("mime_type", "audio/wav")
            put("is_pending", 1)
        }))
        rows.add(uri)
        checkNotNull(resolver.openOutputStream(uri)).use { it.write(homeAudioFixture(rows.size)) }
        return uri
    }
    fun publish(uri: Uri) = check(resolver.update(uri, ContentValues().apply { put("is_pending", 0) }, null, null) == 1)
    val origin = HomeRecordingOrigin.QQ
    val origins = setOf(origin)
    val markerKey = "home_source_${origin.name}"
    val prefs = RecordingSettings.prefs(ctx)
    fun start(resume: Boolean): HomeRecordingBoundary {
        val run = UUID.randomUUID().toString()
        val edit = prefs.edit().putString("home_session", run).putString(markerKey, prefix)
        return HomeRecordingBoundary(ctx, run).also {
            it.mark(edit, origins, opening = true, resume = resume)
            check(edit.commit())
        }
    }
    try {
        check(HomeRecordingSync.session(ctx) == null && HomeRecordingSync.markers(ctx).isEmpty())
        val original = start(false)
        val early = create("before-worker").also(::publish)
        fun HomeRecordingBoundary.ids() = scan().map { it.entry.file.uri.lastPathSegment }.toSet()
        check(early.lastPathSegment in original.ids())
        val pending = create("pending")
        check(pending.lastPathSegment !in original.ids())
        publish(pending)
        check(pending.lastPathSegment in original.ids())
        val run = checkNotNull(prefs.getString("home_session", null))
        check(HomeRecordingSync.finish(ctx, run, "测试暂停"))
        val privateRow = create("private").also(::publish)
        val resumed = start(true)
        val newRow = create("accepted").also(::publish)
        val eligible = resumed.ids()
        check(early.lastPathSegment in eligible && newRow.lastPathSegment in eligible && privateRow.lastPathSegment !in eligible)
        result.putString("recording_consent", "PASS: before-first-scan and published rows included; pause gap excluded; earlier backlog preserved")
        val entry = RecordingLibrary.entries(ctx).single { it.file.uri.lastPathSegment == newRow.lastPathSegment }
        val inventory = HistoricalRecordingInventory.capture(ctx, listOf(entry),
            mapOf(entry.volume to mediaIndexVersion(ctx,entry.volume)), setOf(entry.origin))
        check(inventory.currentFile(ctx,entry.file) != null)
        check(resolver.update(newRow, ContentValues().apply { put("relative_path","Recordings/MIUI/sound_recorder/") }, null, null) == 1)
        check(inventory.scan(ctx).isEmpty() && inventory.currentFile(ctx,entry.file) == null)
        check(inventory.missingExamples(emptySet()) == listOf(entry.file.name) && inventory.confirmedCount == 1)
        result.putString("frozen_inventory", "PASS: same row moved outside the confirmed source refused; missing name retained")
        RecordingJournal(ctx).use { db ->
            val a = "-1000000000001"
            val b = "-1000000000002"
            val file = entry.file
            val digest = checkNotNull(inventory.confirmedVersions.getValue(file.id).digest)
            db.put(file, a, "sent", digest = digest)
            check(db.hasSent(a, digest) && !db.hasSent(b, digest))
            check(db.terminalStates(b,listOf(file)).isEmpty())
            db.put(file,b,"pending")
            db.clearUnsent(file.id,b)
            check(db.terminalStates(a,listOf(file))[file.id] == "sent")
            db.put(file,b,"sent",digest = digest)
            check(db.hasSent(b,digest) && db.statesForVersions(a, inventory.confirmedVersions).size == 1)
            result.putString("target_scoped_receipts", "PASS: independent targets, retry clears only its own checkpoint")
            val sql = db.writableDatabase
            sql.beginTransaction()
            try {
                repeat(8700) { sql.insertUploadEvent("synthetic", "recording", "observed", UploadLogStage.DISCOVERED) }
                sql.setTransactionSuccessful()
            } finally { sql.endTransaction() }
            val count = sql.rawQuery("SELECT COUNT(*) FROM developer_upload_events",null).use { it.moveToFirst(); it.getInt(0) }
            check(count in 8192..8447 && db.hasSent(a,digest))
            result.putString("bounded_diagnostics", "PASS: old diagnostics trimmed; verified receipts retained")
        }
        val token = "100000021:OnlyForOfflineSecurity${prefix.replace("-", "")}"
        val target = "-1000000000001"
        check(ForwardingRoutes.saveBotToken(ctx, token, history = false))
        check(RealtimeSyncSettings.setTarget(ctx, target, token))
        check(LiveForwardRoutes.setRecordingSources(ctx, LiveRouteSlot.FIRST, origins))
        check(SyncContinuity.setEnabled(ctx, false))
        val active = checkNotNull(prefs.getString("home_session", null))
        val boot = SyncContinuity.bootCount(ctx)
        val route = RecordingConsent.liveRoute(ctx)
        check(RecordingConsent.grant(ctx, active, prefs.edit().putInt("home_session_boot", boot), route))
        check(HomeRecordingSync.mayRun(ctx, active))
        check(prefs.edit().putInt("home_session_boot", boot - 1).commit())
        check(!HomeRecordingSync.mayRun(ctx,active) && !HomeRecordingSync.isActive(ctx))
        result.putString("cross_boot_privacy", "PASS: previous-boot session cleared with auto-resume disabled")
    } finally {
        rows.forEach { resolver.delete(it, null, null) }
        prefs.getString("home_session", null)?.let { HomeRecordingSync.finish(ctx, it, "测试清理") }
        check(prefs.edit().remove(markerKey).remove(HomeRecordingSync.boundaryKey(origin)).commit())
    }
}
