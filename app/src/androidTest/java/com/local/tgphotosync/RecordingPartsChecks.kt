package com.local.tgphotosync

import android.content.Context
import android.net.Uri
import android.os.Bundle
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest

internal fun checkRecordingParts(context: Context, result: Bundle) {
    checkRecordingCaptions(context)
    val original = File.createTempFile("recording-parts-", ".wav", context.cacheDir)
    val reassembled = File.createTempFile("recording-parts-", ".joined", context.cacheDir)
    try {
        val size = 50_000_001L
        check(RECORDING_SINGLE_LIMIT == size - 1)
        val reference = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024) { ((it * 37) xor (it ushr 4)).toByte() }
        val block = ByteBuffer.wrap(buffer)
        original.outputStream().use { output ->
            var written = 0L
            while (written < size) {
                block.putLong(0, written)
                val count = minOf(size - written, buffer.size.toLong()).toInt()
                output.write(buffer, 0, count)
                reference.update(buffer, 0, count)
                written += count
            }
        }
        val plan = original.inputStream().use { planRecordingParts(it, {}) }
        val digest = reference.digest()
        val partSizes = listOf(RECORDING_PART_BYTES, size - RECORDING_PART_BYTES)
        check(plan.size == size && plan.digest.contentEquals(digest) && plan.parts.map { it.size } == partSizes)
        val partNumbers = listOf("part001-of-2", "part002-of-2")
        val target = "-1000000000137"
        val recording = RecordingFile("parts-fixture", Uri.fromFile(original), "offline-large-recording.wav",
            original.length(), original.lastModified())
        val attempts = mutableListOf<String>()
        val ids = mutableListOf<String>()
        val disconnected = IOException("离线模拟：第二个分片尚未提交")
        fun append(staged: File, offset: Long, length: Long) {
            check(reassembled.length() == offset && staged.length() == length)
            FileOutputStream(reassembled, true).use { output ->
                staged.inputStream().use { check(it.copyTo(output, buffer.size) == length) }
            }
        }

        RecordingJournal(context).use { journal ->
            val interrupted = runCatching {
                original.inputStream().use { source ->
                    sendRecordingParts(context.cacheDir, recording, target, plan, source, journal, {}) {
                            part, staged, length, caption ->
                        val index = attempts.size
                        check(index in partNumbers.indices && part.name.endsWith(partNumbers[index]))
                        check(length == partSizes[index] && "${index + 1}/2" in caption)
                        attempts.add(part.name.substringAfterLast('.'))
                        ids.add(part.id)
                        if (index == 1) throw disconnected
                        append(staged, 0L, length)
                        journal.put(part, target, "sent")
                    }
                }
            }.exceptionOrNull()
            check(interrupted === disconnected && attempts == partNumbers)
            check(journal.sentPart(ids[0]) && !journal.sentPart(ids[1]))
        }
        val resumed = mutableListOf<String>()
        RecordingJournal(context).use { journal ->
            check(journal.sentPart(ids[0]) && !journal.sentPart(ids[1]))
            original.inputStream().use { source ->
                sendRecordingParts(context.cacheDir, recording, target, plan, source, journal, {}) {
                        part, staged, length, caption ->
                    check(part.id == ids[1] && part.name.endsWith(partNumbers[1]) && "2/2" in caption)
                    resumed.add(part.id)
                    append(staged, partSizes[0], length)
                    journal.put(part, target, "sent")
                }
            }
            check(resumed == listOf(ids[1]) && ids.all(journal::sentPart))
            original.inputStream().use { source ->
                sendRecordingParts(context.cacheDir, recording, target, plan, source, journal, {}) { _, _, _, _ ->
                    error("两个已确认分片均不应再次提交")
                }
            }
        }
        val restoredDigest = MessageDigest.getInstance("SHA-256")
        reassembled.inputStream().use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                restoredDigest.update(buffer, 0, count)
            }
        }
        check(reassembled.length() == size && restoredDigest.digest().contentEquals(digest))
        result.putString("recording_parts", "PASS: caption privacy and withdrawal; 50000001 bytes in ordered parts; reopened ledger sent only the missing part; streaming SHA-256 reconstruction matched")
    } finally {
        original.delete()
        reassembled.delete()
    }
}
