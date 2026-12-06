package com.local.tgphotosync

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import java.io.ByteArrayOutputStream
import java.net.Proxy
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.security.MessageDigest
import java.security.cert.Certificate
import java.util.Base64
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

/** Run in its own instrumentation process. The caller isolates preferences and SQLite databases. */
internal fun checkRecordingAudit(context: Context, result: Bundle) {
    check(context.packageName.endsWith(".preview") && Build.HARDWARE == "ranchu" && Build.VERSION.SDK_INT >= 30)
    check(Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    val run = UUID.randomUUID().toString()
    val origin = HomeRecordingOrigin.QQ
    val markerKey = "home_source_${origin.name}"
    val prefs = RecordingSettings.prefs(context)
    val boundary = HomeRecordingBoundary(context, run)
    check(HomeRecordingSync.session(context) == null && HomeRecordingSync.markers(context).isEmpty())
    // Recreate the scanner's running source marker without launching the foreground service.
    val edit = prefs.edit().putString("home_session", run).putString(markerKey, run)
    boundary.mark(edit, setOf(origin), opening = true, resume = false)
    check(edit.commit())
    val uris = mutableListOf<Uri>()
    var alreadyDeleted: Uri? = null
    val resolver = context.contentResolver
    val primary = MediaStore.VOLUME_EXTERNAL_PRIMARY
    val collection = MediaStore.Audio.Media.getContentUri(primary)
    fun create(name: String): Uri {
        val uri = checkNotNull(resolver.insert(collection, ContentValues().apply {
            put("_display_name", "$run-$name.wav")
            put("relative_path", "Recordings/Tencent/MobileQQ/")
            put("mime_type", "audio/wav")
            put("is_pending", 1)
        }))
        uris.add(uri)
        checkNotNull(resolver.openOutputStream(uri)).use { it.write(homeAudioFixture(uris.size)) }
        check(resolver.update(uri, ContentValues().apply { put("is_pending", 0) }, null, null) == 1)
        return uri
    }
    try {
        val kept = create("keep")
        val excluded = create("exclude")
        val entries = RecordingLibrary.entries(context).filter { it.file.uri in uris }
        val file = entries.single { it.file.uri == kept }
        val draft = HistoricalRecordingInventory.capture(context, entries, mapOf(primary to mediaIndexVersion(context, primary)),
            entries.map { it.origin }.toSet(), previewOnly = true)
        check(runCatching { draft.select(context, emptySet(), false) }.isFailure)
        val selected = draft.select(context, setOf(file.file.id), true)
        check(selected.choices.map { it.id } == listOf(file.file.id) && selected.continueOnline)
        check(selected.scan(context).single().expectedDigest == recordingFixtureDigest(homeAudioFixture(1)))
        val card = file.copy(volume = "test-card", file = file.file.copy(id = "aud_8@test-card!version"))
        val version = checkNotNull(mediaIndexVersion(context, primary))
        val mixed = HistoricalRecordingInventory.catalog(listOf(file, card), mapOf(primary to version, card.volume to "v"), setOf(file.origin))
        val partial = mixed.inspect(setOf(primary), { version }) { volume, _ -> check(volume == primary); listOf(file) }
        check(partial.files.map { it.id } == listOf(file.file.id) && partial.offline == mapOf(card.volume to 1))
        check(partial.offlineIds == setOf(card.file.id) && !mixed.continueOnline && mixed.withOfflinePolicy(true).continueOnline)
        result.putString("selected_files_offline_volumes", "PASS: exact selected digest, omitted file and both offline-volume choices")

        check(boundary.scan().map { it.entry.file.uri }.containsAll(uris))
        check(resolver.update(kept, ContentValues().apply { put("is_trashed", 1) }, null, null) == 1)
        check(resolver.delete(excluded, null, null) == 1)
        alreadyDeleted = excluded
        repeat(2) { check(boundary.scan().none { it.entry.file.uri in uris }) }
        check(selected.scan(context).isEmpty())
        check(resolver.update(kept, ContentValues().apply { put("is_trashed", 0) }, null, null) == 1)
        check(boundary.scan().any { it.entry.file.uri == kept })
        result.putString("trashed_deleted_candidates", "PASS: cached rows removed; restored row reevaluated")
    } finally {
        uris.filterNot { it == alreadyDeleted }.forEach { resolver.delete(it, null, null) }
        HomeRecordingSync.clearReadiness(run)
        check(prefs.edit().remove("home_session").remove(markerKey)
            .remove(HomeRecordingSync.boundaryKey(origin)).commit())
    }
    checkRecordingWireEvidence(context, run, result)
}

private fun recordingFixtureDigest(content: ByteArray): String =
    Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(content))

