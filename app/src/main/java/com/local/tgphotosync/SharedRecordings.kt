package com.local.tgphotosync

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Locale

/**
 * 从录音机等 App「分享」过来的录音。先复制到本软件私有的待发文件夹，
 * 由录音发送线程发给勾选了录音的接收窗口，全部接收方处理完后删除副本。
 */
internal object SharedRecordings {
    private const val DIR = "recording_inbox"
    private const val MAX_ITEMS = 50
    private const val MAX_INBOX_FILES = 50
    private const val MAX_INBOX_BYTES = 256L * 1024 * 1024
    private const val MAX_FILENAME_UTF8_BYTES = 240
    private const val MAX_DISPLAY_PREVIEW_CHARS = 80
    private val privilegedAuthorities = setOf("media", RecordingAccess.AUTHORITY)
    private val extraAudioMimes = setOf(
        "application/ogg",
        "video/3gpp",
        "video/3gpp2",
        "video/mp4",
        "application/mp4"
    )
    private val inboxLock = Any()

    sealed class Result {
        data class Accepted(val count: Int) : Result()
        data class Rejected(val reason: String) : Result()
    }

    fun dir(context: Context): File = File(context.filesDir, DIR)

    /** 清理异常中断遗留的临时 .part 文件。 */
    fun prunePartFiles(context: Context) {
        synchronized(inboxLock) {
            prunePartFilesLocked(dir(context))
        }
    }

