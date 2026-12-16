package com.local.tgphotosync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/** 录音所在文件夹的授权状态。 */
internal enum class RecordingAccessState {
    /** 从未授权。 */
    NONE,
    /** 已授权且仍可读取。 */
    READY,
    /** 曾经授权，但系统授权已被收回（例如清除数据、重装或在系统设置里取消）。 */
    LOST
}

/** 录音类型，决定配文里的来源说明。 */
internal enum class RecordingKind(val label: String) {
    CALL("通话录音"), WECHAT("微信录音"), QQ("QQ录音"), OTHER("录音"), RECORDER("录音机录音")
}

internal data class RecordingDocument(
    val uri: Uri, val documentId: String, val name: String, val size: Long, val modified: Long,
    /** 来源已知时直接指定类型（如录音机私有目录），否则按文件夹和文件名判断。 */
    val origin: RecordingKind? = null
) {
    /** 相对授权根目录上一级的路径，例如 MIUI/sound_recorder/call_rec/。 */
    val relativePath: String get() {
        val parent = documentId.substringAfter(':', "").trim('/').substringBeforeLast('/', "")
        return if (parent.isEmpty()) "" else "$parent/"
    }
    val kind: RecordingKind get() = origin ?: classifyRecording(name, relativePath)
    /** 红米文件名里的开始录音时间，认不出时用文件修改时间。 */
    val recordedAt: Long get() = recordingNameTime(name) ?: modified
}

/**
 * 用户通过系统文件夹选择器授权的录音文件夹。
 * 小米、红米等手机把通话录音和微信、QQ 录音放在 MIUI/sound_recorder，并用 .nomedia 阻止媒体库收录，
 * 因此只能由用户授权文件夹后直接读取。不申请任何音频或录音权限，只读，不修改、不删除原文件。
 * 旧版的授权保存在 recorder_sync，会被 [releaseRetiredFolderAccess] 归还；新版改用独立的存储，互不影响。
 */
internal object RecordingAccess {
    const val AUTHORITY = "com.android.externalstorage.documents"
    private const val PREFS = "recording_access"
    private const val KEY_FOLDER = "folder"
    private const val KEY_SINCE = "since"
    private const val KEY_SLOT = "slot_enabled_"
    private const val MAX_DEPTH = 6
    private const val MAX_FILES = 5_000
    /** 小米、红米录音机的默认目录。 */
    const val SUGGESTED_PATH = "MIUI/sound_recorder"

    /** 读取文件夹的方式。正式运行使用系统文件提供者，离线检查替换为合成文件。 */
    internal interface Source {
        fun granted(context: Context, tree: Uri): Boolean
        fun list(context: Context, tree: Uri): List<RecordingDocument>
    }

    @Volatile internal var source: Source = SystemSource

    internal fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun folder(context: Context): Uri? = prefs(context).getString(KEY_FOLDER, null)?.let(Uri::parse)

    fun state(context: Context): RecordingAccessState {
        val tree = folder(context) ?: return RecordingAccessState.NONE
        return if (runCatching { source.granted(context, tree) }.getOrDefault(false)) RecordingAccessState.READY
            else RecordingAccessState.LOST
    }

    fun label(tree: Uri?): String {
        val id = tree?.let { runCatching { DocumentsContract.getTreeDocumentId(it) }.getOrNull() } ?: return "未授权"
        val path = id.substringAfter(':', "").trim('/')
        val prefix = if (id.substringBefore(':') == "primary") "手机存储" else "存储卡"
        return if (path.isEmpty()) prefix else "$prefix/$path"
    }