private fun checkRecordingWireEvidence(context: Context, run: String, result: Bundle) {
    var http = 200
    val delivered = mutableListOf<Pair<String, String>>()
    URL.setURLStreamHandlerFactory { protocol -> if (protocol != "https") null else object : URLStreamHandler() {
        override fun openConnection(url: URL): URLConnection = error("fixture requires explicit route")
        override fun openConnection(url: URL, proxy: Proxy): URLConnection {
            check(proxy == Proxy.NO_PROXY && url.host == "api.telegram.org" && url.path.endsWith("/sendDocument"))
            return object : HttpsURLConnection(url) {
                private val body = ByteArrayOutputStream()
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getCipherSuite() = "fixture"
                override fun getLocalCertificates(): Array<Certificate>? = null
                override fun getServerCertificates(): Array<Certificate> = emptyArray()
                override fun getOutputStream() = body
                override fun getResponseCode(): Int {
                    if (http == 200) {
                        val wire = body.toString("ISO-8859-1")
                        val target = wire.substringAfter("name=\"chat_id\"\r\n\r\n").substringBefore("\r\n")
                        val bytes = wire.substringAfter("application/octet-stream\r\n\r\n").substringBeforeLast("\r\n--")
                        delivered += target to bytes
                    }
                    return http
                }
                override fun getInputStream() = TelegramReceiptFixtures.document(1, delivered.last().first.toLong()).byteInputStream()
                override fun getErrorStream() = """{"ok":false,"error_code":$http,"description":"test rejection"}""".byteInputStream()
            }
        }
    } }
    val token = "12345678:" + run.replace("-", "")
    val sender = TelegramSender(context, token, {}, {})
    val a = "-10000111"
    val b = "-10000222"
    val original = "AAAA"
    val replaced = "BBBB"
    val file = RecordingFile("audit-$run", Uri.EMPTY, "fixture.wav", 4, 1000, generationModified = 1)
    RecordingJournal(context).use { journal ->
        fun attempt(target: String, row: RecordingFile, content: String) {
            var time = 0L
            val pump = RecordingPump(context.cacheDir, journal, target, {}, {}, now = { time },
                onRejectedCredential = { ForwardingRoutes.recordRejectedCredential(context, token, it) })
            fun pass() = pump.pass(listOf(row), { row }, { content.byteInputStream() }, sender)
            pass()
            time = 6500L
            pass()
        }
        attempt(a, file, original)
        attempt(b, file, original)
        val newer = file.copy(generationModified = 2)
        attempt(a, newer, replaced)
        attempt(a, newer.copy(id = "duplicate-$run"), original)
        val hash = recordingFixtureDigest(original.toByteArray())
        val changed = newer.copy(id = "replaced-$run", expectedDigest = hash)
        attempt(a, changed, replaced)
        check(journal.terminalStates(a, listOf(changed))[changed.id] == "changed")
        check(journal.hasSent(a, hash) && journal.hasSent(b, hash) && journal.hasSent(a, recordingFixtureDigest(replaced.toByteArray())))
        check(delivered == listOf(a to original, b to original, a to replaced))
        check(journal.recent().any { it.state == "skip" && it.target == a })
        result.putString("target_digest_wire_bytes", "PASS: two targets, same-time same-size replacement, old digest preserved; unconfirmed bytes blocked")

        for (code in listOf(403, 404, 401)) {
            http = code
            runCatching { attempt(a, file.copy(id = "error-$code-$run"), "E" + code) }
            check((ForwardingRoutes.credentialRejection(context, token) != null) == (code == 401))
            check(journal.pending() == null)
        }
        check(runCatching { ForwardingRoutes.usableToken(context, token) }.isFailure)
        result.putString("definite_recording_auth_only", "PASS: only a confirmed 401 blocks reuse; 403 and method 404 retain credentials")
    }
}