    private fun prunePartFilesLocked(target: File) {
        target.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".part")) file.delete()
        }
    }

    /** 待发送的分享录音。编号与录音机录音一致（文件名 + 大小），同一条不会发两次。 */
    fun files(context: Context): List<RecordingDocument> =
        dir(context).listFiles().orEmpty().filter { it.isFile && acceptsRecording(it.name) && it.length() > 0 }.map {
            RecordingDocument(Uri.fromFile(it), recorderDocumentId(it.name, it.length()), it.name, it.length(),
                it.lastModified())
        }

    fun remove(context: Context, document: RecordingDocument) {
        synchronized(inboxLock) {
            val file = File(dir(context), document.name)
            if (file.parentFile == dir(context) && file.length() == document.size) file.delete()
        }
    }

    /** 仅用于分享确认弹窗预览安全截断后的文件名，不复制内容。 */
    fun previewNames(context: Context, uris: List<Uri>, grantedUris: Set<Uri>): List<String> {
        val resolver = context.contentResolver
        return uris.distinct().take(MAX_ITEMS).map { uri ->
            if (!isAllowedSourceUri(context, uri, uri in grantedUris)) return@map "未命名录音"
            val rawName = try {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            } catch (_: RuntimeException) {
                null
            }.orEmpty()
            val cleaned = rawName.substringAfterLast('/').substringAfterLast('\\').filter { it >= ' ' }.trim()
            if (cleaned.isEmpty()) "未命名录音"
            else if (cleaned.length <= MAX_DISPLAY_PREVIEW_CHARS) cleaned
            else cleaned.take(MAX_DISPLAY_PREVIEW_CHARS - 1) + "…"
        }
    }

    /**
     * 复制分享过来的录音。只接受其他 App 的 content:// 链接（拒绝 file:// 和本软件自己的内容，防止被借道读取私有文件），
     * 对 media 与外部存储文档 URI 要求调用方显式授予读权限；同时校验扩展名、MIME（或音频文件头）与待发区配额。
     */
    fun accept(context: Context, uris: List<Uri>, hasReadGrant: Boolean = true): Result =
        accept(context, uris, if (hasReadGrant) uris.toSet() else emptySet())

    fun accept(context: Context, uris: List<Uri>, grantedUris: Set<Uri>): Result = synchronized(inboxLock) {
        if (uris.isEmpty()) return Result.Rejected("没有收到录音文件")
        val resolver = context.contentResolver
        val target = dir(context).apply { mkdirs() }
        prunePartFilesLocked(target)
        val existing = target.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".part") }
        var inboxCount = existing.size
        var inboxBytes = existing.sumOf { it.length() }
        var count = 0
        var lastProblem: String? = null
        for (uri in uris.distinct().take(MAX_ITEMS)) {
            if (Thread.currentThread().isInterrupted) {
                lastProblem = "已取消接收录音"
                break
            }
            if (!isAllowedSourceUri(context, uri, uri in grantedUris)) {
                lastProblem = "只接受从录音机等 App 分享的录音"
                continue
            }
            val mime = try {
                resolver.getType(uri)?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            } catch (_: RuntimeException) {
                null
            }
            val needsMagicCheck = when {
                mime.isNullOrEmpty() || mime == "application/octet-stream" || mime == "binary/octet-stream" -> true
                mime.startsWith("audio/") || mime in extraAudioMimes -> false
                else -> {
                    lastProblem = "分享的文件不是受支持的录音格式"
                    continue
                }
            }
            val (rawName, size) = try {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                    if (!it.moveToFirst()) null else
                        (it.getString(0) ?: "") to (if (it.isNull(1)) -1L else it.getLong(1))
                }
            } catch (_: RuntimeException) { null } ?: ("" to -1L)
            val name = safeName(rawName)
            if (name == null || !acceptsRecording(name)) {
                lastProblem = "「${rawName.ifBlank { "未命名" }.take(MAX_DISPLAY_PREVIEW_CHARS)}」不是录音文件"
                continue
            }
            if (size > MAX_MEDIA_BYTES) {
                lastProblem = "「$name」超过 49.5 MiB，Telegram 机器人无法发送"
                continue
            }
            val final = File(target, name)
            val replacingSame = final.exists() && size > 0L && final.length() == size
            if (!replacingSame && inboxCount >= MAX_INBOX_FILES) {
                lastProblem = "待发录音队列已满（最多 $MAX_INBOX_FILES 条），请先发送现有录音"
                break
            }
            if (!replacingSame && size > 0L && inboxBytes + size > MAX_INBOX_BYTES) {
                lastProblem = "待发录音空间已满，请先发送现有录音"
                continue
            }
            val part = try {
                File.createTempFile("share-", ".part", target)
            } catch (_: IOException) {
                lastProblem = "无法创建临时文件，请检查手机剩余空间"
                continue
            }
            try {
                val maxAdditional = (MAX_INBOX_BYTES - inboxBytes).coerceAtLeast(0L)
                val copyLimit = if (final.exists()) {
                    minOf(
                        MAX_MEDIA_BYTES,
                        if (inboxCount >= MAX_INBOX_FILES) final.length() else maxOf(final.length(), maxAdditional)
                    )
                } else {
                    minOf(MAX_MEDIA_BYTES, maxAdditional)
                }
                val header = ByteArray(16)
                var headerRead = 0
                val copied = (resolver.openInputStream(uri) ?: throw IOException()).use { input ->
                    part.outputStream().use { output ->
                        copyLimited(input, output, copyLimit) { chunk, len ->
                            if (headerRead < header.size) {
                                val take = minOf(len, header.size - headerRead)
                                System.arraycopy(chunk, 0, header, headerRead, take)
                                headerRead += take
                            }
                        }
                    }
                }
                if (copied <= 0) throw IOException()
                if (needsMagicCheck && !hasAudioMagicBytes(header, headerRead)) throw InvalidAudio()
                val sameExisting = final.exists() && final.length() == copied
                if (!sameExisting) {
                    if (inboxCount >= MAX_INBOX_FILES) throw QuotaExceeded("待发录音队列已满（最多 $MAX_INBOX_FILES 条），请先发送现有录音")
                    if (inboxBytes + copied > MAX_INBOX_BYTES) throw QuotaExceeded("待发录音空间已满，请先发送现有录音")
                }
                // 同名但内容不同（大小不同）时保留两份，避免覆盖还没发出去的那份。
                val destination = if (final.exists() && !sameExisting) {
                    File(target, uniqueName(target, name))
                } else final
                if (!part.renameTo(destination)) throw IOException()
                if (!sameExisting) {
                    inboxCount++
                    inboxBytes += copied
                }
                count++
            } catch (_: InterruptedIOException) {
                part.delete()
                lastProblem = "已取消接收录音"
                break
            } catch (_: InvalidAudio) {
                part.delete()
                lastProblem = "「$name」不是有效的录音文件"
            } catch (quota: QuotaExceeded) {
                part.delete()
                lastProblem = quota.message ?: "待发录音空间已满，请先发送现有录音"
            } catch (_: IOException) {
                part.delete()
                lastProblem = "「$name」读取失败，请重新分享"
            } catch (_: SecurityException) {
                part.delete()
                lastProblem = "「$name」没有读取权限，请重新分享"
            } catch (_: RuntimeException) {
                part.delete()
                lastProblem = "「$name」读取失败，请重新分享"
            } catch (_: TooLarge) {
                part.delete()
                lastProblem = "「$name」超过 49.5 MiB，Telegram 机器人无法发送"
            }
        }
        if (count > 0) SyncService.requestRecordingScan()
        if (count > 0) Result.Accepted(count) else Result.Rejected(lastProblem ?: "没有收到录音文件")
    }

    private fun isAllowedSourceUri(context: Context, uri: Uri, hasReadGrant: Boolean): Boolean {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
        val rawAuthority = uri.authority.orEmpty()
        val authority = rawAuthority.substringAfterLast('@').trim()
        if (authority.isEmpty()) return false
        if (authority.startsWith(context.packageName)) return false
        val providerPackage = resolveProviderPackage(context, authority)
        if (providerPackage == context.packageName) return false
        if (authority in privilegedAuthorities && !hasReadGrant) return false
        return true
    }

    @Suppress("DEPRECATION")
    private fun resolveProviderPackage(context: Context, authority: String): String? = try {
        val info = if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.resolveContentProvider(
                authority,
                android.content.pm.PackageManager.ComponentInfoFlags.of(0L)
            )
        } else {
            context.packageManager.resolveContentProvider(authority, 0)
        }
        info?.packageName
    } catch (_: RuntimeException) {
        null
    }

    private fun hasAudioMagicBytes(buf: ByteArray, len: Int): Boolean {
        if (len < 4) return false
        fun matchAscii(offset: Int, text: String): Boolean {
            if (offset + text.length > len) return false
            for (i in text.indices) {
                if (buf[offset + i].toInt().toChar() != text[i]) return false
            }
            return true
        }
        val b0 = buf[0].toInt() and 0xff
        val b1 = buf[1].toInt() and 0xff
        return when {
            matchAscii(0, "ID3") -> true
            b0 == 0xff && (b1 and 0xe0) == 0xe0 -> true // MP3 / AAC ADTS sync
            matchAscii(0, "ADIF") -> true
            matchAscii(4, "ftyp") -> true // M4A / 3GP / 3GA ISO BMFF
            matchAscii(0, "OggS") -> true // OGG / Opus
            matchAscii(0, "fLaC") -> true // FLAC
            matchAscii(0, "#!AMR") -> true // AMR / AMR-WB
            len >= 12 && matchAscii(0, "RIFF") && matchAscii(8, "WAVE") -> true // WAV
            else -> false
        }
    }

    private class TooLarge : Exception()
    private class InvalidAudio : Exception()
    private class QuotaExceeded(message: String) : Exception(message)

    private fun copyLimited(
        input: java.io.InputStream,
        output: java.io.OutputStream,
        maxBytes: Long,
        onChunk: (ByteArray, Int) -> Unit
    ): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            val n = input.read(buffer)
            if (n < 0) return total
            if (n == 0) continue
            total += n
            if (total > MAX_MEDIA_BYTES) throw TooLarge()
            if (total > maxBytes) throw QuotaExceeded("待发录音空间已满，请先发送现有录音")
            onChunk(buffer, n)
            output.write(buffer, 0, n)
        }
    }

    /** 去掉路径和控制字符，并按 UTF-8 字节长度截断，避免写出待发文件夹或超出文件系统单名上限。 */
    private fun safeName(raw: String): String? {
        val cleaned = raw.substringAfterLast('/').substringAfterLast('\\').filter { it >= ' ' }.trim()
        if (cleaned.isEmpty() || cleaned == "." || cleaned == ".." || cleaned.startsWith('.')) return null
        val dot = cleaned.lastIndexOf('.')
        if (dot <= 0 || dot == cleaned.lastIndex) return null
        val ext = cleaned.substring(dot + 1)
        val extBytes = ext.toByteArray(Charsets.UTF_8).size
        if (extBytes == 0 || extBytes > 16) return null
        val stemBudget = MAX_FILENAME_UTF8_BYTES - extBytes - 1 - 12 // 为去重序号 " (1000)" 留出余量
        val stem = truncateUtf8(cleaned.substring(0, dot).trim(), stemBudget)
        if (stem.isEmpty() || stem.startsWith('.')) return null
        return "$stem.$ext"
    }

    private fun uniqueName(dir: File, name: String): String {
        val dot = name.lastIndexOf('.')
        val rawStem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        val extBytes = ext.toByteArray(Charsets.UTF_8).size
        var i = 2
        while (i <= 2000) {
            val suffix = " ($i)"
            val stemBudget = MAX_FILENAME_UTF8_BYTES - extBytes - suffix.toByteArray(Charsets.UTF_8).size
            val candidate = truncateUtf8(rawStem, stemBudget) + suffix + ext
            if (!File(dir, candidate).exists()) return candidate
            i++
        }
        val fallbackSuffix = "-${System.nanoTime()}"
        val stemBudget = MAX_FILENAME_UTF8_BYTES - extBytes - fallbackSuffix.toByteArray(Charsets.UTF_8).size
        return truncateUtf8(rawStem, stemBudget) + fallbackSuffix + ext
    }

    private fun truncateUtf8(value: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        if (value.toByteArray(Charsets.UTF_8).size <= maxBytes) return value
        val out = StringBuilder()
        var used = 0
        var idx = 0
        while (idx < value.length) {
            val cp = value.codePointAt(idx)
            val charCount = Character.charCount(cp)
            val cpBytes = when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (used + cpBytes > maxBytes) break
            out.appendCodePoint(cp)
            used += cpBytes
            idx += charCount
        }
        return out.toString().trimEnd()
    }
}
