package com.local.tgphotosync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import org.json.JSONArray
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

/**
 * 用户用系统文件夹选择器授权的录音文件夹。
 * 有些手机（如红米的 MIUI/sound_recorder）不让系统媒体库收录录音，这里直接读取文件夹，
 * 历史补传和实时录音都会把这些文件夹当作一个名为 [VOLUME] 的独立“存储卷”处理。
 * 只读取，不修改、不删除原文件。
 */
internal object RecordingFolders {
    const val VOLUME = "folder"
    const val AUTHORITY = "com.android.externalstorage.documents"
    private const val KEY = "recording_folders"
    private const val MAX_DEPTH = 8

    internal data class FolderFile(val uri: Uri, val documentId: String, val name: String, val mime: String,
                                   val size: Long, val modified: Long) {
        /** 与系统媒体库的 RELATIVE_PATH 同格式，例如 MIUI/sound_recorder/call_rec/。 */
        val relativePath: String get() = relativeOf(documentId)
    }

    /** 读取文件夹的方式。正式运行使用系统文件提供者，离线检查替换为合成文件。 */
    internal interface Source {
        fun folders(context: Context): List<Uri>
        fun list(context: Context, tree: Uri): List<FolderFile>
        fun find(context: Context, uri: Uri): FolderFile?
    }

    @Volatile internal var source: Source = SystemSource

    fun folders(context: Context): List<Uri> = source.folders(context)

    /** 授权文件夹的组合决定这一“存储卷”的版本；增减文件夹或失去授权都会让旧清单失效。 */
    fun version(context: Context): String? = folders(context).takeIf { it.isNotEmpty() }
        ?.joinToString("|", prefix = "folders-1:") { it.toString() }

    fun files(context: Context): List<FolderFile> {
        val seen = HashSet<String>()
        return folders(context).flatMap { tree -> source.list(context, tree) }.filter { seen.add(it.documentId) }
    }

    fun find(context: Context, uri: Uri): FolderFile? = source.find(context, uri)

    /** 系统媒体库里位于已授权文件夹内的录音改由文件夹读取，避免同一文件发送两次。 */
    fun covers(folders: List<Uri>, volume: String, relativePath: String?): Boolean {
        val path = relativePath?.trimStart('/')?.lowercase(Locale.ROOT) ?: return false
        return folders.any { tree ->
            val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return@any false
            val root = id.substringBefore(':')
            val mediaVolume = if (root == "primary") setOf("external_primary", "external") else setOf(root.lowercase(Locale.ROOT))
            val prefix = id.substringAfter(':', "").trim('/').lowercase(Locale.ROOT)
            volume.lowercase(Locale.ROOT) in mediaVolume && (prefix.isEmpty() || path == "$prefix/" || path.startsWith("$prefix/"))
        }
    }

    /** 文件在本应用内的稳定编号，同一文件每次读取都相同。 */
    fun number(documentId: String): Long {
        val digest = MessageDigest.getInstance("SHA-256").digest(documentId.toByteArray(Charsets.UTF_8))
        val value = digest.take(8).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) } and Long.MAX_VALUE
        return if (value == 0L) 1L else value
    }

    fun label(tree: Uri): String {
        val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return tree.toString()
        val root = id.substringBefore(':')
        val path = id.substringAfter(':', "").trim('/')
        val prefix = if (root == "primary") "手机存储" else "存储卡"
        return if (path.isEmpty()) prefix else "$prefix/$path"
    }

    /** 打开选择器时默认定位到常见的录音目录。 */
    fun suggestedLocation(): Uri = DocumentsContract.buildDocumentUri(AUTHORITY, "primary:MIUI/sound_recorder")

    /** 返回 null 表示保存成功，否则返回给用户看的原因。 */
    fun add(context: Context, tree: Uri): String? {
        if (tree.authority != AUTHORITY || !DocumentsContract.isTreeUri(tree)) return "请选择手机存储或存储卡里的文件夹。"
        val id = DocumentsContract.getTreeDocumentId(tree)
        if (id.substringAfter(':', "").isBlank()) return "请选择具体的录音文件夹，不要选择整个存储空间。"
        try {
            context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            return "系统没有给出长期读取权限，请重新选择文件夹并点「允许」。"
        }
        val saved = saved(context)
        if (tree.toString() !in saved && !store(context, saved + tree.toString())) return "保存失败，请重试。"
        return null
    }

    fun remove(context: Context, tree: Uri): Boolean {
        if (!store(context, saved(context) - tree.toString())) return false
        runCatching { context.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        return true
    }

    private fun saved(context: Context): List<String> {
        val raw = RecordingSettings.prefs(context).getString(KEY, null) ?: return emptyList()
        return runCatching { JSONArray(raw).let { array -> (0 until array.length()).map(array::getString) } }
            .getOrDefault(emptyList())
    }

    private fun store(context: Context, folders: List<String>): Boolean =
        RecordingSettings.prefs(context).edit().putString(KEY, JSONArray(folders.distinct()).toString()).commit()

    private fun relativeOf(documentId: String): String {
        val parent = documentId.substringAfter(':', "").trim('/').substringBeforeLast('/', "")
        return if (parent.isEmpty()) "" else "$parent/"
    }

    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)

    private object SystemSource : Source {
        override fun folders(context: Context): List<Uri> {
            val readable = context.contentResolver.persistedUriPermissions
                .filter { it.isReadPermission }.mapTo(HashSet()) { it.uri.toString() }
            return saved(context).filter { it in readable }.map(Uri::parse)
        }

        override fun list(context: Context, tree: Uri): List<FolderFile> {
            val result = ArrayList<FolderFile>()
            val pending = ArrayDeque(listOf(DocumentsContract.getTreeDocumentId(tree) to 0))
            while (pending.isNotEmpty()) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val (parent, depth) = pending.removeFirst()
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
                val cursor = try {
                    context.contentResolver.query(children, columns, null, null, null)
                } catch (_: RuntimeException) { null } ?: throw IOException("录音文件夹暂时无法读取，请确认仍已授权。")
                cursor.use {
                    while (it.moveToNext()) {
                        val id = it.getString(0) ?: continue
                        val name = it.getString(1) ?: continue
                        val mime = it.getString(2).orEmpty()
                        if (mime == Document.MIME_TYPE_DIR) {
                            if (!name.startsWith('.') && depth < MAX_DEPTH) pending.add(id to depth + 1)
                            continue
                        }
                        result.add(FolderFile(DocumentsContract.buildDocumentUriUsingTree(tree, id), id, name, mime,
                            if (it.isNull(3)) -1L else it.getLong(3), if (it.isNull(4)) 0L else it.getLong(4)))
                    }
                }
            }
            return result
        }

        override fun find(context: Context, uri: Uri): FolderFile? = try {
            context.contentResolver.query(uri, columns, null, null, null)?.use {
                if (!it.moveToFirst()) return null
                val mime = it.getString(2).orEmpty()
                if (mime == Document.MIME_TYPE_DIR) return null
                FolderFile(uri, it.getString(0) ?: return null, it.getString(1) ?: return null, mime,
                    if (it.isNull(3)) -1L else it.getLong(3), if (it.isNull(4)) 0L else it.getLong(4))
            } ?: throw IOException("录音文件夹暂时无法读取")
        } catch (_: FileNotFoundException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
