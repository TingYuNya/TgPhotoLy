package com.local.tgphotosync

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import android.provider.DocumentsContract.Document
import java.util.Locale

internal data class RecordingFile(
    val id: String, val uri: Uri, val name: String, val size: Long, val modified: Long,
    val durationMs: Long? = null, val capturedAtMs: Long? = null, val sourceLabel: String? = null, val addedAtMs: Long? = null,
    val generationModified: Long = 0L, val expectedDigest: String? = null
) {
    fun sameVersion(other: RecordingFile?): Boolean = other != null && other.id == id &&
        other.uri == uri && other.name == name && other.size == size && other.modified == modified &&
        other.generationModified == generationModified

    val revision get() = RecordingRevision(size, modified, generationModified, expectedDigest)
}

internal data class RecordingRevision(val size: Long, val modified: Long, val generation: Long, val digest: String?)

/** Some recorder apps publish a file before MediaStore has extracted its duration or creation tag. */
internal fun RecordingFile.withAudioMetadata(context: Context): RecordingFile {
    if (durationMs != null && capturedAtMs != null) return this
    val reader = MediaMetadataRetriever()
    try {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { reader.setDataSource(it.fileDescriptor) }
            ?: return this
        val duration = durationMs ?: reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull()?.takeIf { it > 0 }
        val date = capturedAtMs ?: reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)?.let { raw ->
            runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()
                ?: runCatching { OffsetDateTime.parse(raw, compactRecordingTime).toInstant().toEpochMilli() }.getOrNull()
        }
        return copy(durationMs = duration, capturedAtMs = date)
    } catch (_: java.io.IOException) {
        return this
    } catch (_: RuntimeException) {
        return this
    } finally {
        runCatching { reader.release() }
    }
}

private val compactRecordingTime = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss[.SSS]X", Locale.ROOT)

internal object RecordingFiles {
    private val extensions = setOf("aac", "amr", "awb", "flac", "m4a", "m4b", "mp3", "mp4", "oga", "ogg",
        "opus", "wav", "wave", "3gp", "3gpp", "3ga")

    fun accepts(name: String, mime: String): Boolean {
        if (name.isBlank() || name.startsWith('.') || mime == Document.MIME_TYPE_DIR) return false
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext in setOf("tmp", "part", "partial", "download")) return false
        // 系统媒体库的音频表只收录音频类型；无明确类型时按扩展名判断，视频容器不当作录音。
        if (mime.startsWith("audio/")) return true
        return mime in setOf("", "application/octet-stream", "application/ogg") &&
            ext in extensions && ext != "3gp" && ext != "3gpp" && ext != "mp4"
    }
}
