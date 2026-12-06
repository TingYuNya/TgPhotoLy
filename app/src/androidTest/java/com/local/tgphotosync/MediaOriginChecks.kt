package com.local.tgphotosync

import android.content.Context
import android.net.Uri
import android.os.Bundle

/** 来源识别、实时来源筛选、录音来源默认值和「允许关闭同步通知」开关。只使用隔离偏好和合成名称。 */
internal fun checkMediaOrigins(context: Context, output: Bundle) {
    // 1. 照片和视频来源。
    listOf(
        Triple("IMG_20250101_120000.jpg", "DCIM/Camera/", null) to PhotoOrigin.CAMERA,
        Triple("VID_20250101_120000.mp4", "DCIM/Camera/", "com.android.camera") to PhotoOrigin.CAMERA,
        Triple("DSC_0001.jpg", "DCIM/100ANDRO/", null) to PhotoOrigin.CAMERA,
        Triple("P1.jpg", "Pictures/", "com.huawei.camera") to PhotoOrigin.CAMERA,
        Triple("Screenshot_20250101-120000.png", "Pictures/Screenshots/", null) to PhotoOrigin.SCREENSHOT,
        Triple("Screenshot_2025-01-01-12-00-00-000_com.tencent.mm.jpg", "DCIM/Screenshots/", null) to PhotoOrigin.SCREENSHOT,
        Triple("Screen_recording_20250101_120000.mp4", "Movies/", null) to PhotoOrigin.SCREENSHOT,
        Triple("a.mp4", "DCIM/ScreenRecorder/", null) to PhotoOrigin.SCREENSHOT,
        Triple("录屏_20250101.mp4", "DCIM/Screen recordings/", null) to PhotoOrigin.SCREENSHOT,
        Triple("photo.jpg", "Download/", null) to PhotoOrigin.DOWNLOAD,
        Triple("photo.jpg", "Download/Browser/", "com.android.chrome") to PhotoOrigin.DOWNLOAD,
        Triple("mmexport1700000000000.jpg", "Pictures/WeiXin/", null) to PhotoOrigin.DOWNLOAD,
        Triple("wx_camera_1700000000000.mp4", "DCIM/Camera/", "com.tencent.mm") to PhotoOrigin.DOWNLOAD,
        Triple("1.jpg", "Pictures/QQ/", null) to PhotoOrigin.DOWNLOAD,
        Triple("1.jpg", "Tencent/QQ_Images/", null) to PhotoOrigin.DOWNLOAD,
        Triple("edit.jpg", "Pictures/Edited/", "com.example.editor") to PhotoOrigin.OTHER,
        Triple("x.jpg", null, null) to PhotoOrigin.OTHER,
        Triple("x.jpg", "Pictures/xiaohongshu/", "com.xingin.xhs") to PhotoOrigin.OTHER
    ).forEachIndexed { index, (input, expected) ->
        val actual = classifyPhotoOrigin(input.first, input.second, input.third)
        check(actual == expected) { "照片样本 $index 识别为 $actual，预期 $expected" }
    }
    // Android 9 及以下从完整路径推算目录。
    check(legacyRelativePath("/storage/emulated/0/DCIM/Camera/a.jpg") == "DCIM/Camera/")
    check(legacyRelativePath("/storage/1A2B-3C4D/Download/a.jpg") == "Download/")
    check(legacyRelativePath("/storage/emulated/0/a.jpg") == "")
    check(legacyRelativePath("/data/a.jpg") == null)
    output.putString("photo_origins", "PASS")

    // 2. 录音来源。null 表示不是录音，任何勾选都不会发送。
    val recording = AudioFlags(recording = true)
    listOf(
        listOf("call_13800000000_20250101.mp3", "MIUI/sound_recorder/call_rec/", null, AudioFlags()) to RecordingOrigin.CALL,
        listOf("张三 13800000000.m4a", "Recordings/Call/", null, recording) to RecordingOrigin.CALL,
        listOf("13800000000.m4a", "Music/Recordings/Call Recordings/", null, AudioFlags()) to RecordingOrigin.CALL,
        listOf("a.amr", "Sounds/CallRecord/", null, AudioFlags()) to RecordingOrigin.CALL,
        listOf("a.m4a", "Record/Call/", null, AudioFlags()) to RecordingOrigin.CALL,
        listOf("通话录音@张三.mp3", "Recordings/", null, recording) to RecordingOrigin.CALL,
        listOf("a.m4a", "Recordings/", "com.google.android.dialer", AudioFlags()) to RecordingOrigin.CALL,
        listOf("voice.mp3", "Download/WeiXin/", null, AudioFlags()) to RecordingOrigin.CHAT,
        listOf("voice.amr", "Tencent/QQfile_recv/", null, AudioFlags()) to RecordingOrigin.CHAT,
        listOf("voice.m4a", "Music/", "com.tencent.mobileqq", AudioFlags()) to RecordingOrigin.CHAT,
        listOf("录音 001.m4a", "MIUI/sound_recorder/", null, AudioFlags()) to RecordingOrigin.RECORDER,
        listOf("Voice 001.m4a", "Recordings/Voice Recorder/", null, recording) to RecordingOrigin.RECORDER,
        listOf("a.m4a", "Music/Recordings/Standard Recordings/", null, AudioFlags()) to RecordingOrigin.RECORDER,
        listOf("a.m4a", "Sounds/", null, AudioFlags()) to RecordingOrigin.RECORDER,
        listOf("a.m4a", "Documents/", "com.sec.android.app.voicenote", AudioFlags()) to RecordingOrigin.RECORDER,
        listOf("a.wav", "Documents/QA/", null, recording) to RecordingOrigin.RECORDER,
        listOf("lecture.mp3", "Download/", null, AudioFlags()) to RecordingOrigin.DOWNLOAD,
        listOf("memo.m4a", "Documents/", null, AudioFlags()) to RecordingOrigin.OTHER,
        listOf("song.mp3", "Music/", null, AudioFlags()) to null,
        listOf("ring.ogg", "Ringtones/", null, AudioFlags()) to null,
        listOf("tone.ogg", "Documents/", null, AudioFlags(notification = true)) to null,
        listOf("alarm.ogg", "Download/", null, AudioFlags(alarm = true)) to null
    ).forEachIndexed { index, (input, expected) ->
        val actual = classifyRecordingOrigin(input[0] as String, input[1] as String?, input[2] as String?, input[3] as AudioFlags)
        check(actual == expected) { "录音样本 $index 识别为 $actual，预期 $expected" }
    }
    output.putString("recording_origins", "PASS")

    // 3. 实时筛选：截屏只由来源勾选决定，年份和照片 / 视频规则照旧。
    fun item(origin: PhotoOrigin, image: Boolean = true, screenshot: Boolean = origin == PhotoOrigin.SCREENSHOT) =
        MediaItem("img_1", Uri.EMPTY, "a.jpg", 1, 1, image, screenshot = screenshot, origin = origin)
    val legacyExcluding = SyncRules(excludeScreenshots = true)
    check(allowsLive(legacyExcluding, setOf(PhotoOrigin.SCREENSHOT), 2025, item(PhotoOrigin.SCREENSHOT)))
    check(!allowsLive(SyncRules(), setOf(PhotoOrigin.CAMERA, PhotoOrigin.DOWNLOAD), 2025, item(PhotoOrigin.SCREENSHOT)))
    check(!allowsLive(SyncRules(), setOf(PhotoOrigin.CAMERA), 2025, item(PhotoOrigin.OTHER)))
    check(allowsLive(SyncRules(), setOf(PhotoOrigin.CAMERA), 2025, item(PhotoOrigin.CAMERA, image = false)))
    check(!allowsLive(SyncRules(includeVideos = false), setOf(PhotoOrigin.CAMERA), 2025, item(PhotoOrigin.CAMERA, image = false)))
    check(!allowsLive(SyncRules(yearMedia = mapOf(2025 to "off")), PhotoOrigin.entries.toSet(), 2025, item(PhotoOrigin.CAMERA)))
    output.putString("realtime_source_filter", "PASS")

    // 4. 默认勾选：未设置时全部来源，旧版「排除截图」迁移为不勾选截屏；保存后以保存值为准。
    check(RealtimePhotoSources.load(context) == PhotoOrigin.entries.toSet())
    check(SyncRulesStore.saveIfUnchanged(context, SyncRulesStore.load(context), SyncRules(excludeScreenshots = true)))
    check(RealtimePhotoSources.load(context) == PhotoOrigin.entries.toSet() - PhotoOrigin.SCREENSHOT)
    check(RealtimePhotoSources.save(context, setOf(PhotoOrigin.CAMERA, PhotoOrigin.SCREENSHOT)))
    check(RealtimePhotoSources.load(context) == setOf(PhotoOrigin.CAMERA, PhotoOrigin.SCREENSHOT))
    check(!RecordingSources.confirmed(context) && RecordingSources.load(context) == RecordingSources.defaults)
    check(RecordingSources.save(context, setOf(RecordingOrigin.CHAT, RecordingOrigin.DOWNLOAD)))
    check(RecordingSources.confirmed(context) && RecordingSources.load(context) == setOf(RecordingOrigin.CHAT, RecordingOrigin.DOWNLOAD))
    output.putString("source_defaults", "PASS")

    // 老版本存下的隐藏通知选项不能代替系统通知授权。
    context.getSharedPreferences("tg_sync_background", Context.MODE_PRIVATE).edit()
        .putBoolean("allow_hidden_notice", true).commit()
    check(SyncContinuity.noticeRequirementMet(context) == SyncContinuity.canShowSyncNotification(context))
    output.putString("notification_gate", "PASS")
}
