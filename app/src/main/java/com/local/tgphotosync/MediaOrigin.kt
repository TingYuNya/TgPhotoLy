package com.local.tgphotosync

import android.content.Context
import java.util.Locale

/** 实时同步中照片和视频的来源。只依据系统相册登记的信息判断，认不出的归「其他」。 */
internal enum class PhotoOrigin(val key: String) {
    CAMERA("camera"), SCREENSHOT("screenshot"), DOWNLOAD("download"), OTHER("other");

    companion object {
        fun of(key: String): PhotoOrigin? = entries.firstOrNull { it.key == key }
    }
}

private val chatPackages = setOf("com.tencent.mm", "com.tencent.mobileqq", "com.tencent.tim")
private val chatDirectories = setOf("weixin", "wechat", "微信", "qq", "tim", "tencent", "micromsg", "qq_images",
    "qqfile_recv", "qq_collection")
private val downloadDirectories = setOf("download", "downloads")
private val mediaDirectories = setOf("pictures", "movies")
private val downloadOwners = setOf(
    "com.android.providers.downloads", "com.android.browser", "com.android.chrome", "org.mozilla.firefox",
    "com.microsoft.emmx", "com.sec.android.app.sbrowser", "com.mi.globalbrowser", "com.huawei.browser",
    "com.tencent.mtt", "com.UCMobile"
)
private val cameraOwners = setOf(
    "com.android.camera", "com.android.camera2", "com.google.android.GoogleCamera", "com.sec.android.app.camera",
    "com.huawei.camera", "com.hihonor.camera", "com.oppo.camera", "com.oplus.camera", "com.motorola.camera3"
)
private val screenOwners = setOf(
    "com.android.systemui", "com.miui.screenshot", "com.miui.screenrecorder", "com.samsung.android.app.smartcapture",
    "com.coloros.screenshot", "com.oplus.screenshot", "com.huawei.screenshot"
)
private val screenRecordingDirectories = setOf("screenrecorder", "screenrecord", "screenrecords", "screen recordings",
    "screen recorder", "screen_recordings", "screenrecordings", "录屏", "屏幕录制", "屏幕录像")
private val screenRecordingPrefix = Regex("""^(screen[ _-]?record(er|ing|ings)?|录屏|屏幕录制)[_ -]*\d""")
// DCF 标准的相机目录，例如 DCIM/100ANDRO、DCIM/100MEDIA。
private val dcfCameraDirectory = Regex("""^\d{3}[a-z_]{5}$""")

private fun directories(relativePath: String?): List<String> =
    relativePath.orEmpty().trim('/').lowercase(Locale.ROOT).split('/').filter(String::isNotEmpty)

private fun normalizedOwner(ownerPackage: String?): String? = ownerPackage?.trim()?.lowercase(Locale.ROOT)

/** 目录、文件名和下载标志只用于分类。额外的来源证据须与系统登记的保存应用相符。 */
internal fun hasTrustedPhotoOwner(origin: PhotoOrigin, ownerPackage: String?): Boolean {
    val owner = ownerPackage ?: return false
    return when (origin) {
        PhotoOrigin.CAMERA -> owner in cameraOwners
        PhotoOrigin.SCREENSHOT -> owner in screenOwners
        PhotoOrigin.DOWNLOAD -> owner in downloadOwners
        PhotoOrigin.OTHER -> false
    }
}

/** 截屏和录屏优先。微信、QQ 保存的照片和视频仍按原规则算作下载。 */
@JvmOverloads
internal fun classifyPhotoOrigin(fileName: String, relativePath: String?, ownerPackage: String?,
                                 isDownload: Boolean = false): PhotoOrigin {
    val stem = fileName.substringBeforeLast('.').lowercase(Locale.ROOT)
    val path = directories(relativePath)
    val owner = normalizedOwner(ownerPackage)
    if (isPhotoScreenshot(fileName, relativePath) || screenRecordingPrefix.containsMatchIn(stem) ||
        path.any { it in screenRecordingDirectories }) return PhotoOrigin.SCREENSHOT
    if (owner in chatPackages || path.any { it in chatDirectories }) return PhotoOrigin.DOWNLOAD
    if (isDownload || ownerPackage in downloadOwners || path.firstOrNull() in downloadDirectories ||
        (path.firstOrNull() in mediaDirectories && path.getOrNull(1) in downloadDirectories))
        return PhotoOrigin.DOWNLOAD
    if (path.firstOrNull() == "dcim" && (path.size == 1 || path[1] == "camera" || dcfCameraDirectory.matches(path[1])))
        return PhotoOrigin.CAMERA
    if (owner != null && "camera" in owner) return PhotoOrigin.CAMERA
    return PhotoOrigin.OTHER
}

/** 实时同步要发送哪些来源的照片和视频。只影响实时同步，历史补传不受影响。 */
internal object RealtimePhotoSources {
    private const val PREFS = "tg_realtime_sources"
    private const val KEY = "photo_sources"

    fun load(context: Context): Set<PhotoOrigin> =
        RealtimeSyncSettings.photoSources(context, LiveRouteSlot.FIRST)

    fun save(context: Context, sources: Set<PhotoOrigin>): Boolean =
        RealtimeSyncSettings.setPhotoSources(context, LiveRouteSlot.FIRST, sources)

    fun legacySelection(context: Context): Set<PhotoOrigin> {
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        preferences.getStringSet(KEY, null)?.let { saved -> return saved.mapNotNullTo(HashSet(), PhotoOrigin::of) }
        // 首次使用时沿用旧版「排除截图」规则，其余来源全部同步，与升级前的行为一致。
        val excludeScreenshots = try { SyncRulesStore.load(context).excludeScreenshots } catch (_: IllegalStateException) { false }
        return PhotoOrigin.entries.filterTo(HashSet()) { !(excludeScreenshots && it == PhotoOrigin.SCREENSHOT) }
    }
}
