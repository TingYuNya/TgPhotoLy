package com.local.tgphotosync

import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException
import kotlin.system.exitProcess

/**
 * 由 Shizuku 以 shell 身份启动的独立进程。只读列出、打开录音机私有目录里的录音文件，
 * 不写入、不删除，路径不能越出该目录。录音机 App 在安卓 11 起把自己录的录音放在这里，普通 App 无法读取。
 */
internal class RecorderFileService : IRecorderFiles.Stub() {
    companion object {
        const val RECORDER_PACKAGE = "com.android.soundrecorder"
        private const val MAX_DEPTH = 4
        private const val MAX_FILES = 5_000
    }

    private val root: File = File("/storage/emulated/0/Android/data/$RECORDER_PACKAGE/files")

    override fun destroy() {
        exitProcess(0)
    }

    override fun list(): List<String> {
        val base = root.canonicalFile
        val result = ArrayList<String>()
        val pending = ArrayDeque(listOf(base to 0))
        while (pending.isNotEmpty() && result.size < MAX_FILES) {
            val (dir, depth) = pending.removeFirst()
            for (child in dir.listFiles().orEmpty()) {
                if (child.name.startsWith('.')) continue
                if (child.isDirectory) {
                    if (depth < MAX_DEPTH) pending.add(child to depth + 1)
                    continue
                }
                if (!child.isFile || !acceptsRecording(child.name)) continue
                val relative = child.path.removePrefix(base.path).trimStart('/')
                result.add("$relative\t${child.length()}\t${child.lastModified()}")
            }
        }
        return result
    }

    override fun open(relativePath: String): ParcelFileDescriptor? {
        val base = root.canonicalFile
        val file = try {
            File(base, relativePath).canonicalFile
        } catch (_: IOException) {
            return null
        }
        if (!file.path.startsWith(base.path + "/") || !file.isFile || !acceptsRecording(file.name)) return null
        // 文件可能在列出后被录音机删除或改名；跨进程调用不能抛出这类异常，按「已不存在」返回。
        return try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (_: java.io.FileNotFoundException) {
            null
        }
    }
}
