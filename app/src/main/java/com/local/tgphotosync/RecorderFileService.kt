package com.local.tgphotosync

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.system.exitProcess

/**
 * 由 Shizuku 以 shell 身份启动的独立进程。只读列出、打开录音机私有目录里的录音文件，
 * 不写入、不删除，路径不能越出该目录且拒绝符号链接。录音机 App 在安卓 11 起把自己录的录音放在这里，普通 App 无法读取。
 */
internal class RecorderFileService : IRecorderFiles.Stub() {
    companion object {
        const val RECORDER_PACKAGE = "com.android.soundrecorder"
        private const val MAX_DEPTH = 4
        private const val MAX_FILES = 5_000
        private const val MAX_OUTPUT_BYTES = 512 * 1024
        private const val PARCEL_ENTRY_OVERHEAD = 16
    }

    private val root: File = File("/storage/emulated/0/Android/data/$RECORDER_PACKAGE/files")

    override fun destroy() {
        exitProcess(0)
    }

    override fun list(): List<String> {
        val base = canonicalRoot() ?: return emptyList()
        if (!base.isDirectory) return emptyList()
        val basePrefix = base.path.trimEnd('/') + "/"
        val result = ArrayList<String>()
        val visited = HashSet<String>().apply { add(base.path) }
        val pending = ArrayDeque(listOf(base to 0))
        var outputBytes = 0
        while (pending.isNotEmpty() && result.size < MAX_FILES) {
            val (dir, depth) = pending.removeFirst()
            for (child in dir.listFiles().orEmpty()) {
                if (result.size >= MAX_FILES) return result
                val name = child.name
                if (name.isEmpty() || name.startsWith('.')) continue
                if (isSymbolicLink(child)) continue
                val canonical = try {
                    child.canonicalFile
                } catch (_: IOException) {
                    continue
                }
                if (!canonical.path.startsWith(basePrefix)) continue
                if (canonical.isDirectory) {
                    if (depth < MAX_DEPTH && visited.add(canonical.path)) {
                        pending.add(canonical to depth + 1)
                    }
                    continue
                }
                if (!canonical.isFile || !acceptsRecording(name)) continue
                val relative = canonical.path.removePrefix(basePrefix)
                val entry = "$relative\t${canonical.length()}\t${canonical.lastModified()}"
                val entryBytes = entry.length * 2 + PARCEL_ENTRY_OVERHEAD
                if (outputBytes + entryBytes >= MAX_OUTPUT_BYTES) return result
                result.add(entry)
                outputBytes += entryBytes
            }
        }
        return result
    }

    override fun open(relativePath: String?): ParcelFileDescriptor? {
        if (relativePath.isNullOrEmpty() || '\u0000' in relativePath || '\\' in relativePath) return null
        if (relativePath.startsWith('/') || relativePath.endsWith('/')) return null
        val segments = relativePath.split('/')
        if (segments.isEmpty() || segments.any { it.isEmpty() || it == "." || it == ".." || it.startsWith('.') }) {
            return null
        }
        val base = canonicalRoot() ?: return null
        val basePrefix = base.path.trimEnd('/') + "/"
        // 逐级检查路径分量，拒绝任意中间目录或目标文件为符号链接。
        var cursor = base
        for (segment in segments) {
            cursor = File(cursor, segment)
            if (isSymbolicLink(cursor)) return null
        }
        val file = try {
            cursor.canonicalFile
        } catch (_: IOException) {
            return null
        }
        if (!file.path.startsWith(basePrefix) || !acceptsRecording(file.name)) return null
        // 文件可能在列出后被录音机删除或改名；跨进程调用不能抛出这类异常，按「已不存在」返回。
        return openRegularNoFollow(file)
    }

    private fun canonicalRoot(): File? = try {
        if (isSymbolicLink(root)) null else root.canonicalFile
    } catch (_: IOException) {
        null
    }

    private fun isSymbolicLink(file: File): Boolean = try {
        OsConstants.S_ISLNK(Os.lstat(file.path).st_mode)
    } catch (_: ErrnoException) {
        // 无法通过 lstat 核验时从严视为不安全（或文件已消失），直接跳过。
        true
    } catch (_: LinkageError) {
        try {
            java.nio.file.Files.isSymbolicLink(file.toPath())
        } catch (_: Exception) {
            true
        }
    }

    private fun openRegularNoFollow(file: File): ParcelFileDescriptor? {
        try {
            val openFlags = OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) OsConstants.O_CLOEXEC else 0
            val fd = Os.open(file.path, openFlags, 0)
            return try {
                val stat = Os.fstat(fd)
                if (!OsConstants.S_ISREG(stat.st_mode)) null
                else ParcelFileDescriptor.dup(fd)
            } finally {
                try {
                    Os.close(fd)
                } catch (_: ErrnoException) {
                }
            }
        } catch (_: ErrnoException) {
            return null
        } catch (_: IOException) {
            return null
        } catch (_: LinkageError) {
            if (isSymbolicLink(file) || !file.isFile) return null
            return try {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (_: FileNotFoundException) {
                null
            }
        }
    }
}
