package com.local.tgphotosync

import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Locale

internal const val RECORDING_SINGLE_LIMIT = 50_000_000L
internal const val RECORDING_PART_BYTES = 45L * 1024 * 1024

internal data class RecordingPart(val size: Long, val digest: ByteArray)
internal data class RecordingPartPlan(val size: Long, val digest: ByteArray, val parts: List<RecordingPart>)

internal fun sendRecordingParts(
    cache: File, file: RecordingFile, target: String, plan: RecordingPartPlan, input: InputStream,
    journal: RecordingJournal, active: () -> Unit, send: (RecordingFile, File, Long, String) -> Unit
) {
    val hex = plan.digest.joinToString("") { "%02x".format(Locale.ROOT, it) }
    val digits = plan.parts.size.toString().length.coerceAtLeast(3)
    // Leave room for the Telegram download suffix even with a 255-byte UTF-8 file name.
    val baseName = file.name.let { original ->
        if (original.toByteArray().size <= 190) original else {
            val extension = original.substringAfterLast('.', "").takeIf { it.length in 1..10 }.orEmpty()
            val base = if (extension.isEmpty()) original else original.dropLast(extension.length + 1)
            val shortened = StringBuilder()
            var bytes = 0
            for (cp in base.codePoints().toArray()) {
                val count = String(Character.toChars(cp)).toByteArray().size
                if (bytes + count > 145) break
                shortened.appendCodePoint(cp)
                bytes += count
            }
            if (extension.isEmpty()) shortened.toString() else "$shortened.$extension"
        }
    }
    for ((index, part) in plan.parts.withIndex()) {
        active()
        val number = (index + 1).toString().padStart(digits, '0')
        val id = "part:$target:$hex:$number"
        val slice = RecordingSlice(input, part.size)
        if (journal.sentPart(id)) {
            while (slice.remaining > 0) {
                active()
                val skipped = input.skip(slice.remaining)
                if (skipped > 0) slice.remaining -= skipped else if (slice.read() < 0) throw EOFException()
            }
            continue
        }
        val verified = MessageDigest.getInstance("SHA-256")
        OriginalMediaStage.withStaged(cache, active, { consume -> consume(DigestInputStream(slice, verified)) }) { staged, size ->
            if (size != part.size || !verified.digest().contentEquals(part.digest))
                throw MediaFailure("录音在读取过程中发生变化，请等保存完成后重试。", code = "MEDIA-READ")
            val name = "${baseName}.${hex.take(12)}.part$number-of-${plan.parts.size}"
            send(file.copy(id = id, name = name, size = size), staged, size, "原文件分片 ${index + 1}/${plan.parts.size} · 按编号合并还原")
        }
    }
    if (input.read() != -1) throw MediaFailure("录音仍在写入。", code = "MEDIA-READ")
}

/** A short view over a shared stream. The caller owns the underlying stream. */
internal class RecordingSlice(private val source: InputStream, var remaining: Long) : InputStream() {
    override fun read(): Int {
        if (remaining == 0L) return -1
        return source.read().also { if (it != -1) remaining-- }
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (remaining == 0L) return -1
        return source.read(b, off, minOf(remaining, len.toLong()).toInt()).also { if (it > 0) remaining -= it }
    }
}

internal fun planRecordingParts(input: InputStream, active: () -> Unit, limit: Long = RECORDING_PART_BYTES): RecordingPartPlan {
    require(limit > 0)
    val full = MessageDigest.getInstance("SHA-256")
    val partial = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    val parts = mutableListOf<RecordingPart>()
    var size = 0L
    var partSize = 0L
    while (true) {
        active()
        val length = minOf(limit - partSize, buffer.size.toLong()).toInt()
        val count = input.read(buffer, 0, length)
        if (count < 0) break
        if (count == 0) throw EOFException("录音读取没有进展")
        full.update(buffer, 0, count)
        partial.update(buffer, 0, count)
        size += count
        partSize += count
        if (partSize == limit) {
            parts.add(RecordingPart(partSize, partial.digest()))
            partSize = 0
        }
    }
    if (partSize > 0) parts.add(RecordingPart(partSize, partial.digest()))
    return RecordingPartPlan(size, full.digest(), parts)
}
