package com.local.tgphotosync

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Build
import android.provider.BaseColumns
import android.provider.MediaStore
import java.io.IOException
import java.util.Locale

/**
 * 从系统媒体库读取手机里所有公共目录的录音，并按来源筛选。
 * 媒体库默认不返回尚未写完（IS_PENDING）和已进回收站的文件。
 */
internal object RecordingLibrary {
    val collection: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL) else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI

    val permission: String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE

    fun granted(context: Context): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private val baseColumns = arrayOf(BaseColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED,
        MediaStore.MediaColumns.DATE_ADDED,
        MediaStore.Audio.AudioColumns.IS_RINGTONE, MediaStore.Audio.AudioColumns.IS_ALARM,
        MediaStore.Audio.AudioColumns.IS_NOTIFICATION)

    @Suppress("DEPRECATION")
    private val requiredColumns: Array<String> = buildList {
        addAll(baseColumns)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            add(MediaStore.MediaColumns.RELATIVE_PATH)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) add(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
            add(MediaStore.MediaColumns.VOLUME_NAME)
        } else {
            add(MediaStore.MediaColumns.DATA)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) addAll(listOf(MediaStore.MediaColumns.GENERATION_ADDED, MediaStore.MediaColumns.GENERATION_MODIFIED))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(MediaStore.Audio.AudioColumns.IS_RECORDING)
    }.toTypedArray()
    @Volatile private var columns = requiredColumns + MediaStore.Audio.AudioColumns.DURATION +
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) arrayOf(MediaStore.MediaColumns.DATE_TAKEN) else emptyArray()

    internal data class Entry(val file: RecordingFile, val origin: RecordingOrigin, val homeOrigin: HomeRecordingOrigin?,
                              val added: Long, val generationAdded: Long, val volume: String, val generationModified: Long = 0)

    /** 所有可识别来源的录音，按保存时间从旧到新排列。 */
    fun entries(context: Context): List<Entry> {
        if (!granted(context)) throw SecurityException()
        return try {
            query(context, collection, null, null)
        } catch (revoked: SecurityException) {
            throw revoked
        } catch (_: RuntimeException) {
            throw IOException("系统媒体库暂时无法读取录音")
        }.plus(folderEntries(context)).sortedWith(compareBy({ it.file.modified }, { it.file.id }))
    }

    fun scan(context: Context, sources: Set<RecordingOrigin>): List<RecordingFile> =
        entries(context).filter { it.origin in sources }.map { it.file }

    fun counts(context: Context, sources: Set<RecordingOrigin>): Map<RecordingOrigin, Int> =
        entries(context).filter { it.origin in sources }.groupingBy { it.origin }.eachCount()

    fun historicalInventory(context: Context, sources: Set<RecordingOrigin>, previewOnly: Boolean = false): HistoricalRecordingInventory {
        val versions = availableVolumes(context).associateWith { mediaIndexVersion(context, it) }
        val rows = entries(context).filter { it.origin in sources }
        return HistoricalRecordingInventory.capture(context, rows, versions, sources, previewOnly)
    }

    fun availableVolumes(context: Context): Set<String> = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.getExternalVolumeNames(context)
        else setOf(MediaStore.VOLUME_EXTERNAL)
    } catch (_: RuntimeException) {
        throw IOException("系统媒体库暂时无法确定录音的存储位置。")
    }.let { if (RecordingFolders.version(context) != null) it + RecordingFolders.VOLUME else it }

    /** 重新读取单个录音的当前状态；文件已删除或不再算录音时返回 null。 */
    fun metadata(context: Context, file: RecordingFile): RecordingFile? = if (inFolder(file)) liveMetadata(context, file)?.file
    else try {
        query(context, file.uri, null, null).singleOrNull()?.file
    } catch (revoked: SecurityException) {
        throw revoked
    } catch (_: RuntimeException) {
        throw IOException("无法确认录音状态")
    }

    fun liveEntries(context: Context, volume: String, selection: MediaSelection): List<Entry> {
        // 文件夹没有媒体库的新增编号，返回全部文件，由调用方按保存时间判断新增。
        if (volume == RecordingFolders.VOLUME) return folderEntries(context)
        val audio = volumeCollection(volume)
        return readLive(context, audio, audio, selection)
    }

    fun entriesForIds(context: Context, volume: String, ids: Collection<String>): List<Entry> =
        if (volume == RecordingFolders.VOLUME) {
            val wanted = ids.toHashSet()
            folderEntries(context).filter { rowNumber(it.file).toString() in wanted }
        } else ids.chunked(400).flatMap { chunk ->
            val selection = MediaSelection("_id IN (" + chunk.joinToString(",") { "?" } + ")", chunk.toTypedArray())
            liveEntries(context, volume, selection)
        }

    fun liveMetadata(context: Context, file: RecordingFile): Entry? {
        if (inFolder(file)) {
            val version = RecordingFolders.version(context) ?: return null
            return RecordingFolders.find(context, file.uri)?.let { folderEntry(it, mediaIndexEpoch(version)) }
        }
        val volume = file.uri.pathSegments.firstOrNull() ?: return null
        return readLive(context, file.uri, volumeCollection(volume), null).singleOrNull()
    }

    @Suppress("DEPRECATION")
    fun existingInSecond(context: Context, volume: String, second: Long): Set<Long> {
        if (volume == RecordingFolders.VOLUME)
            return folderEntries(context).filter { it.added == second }.mapTo(HashSet()) { rowNumber(it.file) }
        val audio = volumeCollection(volume)
        val queryUri = if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) MediaStore.setIncludePending(audio) else audio
        return try {
            context.contentResolver.query(queryUri, arrayOf(BaseColumns._ID),
                "${MediaStore.MediaColumns.DATE_ADDED} = ?", arrayOf(second.toString()), null)?.use { cursor ->
                buildSet { while (cursor.moveToNext()) add(cursor.getLong(0)) }
            } ?: throw IOException("系统媒体库暂时无法读取录音")
        } catch (revoked: SecurityException) {
            throw revoked
        } catch (_: RuntimeException) {
            throw IOException("系统媒体库暂时无法读取录音")
        }
    }

    private fun volumeCollection(volume: String): Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        MediaStore.Audio.Media.getContentUri(volume) else collection

    private fun readLive(context: Context, uri: Uri, parent: Uri, selection: MediaSelection?): List<Entry> = try {
        query(context, uri, selection?.sql, selection?.args, parent = parent)
    } catch (revoked: SecurityException) {
        throw revoked
    } catch (_: RuntimeException) {
        throw IOException("系统媒体库暂时无法读取录音")
    }

    private fun query(context: Context, uri: Uri, selection: String?, args: Array<String>?,
                      parent: Uri = collection): List<Entry> {
        val committedRows = buildList {
            selection?.let { add("($it)") }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) add("is_pending=0")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) add("is_trashed=0")
        }.joinToString(" AND ").ifEmpty { null }
        val projection = columns
        val cursor = try {
            context.contentResolver.query(uri, projection, committedRows, args, null)
        } catch (error: RuntimeException) {
            if (projection === requiredColumns || (error !is IllegalArgumentException && error !is SQLiteException)) throw error
            // 某些系统媒体库不公开录音的时长或拍摄时间；只在缺少可选列时简化查询。
            context.contentResolver.query(uri, requiredColumns, committedRows, args, null)?.also { columns = requiredColumns }
        }
            ?: throw IOException("系统媒体库暂时无法读取录音")
        return cursor.use { read(context, it, parent) }
    }

    @Suppress("DEPRECATION")
    private fun read(context: Context, cursor: Cursor, parent: Uri): List<Entry> {
        fun index(name: String) = cursor.getColumnIndex(name)
        fun Cursor.text(column: Int) = if (column >= 0 && !isNull(column)) getString(column) else null
        fun Cursor.flag(column: Int) = column >= 0 && !isNull(column) && getInt(column) != 0
        fun Cursor.number(column: Int, fallback: Long) = if (column >= 0 && !isNull(column)) getLong(column) else fallback
        val id = index(BaseColumns._ID)
        val name = index(MediaStore.MediaColumns.DISPLAY_NAME)
        val mime = index(MediaStore.MediaColumns.MIME_TYPE)
        val size = index(MediaStore.MediaColumns.SIZE)
        val modified = index(MediaStore.MediaColumns.DATE_MODIFIED)
        val added = index(MediaStore.MediaColumns.DATE_ADDED)
        val captured = index(MediaStore.MediaColumns.DATE_TAKEN)
        val duration = index(MediaStore.Audio.AudioColumns.DURATION)
        val volume = index(MediaStore.MediaColumns.VOLUME_NAME)
        val generationAdded = index(MediaStore.MediaColumns.GENERATION_ADDED)
        val path = index(MediaStore.MediaColumns.RELATIVE_PATH)
        val data = index(MediaStore.MediaColumns.DATA)
        val owner = index(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
        val ringtone = index(MediaStore.Audio.AudioColumns.IS_RINGTONE)
        val alarm = index(MediaStore.Audio.AudioColumns.IS_ALARM)
        val notification = index(MediaStore.Audio.AudioColumns.IS_NOTIFICATION)
        val recording = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) index(MediaStore.Audio.AudioColumns.IS_RECORDING) else -1
        val result = ArrayList<Entry>()
        val epochs = mutableMapOf<String, String>()
        val changedGeneration = index(MediaStore.MediaColumns.GENERATION_MODIFIED)
        val folders = RecordingFolders.folders(context)
        while (cursor.moveToNext()) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val displayName = cursor.text(name) ?: continue
            if (!RecordingFiles.accepts(displayName, cursor.text(mime).orEmpty())) continue
            val relative = cursor.text(path) ?: legacyRelativePath(cursor.text(data))
            val shared = relative.orEmpty().trimStart('/').lowercase(Locale.ROOT)
            if (shared.startsWith("android/data/") || shared.startsWith("android/obb/")) continue
            val storage = cursor.text(volume) ?: parent.pathSegments.first()
            if (folders.isNotEmpty() && RecordingFolders.covers(folders, storage, relative)) continue
            val ownerPackage = cursor.text(owner)
            val origin = classifyRecordingOrigin(displayName, relative, ownerPackage, AudioFlags(
                recording = cursor.flag(recording), ringtone = cursor.flag(ringtone), alarm = cursor.flag(alarm),
                notification = cursor.flag(notification))) ?: continue
            val rowId = cursor.getLong(id)
            val homeOrigin = homeOrigin(origin, displayName, relative, ownerPackage)
            val addedSeconds = cursor.number(added, 0L)
            val capturedAt = cursor.number(captured, 0L).takeIf { it > 0 }
            val sourceLabel = sourceLabel(origin, homeOrigin)
            val epoch = epochs.getOrPut(storage) { mediaIndexVersion(context, storage)?.let(::mediaIndexEpoch)
                ?: throw IOException("无法核对录音媒体库版本") }
            val file = RecordingFile("aud_${rowId}@$storage!$epoch", ContentUris.withAppendedId(volumeCollection(storage), rowId), displayName,
                cursor.number(size, -1L), cursor.number(modified, 0L) * 1_000L,
                durationMs = cursor.number(duration, 0L).takeIf { it > 0 }, capturedAtMs = capturedAt,
                sourceLabel = sourceLabel, addedAtMs = addedSeconds.takeIf { it > 0 }?.times(1_000L),
                generationModified = cursor.number(changedGeneration, 0L))
            result.add(Entry(file, origin, homeOrigin, addedSeconds, cursor.number(generationAdded, 0L),
                storage, cursor.number(changedGeneration, 0L)))
        }
        return result
    }

    private fun sourceLabel(origin: RecordingOrigin, homeOrigin: HomeRecordingOrigin?): String? = when (homeOrigin) {
        HomeRecordingOrigin.CALL -> "电话"
        HomeRecordingOrigin.QQ -> "QQ"
        HomeRecordingOrigin.WECHAT -> "微信"
        HomeRecordingOrigin.RECORDER -> "录音机"
        HomeRecordingOrigin.OTHER, null -> if (origin == RecordingOrigin.DOWNLOAD) "下载" else null
    }

    /** 录音在本应用内的数字编号：媒体库行号，或授权文件夹里文件的稳定编号。 */
    fun rowNumber(file: RecordingFile): Long = file.id.substringBefore('@').removePrefix("aud_").toLong()

    fun inFolder(file: RecordingFile): Boolean = "@${RecordingFolders.VOLUME}!" in file.id

    private fun folderEntries(context: Context): List<Entry> {
        val version = RecordingFolders.version(context) ?: return emptyList()
        val epoch = mediaIndexEpoch(version)
        val rows = RecordingFolders.files(context).mapNotNull { folderEntry(it, epoch) }
        // 读取期间增减了文件夹时，这次结果作废，避免把两套文件夹混成一份清单。
        if (RecordingFolders.version(context) != version) throw IOException("录音文件夹已变化，请重新统计。")
        return rows
    }

    private fun folderEntry(file: RecordingFolders.FolderFile, epoch: String): Entry? {
        if (!RecordingFiles.accepts(file.name, file.mime)) return null
        val relative = file.relativePath
        // 用户亲自授权的录音文件夹里，认不出具体来源的音频按录音机录音处理；音乐、铃声目录仍排除。
        val origin = when (val found = classifyRecordingOrigin(file.name, relative, null) ?: return null) {
            RecordingOrigin.OTHER, RecordingOrigin.DOWNLOAD -> RecordingOrigin.RECORDER
            else -> found
        }
        val homeOrigin = homeOrigin(origin, file.name, relative, null)
        val modified = file.modified.coerceAtLeast(0L)
        val number = RecordingFolders.number(file.documentId)
        val recording = RecordingFile("aud_${number}@${RecordingFolders.VOLUME}!$epoch", file.uri, file.name, file.size,
            modified, sourceLabel = sourceLabel(origin, homeOrigin), addedAtMs = modified.takeIf { it > 0 })
        // 文件夹没有“加入时间”，用最后修改时间代替：录音写完的时刻。
        return Entry(recording, origin, homeOrigin, modified / 1_000L, 0L, RecordingFolders.VOLUME)
    }

    private val qqPaths = setOf("qq", "mobileqq", "tim", "qqfile_recv", "qq_collection", "qq_images",
        "com.tencent.mobileqq", "com.tencent.tim")
    private val wechatPaths = setOf("micromsg", "weixin", "wechat", "微信", "com.tencent.mm")
    private val qqName = Regex("""(?:^|[^a-z])qq(?:[^a-z]|$)""")
    private val wechatName = Regex("""微信|wechat|weixin""")
    private val speechExtensions = setOf("amr", "awb", "3ga", "silk")
    private val recordingName = Regex(
        """(?:^|[\s_.-])(?:voice(?:[ _-]?notes?)?|memo|record(?:ing)?|lecture|interview|audio[ _-]?message)(?:[\s_.\d-]|$)|录音|语音|口述|讲座|采访"""
    )

    private fun homeOrigin(origin: RecordingOrigin, name: String, path: String?,
                           ownerPackage: String?): HomeRecordingOrigin? {
        val directories = path.orEmpty().lowercase(Locale.ROOT).split('/')
        val owner = ownerPackage?.lowercase(Locale.ROOT)
        val lowerName = name.lowercase(Locale.ROOT)
        // 小米等录音机把微信、QQ 通话录音和普通录音放在同一目录，只能从文件名区分。
        val qq = owner == "com.tencent.mobileqq" || owner == "com.tencent.tim" || directories.any { it in qqPaths } ||
            qqName.containsMatchIn(lowerName)
        val wechat = owner == "com.tencent.mm" || directories.any { it in wechatPaths } || wechatName.containsMatchIn(lowerName)
        // 「微信通话录音」这类文件名同时像电话录音，按发起的应用归类。
        return when {
            qq && wechat -> if (origin == RecordingOrigin.CALL) HomeRecordingOrigin.CALL else HomeRecordingOrigin.OTHER
            qq -> HomeRecordingOrigin.QQ
            wechat -> HomeRecordingOrigin.WECHAT
            origin == RecordingOrigin.CALL -> HomeRecordingOrigin.CALL
            origin == RecordingOrigin.RECORDER -> HomeRecordingOrigin.RECORDER
            // 下载目录和未识别的公共目录也可能存有音乐，只在有可识别的录音线索时纳入实时同步。
            name.substringAfterLast('.', "").lowercase(Locale.ROOT) in speechExtensions ||
                recordingName.containsMatchIn(name.lowercase(Locale.ROOT)) ||
                directories.any { it == "recordings" || recordingName.containsMatchIn(it) } -> HomeRecordingOrigin.OTHER
            else -> null
        }
    }
}
