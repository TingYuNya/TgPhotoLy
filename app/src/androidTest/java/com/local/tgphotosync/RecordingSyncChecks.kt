package com.local.tgphotosync

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.net.Proxy
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.security.cert.Certificate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

/**
 * 录音同步：授权判断与分类规则；只发授权后的新录音、写完才发、不重复；
 * 回执丢失时补发一次并标「（补）」；授权失效后暂停。全程离线，合成录音文件，不读取真实录音。
 */
internal fun checkRecordingSync(test: Instrumentation, output: Bundle) {
    val ctx = test.targetContext
    check(Build.VERSION.SDK_INT >= 30 && Build.HARDWARE == "ranchu")
    check(ctx.packageName == "com.local.tgphotosync.preview")
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork == null)

    checkRecordingRules()
    // 发送次数只在大小变化时清零：修改时间被系统改写不能让失败次数归零，否则同一条录音会无限重发。
    SyncDbHelper(ctx).use { db ->
        val id = "ledger-check:" + System.nanoTime()
        val doc = RecordingDocument(Uri.parse("content://offline/ledger"), id, "a.m4a", 100, 1_000)
        try {
            check(db.beginRecordingDelivery(doc, "k") == 1)
            db.finishRecordingDelivery(id, "k", "unconfirmed", "离线")
            check(db.beginRecordingDelivery(doc.copy(modified = 9_000), "k") == 2) { "修改时间变化后次数被清零" }
            check(db.beginRecordingDelivery(doc.copy(size = 200), "k") == 1) { "大小变化应视为新版本" }
        } finally {
            db.writableDatabase.delete("recording_deliveries", "document_id=?", arrayOf(id))
        }
    }
    output.putString("recording_rules", "PASS: 文件夹选择判断正确，红米通话、微信、QQ 录音分类正确，通话时间识别正确，发送次数只在内容变化时清零")

    val token = "123456789:OnlyForOfflineFixtureABCDEFGHIJKLMNOP"
    val target = "-1000123456791"
    check(ForwardingRoutes.saveBotToken(ctx, token, history = false))
    check(RealtimeSyncSettings.setTarget(ctx, target, token))
    val previousSources = RealtimePhotoSources.load(ctx)
    val folder = File(ctx.cacheDir, "recording-fixture").apply { deleteRecursively(); mkdirs() }
    val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMIUI%2Fsound_recorder")
    val granted = AtomicBoolean(true)
    val files = CopyOnWriteArrayList<RecordingDocument>()
    val since = System.currentTimeMillis()
    fun put(relative: String, name: String, bytes: ByteArray, modified: Long = System.currentTimeMillis()): RecordingDocument {
        val file = File(folder, name).apply { writeBytes(bytes); setLastModified(modified) }
        val doc = RecordingDocument(Uri.fromFile(file), "primary:MIUI/sound_recorder/$relative$name", name,
            bytes.size.toLong(), modified)
        // 模拟写入线程与主线程会同时更新清单：Kotlin 的 removeAll 在并发下不是原子操作，可能挤掉别的条目，必须加锁。
        synchronized(files) {
            files.removeAll { it.documentId == doc.documentId }
            files.add(doc)
        }
        return doc
    }
    val oldName = "张三(13800000000)_20261201090000.mp3"
    val callName = "张三(13800000000)_20261214103000.mp3"
    val wechatName = "微信录音 李四_20261214110000.aac"
    val qqName = "QQ录音 王五_20261214120000.aac"
    val lateName = "微信录音 赵六_20261214130000.aac"
    val callBytes = ByteArray(6000) { (it % 251).toByte() }
    val wechatBytes = ByteArray(3000) { (it % 13).toByte() }
    val qqBytes = ByteArray(2000) { (it % 7).toByte() }
    put("call_rec/", oldName, ByteArray(500), since - 3_600_000L)
    val olderName = "微信录音 历史_20261130080000.aac"
    put("app_rec/", olderName, ByteArray(400) { 5 }, since - 7_200_000L)

    val arrived = CopyOnWriteArrayList<String>()
    val captions = ConcurrentHashMap<String, MutableList<String>>()
    val bodies = ConcurrentHashMap<String, ByteArray>()
    val loseFirstQqReceipt = AtomicBoolean(true)
    interceptRecordingReceipts { method, body ->
        check(method == "sendDocument") { "收到未预期的请求 $method" }
        val wire = body.toString(Charsets.ISO_8859_1)
        val boundary = wire.substringBefore("\r\n").removePrefix("--")
        check(wire.contains("name=\"chat_id\"\r\n\r\n$target\r\n"))
        val rawName = wire.substringAfter("filename=\"").substringBefore('"')
        val name = String(rawName.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        val caption = String(wire.substringAfter("name=\"caption\"\r\n\r\n").substringBefore("\r\n--$boundary")
            .toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        val document = wire.substringAfter("filename=\"$rawName\"").substringAfter("\r\n\r\n")
            .removeSuffix("\r\n--$boundary--\r\n").toByteArray(Charsets.ISO_8859_1)
        captions.getOrPut(name) { CopyOnWriteArrayList() }.add(caption)
        bodies[name] = document
        // QQ 录音的第一次回执内容不完整，模拟回执丢失。
        if (name == qqName && loseFirstQqReceipt.getAndSet(false)) return@interceptRecordingReceipts "{\"ok\":true}"
        arrived.add(name)
        JSONObject(TelegramReceiptFixtures.document(8600 + arrived.size, target.toLong())).apply {
            getJSONObject("result").getJSONObject("document")
                .put("file_name", name).put("mime_type", "audio/mpeg").put("file_size", document.size)
        }.toString()
    }

    val intent = Intent(ctx, SyncService::class.java).setAction(SyncService.ACTION_START_REALTIME)
    fun await(label: String, timeoutMs: Long = 60_000, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < end) {
                "$label 超时 / ${SyncService.snapshot.displayStatus} / ${RecordingRelay.status} / " +
                    "${RecordingRelay.trace} / 发送尝试 ${captions.mapValues { it.value.size }.values} / ${arrived.size}"
            }
            Thread.sleep(50)
        }
    }

    check(RealtimePhotoSources.save(ctx, setOf(PhotoOrigin.CAMERA)))
    RecordingAccess.source = object : RecordingAccess.Source {
        override fun granted(context: Context, tree: Uri) = granted.get()
        override fun list(context: Context, tree: Uri) = synchronized(files) { files.toList() }
    }
    check(RecordingAccess.prefs(ctx).edit().putString("folder", tree.toString()).putLong("since", since).commit())
    RecordingRelay.stableMs = 600L
    // 保持系统断网，只给进程内假连接放行；在服务启动前设好。
    RecordingRelay.testConnectionRetry = TelegramConnectionRetry({})
    Closeable {
        ctx.stopService(intent)
        await("结束测试服务") { !SyncService.snapshot.running }
        RecordingRelay.stableMs = RecordingRelay.STABLE_MS
        RecordingRelay.testConnectionRetry = null
        RecordingAccess.prefs(ctx).edit().clear().commit()
        RealtimePhotoSources.save(ctx, previousSources)
        folder.deleteRecursively()
    }.use {
        ctx.startForegroundService(intent)
        await("实时监听启动") { SyncService.snapshot.running && SyncService.snapshot.scanComplete }
        check(RecordingAccess.state(ctx) == RecordingAccessState.READY)
        check(RealtimeSyncSettings.recordingTargets(ctx).isEmpty()) { "未勾选录音时不应有录音接收方" }
        check(RecordingAccess.setEnabled(ctx, LiveRouteSlot.FIRST, true))
        check(RealtimeSyncSettings.recordingTargets(ctx) == listOf(target))

        // 通话录音持续写入（大小和修改时间不断变化），确认未写完时不发送。
        val writing = AtomicBoolean(true)
        val writer = Thread {
            var length = 1000
            while (writing.get()) {
                put("call_rec/", callName, callBytes.copyOf(length))
                length = (length + 100).coerceAtMost(callBytes.size - 1)
                Thread.sleep(150)
            }
        }.apply { start() }
        put("app_rec/", wechatName, wechatBytes)
        await("微信录音送达") { wechatName in arrived }
        Thread.sleep(1_500)
        check(!captions.containsKey(callName)) { "通话录音仍在写入时就被发送" }
        writing.set(false)
        writer.join()
        put("call_rec/", callName, callBytes)
        SyncService.requestRecordingScan()
        await("通话录音写完后送达") { callName in arrived }
        check(bodies[callName]!!.contentEquals(callBytes)) { "通话录音发送的不是写完后的完整内容" }
        check(bodies[wechatName]!!.contentEquals(wechatBytes))
        val callCaption = captions.getValue(callName).single()
        check("2026-12-14 10:30:00" in callCaption && "通话录音" in callCaption) { "通话录音配文不符：$callCaption" }
        check("微信录音" in captions.getValue(wechatName).single())

        // 回执丢失：自动补发一次，配文标「（补）」。
        put("app_rec/", qqName, qqBytes)
        await("QQ 录音补发后确认") { qqName in arrived }
        val qqCaptions = captions.getValue(qqName)
        check(qqCaptions.size == 2 && "（补）" !in qqCaptions[0] && "（补）" in qqCaptions[1] && "QQ录音" in qqCaptions[1]) {
            "回执丢失后的补发不符：$qqCaptions"
        }

        // 多轮检查后不重复发送。
        repeat(3) {
            SyncService.requestRecordingScan()
            Thread.sleep(1_000)
        }
        // 授权前已有的录音自动补传一次，配文注明历史补传。
        await("历史录音补传") { oldName in arrived && olderName in arrived && RecordingRelay.backlog == 0 }
        check(arrived.indexOf(olderName) < arrived.indexOf(oldName)) { "历史录音没有从最早的开始补传" }
        check("微信录音（历史补传）" in captions.getValue(olderName).single())
        val oldCaption = captions.getValue(oldName).single()
        check("通话录音（历史补传）" in oldCaption && "2026-12-01 09:00:00" in oldCaption) { "历史补传配文不符：$oldCaption" }
        check(arrived.toList().sorted() == listOf(callName, oldName, olderName, qqName, wechatName).sorted()) { "录音被重复发送：$arrived" }
        SyncDbHelper(ctx).use { helper ->
            val rows = helper.readableDatabase.rawQuery(
                "SELECT file_name, state, attempts FROM recording_deliveries ORDER BY file_name", null
            ).use { c -> buildList { while (c.moveToNext()) add(Triple(c.getString(0), c.getString(1), c.getInt(2))) } }
            check(rows.size == 5 && rows.all { it.second == "sent" }) { "录音发送记录不符：$rows" }
            check(rows.single { it.first == qqName }.third == 2 && rows.filter { it.first != qqName }.all { it.third == 1 })
            check(helper.recordingSummary().sent == 5)
        }
        output.putString("recording_realtime_delivery",
            "PASS: 新录音写完才发送，旧录音按时间补传一次并标注历史补传，配文正确，回执丢失后补发一次，没有重复发送")

        // 授权失效：暂停发送并提示重新授权。
        granted.set(false)
        check(RecordingAccess.state(ctx) == RecordingAccessState.LOST)
        put("app_rec/", lateName, ByteArray(1500) { 3 })
        SyncService.requestRecordingScan()
        await("授权失效提示") { RecordingRelay.status?.contains("授权已失效") == true }
        Thread.sleep(2_000)
        check(!captions.containsKey(lateName)) { "授权失效后仍在发送录音" }
        // 重新授权后继续发送。
        granted.set(true)
        SyncService.requestRecordingScan()
        await("重新授权后继续发送") { lateName in arrived }
        output.putString("recording_access_lost", "PASS: 授权失效时暂停发送并提示重新授权，恢复授权后继续发送")
    }
}

