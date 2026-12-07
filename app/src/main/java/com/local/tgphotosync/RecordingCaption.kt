package com.local.tgphotosync

import android.text.TextUtils
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

// A direction, a separate name field, and a valid date are all required.
private val callName = Regex(
    """^(去电|呼出|拨出|拨打给|来电|呼入|接听)[ _-]+([^_]{1,180}?)[ _-]+(\d{8}|\d{4}-\d{2}-\d{2})(?:[ _-]?(?:[01]\d|2[0-3])[:.-]?[0-5]\d[:.-]?[0-5]\d)?$"""
)
private val unknownCallNames = setOf("未知", "未知联系人", "未知号码", "匿名", "隐藏号码", "私人号码",
    "unknown", "unknown caller", "private number", "anonymous")

/** Returns a caption field only for an explicit, named call. Never use the time or a number as the name. */
internal fun recordingCallParticipant(file: RecordingFile): String? {
    if (file.name.length > 255) return null
    val fields = callName.matchEntire(file.name.substringBeforeLast('.', ""))?.groupValues ?: return null
    val (_, direction, rawName, date) = fields
    try {
        LocalDate.parse(date, if (date.length == 8) DateTimeFormatter.BASIC_ISO_DATE else DateTimeFormatter.ISO_LOCAL_DATE)
    } catch (_: DateTimeParseException) {
        return null
    }
    val name = cleanCaptionField(rawName) ?: return null
    if (rawName.codePoints().anyMatch(Character::isDigit) || !name.codePoints().anyMatch(Character::isLetter)) return null
    if (name.lowercase(Locale.ROOT) in unknownCallNames) return null
    val label = if (direction in setOf("来电", "呼入", "接听")) "来电方" else "拨给"
    return "$label $name"
}

private fun cleanCaptionField(value: String?): String? {
    val cleaned = buildString {
        for (point in value.orEmpty().codePoints().toArray()) {
            when (Character.getType(point)) {
                Character.CONTROL.toInt(), Character.FORMAT.toInt(), Character.SURROGATE.toInt(),
                Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt() -> Unit
                else -> appendCodePoint(point)
            }
        }
    }.trim()
    val length = cleaned.codePointCount(0, cleaned.length).coerceAtMost(64)
    return cleaned.substring(0, cleaned.offsetByCodePoints(0, length)).trimEnd().takeIf { it.isNotEmpty() }
}

internal fun recordingCaption(file: RecordingFile, participant: String? = null, part: String? = null): String {
    val recorded = file.capturedAtMs?.takeIf { it > 0 }
    val time = recorded ?: file.modified.takeIf { it > 0 } ?: file.addedAtMs?.takeIf { it > 0 }
    val source = cleanCaptionField(file.sourceLabel)
    val timestamp = time?.let {
        val local = Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDateTime()
        val details = formatMediaCaption(local, source = source)
        if (recorded == null) "文件时间 $details" else details
    } ?: source?.let { "<u>${TextUtils.htmlEncode(it)}</u>" }
    val duration = file.durationMs?.takeIf { it > 0 }?.let {
        val seconds = it / 1000
        String.format(Locale.ROOT, "时长 %02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    }
    val details = listOfNotNull(timestamp, duration, participant?.let(TextUtils::htmlEncode))
        .joinToString(" ").takeIf { it.isNotEmpty() }
    val encodedPart = part?.let(TextUtils::htmlEncode)
    return truncateTelegramHtmlCaption(listOfNotNull(details, encodedPart).joinToString("\n"))
}

private const val TELEGRAM_CAPTION_MAX_CODE_POINTS = 1024
private val htmlEntityPrefix = Regex("""^&(?:#[0-9]{1,7}|#x[0-9A-Fa-f]{1,6}|[A-Za-z][A-Za-z0-9]{1,15});""")

/** 按 Unicode 码点安全截断 Telegram HTML Caption（≤ 1024），保留完整实体、代理对及 `<u>` 标签闭合。 */
internal fun truncateTelegramHtmlCaption(
    html: String,
    maxCodePoints: Int = TELEGRAM_CAPTION_MAX_CODE_POINTS
): String {
    if (maxCodePoints <= 0) return ""
    if (html.codePointCount(0, html.length) <= maxCodePoints) return html
    val out = StringBuilder(html.length.coerceAtMost(maxCodePoints * 2))
    var used = 0
    var openUnderline = 0
    var i = 0
    val len = html.length
    while (i < len) {
        val reserved = openUnderline * 4 // "</u>" 占 4 个码点
        if (html.startsWith("<u>", i)) {
            // 至少为 "<u>" + 1 个码点 + "</u>" 预留空间，避免截断后留下未闭合或空标签。
            if (used + 3 + 1 + reserved + 4 > maxCodePoints) break
            out.append("<u>")
            used += 3
            openUnderline++
            i += 3
            continue
        }
        if (html.startsWith("</u>", i) && openUnderline > 0) {
            out.append("</u>")
            used += 4
            openUnderline--
            i += 4
            continue
        }
        if (html[i] == '&') {
            val entity = htmlEntityPrefix.find(html.substring(i, minOf(len, i + 20)))?.value
            if (entity != null) {
                val cpCount = entity.codePointCount(0, entity.length)
                if (used + cpCount + reserved > maxCodePoints) break
                out.append(entity)
                used += cpCount
                i += entity.length
                continue
            }
        }
        val cp = Character.codePointAt(html, i)
        if (used + 1 + reserved > maxCodePoints) break
        out.appendCodePoint(cp)
        used += 1
        i += Character.charCount(cp)
    }
    while (openUnderline > 0) {
        if (out.length >= 3 && out.substring(out.length - 3) == "<u>") {
            out.setLength(out.length - 3)
        } else {
            out.append("</u>")
        }
        openUnderline--
    }
    return out.toString()
}
