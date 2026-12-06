package com.local.tgphotosync

import android.content.Context
import java.util.Locale

/** 实时同步中照片和视频的来源。只依据系统相册登记的目录、文件名和保存应用判断，认不出的归「其他」。 */
internal enum class PhotoOrigin(val key: String) {
    CAMERA("camera"), SCREENSHOT("screenshot"), DOWNLOAD("download"), OTHER("other");

    companion object {
        fun of(key: String): PhotoOrigin? = entries.firstOrNull { it.key == key }
    }
}

/** 录音的来源。微信 / QQ 只包括用户在聊天中保存到公共目录的音频，聊天语音消息系统不允许其他应用读取。 */
internal enum class RecordingOrigin(val key: String) {
    CALL("call"), CHAT("chat"), RECORDER("recorder"), DOWNLOAD("download"), OTHER("other");

    companion object {
        fun of(key: String): RecordingOrigin? = entries.firstOrNull { it.key == key }
    }
}

private val chatPackages = setOf("com.tencent.mm", "com.tencent.mobileqq", "com.tencent.tim")
private val chatDirectories = setOf("weixin", "wechat", "微信", "qq", "tim", "tencent", "micromsg", "qq_images",
    "qqfile_recv", "qq_collection")
private val downloadDirectories = setOf("download", "downloads")
private val screenRecordingDirectories = setOf("screenrecorder", "screenrecord", "screenrecords", "screen recordings",
    "screen recorder", "screen_recordings", "screenrecordings", "录屏", "屏幕录制", "屏幕录像")
private val screenRecordingPrefix = Regex("""^(screen[ _-]?record(er|ing|ings)?|录屏|屏幕录制)[_ -]*\d""")
// DCF 标准的相机目录，例如 DCIM/100ANDRO、DCIM/100MEDIA。
private val dcfCameraDirectory = Regex("""^\d{3}[a-z_]{5}$""")

private fun directories(relativePath: String?): List<String> =
    relativePath.orEmpty().trim('/').lowercase(Locale.ROOT).split('/').filter(String::isNotEmpty)

private fun normalizedOwner(ownerPackage: String?): String? = ownerPackage?.trim()?.lowercase(Locale.ROOT)

/** 优先级：截屏（含录屏）> 微信 / QQ 保存（按用户选择算作下载）> 下载目录 > 相机 > 其他。 */
internal fun classifyPhotoOrigin(fileName: String, relativePath: String?, ownerPackage: String?): PhotoOrigin {
    val stem = fileName.substringBeforeLast('.').lowercase(Locale.ROOT)
    val path = directories(relativePath)
    val owner = normalizedOwner(ownerPackage)
    if (isPhotoScreenshot(fileName, relativePath) || screenRecordingPrefix.containsMatchIn(stem) ||
        path.any { it in screenRecordingDirectories }) return PhotoOrigin.SCREENSHOT
    if (owner in chatPackages || path.any { it in chatDirectories }) return PhotoOrigin.DOWNLOAD
    if (path.firstOrNull() in downloadDirectories) return PhotoOrigin.DOWNLOAD
    if (path.firstOrNull() == "dcim" && (path.size == 1 || path[1] == "camera" || dcfCameraDirectory.matches(path[1])))
        return PhotoOrigin.CAMERA
    if (owner != null && "camera" in owner) return PhotoOrigin.CAMERA
    return PhotoOrigin.OTHER
}

/** 系统登记的录音附加标记。铃声、闹钟、通知音不属于任何录音来源。 */
internal data class AudioFlags(
    val recording: Boolean = false,
    val ringtone: Boolean = false,
    val alarm: Boolean = false,
    val notification: Boolean = false
)

// 各品牌系统拨号器和录音机的保存目录。新机型的目录以真机核实为准。
private val callDirectories = setOf("call_rec", "callrec", "call", "calls", "callrecord", "callrecords",
    "call recordings", "call_recordings", "callrecordings", "call recording", "phonerecord", "通话录音")
private val callPackages = setOf("com.android.incallui", "com.android.phone", "com.android.dialer",
    "com.google.android.dialer", "com.samsung.android.incallui", "com.samsung.android.dialer")
private val recorderDirectories = setOf("sound_recorder", "soundrecorder", "soundrecord", "recordings", "recording",
    "recorder", "record", "records", "voice recorder", "voicerecorder", "voice recordings", "voice memos",
    "standard recordings", "sounds", "录音", "录音机")
private val recorderPackages = setOf("com.android.soundrecorder", "com.sec.android.app.voicenote",
    "com.coloros.soundrecorder", "com.oplus.soundrecorder", "com.huawei.soundrecorder", "com.hihonor.soundrecorder",
    "com.google.android.apps.recorder", "com.vivo.soundrecorder", "com.miui.soundrecorder")
// 不属于录音的系统音频目录，除非已在上方被识别为某种录音来源。
private val nonRecordingDirectories = setOf("music", "ringtones", "alarms", "notifications", "podcasts", "audiobooks")
private val callNamePattern = Regex("""通话录音|call[ _-]?rec""")

/** 返回 null 表示不是录音（铃声、音乐等），任何勾选都不会同步。 */
internal fun classifyRecordingOrigin(fileName: String, relativePath: String?, ownerPackage: String?,
                                     flags: AudioFlags = AudioFlags()): RecordingOrigin? {
    if (flags.ringtone || flags.alarm || flags.notification) return null
    val path = directories(relativePath)
    val owner = normalizedOwner(ownerPackage)
    val name = fileName.lowercase(Locale.ROOT)
    if (path.any { it in callDirectories } || owner in callPackages || callNamePattern.containsMatchIn(name))
        return RecordingOrigin.CALL
    if (owner in chatPackages || path.any { it in chatDirectories }) return RecordingOrigin.CHAT
    if (flags.recording || owner in recorderPackages || path.any { it in recorderDirectories })
        return RecordingOrigin.RECORDER
    if (path.firstOrNull() in downloadDirectories) return RecordingOrigin.DOWNLOAD
    if (path.firstOrNull() in nonRecordingDirectories) return null
    return RecordingOrigin.OTHER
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

/** 录音同步要发送哪些来源。存放在录音同步自己的偏好中。 */
internal object RecordingSources {
    private const val KEY = "sources"
    /** 尚未选择时的默认勾选：只有电话和录音机，避免一次补传整个下载目录或其他音频。 */
    val defaults: Set<RecordingOrigin> = setOf(RecordingOrigin.CALL, RecordingOrigin.RECORDER)

    fun confirmed(context: Context): Boolean = RecordingSettings.prefs(context).contains(KEY)

    fun load(context: Context): Set<RecordingOrigin> =
        RecordingSettings.prefs(context).getStringSet(KEY, null)?.mapNotNullTo(HashSet(), RecordingOrigin::of) ?: defaults

    fun save(context: Context, sources: Set<RecordingOrigin>): Boolean =
        RecordingSettings.prefs(context).edit().putStringSet(KEY, sources.mapTo(HashSet()) { it.key }).commit()
}
