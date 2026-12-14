package com.local.tgphotosync

import android.content.Context
import android.net.Uri
import android.os.Bundle

private fun checkPhotoOrigins() {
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
        Triple("saved.jpg", "Pictures/", "com.android.chrome") to PhotoOrigin.DOWNLOAD,
        Triple("saved.webp", "Pictures/", "com.mi.globalbrowser") to PhotoOrigin.DOWNLOAD,
        Triple("saved.mp4", "Movies/", "com.android.providers.downloads") to PhotoOrigin.DOWNLOAD,
        Triple("saved.jpg", "Pictures/Downloads/", null) to PhotoOrigin.DOWNLOAD,
        Triple("saved.mp4", "Movies/Download/", null) to PhotoOrigin.DOWNLOAD,
        Triple("unknown.jpg", "Pictures/", null) to PhotoOrigin.OTHER,
        Triple("unknown.jpg", "Pictures/", "com.android.chrome.editor") to PhotoOrigin.OTHER,
        Triple("unknown.jpg", "Pictures/DownloadEdits/", null) to PhotoOrigin.OTHER,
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
    check(classifyPhotoOrigin("saved.jpg", "Pictures/", null, isDownload = true) == PhotoOrigin.DOWNLOAD)
    check(classifyPhotoOrigin("screen.mp4", "Movies/ScreenRecord/", "com.android.chrome", true) == PhotoOrigin.SCREENSHOT)
    check(hasTrustedPhotoOwner(PhotoOrigin.CAMERA, "com.android.camera"))
    check(hasTrustedPhotoOwner(PhotoOrigin.CAMERA, "com.google.android.GoogleCamera"))
    check(hasTrustedPhotoOwner(PhotoOrigin.SCREENSHOT, "com.android.systemui"))
    check(hasTrustedPhotoOwner(PhotoOrigin.DOWNLOAD, "com.android.chrome"))
    check(hasTrustedPhotoOwner(PhotoOrigin.DOWNLOAD, "com.android.providers.downloads"))
    check(!hasTrustedPhotoOwner(PhotoOrigin.DOWNLOAD, "com.tencent.mm"))
    check(!hasTrustedPhotoOwner(PhotoOrigin.DOWNLOAD, null))
    check(!hasTrustedPhotoOwner(PhotoOrigin.DOWNLOAD, "com.android.chrome.editor"))
    check(!hasTrustedPhotoOwner(PhotoOrigin.DOWNLOAD, "com.android.Chrome"))
    check(!hasTrustedPhotoOwner(PhotoOrigin.CAMERA, "com.example.camera"))
    check(!hasTrustedPhotoOwner(PhotoOrigin.SCREENSHOT, "com.android.chrome"))
    // Android 9 及以下从完整路径推算目录。
    check(legacyRelativePath("/storage/emulated/0/DCIM/Camera/a.jpg") == "DCIM/Camera/")
    check(legacyRelativePath("/storage/1A2B-3C4D/Download/a.jpg") == "Download/")
    check(legacyRelativePath("/storage/emulated/0/a.jpg") == "")
    check(legacyRelativePath("/data/a.jpg") == null)
}

/** 来源识别、实时来源筛选和同步通知授权检查。只使用隔离偏好和合成名称。 */
internal fun checkMediaOrigins(context: Context, output: Bundle) {
    checkPhotoOrigins()
    output.putString("photo_origins", "PASS")

    // 2. 实时筛选：截屏只由来源勾选决定，年份和照片 / 视频规则照旧。
    fun item(origin: PhotoOrigin, image: Boolean = true, screenshot: Boolean = origin == PhotoOrigin.SCREENSHOT) =
        MediaItem("img_1", Uri.EMPTY, "a.jpg", 1, 1, image, screenshot = screenshot, origin = origin)
    val legacyExcluding = SyncRules(excludeScreenshots = true)
    check(allowsLive(legacyExcluding, setOf(PhotoOrigin.SCREENSHOT), 2025, item(PhotoOrigin.SCREENSHOT)))
    check(!allowsLive(SyncRules(), setOf(PhotoOrigin.CAMERA, PhotoOrigin.DOWNLOAD), 2025, item(PhotoOrigin.SCREENSHOT)))
    check(!allowsLive(SyncRules(), setOf(PhotoOrigin.CAMERA), 2025, item(PhotoOrigin.OTHER)))
    check(!allowsLive(SyncRules(), setOf(PhotoOrigin.DOWNLOAD), 2025,
        item(classifyPhotoOrigin("unknown.jpg", "Pictures/", null))))
    check(!allowsLive(SyncRules(), setOf(PhotoOrigin.OTHER), 2025,
        item(classifyPhotoOrigin("saved.jpg", "Pictures/", "com.android.chrome"))))
    check(allowsLive(SyncRules(), setOf(PhotoOrigin.CAMERA), 2025, item(PhotoOrigin.CAMERA, image = false)))
    check(!allowsLive(SyncRules(includeVideos = false), setOf(PhotoOrigin.CAMERA), 2025, item(PhotoOrigin.CAMERA, image = false)))
    check(!allowsLive(SyncRules(yearMedia = mapOf(2025 to "off")), PhotoOrigin.entries.toSet(), 2025, item(PhotoOrigin.CAMERA)))
    output.putString("realtime_source_filter", "PASS")

    // 3. 默认勾选：未设置时全部来源，旧版「排除截图」迁移为不勾选截屏；保存后以保存值为准。
    check(RealtimePhotoSources.load(context) == PhotoOrigin.entries.toSet())
    check(SyncRulesStore.saveIfUnchanged(context, SyncRulesStore.load(context), SyncRules(excludeScreenshots = true)))
    check(RealtimePhotoSources.load(context) == PhotoOrigin.entries.toSet() - PhotoOrigin.SCREENSHOT)
    check(RealtimePhotoSources.save(context, setOf(PhotoOrigin.CAMERA, PhotoOrigin.SCREENSHOT)))
    check(RealtimePhotoSources.load(context) == setOf(PhotoOrigin.CAMERA, PhotoOrigin.SCREENSHOT))
    output.putString("source_defaults", "PASS")

    // 老版本存下的隐藏通知选项不能代替系统通知授权。
    context.getSharedPreferences("tg_sync_background", Context.MODE_PRIVATE).edit()
        .putBoolean("allow_hidden_notice", true).commit()
    check(SyncContinuity.noticeRequirementMet(context) == SyncContinuity.canShowSyncNotification(context))
    output.putString("notification_gate", "PASS")
}
