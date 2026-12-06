package com.local.tgphotosync

import android.content.Context
import android.content.SharedPreferences
import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONObject
import java.io.IOException
import java.io.StringReader

internal data class SyncRules(
    val maxChannels: Int = 6,
    val includePhotos: Boolean = true,
    val includeVideos: Boolean = true,
    val includeLocation: Boolean = true,
    val includeSource: Boolean = true,
    val excludeScreenshots: Boolean = false,
    val yearMedia: Map<Int, String> = emptyMap()
) {
    fun allows(year: Int, image: Boolean, screenshot: Boolean): Boolean {
        if (screenshot && excludeScreenshots) return false
        return when (yearMedia[year]) {
            "all" -> true
            "photos" -> image
            "videos" -> !image
            "off" -> false
            else -> if (image) includePhotos else includeVideos
        }
    }
}

internal object SyncRulesStore {
    private const val PREFS = "tg_sync_rules"
    private const val KEY = "rules"
    private const val PREVIOUS = "previous_rules"

    @Synchronized
    fun load(context: Context): SyncRules {
        val raw = readValue(prefs(context), KEY) ?: return SyncRules()
        return parseSaved(raw) ?: throw IllegalStateException("无法读取本机同步规则")
    }

    @Synchronized
    fun previous(context: Context): SyncRules? = parseSaved(readValue(prefs(context), PREVIOUS))

    @Synchronized
    fun saveIfUnchanged(context: Context, expectedCurrent: SyncRules?, rules: SyncRules): Boolean {
        val prefs = prefs(context)
        val currentRaw = readValue(prefs, KEY)
        val previousRaw = readValue(prefs, PREVIOUS)
        val current = if (currentRaw == null) SyncRules() else parseSaved(currentRaw)
        if (current != expectedCurrent) return false
        if (current == rules) return true
        val previous = (current ?: parseSaved(previousRaw))?.takeIf { it != rules }
        persist(prefs, currentRaw, previousRaw, serialize(rules), previous?.let(::serialize))
        return true
    }

    @Synchronized
    fun rollback(
        context: Context, expectedCurrent: SyncRules? = null, expectedPrevious: SyncRules? = null
    ): SyncRules? {
        val prefs = prefs(context)
        val currentRaw = readValue(prefs, KEY)
        val previousRaw = readValue(prefs, PREVIOUS)
        val current = if (currentRaw == null) SyncRules() else parseSaved(currentRaw)
        val previous = parseSaved(previousRaw) ?: return null
        if (current == previous || (expectedPrevious != null &&
                (current != expectedCurrent || previous != expectedPrevious))) return null
        persist(prefs, currentRaw, previousRaw, serialize(previous), current?.let(::serialize))
        return previous
    }

    private fun prefs(context: Context): SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun readValue(prefs: SharedPreferences, key: String): String? = try {
        prefs.getString(key, null)
    } catch (_: ClassCastException) {
        // 类型异常也算损坏，防止当前规则悄悄退回全量上传的默认值。
        ""
    }

