package com.local.tgphotosync

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import java.io.File
import java.util.UUID

/** 合成的“授权文件夹”：文件放在应用缓存里，文件编号仿照系统文件提供者的写法。 */
private class FixtureFolders(private val dir: File) : RecordingFolders.Source {
    val trees = mutableListOf<Uri>()
    private val documents = mutableMapOf<Uri, MutableList<Pair<String, File>>>()

    fun tree(id: String): Uri = DocumentsContract.buildTreeDocumentUri(RecordingFolders.AUTHORITY, id).also {
        trees.add(it)
        documents[it] = mutableListOf()
    }

    fun put(tree: Uri, documentId: String, content: ByteArray, modified: Long): File {
        val file = File(dir, "${documents.values.sumOf { it.size } + 1}.bin")
        file.writeBytes(content)
        check(file.setLastModified(modified))
        documents.getValue(tree).add(documentId to file)
        return file
    }

    private fun describe(id: String, file: File): RecordingFolders.FolderFile {
        val name = id.substringAfterLast('/')
        val mime = when (name.substringAfterLast('.').lowercase()) {
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "wav" -> "audio/x-wav"
            else -> "text/plain"
        }
        return RecordingFolders.FolderFile(Uri.fromFile(file), id, name, mime, file.length(), file.lastModified())
    }

    override fun folders(context: Context): List<Uri> = trees.toList()
    override fun list(context: Context, tree: Uri) =
        documents[tree].orEmpty().filter { it.second.exists() }.map { (id, file) -> describe(id, file) }
    override fun find(context: Context, uri: Uri) = documents.values.flatten()
        .firstOrNull { Uri.fromFile(it.second) == uri && it.second.exists() }?.let { (id, file) -> describe(id, file) }
}