private fun checkRecordingRules() {
    fun tree(path: String, authority: String = RecordingAccess.AUTHORITY) =
        Uri.parse("content://$authority/tree/" + Uri.encode("primary:$path"))
    check(RecordingAccess.judge(tree("MIUI/sound_recorder")) == RecordingAccess.Choice.Recommended)
    check((RecordingAccess.judge(tree("MIUI/sound_recorder/call_rec")) as RecordingAccess.Choice.Partial).missing.contains("微信"))
    check((RecordingAccess.judge(tree("MIUI/sound_recorder/app_rec")) as RecordingAccess.Choice.Partial).missing.contains("通话"))
    check(RecordingAccess.judge(tree("Recordings")) == RecordingAccess.Choice.Unusual)
    for (bad in listOf("", "MIUI", "Android/data/com.android.soundrecorder/files")) {
        check(RecordingAccess.judge(tree(bad)) is RecordingAccess.Choice.Rejected) { "应拒绝：$bad" }
    }
    check(RecordingAccess.judge(tree("MIUI/sound_recorder", "invalid.example")) is RecordingAccess.Choice.Rejected)

    check(classifyRecording("张三(13800000000)_20261214103000.mp3", "MIUI/sound_recorder/call_rec/") == RecordingKind.CALL)
    check(classifyRecording("微信录音 李四_20261214110000.aac", "MIUI/sound_recorder/app_rec/") == RecordingKind.WECHAT)
    check(classifyRecording("QQ录音 王五_20261214120000.aac", "MIUI/sound_recorder/app_rec/") == RecordingKind.QQ)
    check(classifyRecording("2026年08月25日 14点09分.m4a", "MIUI/sound_recorder/") == RecordingKind.OTHER)
    val expected = LocalDateTime.of(2026, 12, 14, 10, 30).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    check(recordingNameTime("张三(13800000000)_20261214103000.mp3") == expected)
    check(recordingNameTime("微信录音 李四_20261214103000.aac") == expected)
    check(recordingNameTime("随便.m4a") == null)
    check(acceptsRecording("a.mp3") && acceptsRecording("b.AAC") && !acceptsRecording(".a.mp3") && !acceptsRecording("c.txt"))
}

internal fun interceptRecordingReceipts(reply: (String, ByteArrayOutputStream) -> String) {
    URL.setURLStreamHandlerFactory { protocol ->
        if (protocol != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL): URLConnection = error("应显式指定直连")

            override fun openConnection(url: URL, proxy: Proxy): URLConnection {
                check(url.host == "api.telegram.org" && proxy == Proxy.NO_PROXY)
                return object : HttpsURLConnection(url) {
                    private val request = ByteArrayOutputStream()

                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getCipherSuite() = "offline-test"
                    override fun getLocalCertificates(): Array<Certificate>? = null
                    override fun getServerCertificates(): Array<Certificate> = emptyArray()
                    override fun getOutputStream(): ByteArrayOutputStream = request
                    override fun getResponseCode() = HTTP_OK
                    override fun getInputStream() =
                        reply(url.path.substringAfterLast('/'), request).byteInputStream()
                }
            }
        }
    }
}
