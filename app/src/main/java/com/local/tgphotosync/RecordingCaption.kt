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
    return listOfNotNull(details, part).joinToString("\n")
}