/** 在独立进程与隔离偏好中运行；不联网、不读真实文件夹。 */
internal fun checkRecordingFolders(context: Context, result: Bundle) {
    check(context.packageName.endsWith(".preview") && Build.HARDWARE == "ranchu" && Build.VERSION.SDK_INT >= 30)
    check(Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    val run = UUID.randomUUID().toString().take(8)
    val dir = File(context.cacheDir, "folder-qa-$run").apply { mkdirs() }
    val fixture = FixtureFolders(dir)
    val original = RecordingFolders.source
    val resolver = context.contentResolver
    val primary = MediaStore.VOLUME_EXTERNAL_PRIMARY
    var mediaRow: Uri? = null
    val prefs = RecordingSettings.prefs(context)
    val markers = listOf(HomeRecordingOrigin.RECORDER, HomeRecordingOrigin.WECHAT)
    try {
        // 系统媒体库里有一份录音，稍后它所在的文件夹会被授权，应改由文件夹读取且只出现一次。
        val shared = "Recordings/FolderQA-$run/"
        mediaRow = checkNotNull(resolver.insert(MediaStore.Audio.Media.getContentUri(primary), ContentValues().apply {
            put("_display_name", "cover-$run.wav")
            put("relative_path", shared)
            put("mime_type", "audio/wav")
            put("is_pending", 1)
        }))
        checkNotNull(resolver.openOutputStream(mediaRow)).use { it.write(homeAudioFixture(9)) }
        check(resolver.update(mediaRow, ContentValues().apply { put("is_pending", 0) }, null, null) == 1)
        RecordingFolders.source = fixture
        check(RecordingLibrary.entries(context).count { it.file.name == "cover-$run.wav" } == 1)
        check(!RecordingLibrary.availableVolumes(context).contains(RecordingFolders.VOLUME))

        val old = System.currentTimeMillis() - 86_400_000L
        val miui = fixture.tree("primary:MIUI/sound_recorder")
        val base = "primary:MIUI/sound_recorder/"
        fixture.put(miui, base + "call_rec/通话录音@联系人_20261201.mp3", homeAudioFixture(1), old)
        fixture.put(miui, base + "微信通话录音_20261202.m4a", homeAudioFixture(2), old + 1_000)
        fixture.put(miui, base + "QQ语音通话_20261203.m4a", homeAudioFixture(3), old + 2_000)
        val plain = fixture.put(miui, base + "app_rec/录音_20261204.mp3", homeAudioFixture(4), old + 3_000)
        fixture.put(miui, base + "说明.txt", "不是录音".toByteArray(), old + 4_000)
        val covered = fixture.tree("primary:Recordings/FolderQA-$run")
        fixture.put(covered, "primary:${shared}cover-$run.wav", homeAudioFixture(9), old + 5_000)

        val rows = RecordingLibrary.entries(context).filter { RecordingLibrary.inFolder(it.file) }
        val byName = rows.associateBy { it.file.name }
        check(rows.size == 5 && "说明.txt" !in byName) { "文件夹录音：" + rows.map { it.file.name + "/" + it.origin } }
        check(byName.getValue("通话录音@联系人_20261201.mp3").let { it.origin == RecordingOrigin.CALL && it.homeOrigin == HomeRecordingOrigin.CALL })
        check(byName.getValue("微信通话录音_20261202.m4a").homeOrigin == HomeRecordingOrigin.WECHAT)
        check(byName.getValue("QQ语音通话_20261203.m4a").homeOrigin == HomeRecordingOrigin.QQ) { byName.getValue("QQ语音通话_20261203.m4a").toString() }
        check(byName.getValue("录音_20261204.mp3").let { it.origin == RecordingOrigin.RECORDER && it.homeOrigin == HomeRecordingOrigin.RECORDER })
        check(RecordingLibrary.entries(context).count { it.file.name == "cover-$run.wav" } == 1)
        check(byName.getValue("cover-$run.wav").volume == RecordingFolders.VOLUME)
        // 同一文件两次读取编号不变。
        check(RecordingLibrary.entries(context).filter { RecordingLibrary.inFolder(it.file) }.map { it.file.id }.toSet() ==
            rows.map { it.file.id }.toSet())
        result.putString("folder_recordings_classified",
            "PASS: call, WeChat, QQ and recorder files read from an authorized folder; text skipped; media-library copy counted once")

        val all = RecordingOrigin.entries.toSet()
        val draft = RecordingLibrary.historicalInventory(context, all, previewOnly = true)
        val folderIds = draft.choices.map { it.id }.filter { "@${RecordingFolders.VOLUME}!" in it }.toSet()
        check(folderIds == rows.map { it.file.id }.toSet())
        val selected = draft.select(context, folderIds, false)
        val scanned = selected.scan(context)
        check(scanned.size == 5 && scanned.all { it.expectedDigest != null })
        val target = scanned.single { it.name == "录音_20261204.mp3" }
        check(selected.currentFile(context, target) != null)
        plain.appendBytes(byteArrayOf(1, 2, 3))
        check(plain.setLastModified(old + 60_000))
        check(selected.currentFile(context, target) == null && selected.scan(context).size == 4)
        val trees = fixture.trees.toList()
        fixture.trees.clear()
        check(selected.inspect(context).offline[RecordingFolders.VOLUME] == 5)
        fixture.trees.addAll(trees)
        result.putString("folder_history_inventory",
            "PASS: confirmed folder list digests files, changed file is withheld and a revoked folder counts as offline")

        // 实时录音：开启时已有的文件不算新录音，开启后写完的才算，并按微信等来源区分。
        val boundary = HomeRecordingBoundary(context, run)
        val edit = prefs.edit().putString("home_session", run)
        markers.forEach { edit.putString("home_source_${it.name}", run) }
        boundary.mark(edit, markers.toSet(), opening = true, resume = false)
        check(edit.commit())
        check(boundary.scan().none { RecordingLibrary.inFolder(it.entry.file) })
        val later = System.currentTimeMillis() + 5_000L
        fixture.put(miui, base + "微信通话录音_新.m4a", homeAudioFixture(5), later)
        fixture.put(miui, base + "录音_新.mp3", homeAudioFixture(6), later + 1_000)
        val fresh = boundary.scan().filter { RecordingLibrary.inFolder(it.entry.file) }
        check(fresh.map { it.entry.file.name to it.origin }.toSet() == setOf(
            "微信通话录音_新.m4a" to HomeRecordingOrigin.WECHAT, "录音_新.mp3" to HomeRecordingOrigin.RECORDER))
        check(fresh.all { it.currentFile(context) != null })
        result.putString("folder_live_boundary",
            "PASS: files already in the folder are ignored; files written after opening are picked up with their source")
    } finally {
        RecordingFolders.source = original
        mediaRow?.let { resolver.delete(it, null, null) }
        dir.deleteRecursively()
        HomeRecordingSync.clearReadiness(run)
        val edit = prefs.edit().remove("home_session")
        markers.forEach { edit.remove("home_source_${it.name}").remove(HomeRecordingSync.boundaryKey(it)) }
        check(edit.commit())
    }
}