    /** 打开系统文件夹选择器时预先定位到录音目录，用户只需点「使用此文件夹」再点「允许」。 */
    fun pickerIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
        putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(AUTHORITY, "primary:$SUGGESTED_PATH"))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
    }

    /** 选择结果的判断。 */
    internal sealed interface Choice {
        /** 正是录音机目录。 */
        object Recommended : Choice
        /** 只选了录音机目录里的一个子文件夹，另一类录音会漏掉。 */
        class Partial(val missing: String) : Choice
        /** 不是常见的录音目录，但可能是其他品牌的录音文件夹。 */
        object Unusual : Choice
        /** 不能用的选择，附带给用户看的原因。 */
        class Rejected(val reason: String) : Choice
    }

    fun judge(tree: Uri): Choice {
        if (tree.authority != AUTHORITY || !DocumentsContract.isTreeUri(tree))
            return Choice.Rejected("选到的不是手机存储里的文件夹。请在左上角菜单里选手机存储，再找到录音文件夹。")
        val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull()
            ?: return Choice.Rejected("系统没有返回文件夹信息，请重新选择。")
        val path = id.substringAfter(':', "").trim('/')
        val lower = path.lowercase(Locale.ROOT)
        return when {
            path.isEmpty() -> Choice.Rejected("不能选整个手机存储，请进入 MIUI → sound_recorder 文件夹后再点「使用此文件夹」。")
            isPrivatePath(lower) -> Choice.Rejected("系统不允许读取 Android/data 里的文件，请选 MIUI → sound_recorder 文件夹。")
            lower == SUGGESTED_PATH.lowercase(Locale.ROOT) -> Choice.Recommended
            lower == "miui" -> Choice.Rejected("选到了上一级的 MIUI 文件夹，请再点进 sound_recorder 后点「使用此文件夹」。")
            lower == "$SUGGESTED_PATH/call_rec".lowercase(Locale.ROOT) -> Choice.Partial("微信、QQ 录音")
            lower == "$SUGGESTED_PATH/app_rec".lowercase(Locale.ROOT) -> Choice.Partial("通话录音")
            lower.startsWith(SUGGESTED_PATH.lowercase(Locale.ROOT) + "/") -> Choice.Partial("其他录音")
            else -> Choice.Unusual
        }
    }

    /** 保存授权。返回 null 表示成功，否则返回给用户看的原因。 */
    fun save(context: Context, tree: Uri): String? {
        (judge(tree) as? Choice.Rejected)?.let { return it.reason }
        try {
            context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            return "系统没有给出长期读取权限，请重新选择文件夹，并在最后一步点「允许」。"
        }
        val old = folder(context)
        val edit = prefs(context).edit().putString(KEY_FOLDER, tree.toString())
        if (!prefs(context).contains(KEY_SINCE)) edit.putLong(KEY_SINCE, System.currentTimeMillis())
        if (!edit.commit()) return "保存失败，请重试。"
        // 换了文件夹时归还旧授权，避免无用的长期权限。
        if (old != null && old != tree) runCatching {
            context.contentResolver.releasePersistableUriPermission(old, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return null
    }

    /** 只发送这个时间点之后保存或仍在写入的录音。首次授权时记录，之后不变。 */
    fun since(context: Context): Long = prefs(context).getLong(KEY_SINCE, Long.MAX_VALUE)

    fun enabled(context: Context, slot: LiveRouteSlot): Boolean = prefs(context).getBoolean(KEY_SLOT + slot.name, false)

    fun setEnabled(context: Context, slot: LiveRouteSlot, enabled: Boolean): Boolean =
        prefs(context).edit().putBoolean(KEY_SLOT + slot.name, enabled).commit().also { if (it) SyncService.requestRecordingScan() }

    fun anyEnabled(context: Context): Boolean = LiveRouteSlot.entries.any { enabled(context, it) }

    /** 当前授权文件夹里的全部录音，跳过回收站等隐藏文件夹。 */
    fun files(context: Context): List<RecordingDocument> {
        val tree = folder(context) ?: return emptyList()
        return source.list(context, tree).filter { acceptsRecording(it.name) }
    }

    internal fun isPrivatePath(lowerPath: String): Boolean =
        lowerPath == "android/data" || lowerPath.startsWith("android/data/") ||
            lowerPath == "android/obb" || lowerPath.startsWith("android/obb/")

    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)

    private object SystemSource : Source {
        override fun granted(context: Context, tree: Uri): Boolean =
            context.contentResolver.persistedUriPermissions.any { it.isReadPermission && it.uri == tree }

        override fun list(context: Context, tree: Uri): List<RecordingDocument> {
            val result = ArrayList<RecordingDocument>()
            val pending = ArrayDeque(listOf(DocumentsContract.getTreeDocumentId(tree) to 0))
            while (pending.isNotEmpty() && result.size < MAX_FILES) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val (parent, depth) = pending.removeFirst()
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
                val cursor = try {
                    context.contentResolver.query(children, columns, null, null, null)
                } catch (security: SecurityException) {
                    if (depth == 0) throw security else null
                } catch (_: RuntimeException) {
                    null
                }
                if (cursor == null) {
                    if (depth == 0) throw IOException("录音文件夹暂时无法读取")
                    continue
                }
                try {
                    cursor.use {
                        while (it.moveToNext()) {
                            if (result.size >= MAX_FILES) break
                            val id = it.getString(0) ?: continue
                            val name = it.getString(1) ?: continue
                            if (name.startsWith('.')) continue
                            if (it.getString(2) == Document.MIME_TYPE_DIR) {
                                if (depth < MAX_DEPTH) pending.add(id to depth + 1)
                                continue
                            }
                            if (!acceptsRecording(name)) continue
                            result.add(RecordingDocument(DocumentsContract.buildDocumentUriUsingTree(tree, id), id, name,
                                if (it.isNull(3)) -1L else it.getLong(3), if (it.isNull(4)) 0L else it.getLong(4)))
                        }
                    }
                } catch (security: SecurityException) {
                    if (depth == 0) throw security
                } catch (_: RuntimeException) {
                    if (depth == 0) throw IOException("录音文件夹暂时无法读取")
                }
            }
            return result
        }
    }
}

