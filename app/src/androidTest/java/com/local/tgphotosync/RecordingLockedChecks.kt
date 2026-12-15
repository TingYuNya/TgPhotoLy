package com.local.tgphotosync

import android.app.Instrumentation
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * 录音机锁定录音与手动分享：模拟 Shizuku 可用 / 掉线，确认录音机录音（新录音和历史补传）发送、
 * 掉线时其他录音照常发送并提示、恢复后继续；从其他 App 分享的录音复制后发送、发完删除副本，
 * 与录音机录音同名同大小时不重复发送；拒绝 file:// 链接、本软件自己的内容和非录音文件。全程离线。
 */
internal fun checkRecordingLocked(test: Instrumentation, output: Bundle) {
    val ctx = test.targetContext
    check(Build.VERSION.SDK_INT >= 30 && Build.HARDWARE == "ranchu")
    check(ctx.packageName == "com.local.tgphotosync.preview")
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork == null)

    val token = "123456789:OnlyForOfflineFixtureABCDEFGHIJKLMNOP"
    val target = "-1000123456792"
    check(ForwardingRoutes.saveBotToken(ctx, token, history = false))
    check(RealtimeSyncSettings.setTarget(ctx, target, token))
    val previousSources = RealtimePhotoSources.load(ctx)
    val since = System.currentTimeMillis()
    // 授权的录音文件夹（假），放一条新的微信录音。
    val folder = File(ctx.cacheDir, "recording-locked-fixture").apply { deleteRecursively(); mkdirs() }
    val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMIUI%2Fsound_recorder")
    val folderFiles = CopyOnWriteArrayList<RecordingDocument>()
    fun putFolder(name: String, bytes: ByteArray) {
        val file = File(folder, name).apply { writeBytes(bytes) }
        folderFiles.add(RecordingDocument(Uri.fromFile(file), "primary:MIUI/sound_recorder/app_rec/$name", name,
            bytes.size.toLong(), file.lastModified()))
    }
    // 录音机私有目录（假），由模拟的 Shizuku 读取。
    val recorder = File(ctx.cacheDir, "recorder-fixture").apply { deleteRecursively(); mkdirs() }
    val shizuku = AtomicReference(LockedRecordingState.READY)
    fun putRecorder(relative: String, bytes: ByteArray, modified: Long = System.currentTimeMillis()) {
        File(recorder, relative).apply { parentFile?.mkdirs(); writeBytes(bytes); setLastModified(modified) }
    }
    val oldRecorder = "标准录音 001.m4a"
    val newRecorder = "标准录音 002.m4a"
    val lateRecorder = "会议录音 003.m4a"
    val newRecorderBytes = ByteArray(700) { (it % 17).toByte() }
    putRecorder("Recordings/$oldRecorder", ByteArray(600) { 1 }, since - 86_400_000L)

    val captions = ConcurrentHashMap<String, MutableList<String>>()
    val arrived = CopyOnWriteArrayList<String>()
    interceptRecordingReceipts { method, body ->
        check(method == "sendDocument")
        val wire = body.toString(Charsets.ISO_8859_1)
        val boundary = wire.substringBefore("\r\n").removePrefix("--")
        val name = String(wire.substringAfter("filename=\"").substringBefore('"').toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        val caption = String(wire.substringAfter("name=\"caption\"\r\n\r\n").substringBefore("\r\n--$boundary")
            .toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        captions.getOrPut(name) { CopyOnWriteArrayList() }.add(caption)
        arrived.add(name)
        JSONObject(TelegramReceiptFixtures.document(9100 + arrived.size, target.toLong())).apply {
            getJSONObject("result").getJSONObject("document").put("file_name", name).put("mime_type", "audio/mp4")
        }.toString()
    }
    val intent = Intent(ctx, SyncService::class.java).setAction(SyncService.ACTION_START_REALTIME)
    fun await(label: String, timeoutMs: Long = 60_000, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < end) {
                "$label 超时 / ${RecordingRelay.status} / ${RecordingRelay.trace} / 已送达 ${arrived.size}"
            }
            Thread.sleep(50)
        }
    }

    check(RealtimePhotoSources.save(ctx, setOf(PhotoOrigin.CAMERA)))
    RecordingAccess.source = object : RecordingAccess.Source {
        override fun granted(context: Context, tree: Uri) = true
        override fun list(context: Context, tree: Uri) = folderFiles.toList()
    }
    LockedRecordings.source = object : LockedRecordings.Source {
        override fun state(context: Context) = shizuku.get()
        override fun list(context: Context): List<String> {
            check(shizuku.get() == LockedRecordingState.READY)
            return recorder.walkTopDown().filter { it.isFile }.map {
                "${it.relativeTo(recorder).path}\t${it.length()}\t${it.lastModified()}"
            }.toList()
        }
        override fun open(context: Context, relativePath: String): InputStream? =
            File(recorder, relativePath).takeIf { it.isFile }?.inputStream()
    }
    check(RecordingAccess.prefs(ctx).edit().putString("folder", tree.toString()).putLong("since", since).commit())
    RecordingRelay.stableMs = 600L
    RecordingRelay.testConnectionRetry = TelegramConnectionRetry({})
    val mediaUris = ArrayList<Uri>()
    Closeable {
        ctx.stopService(intent)
        await("结束测试服务") { !SyncService.snapshot.running }
        RecordingRelay.stableMs = RecordingRelay.STABLE_MS
        RecordingRelay.testConnectionRetry = null
        RecordingAccess.prefs(ctx).edit().clear().commit()
        LockedRecordings.prefs(ctx).edit().clear().commit()
        RealtimePhotoSources.save(ctx, previousSources)
        mediaUris.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
        SharedRecordings.dir(ctx).deleteRecursively()
        folder.deleteRecursively()
        recorder.deleteRecursively()
    }.use {
        ctx.startForegroundService(intent)
        await("实时监听启动") { SyncService.snapshot.running && SyncService.snapshot.scanComplete }
        check(RecordingAccess.setEnabled(ctx, LiveRouteSlot.FIRST, true))
        check(LockedRecordings.setEnabled(ctx, true))

        // Shizuku 可用：录音机新录音实时发送，旧录音补传。
        putRecorder("Recordings/$newRecorder", newRecorderBytes)
        SyncService.requestRecordingScan()
        await("录音机录音送达") { newRecorder in arrived && oldRecorder in arrived }
        check("录音机录音" in captions.getValue(newRecorder).single() && "历史补传" !in captions.getValue(newRecorder).single())
        check("录音机录音（历史补传）" in captions.getValue(oldRecorder).single())
        output.putString("locked_recorder_delivery", "PASS: 经 Shizuku 读取录音机受保护目录，新录音发送、旧录音补传")

        // Shizuku 掉线（例如手机重启）：提示重新启动，其他录音照常发送；恢复后继续。
        shizuku.set(LockedRecordingState.NOT_RUNNING)
        putRecorder("Recordings/$lateRecorder", ByteArray(800) { 9 })
        putFolder("微信录音 掉线期间_20261215090000.aac", ByteArray(900) { 4 })
        SyncService.requestRecordingScan()
        await("掉线时文件夹录音照常发送") { "微信录音 掉线期间_20261215090000.aac" in arrived }
        await("掉线提示") { RecordingRelay.status?.contains("Shizuku 没有运行") == true }
        check(lateRecorder !in arrived)
        shizuku.set(LockedRecordingState.READY)
        SyncService.requestRecordingScan()
        await("恢复后录音机录音送达") { lateRecorder in arrived }
        output.putString("locked_shizuku_down", "PASS: Shizuku 停止时其他录音照常发送并提示重新启动，恢复后继续发送")

        // 手动分享：拒绝不安全或非录音的内容。
        val ownFile = File(ctx.filesDir, "secret.m4a").apply { writeBytes(ByteArray(10)) }
        check(SharedRecordings.accept(ctx, listOf(Uri.fromFile(ownFile))) is SharedRecordings.Result.Rejected)
        check(SharedRecordings.accept(ctx, listOf(Uri.parse("content://${ctx.packageName}.files/secret.m4a"))) is
            SharedRecordings.Result.Rejected)
        ownFile.delete()
        val notAudio = insertAudio(ctx, "说明.txt", ByteArray(20), "text/plain", mediaUris, downloads = true)
        check(SharedRecordings.accept(ctx, listOf(notAudio)) is SharedRecordings.Result.Rejected)

        // 分享与录音机里同名同大小的录音：视为同一条，不重复发送，副本删除。
        val duplicate = insertAudio(ctx, newRecorder, newRecorderBytes, "audio/mp4", mediaUris)
        val fresh = insertAudio(ctx, "分享录音 004.m4a", ByteArray(1000) { 6 }, "audio/mp4", mediaUris)
        val accepted = SharedRecordings.accept(ctx, listOf(duplicate, fresh))
        check(accepted == SharedRecordings.Result.Accepted(2)) { "分享录音接收结果不符：$accepted" }
        await("分享录音送达") { "分享录音 004.m4a" in arrived }
        await("分享副本清理") { SharedRecordings.dir(ctx).listFiles().orEmpty().isEmpty() }
        check(captions.getValue(newRecorder).size == 1) { "同一条录音分享后被重复发送" }
        check(arrived.size == arrived.toSet().size) { "录音被重复发送：$arrived" }
        output.putString("recording_share_import", "PASS: 分享的录音复制后发送并删除副本，与录音机同一条录音不重复发送，不安全或非录音内容被拒绝")
    }
}

private fun insertAudio(ctx: Context, name: String, bytes: ByteArray, mime: String, created: MutableList<Uri>,
                        downloads: Boolean = false): Uri {
    val collection = if (downloads) MediaStore.Downloads.EXTERNAL_CONTENT_URI else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
    val folder = if (downloads) "Download/TgPhotoLyShareTest" else "Music/TgPhotoLyShareTest"
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        put(MediaStore.MediaColumns.MIME_TYPE, mime)
        put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
    }
    val uri = checkNotNull(ctx.contentResolver.insert(collection, values)) { "无法创建测试分享文件" }
    created.add(uri)
    ctx.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
    return uri
}
