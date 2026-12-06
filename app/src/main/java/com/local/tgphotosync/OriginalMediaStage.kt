package com.local.tgphotosync

import java.io.File
import java.io.IOException
import java.io.InputStream

internal object OriginalMediaStage {
    private const val PREFIX = "media-upload-"
    private const val SUFFIX = ".tmp"
    private val active = HashSet<File>()

    fun prune(cache: File) {
        synchronized(active) {
            directory(cache).listFiles()?.forEach {
                if (it.isFile && it.name.startsWith(PREFIX) && it.name.endsWith(SUFFIX) && it !in active) it.delete()
            }
        }
    }

    fun <T> withStaged(
        cache: File,
        checkActive: () -> Unit,
        readMedia: ((InputStream) -> Unit) -> Unit,
        use: (File, Long) -> T
    ): T {
        val file = try {
            synchronized(active) {
                val parent = directory(cache)
                if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) throw IOException()
                File.createTempFile(PREFIX, SUFFIX, parent).also { active.add(it) }
            }
        } catch (_: IOException) {
            throw cacheFailure()
        }
        try {
            var size = 0L
            try {
                file.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    readMedia { input ->
                        while (true) {
                            checkActive()
                            val count = try { input.read(buffer) } catch (_: IOException) {
                                throw MediaFailure("无法读取媒体内容。")
                            }
                            if (count < 0) break
                            if (count == 0) throw MediaFailure("读取媒体没有进展，请重试。")
                            size += count
                            if (size > MAX_MEDIA_BYTES) throw MediaFailure("超过 49.5 MiB", "skip", code = "MEDIA-SIZE")
                            output.write(buffer, 0, count)
                        }
                    }
                }
            } catch (_: IOException) {
                throw cacheFailure()
            }
            if (size == 0L) throw MediaFailure("文件为空，请确认相册里能正常打开后再重试。", code = "MEDIA-EMPTY")
            checkActive()
            return use(file, size)
        } finally {
            synchronized(active) {
                file.delete()
                active.remove(file)
            }
        }
    }

    private fun directory(cache: File) = File(cache.absoluteFile, "tgphotosync-media-stage")

    private fun cacheFailure() = MediaFailure("无法暂存媒体，请检查手机剩余空间后重试。", code = "MEDIA-STAGE")
}