    private fun parseSaved(raw: String?): SyncRules? = try {
        raw?.let(::parseRules)
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun persist(
        prefs: SharedPreferences, oldCurrent: String?, oldPrevious: String?, next: String, previous: String?
    ) {
        if (!prefs.edit().putString(KEY, next).putString(PREVIOUS, previous).commit()) {
            // commit 会先修改进程内缓存，写入失败也要同步还原两个快照。
            prefs.edit().putString(KEY, oldCurrent).putString(PREVIOUS, oldPrevious).commit()
            throw IllegalStateException("同步规则未能保存到手机")
        }
    }

    private fun serialize(rules: SyncRules): String {
        val annual = JSONObject()
        require(rules.yearMedia.size <= MAX_YEAR_RULES) { "最多保存 64 项按年媒体规则" }
        for ((year, media) in rules.yearMedia.toSortedMap()) {
            require(year in 1..9999 && media in mediaModes) { "按年媒体规则无效" }
            annual.put(year.toString().padStart(4, '0'), media)
        }
        require(rules.maxChannels in 1..MAX_SYNC_CHANNELS) { "并行频道数必须在 1 至 6 之间" }
        return JSONObject()
            .put("max_channels", rules.maxChannels)
            .put("include_photos", rules.includePhotos)
            .put("include_videos", rules.includeVideos)
            .put("include_location", rules.includeLocation)
            .put("include_source", rules.includeSource)
            .put("exclude_screenshots", rules.excludeScreenshots)
            .put("year_media", annual)
            .toString()
    }
}

private val mediaModes = setOf("all", "photos", "videos", "off")
private val yearKey = Regex("[0-9]{4}")
// 限制累计保存的覆盖项，让本地持久化的规则始终能通过读取时的大小校验。
private const val MAX_YEAR_RULES = 64
private const val INVALID_RULES = "本机同步规则无效"
// Android JsonReader 即使关闭宽松模式，也会接受 TRUE 等非标准字面量。
private val jsonToken = Regex(
    """"(?:[^"\\\x00-\x1f]++|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*+"|true|false|null|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?|[{}\[\]:, \t\r\n]++"""
)

internal fun requireStrictJsonTokens(raw: String) {
    var position = 0
    while (position < raw.length) {
        val match = requireNotNull(jsonToken.matchAt(raw, position)) { "无效的 JSON 格式" }
        position = match.range.last + 1
    }
}

private fun parseRules(raw: String): SyncRules {
    require(raw.length <= 65_536) { INVALID_RULES }
    requireStrictJsonTokens(raw)
    try {
        return JsonReader(StringReader(raw)).use { reader ->
            reader.isLenient = false
            require(reader.peek() == JsonToken.BEGIN_OBJECT) { INVALID_RULES }
            reader.beginObject()
            val fields = HashSet<String>()
            var result = SyncRules()
            while (reader.hasNext()) {
                val key = reader.nextName()
                require(fields.add(key)) { INVALID_RULES }
                result = when (key) {
                    "max_channels" -> result.copy(maxChannels = readChannelLimit(reader))
                    "include_photos" -> result.copy(includePhotos = readFlag(reader))
                    "include_videos" -> result.copy(includeVideos = readFlag(reader))
                    "include_location" -> result.copy(includeLocation = readFlag(reader))
                    "include_source" -> result.copy(includeSource = readFlag(reader))
                    "exclude_screenshots" -> result.copy(excludeScreenshots = readFlag(reader))
                    "year_media" -> result.copy(yearMedia = readYearRules(reader))
                    else -> throw IllegalArgumentException(INVALID_RULES)
                }
            }
            reader.endObject()
            require(reader.peek() == JsonToken.END_DOCUMENT) { INVALID_RULES }
            result
        }
    } catch (_: IOException) {
        throw IllegalArgumentException(INVALID_RULES)
    } catch (_: IllegalStateException) {
        throw IllegalArgumentException(INVALID_RULES)
    }
}

private fun readChannelLimit(reader: JsonReader): Int {
    require(reader.peek() == JsonToken.NUMBER) { INVALID_RULES }
    val raw = reader.nextString()
    val number = raw.toIntOrNull()
    require(number != null && raw == number.toString() && number in 1..MAX_SYNC_CHANNELS) { INVALID_RULES }
    return number
}

private fun readFlag(reader: JsonReader): Boolean {
    require(reader.peek() == JsonToken.BOOLEAN) { INVALID_RULES }
    return reader.nextBoolean()
}

private fun readYearRules(reader: JsonReader): Map<Int, String> {
    require(reader.peek() == JsonToken.BEGIN_OBJECT) { INVALID_RULES }
    reader.beginObject()
    val result = mutableMapOf<Int, String>()
    val seenYears = HashSet<Int>()
    while (reader.hasNext()) {
        val key = reader.nextName()
        require(yearKey.matches(key) && key != "0000") { INVALID_RULES }
        val year = key.toInt()
        require(seenYears.add(year) && reader.peek() == JsonToken.STRING) { INVALID_RULES }
        val media = reader.nextString()
        if (media == "inherit") continue
        require(media in mediaModes) { INVALID_RULES }
        result[year] = media
    }
    reader.endObject()
    require(result.size <= MAX_YEAR_RULES) { INVALID_RULES }
    return result
}

internal fun describeRules(rules: SyncRules): String = buildList {
    add("最多 ${rules.maxChannels} 路并行，默认${defaultMediaLabel(rules)}")
    add("排除截图${enabledLabel(rules.excludeScreenshots)}")
    add("照片说明附拍摄城市${enabledLabel(rules.includeLocation)}、附来源${enabledLabel(rules.includeSource)}")
    for ((year, media) in rules.yearMedia.toSortedMap()) add("$year 年${mediaLabel(media)}")
}.joinToString("\n")

private fun defaultMediaLabel(rules: SyncRules): String = when {
    rules.includePhotos && rules.includeVideos -> mediaLabel("all")
    rules.includePhotos -> mediaLabel("photos")
    rules.includeVideos -> mediaLabel("videos")
    else -> mediaLabel("off")
}

private fun enabledLabel(enabled: Boolean) = if (enabled) "开启" else "关闭"

private fun mediaLabel(media: String?): String = when (media) {
    "all" -> "同步照片和视频"
    "photos" -> "仅同步照片"
    "videos" -> "仅同步视频"
    "off" -> "暂停照片和视频"
    else -> "跟随默认规则"
}
