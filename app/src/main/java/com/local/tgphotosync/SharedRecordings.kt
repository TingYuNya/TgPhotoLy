package com.local.tgphotosync

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException

/**
 * 从录音机等 App「分享」过来的录音。先复制到本软件私有的待发文件夹，
 * 由录音发送线程发给勾选了录音的接收窗口，全部接收方处理完后删除副本。
 */
internal object SharedRecordings {
    private const val DIR = "recording_inbox"

    sealed class Result {
        data class Accepted(val count: Int) : Result()
        data class Rejected(val reason: String) : Result()
    }

    fun dir(context: Context): File = File(context.filesDir, DIR)

    /** 待发送的分享录音。编号与录音机录音一致（文件名 + 大小），同一条不会发两次。 */
    fun files(context: Context): List<RecordingDocument> =
        dir(context).listFiles().orEmpty().filter { it.isFile && acceptsRecording(it.name) && it.length() > 0 }.map {
            RecordingDocument(Uri.fromFile(it), recorderDocumentId(it.name, it.length()), it.name, it.length(),
                it.lastModified())
        }

    fun remove(context: Context, document: RecordingDocument) {
        val file = File(dir(context), document.name)
        if (file.parentFile == dir(context) && file.length() == document.size) file.delete()
    }

    /**
     * 复制分享过来的录音。只接受其他 App 的 content:// 链接（拒绝 file:// 和本软件自己的内容，防止被借道读取私有文件），
     * 只接受录音扩展名，超过 Telegram 机器人上限的直接说明原因。
     */
    fun accept(context: Context, uris: List<Uri>): Result {
        if (uris.isEmpty()) return Result.Rejected("没有收到录音文件")
        val resolver = context.contentResolver
        val target = dir(context).apply { mkdirs() }
        var count = 0
        var lastProblem: String? = null
        for (uri in uris.distinct().take(MAX_ITEMS)) {
            if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.orEmpty().startsWith(context.packageName)) {
                lastProblem = "只接受从录音机等 App 分享的录音"
                continue
            }
            val (rawName, size) = try {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                    if (!it.moveToFirst()) null else
                        (it.getString(0) ?: "") to (if (it.isNull(1)) -1L else it.getLong(1))
                }
            } catch (_: RuntimeException) { null } ?: ("" to -1L)
            val name = safeName(rawName)
            if (name == null || !acceptsRecording(name)) {
                lastProblem = "「${rawName.ifBlank { "未命名" }}」不是录音文件"
                continue
            }
            if (size > MAX_MEDIA_BYTES) {
                lastProblem = "「$name」超过 49.5 MiB，Telegram 机器人无法发送"
                continue
            }
            val part = File(target, "$name.part")
            try {
                val copied = (resolver.openInputStream(uri) ?: throw IOException()).use { input ->
                    part.outputStream().use { output -> copyLimited(input, output) }
                }
                if (copied <= 0) throw IOException()
                val final = File(target, name)
                // 同名但内容不同（大小不同）时保留两份，避免覆盖还没发出去的那份。
                val destination = if (final.exists() && final.length() != copied) File(target, uniqueName(target, name)) else final
                if (!part.renameTo(destination)) throw IOException()
                count++
            } catch (_: IOException) {
                part.delete()
                lastProblem = "「$name」读取失败，请重新分享"
            } catch (_: SecurityException) {
                part.delete()
                lastProblem = "「$name」没有读取权限，请重新分享"
            } catch (_: TooLarge) {
                part.delete()
                lastProblem = "「$name」超过 49.5 MiB，Telegram 机器人无法发送"
            }
        }
        if (count > 0) SyncService.requestRecordingScan()
        return if (count > 0) Result.Accepted(count) else Result.Rejected(lastProblem ?: "没有收到录音文件")
    }

    private const val MAX_ITEMS = 50

    private class TooLarge : Exception()

    private fun copyLimited(input: java.io.InputStream, output: java.io.OutputStream): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return total
            total += n
            if (total > MAX_MEDIA_BYTES) throw TooLarge()
            output.write(buffer, 0, n)
        }
    }

    /** 去掉路径和控制字符，避免写出待发文件夹。 */
    private fun safeName(raw: String): String? {
        val name = raw.substringAfterLast('/').substringAfterLast('\\').filter { it >= ' ' }.trim()
        if (name.isEmpty() || name == "." || name == ".." || name.startsWith('.') || name.length > 200) return null
        return name
    }

    private fun uniqueName(dir: File, name: String): String {
        val stem = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.')
        var i = 2
        while (File(dir, "$stem ($i).$ext").exists()) i++
        return "$stem ($i).$ext"
    }
}
