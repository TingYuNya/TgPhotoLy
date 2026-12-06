package com.local.tgphotosync

import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Button
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private class RecordingConnectionGate {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
}

/** 在断网预览机实点主页开关，再用系统媒体库验证仅新增录音的发送边界。 */
internal fun checkHomeRecordingLive(test: Instrumentation, output: Bundle) {
    val context = test.targetContext
    val resolver = context.contentResolver
    check(Build.VERSION.SDK_INT >= 31 && Build.HARDWARE == "ranchu" && context.packageName.endsWith(".preview"))
    check(Settings.Global.getInt(resolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(context.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
    check(MainActivity.hasFullMediaAccess(context) && RecordingLibrary.granted(context))
    check(TelegramRouteSettings(context).read().mode == TelegramRouteMode.DIRECT_ONLY)
    check(RecordingLibrary.entries(context).isEmpty()) { "请使用无其他录音的离线预览机" }
    check(HomeRecordingSync.selected(context).isEmpty() && !HomeRecordingSync.isActive(context))

    val runId = UUID.randomUUID()
    val botId = 100_000_000L + (runId.mostSignificantBits and 0x0fffffffL)
    val token = "$botId:OnlyForOfflineFixture${runId.toString().replace("-", "")}"
    val historicalToken = "${botId + 1}:OnlyForOfflineHistory${runId.toString().replace("-", "")}"
    val recordingTarget = "-1000000000131"
    val secondRecordingTarget = "-1000000000133"
    val historicalTarget = RealtimeTarget(-1000000000132L, RealtimeTargetKind.CHANNEL, "历史测试频道", null)
    val prefix = "home-rec-${runId.toString().take(8)}"
    val qqFolder = "Recordings/Tencent/MobileQQ/"
    val wechatFolder = "Recordings/Tencent/MicroMsg/"
    val qq = setOf(HomeRecordingOrigin.QQ)
    val wechat = setOf(HomeRecordingOrigin.WECHAT)
    val audio = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val rows = mutableListOf<Uri>()
    val received = CopyOnWriteArrayList<Pair<String, String>>()
    val photoRequests = AtomicInteger()
    val pendingGate = AtomicReference<RecordingConnectionGate?>()
    val previousPhotoSources = RealtimePhotoSources.load(context)
    val scopePrefs = RecordingSettings.prefs(context)

    fun await(label: String, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 35_000L
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < end) {
                "$label 超时，录音状态 ${RecordingService.progress}，相册状态 ${SyncService.snapshot.displayStatus}，请求 $received"
            }
            Thread.sleep(100)
        }
    }
    fun writeMedia(uri: Uri, action: (OutputStream) -> Unit) {
        checkNotNull(resolver.openOutputStream(uri, "wt")).use(action)
    }
    fun setPending(uri: Uri, pending: Boolean) {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, if (pending) 1 else 0) }
        check(resolver.update(uri, values, null, null) == 1)
    }
    fun publish(collection: Uri, name: String, mime: String, folder: String, action: (OutputStream) -> Unit): Uri {
        val row = checkNotNull(resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        rows.add(row)
        writeMedia(row, action)
        setPending(row, false)
        return row
    }
    fun recording(name: String, seed: Int, folder: String) =
        publish(audio, "$prefix-$name.wav", "audio/wav", folder) { it.write(homeAudioFixture(seed)) }
    fun revision(row: Uri): Pair<Long, Long> {
        val columns = arrayOf(MediaStore.MediaColumns.GENERATION_ADDED, MediaStore.MediaColumns.GENERATION_MODIFIED)
        return checkNotNull(resolver.query(row, columns, null, null, null)).use { cursor ->
            check(cursor.moveToFirst())
            cursor.getLong(0) to cursor.getLong(1)
        }
    }
    val expectedPayloads = linkedMapOf(
        "$prefix-qq-first.wav" to homeAudioFixture(4),
        "$prefix-wechat-first.wav" to homeAudioFixture(6),
        "$prefix-qq-kept.wav" to homeAudioFixture(8),
        "$prefix-qq-after-resume.wav" to homeAudioFixture(9),
        "$prefix-qq-unknown.wav" to homeAudioFixture(11),
        "$prefix-qq-while-blocked.wav" to homeAudioFixture(12)
    )
    val expectedDeliveries = listOf(
        "$prefix-qq-first.wav" to recordingTarget,
        "$prefix-qq-first.wav" to secondRecordingTarget,
        "$prefix-wechat-first.wav" to recordingTarget,
        "$prefix-qq-kept.wav" to recordingTarget,
        "$prefix-qq-kept.wav" to secondRecordingTarget,
        "$prefix-qq-after-resume.wav" to recordingTarget,
        "$prefix-qq-after-resume.wav" to secondRecordingTarget,
        "$prefix-qq-unknown.wav" to recordingTarget,
        "$prefix-qq-unknown.wav" to secondRecordingTarget,
        "$prefix-qq-while-blocked.wav" to secondRecordingTarget
    )
    interceptOfflineTelegram(connectAttempt = {
        pendingGate.getAndSet(null)?.let {
            it.entered.countDown()
            check(it.release.await(40, TimeUnit.SECONDS))
        }
    }) { url, _, body ->
        check(url.path.startsWith("/bot$token/"))
        val wire = body.toString(Charsets.ISO_8859_1.name())
        val name = wire.substringAfter("filename=\"").substringBefore('"')
        if (url.path.endsWith("/sendMessage") || name.endsWith(".jpg")) photoRequests.incrementAndGet()
        check(url.path.endsWith("/sendDocument"))
        val caption = body.toString(Charsets.UTF_8.name()).substringAfter("name=\"caption\"\r\n\r\n").substringBefore("\r\n--")
        val expectedSource = if (name.contains("-wechat-")) "微信" else "QQ"
        check(Regex("""(?:文件时间 )?\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} <u>$expectedSource</u> 时长 00:00:01""")
            .matches(caption)) { "Unexpected recording caption: $caption" }
        val sentTo = wire.substringAfter("name=\"chat_id\"\r\n\r\n").substringBefore("\r\n")
        check(sentTo == recordingTarget || sentTo == secondRecordingTarget)
        check(wire.contains(expectedPayloads.getValue(name).toString(Charsets.ISO_8859_1)))
        received.add(name to sentTo)
        if (name == "$prefix-qq-unknown.wav" && sentTo == recordingTarget)
            throw IOException("offline fixture dropped the delivery receipt")
    }
    fun awaitReady(label: String) = await(label) {
        HomeRecordingSync.isActive(context) && HomeRecordingSync.isReady(context)
    }
    fun checkRequestOrder(expected: List<Pair<String, String>>) {
        val actual = received.toList()
        // 各方向独立等待媒体稳定，同一录音到达两个方向的先后可以不同。
        check(actual.groupBy { it.second } == expected.groupBy { it.second }) {
            "各方向录音请求与预期不符，实际 $actual，预期 $expected"
        }
    }
    fun assertRequests(size: Int, blocked: String? = null) {
        await("已发送 $size 份预期录音") { received.size >= size }
        val expected = expectedDeliveries.take(size)
        checkRequestOrder(expected)
        RecordingJournal(context, live = true).use { journal ->
            await("$size 份录音回执均已落账") {
                val receipts = journal.recent().associate { (it.name to it.target) to it.state }
                expected.all { pair ->
                    val shouldBePending = pair == ("$prefix-qq-unknown.wav" to blocked)
                    receipts[pair] == if (shouldBePending) "pending" else "sent"
                }
            }
            check(journal.pendingTargets() == setOfNotNull(blocked))
        }
        checkRequestOrder(expected)
        check(!scopePrefs.contains("session")) { "主页不应启动历史录音补传" }
    }
    fun stopped() = !HomeRecordingSync.isActive(context) && RecordingService.activeSession == null

    var home: MainActivity? = null
    try {
        check(ForwardingRoutes.saveBotToken(context, token, history = false))
        check(HistoricalRecordingSettings.saveToken(context, historicalToken))
        check(HistoricalRecordingSettings.saveTarget(context, historicalTarget, historicalToken,
            HistoricalRecordingSettings.revision(context)))
        check(RealtimeSyncSettings.setTarget(context, recordingTarget, token, displayAddress = recordingTarget))
        check(RealtimeSyncSettings.setTarget(context, secondRecordingTarget, token, slot = LiveRouteSlot.SECOND))
        check(RealtimePhotoSources.save(context, emptySet()) && RealtimePhotoSources.load(context).isEmpty())
        val oldQq = recording("qq-existing", 1, qqFolder)
        recording("wechat-existing", 2, wechatFolder)
        val existing = RecordingLibrary.entries(context).associate { it.file.name to it.homeOrigin }
        check(existing == mapOf(
            "$prefix-qq-existing.wav" to HomeRecordingOrigin.QQ,
            "$prefix-wechat-existing.wav" to HomeRecordingOrigin.WECHAT
        )) { "合成文件应由媒体库识别为两个不同的录音来源" }
        val oldRevision = revision(oldQq)
        check(HomeRecordingSync.setSelected(context, qq) && HomeRecordingSync.selected(context) == qq)
        check(LiveForwardRoutes.setRecordingSources(context, LiveRouteSlot.SECOND, qq))
        check(!HomeRecordingSync.isActive(context) && received.isEmpty())

        val activity = test.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(MainActivity.EXTRA_OPEN_HOME, true)) as MainActivity
        home = activity
        test.runOnMainSync {
            val start = activity.findViewById<Button>(R.id.btnOverviewRealtime)
            check(start.isShown && start.isEnabled && start.performClick())
        }
        awaitReady("从主页开启录音监听")
        val firstSession = checkNotNull(HomeRecordingSync.progress(context)).sessionId
        check(!SyncService.snapshot.running)
        setPending(oldQq, true)
        writeMedia(oldQq) { it.write(homeAudioFixture(10)) }
        setPending(oldQq, false)
        val changedRevision = revision(oldQq)
        check(changedRevision.first == oldRevision.first && changedRevision.second > oldRevision.second) {
            "合成录音必须是同一条媒体的修改"
        }
        publish(images, "$prefix-photo.jpg", "image/jpeg", "DCIM/Camera/") { stream ->
            val image = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            try { check(image.compress(Bitmap.CompressFormat.JPEG, 90, stream)) } finally { image.recycle() }
        }
        recording("wechat-unselected", 3, wechatFolder)
        recording("qq-first", 4, qqFolder)
        assertRequests(2)
        check(RealtimePhotoSources.load(context).isEmpty() && !SyncService.snapshot.running && photoRequests.get() == 0)

        check(LiveForwardRoutes.setRecordingSources(context, LiveRouteSlot.SECOND, emptySet()))
        check(HomeRecordingSync.setSelected(context, wechat) && HomeRecordingSync.selected(context) == wechat)
        await("录音方向变化撤销旧授权", ::stopped)
        recording("qq-unselected", 5, qqFolder)
        HomeRecordingSync.start(context)
        awaitReady("切换微信来源")
        check(HomeRecordingSync.progress(context)?.sessionId != firstSession)
        recording("wechat-first", 6, wechatFolder)
        assertRequests(3)

        val gate = RecordingConnectionGate()
        check(pendingGate.compareAndSet(null, gate))
        try {
            recording("wechat-cancelled", 7, wechatFolder)
            check(gate.entered.await(35, TimeUnit.SECONDS)) { "取消验证需要先进入联网但尚未写请求体" }
            check(received.size == 3)
            check(HomeRecordingSync.setSelected(context, qq) && HomeRecordingSync.selected(context) == qq)
        } finally {
            pendingGate.compareAndSet(gate, null)
            gate.release.countDown()
        }
        await("取消微信会结束现有授权", ::stopped)
        check(LiveForwardRoutes.setRecordingSources(context, LiveRouteSlot.SECOND, qq))
        HomeRecordingSync.start(context)
        awaitReady("取消微信后继续 QQ 监听")
        recording("qq-kept", 8, qqFolder)
        assertRequests(5)
        await("一条录音复制到两方向只计一条") {
            HomeRecordingSync.progress(context)?.let { it.sessionId != firstSession && it.sent == 1 } == true
        }

        HomeRecordingSync.stop(context)
        await("已暂停主页录音", ::stopped)
        check(received.size == 5 && HomeRecordingSync.selected(context) == qq)
        // 暂停期间创建的不同内容不属于之后的会话。
        recording("qq-private", 117, qqFolder)
        HomeRecordingSync.start(context)
        awaitReady("重新启动录音监听")
        check(HomeRecordingSync.progress(context)?.let { it.sessionId != firstSession && it.sent == 0 } == true)
        recording("qq-duplicate", 8, qqFolder)
        recording("qq-after-resume", 9, qqFolder)
        assertRequests(7)
        RecordingJournal(context, live = true).use { journal ->
            await("重复录音已由持久回执去重") {
                journal.recent().count { it.name == "$prefix-qq-duplicate.wav" && it.state == "skip" } == 2
            }
            check(journal.recent().none { it.name == "$prefix-qq-private.wav" })
        }
        await("重新开启只计入一份实际发送") { HomeRecordingSync.progress(context)?.sent == 1 }
        check(RealtimePhotoSources.load(context).isEmpty() && !SyncService.snapshot.running && photoRequests.get() == 0)
        recording("qq-unknown", 11, qqFolder)
        assertRequests(9, blocked = recordingTarget)
        check(HomeRecordingSync.isActive(context))
        recording("qq-while-blocked", 12, qqFolder)
        assertRequests(10, blocked = recordingTarget)
        check(HomeRecordingSync.isActive(context))
        HomeRecordingSync.stop(context)
        await("暂停后核对方向一的回执", ::stopped)
        checkRequestOrder(expectedDeliveries)
        RecordingJournal(context, live = true).use { journal ->
            val waiting = checkNotNull(journal.pending(recordingTarget))
            check(waiting.name == "$prefix-qq-unknown.wav" && journal.pending(secondRecordingTarget) == null)
            journal.resolve(waiting.id, recordingTarget, true)
            check(journal.pending() == null)
        }

        output.putString("home_recording_only", "PASS: empty photo sources persisted; home started audio without starting album sync or sending JPEG")
        output.putString("home_recording_sources", "PASS: existing and edited audio skipped; QQ and WeChat selected separately; only newly saved audio sent")
        output.putString("home_recording_cancel", "PASS: removing WeChat while its connection was open prevented its request body")
        output.putString("home_recording_restart", "PASS: paused and restarted; previously sent content was not sent again; new audio followed")
        output.putString("home_recording_dual", "PASS: two authorized chats received the same recording once; unknown delivery only blocked its chat")
        output.putString("home_recording_arrival", received.joinToString { (name, target) ->
            val slot = if (target == recordingTarget) "A" else "B"
            "${name.removePrefix("$prefix-").removeSuffix(".wav")} $slot"
        })
    } finally {
        pendingGate.getAndSet(null)?.release?.countDown()
        HomeRecordingSync.stop(context)
        if (SyncService.snapshot.running) SyncService.pause(context)
        await("清理主页同步") { stopped() && SyncService.awaitStoppedForRules(0) }
        test.runOnMainSync { home?.finish() }
        rows.forEach { resolver.delete(it, null, null) }
        RealtimePhotoSources.save(context, previousPhotoSources)
        LiveForwardRoutes.setRecordingSources(context, LiveRouteSlot.SECOND, emptySet())
        RealtimeSyncSettings.setTarget(context, null, slot = LiveRouteSlot.SECOND)
        HomeRecordingSync.setSelected(context, emptySet())
    }
}

internal fun homeAudioFixture(seed: Int): ByteArray {
    val samples = ByteArray(8_800 + seed) { (it + seed).toByte() }
    return ByteBuffer.allocate(44 + samples.size).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray())
        putInt(36 + samples.size)
        put("WAVEfmt ".toByteArray())
        putInt(16)
        putShort(1)
        putShort(1)
        putInt(8000)
        putInt(8000)
        putShort(1)
        putShort(8)
        put("data".toByteArray())
        putInt(samples.size)
        put(samples)
    }.array()
}
