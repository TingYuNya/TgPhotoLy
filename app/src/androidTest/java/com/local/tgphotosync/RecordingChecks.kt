package com.local.tgphotosync

import android.app.Instrumentation
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Intent
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 在断网预览 AVD 上，宿主事先授予读取音频权限，并确认测试机没有其他录音。宿主隔离偏好和数据库。 */
internal fun checkRecordingPipeline(test: Instrumentation, output: Bundle) {
    val ctx = test.targetContext
    check(Build.HARDWARE == "ranchu" && ctx.packageName == "com.local.tgphotosync.preview")
    check(Build.VERSION.SDK_INT >= 31)
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(RecordingLibrary.granted(ctx)) { "请先给预览包授予读取音频权限" }
    check(RecordingLibrary.scan(ctx, RecordingOrigin.entries.toSet()).isEmpty()) { "测试机上不能有其他录音" }
    if (ForwardingRoutes.botToken(ctx).isEmpty()) {
        val fixture = "100000080:OnlyForOfflineFixture" + UUID.randomUUID().toString().replace("-", "")
        check(ForwardingRoutes.saveBotToken(ctx, fixture, history = false))
    }
    val liveToken = ForwardingRoutes.botToken(ctx)
    check("OnlyForOfflineFixture" in liveToken)
    val token = "100000081:OnlyForOfflineHistory" + UUID.randomUUID().toString().replace("-", "")
    check(token.substringBefore(':') != liveToken.substringBefore(':'))
    val target = RealtimeTarget(-10010108, RealtimeTargetKind.CHANNEL, "历史测试频道", null)
    val prefs = RecordingSettings.prefs(ctx)
    check(!prefs.contains("session") && !prefs.contains("target") && !prefs.contains("sources"))
    val prefix = "rec-qa-" + UUID.randomUUID().toString().take(8)
    val dir = "/sdcard/Recordings/TgPhotoLy-AudioQA"
    val downloads = "/sdcard/Download"
    fun shell(cmd: String) = android.os.ParcelFileDescriptor.AutoCloseInputStream(
        test.uiAutomation.executeShellCommand(cmd)).bufferedReader().use { it.readText() }
    shell("mkdir -p $dir $downloads")
    check(shell("ls -A $dir").isBlank()) { "测试需要专属空目录" }
    fun bytes(n: Int): ByteArray {
        val data = ByteArray(400) { (it + n).toByte() }
        return ByteBuffer.allocate(44 + data.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + data.size); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(8000); putInt(8000); putShort(1); putShort(8)
            put("data".toByteArray()); putInt(data.size); put(data)
        }.array()
    }
    // 修改时间后需要系统媒体库重新登记，等待扫描完成再继续。
    fun index(path: String) {
        val done = CountDownLatch(1)
        MediaScannerConnection.scanFile(ctx, arrayOf(path), null) { _, _ -> done.countDown() }
        check(done.await(20, TimeUnit.SECONDS)) { "媒体库未完成登记 $path" }
    }
    fun write(name: String, n: Int, whenSaved: String? = null, folder: String = dir) {
        val pipes = test.uiAutomation.executeShellCommandRw("tee $folder/$name")
        android.os.ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).use { it.write(bytes(n)) }
        android.os.ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).use { check(it.readBytes().contentEquals(bytes(n))) }
        if (whenSaved != null) shell("touch -t $whenSaved $folder/$name")
        index("$folder/$name")
    }
    fun waitFor(label: String, seconds: Int = 65, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + seconds * 1000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < until) { "$label 超时，状态 " + (RecordingService.progress.ifBlank { prefs.getString("status", "") ?: "" }) }
            Thread.sleep(200)
        }
    }
    val old1 = "$prefix-old1.wav"
    val old2 = "$prefix-old2.wav"
    val during = "$prefix-during.wav"
    val afterEnd = "$prefix-after-end.wav"
    val copy = "$prefix-copy.wav"
    val lost = "$prefix-unknown.wav"
    val after = "$prefix-after-unknown.wav"
    val removed = "$prefix-removed.wav"
    val unchecked = "$prefix-download.wav"
    val requests = CopyOnWriteArrayList<String>()
    val firstConnection = AtomicBoolean(true)
    val connectionReached = CountDownLatch(1)
    val releaseConnection = CountDownLatch(1)
    val expected = mapOf(old1 to 1, old2 to 2, lost to 4, after to 5)
    interceptOfflineTelegram(connectAttempt = {
        if (firstConnection.compareAndSet(true, false)) {
            connectionReached.countDown()
            check(releaseConnection.await(45, TimeUnit.SECONDS))
        }
    }) { url, _, body ->
        check(url.path == "/bot$token/sendDocument")
        val wire = body.toString("ISO-8859-1")
        val name = wire.substringAfter("filename=\"").substringBefore('"')
        requests.add(name)
        check(wire.contains("name=\"chat_id\"\r\n\r\n${target.chatId}\r\n"))
        check(wire.contains(bytes(expected.getValue(name)).toString(Charsets.ISO_8859_1)))
        if (name == lost) throw IOException("offline fixture simulates lost receipt")
    }
    val sources = setOf(RecordingOrigin.RECORDER)
    fun inventory() = RecordingLibrary.historicalInventory(ctx, sources)
    fun remove(name: String) {
        shell("rm -f $dir/$name")
        index("$dir/$name")
    }
    fun stopped() = !prefs.contains("session") && RecordingService.activeSession == null
    fun stop() {
        RecordingService.paused(ctx, "测试暂停")
        ctx.stopService(Intent(ctx, RecordingService::class.java))
        waitFor("停止", condition = ::stopped)
    }
    try {
        check(HistoricalRecordingSettings.saveToken(ctx, token))
        check(HistoricalRecordingSettings.saveTarget(ctx, target, token, HistoricalRecordingSettings.revision(ctx)))
        check(HistoricalRecordingSettings.token(ctx) == token &&
            HistoricalRecordingSettings.target(ctx) == target.chatId.toString() && ForwardingRoutes.botToken(ctx) == liveToken)
        write(old2, 2, "202501020900")
        write(old1, 1, "202501010900")
        write(removed, 9, "202401010900")
        write("$prefix-ignore.txt", 9)
        write("$prefix.wav.part", 9)
        // 未勾选来源（下载）的录音不会发送。
        write(unchecked, 6, "202401010800", folder = downloads)
        check(RecordingLibrary.entries(ctx).filter { it.file.name == unchecked }.map { it.origin } == listOf(RecordingOrigin.DOWNLOAD))
        // The legacy start, stale pause action and missing inventory all arrive through the real FGS entry.
        // Keep the instrumented process alive afterwards to catch Android's deferred startup-timeout crash.
        val intent = Intent(ctx, RecordingService::class.java)
        fun awaitServiceGone() {
            waitFor("录音服务与通知一并退出") {
                @Suppress("DEPRECATION")
                val running = ctx.getSystemService(ActivityManager::class.java).getRunningServices(Int.MAX_VALUE)
                    .any { it.service.className == RecordingService::class.java.name }
                !running && stopped() && ctx.getSystemService(NotificationManager::class.java)
                    .activeNotifications.none { it.id == 1012 }
            }
        }
        check(prefs.edit().putString("session", UUID.randomUUID().toString()).commit())
        ctx.startForegroundService(intent)
        waitFor("无历史清单时暂停", condition = ::stopped)
        awaitServiceGone()
        ctx.startForegroundService(Intent(intent).setAction("com.local.tgphotosync.PAUSE_RECORDINGS")
            .putExtra("session", UUID.randomUUID().toString()))
        awaitServiceGone()
        val missingInventory = UUID.randomUUID().toString()
        check(RecordingConsent.grant(ctx, missingInventory, prefs.edit().putString("session", missingInventory)))
        ctx.startForegroundService(intent)
        waitFor("已确认令牌但没有确认清单时暂停", condition = ::stopped)
        awaitServiceGone()
        Thread.sleep(12_000L)
        check(requests.isEmpty() && connectionReached.count == 1L)
        RecordingJournal(ctx).use { check(it.pending() == null && it.recent().isEmpty()) }
        output.putString("recording_rejected_foreground_start",
            "PASS: rejected foreground starts stopped and removed the notification; no connection, journal entry or delayed process crash")

        check(RecordingSources.save(ctx, sources))
        val first = inventory()
        check(first.counts == mapOf(RecordingOrigin.RECORDER to 3))
        RecordingService.startHistory(ctx, first)
        try {
            check(connectionReached.await(45, TimeUnit.SECONDS)) { "首个历史文件未到联网阶段" }
            check(requests.isEmpty())
            write(during, 3)
            remove(removed)
        } finally {
            releaseConnection.countDown()
        }
        waitFor("历史清单处理完成并自动退出", condition = ::stopped)
        check(requests.toList() == listOf(old1, old2))
        write(afterEnd, 7)
        RecordingJournal(ctx).use { db ->
            check(stopped() && requests.toList() == listOf(old1, old2))
            check(db.recent().filter { it.state == "sent" }.map { it.name }.toSet() == setOf(old1, old2))
            check(db.recent().none { it.name in setOf(during, afterEnd, unchecked) })
            output.putString("recording_history_cutoff", "PASS: frozen history used a separate bot and chat, then stopped without sending audio created during or after the run")

            // 另一次手动历史任务只验证失败恢复，使用独立的合成文件。
            remove(during)
            remove(afterEnd)
            write(copy, 1, "202501030900")
            write(lost, 4, "202501040900")
            write(after, 5, "202501050900")
            RecordingService.startHistory(ctx, inventory())
            waitFor("未知回执使历史任务暂停") { stopped() && db.pending()?.name == lost }
            check(requests.toList() == listOf(old1, old2, lost))
            check(db.recent().any { it.name == copy && it.state == "skip" })
            db.resolve(checkNotNull(db.pending()).id, target.chatId.toString(), true)
            RecordingService.startHistory(ctx, inventory())
            waitFor("人工核对后重新执行历史并结束") { stopped() && db.recent().any { it.name == after && it.state == "sent" } }
            check(requests.toList() == listOf(old1, old2, lost, after))
            check(db.pending() == null && !HomeRecordingSync.isActive(ctx))
            output.putString("recordings", "PASS: history order, unchecked source exclusion, deduplication, unknown receipt block and manual resume")
        }
    } finally {
        releaseConnection.countDown()
        stop()
        // 所有名称都由本次随机前缀生成，只清理本次合成文件。
        for (name in listOf(old1, old2, during, afterEnd, copy, lost, after, removed, "$prefix-ignore.txt", "$prefix.wav.part"))
            shell("rm -f $dir/$name")
        shell("rm -f $downloads/$unchecked")
    }
}