private val recordingExtensions = setOf("aac", "amr", "awb", "flac", "m4a", "mp3", "ogg", "opus", "wav", "3gp", "3ga")

internal fun acceptsRecording(name: String): Boolean =
    !name.startsWith('.') && name.substringAfterLast('.', "").lowercase(Locale.ROOT) in recordingExtensions

// 红米录音机：应用内通话「微信录音 联系人_20260102030405」，电话「联系人(号码)_20260101120000」。
private val redmiAppCallName = Regex("""^(?:微信|QQ|qq)录音[ _-]+(.{1,180}?)_(\d{14})$""")
private val redmiPhoneCallName = Regex("""^(.{1,180}?)\([^()]{1,64}\)_(\d{14})$""")
private val redmiCallTime = DateTimeFormatter.ofPattern("uuuuMMddHHmmss", Locale.ROOT)
private val wechatName = Regex("""^(?:微信|wechat|weixin)""", RegexOption.IGNORE_CASE)
private val qqName = Regex("""^qq""", RegexOption.IGNORE_CASE)
private val callDirectories = setOf("call_rec", "callrec", "call_recordings", "callrecordings", "通话录音")

/** 红米录音文件名里的开始录音时间（本地时间），认不出时返回 null。 */
internal fun recordingNameTime(name: String): Long? {
    val stem = name.substringBeforeLast('.', name)
    val raw = (redmiAppCallName.matchEntire(stem) ?: redmiPhoneCallName.matchEntire(stem))?.groupValues?.last() ?: return null
    return try {
        LocalDateTime.parse(raw, redmiCallTime).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
        null
    }
}

/** 按所在文件夹和红米文件名规则分类。认不出时归为普通录音。 */
internal fun classifyRecording(name: String, relativePath: String): RecordingKind {
    val stem = name.substringBeforeLast('.', name).trim()
    val folders = relativePath.lowercase(Locale.ROOT).split('/').filter { it.isNotEmpty() }
    return when {
        folders.any { it in callDirectories } -> RecordingKind.CALL
        wechatName.containsMatchIn(stem) -> RecordingKind.WECHAT
        qqName.containsMatchIn(stem) -> RecordingKind.QQ
        else -> RecordingKind.OTHER
    }
}
