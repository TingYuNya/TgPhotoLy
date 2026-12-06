package com.local.tgphotosync

import android.content.Context
import android.net.Uri
import java.time.Instant
import java.time.ZoneId

internal fun checkRecordingCaptions(context: Context) {
    val time = 1_700_000_000_000L
    val plainTime = formatMediaCaption(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDateTime())
    val file = RecordingFile("caption-fixture", Uri.EMPTY, "去电_张三、李四_20261206.wav", 4, time,
        durationMs = 3_723_000L, sourceLabel = "电话")
    val privateCaption = "文件时间 $plainTime <u>电话</u> 时长 01:02:03"
    val publicCaption = "$privateCaption 拨给 张三、李四"
    check(recordingCaption(file) == privateCaption)
    check(recordingCaption(file, recordingCallParticipant(file)) == publicCaption)
    val incoming = file.copy(name = "来电_杨<&>\u202e\u0000\u2028_2026-12-06 15.20.31.wav",
        sourceLabel = "微信\u2066<&>\u0001", capturedAtMs = time)
    check(recordingCaption(incoming, recordingCallParticipant(incoming)) ==
        "$plainTime <u>微信&lt;&amp;&gt;</u> 时长 01:02:03 来电方 杨&lt;&amp;&gt;")
    val longName = file.copy(name = "去电_${"张".repeat(100)}_20261206.wav")
    check(recordingCallParticipant(longName) == "拨给 ${"张".repeat(64)}")
    for (name in listOf("去电_13800138000_20261206.wav", "去电_张三_20260230.wav", "去电_20261206.wav",
            "请给张三去电_20261206.wav", "张三_20261206.wav", "来电_李4_20261206.wav", "去电_张三.wav",
            "来电_未知联系人_20261206.wav", "来电_Unknown Caller_20261206.wav")) {
        check(recordingCallParticipant(file.copy(name = name)) == null) { name }
    }
    val missing = file.copy(modified = 0, addedAtMs = 0, sourceLabel = null, durationMs = 0)
    check(recordingCaption(missing).isEmpty())
    check(recordingCaption(missing.copy(addedAtMs = time, sourceLabel = "QQ")) == "文件时间 $plainTime <u>QQ</u>")
    val partLabel = "原文件分片 2/3 · 按编号合并还原"
    check(recordingCaption(missing, part = partLabel) == partLabel)
    check(recordingCaption(file, recordingCallParticipant(file), partLabel) == "$publicCaption\n$partLabel")

    var revokeAtConnect = false
    val received = mutableListOf<String>()
    interceptOfflineTelegram(connectAttempt = {
        if (revokeAtConnect) {
            revokeAtConnect = false
            check(RecordingCaptionSettings.save(context, false))
        }
    }) { url, _, body ->
        check(url.path.endsWith("/sendDocument"))
        received += body.toString(Charsets.UTF_8.name()).substringAfter("name=\"caption\"\r\n\r\n").substringBefore("\r\n--")
    }
    val sender = TelegramSender(context, "0:offline-caption-fixture", {}, {})
    RecordingJournal(context).use { journal ->
        fun send(target: String) {
            var now = 0L
            val pump = RecordingPump(context.cacheDir, journal, target, {}, {}, now = { now },
                includeCallParticipant = { RecordingCaptionSettings.includesCallParticipant(context) })
            fun pass() = pump.pass(listOf(file), { file }, { "data".byteInputStream() }, sender)
            pass()
            now = 6_500L
            pass()
            check(journal.pending() == null)
        }
        check(!RecordingCaptionSettings.includesCallParticipant(context))
        send("-1000000000139")
        check(RecordingCaptionSettings.save(context, true))
        send("-1000000000140")
        revokeAtConnect = true
        send("-1000000000141")
        check(!revokeAtConnect && !RecordingCaptionSettings.includesCallParticipant(context))
        check(received == listOf(privateCaption, publicCaption, privateCaption)) { received.toString() }
    }
}
