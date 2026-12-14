package com.local.tgphotosync

import android.content.ContentUris
import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.BaseColumns
import android.provider.MediaStore

internal data class MediaItem(
    val id: String,
    val uri: Uri,
    val name: String,
    val size: Long,
    val modified: Long,
    val image: Boolean,
    val source: String? = null,
    val screenshot: Boolean = false,
    val added: Long? = null,
    val generationAdded: Long? = null,
    val generationModified: Long? = null,
    val origin: PhotoOrigin = PhotoOrigin.OTHER,
    val trustedFreshSource: Boolean = false
)

internal data class GalleryVolume(val name: String, val images: Int, val videos: Int)

internal val galleryOrder = compareBy<MediaItem> { it.modified }.thenBy { ContentUris.parseId(it.uri) }.thenBy { it.id }

// Some providers publish a new row with DATE_MODIFIED=0 before finishing its metadata.
internal fun MediaItem.savedSecondOr(fallbackSeconds: Long): Long =
    modified.takeIf { it > 0 } ?: added?.takeIf { it > 0 } ?: fallbackSeconds

internal data class GalleryScan(val items: List<MediaItem>, val volumes: List<GalleryVolume>,
    val complete: Boolean = true, val unavailable: List<String> = emptyList())

internal data class MediaSelection(val sql: String, val args: Array<String>)

internal fun galleryDisplayName(name: String?, image: Boolean, rowId: Long): String =
    name?.takeIf { it.isNotBlank() } ?: (if (image) "img_" else "vid_") + rowId

/** MediaStore 的行号只在一个卷的同一版索引内有效。 */
internal fun mediaIndexVersion(context: Context, volume: String): String? = try {
    val version: String? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.getVersion(context, volume)
    else MediaStore.getVersion(context)
    version?.takeIf(String::isNotBlank)
} catch (_: RuntimeException) {
    null
}

internal fun mediaIndexEpoch(version: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(version.toByteArray(Charsets.UTF_8))
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

internal fun MediaItem.matchesMediaIndex(context: Context): Boolean {
    if ('!' !in id) return true
    val volume = uri.pathSegments.firstOrNull() ?: return false
    val version = mediaIndexVersion(context, volume) ?: return false
    return id.substringAfter('!') == mediaIndexEpoch(version)
}

internal class GalleryScanner(private val context: Context) {
    private val projection = arrayOf(
        BaseColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.DATE_MODIFIED
    )

    private val pathProjection = projection + MediaStore.MediaColumns.RELATIVE_PATH
    private val sourceProjection = pathProjection + MediaStore.MediaColumns.OWNER_PACKAGE_NAME
    private val usesGenerations = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    private val addedColumn = MediaStore.MediaColumns.DATE_ADDED
    private val generationColumn = MediaStore.MediaColumns.GENERATION_ADDED
    private val modifiedGenerationColumn = MediaStore.MediaColumns.GENERATION_MODIFIED
    private val boundaryProjections = if (usesGenerations) {
        listOf(arrayOf(generationColumn, addedColumn, modifiedGenerationColumn),
            arrayOf(generationColumn, addedColumn), arrayOf(generationColumn), arrayOf(addedColumn))
    } else {
        listOf(arrayOf(addedColumn))
    }

    fun scan(cancellation: CancellationSignal, checkActive: () -> Unit): GalleryScan =
        read(cancellation, checkActive, partialAllowed = false, window = null)

    fun findExact(id: String, signal: CancellationSignal): MediaItem? {
        val match = Regex("(img|vid)_([1-9][0-9]*)@([a-zA-Z0-9_-]+)!([0-9a-f]{64})").matchEntire(id) ?: return null
        val volume = match.groupValues[3]
        val row = match.groupValues[2].toLongOrNull() ?: return null
        val version = mediaIndexVersion(context, volume) ?: return null
        if (mediaIndexEpoch(version) != match.groupValues[4]) return null
        val image = match.groupValues[1] == "img"
        val collection = if (image) MediaStore.Images.Media.getContentUri(volume) else MediaStore.Video.Media.getContentUri(volume)
        val result = scanCollection(collection, image, id.substring(id.indexOf('@')), signal, signal::throwIfCanceled, null, row)
        return result.singleOrNull()?.takeIf { it.id == id && mediaIndexVersion(context, volume) == version }
    }

    fun scanRealtime(cancellation: CancellationSignal, checkActive: () -> Unit,
        window: RealtimeMediaBoundary.Snapshot?): GalleryScan =
        read(cancellation, checkActive, partialAllowed = true, window = window)

    // 统计页只需要行数。不要为了计数打开三万条路径、推断来源并排序。
    fun countVolumes(cancellation: CancellationSignal): List<GalleryVolume> {
        fun count(uri: Uri) = query(uri, arrayOf(BaseColumns._ID), cancellation, null)?.use { it.count }
        return mountedVolumes().mapNotNull { volume ->
            cancellation.throwIfCanceled()
            try {
                val images = count(MediaStore.Images.Media.getContentUri(volume)) ?: return@mapNotNull null
                val videos = count(MediaStore.Video.Media.getContentUri(volume)) ?: return@mapNotNull null
                GalleryVolume(volume, images, videos)
            } catch (_: SQLiteException) { null } catch (_: IllegalArgumentException) { null }
        }
    }

    private fun mountedVolumes() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        MediaStore.getExternalVolumeNames(context).sorted() else listOf(MediaStore.VOLUME_EXTERNAL)

    private fun read(cancellation: CancellationSignal, checkActive: () -> Unit,
        partialAllowed: Boolean, window: RealtimeMediaBoundary.Snapshot?): GalleryScan {
        val volumes = mountedVolumes()
        val items = ArrayList<MediaItem>()
        val stats = ArrayList<GalleryVolume>(volumes.size)
        val unavailable = mutableListOf<String>()
        for (volume in volumes) {
            checkActive()
            try {
                val version = mediaIndexVersion(context, volume) ?: throw SQLiteException("暂时无法读取媒体索引版本")
                val suffix = "@$volume!" + mediaIndexEpoch(version)
                val selection = window?.selection(volume, version)
                if (window != null && selection == null) throw SQLiteException("尚未取得该卷的实时基准")
                val images = scanCollection(MediaStore.Images.Media.getContentUri(volume), true, suffix,
                    cancellation, checkActive, selection)
                val videos = scanCollection(MediaStore.Video.Media.getContentUri(volume), false, suffix,
                    cancellation, checkActive, selection)
                if (mediaIndexVersion(context, volume) != version) throw SQLiteException("扫描期间媒体索引已重建")
                items.addAll(images)
                items.addAll(videos)
                stats.add(GalleryVolume(volume, images.size, videos.size))
            } catch (error: RuntimeException) {
                if (!partialAllowed || (error !is SQLiteException && error !is IllegalArgumentException &&
                    error !is IllegalStateException)) throw error
                unavailable.add(volume)
            }
        }
        items.sortWith(galleryOrder)
        return GalleryScan(items, stats, window == null && unavailable.isEmpty(), unavailable)
    }

    private fun scanCollection(
        collection: Uri,
        image: Boolean,
        keySuffix: String,
        cancellation: CancellationSignal,
        checkActive: () -> Unit,
        selection: MediaSelection?,
        row: Long? = null
    ): List<MediaItem> {
        val queryUri = row?.let { ContentUris.withAppendedId(collection, it) } ?: collection
        val cursor = queryCollection(queryUri, image, cancellation, selection)
            ?: throw SQLiteException("系统未返回媒体索引")
        return cursor.use {
            val idColumn = it.getColumnIndexOrThrow(BaseColumns._ID)
            val nameColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val dateColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val relativePathColumn = it.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            val ownerColumn = it.getColumnIndex(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
            val downloadColumn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                it.getColumnIndex(MediaStore.MediaColumns.IS_DOWNLOAD) else -1
            @Suppress("DEPRECATION")
            val legacyPathColumn = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) it.getColumnIndex(MediaStore.MediaColumns.DATA) else -1
            val addedIndex = it.getColumnIndex(addedColumn)
            val generationIndex = if (usesGenerations) it.getColumnIndex(generationColumn) else -1
            val modifiedGenerationIndex = if (usesGenerations) it.getColumnIndex(modifiedGenerationColumn) else -1
            val items = ArrayList<MediaItem>()
            while (it.moveToNext()) {
                checkActive()
                val rawId = it.getLong(idColumn)
                val key = if (image) "img_$rawId" else "vid_$rawId"
                val name = galleryDisplayName(it.getString(nameColumn), image, rawId)
                val relativePath = it.stringOrNull(relativePathColumn) ?: legacyRelativePath(it.stringOrNull(legacyPathColumn))
                val owner = it.stringOrNull(ownerColumn)
                val origin = classifyPhotoOrigin(name, relativePath, owner, it.longOrNull(downloadColumn) == 1L)
                val source = if (image) inferPhotoSource(name, relativePath, owner) else null
                val screenshot = image && isPhotoScreenshot(name, relativePath)
                items.add(MediaItem(key + keySuffix, ContentUris.withAppendedId(collection, rawId),
                    name, it.getLong(sizeColumn), it.getLong(dateColumn), image, source, screenshot,
                    added = it.longOrNull(addedIndex),
                    generationAdded = it.longOrNull(generationIndex),
                    generationModified = it.longOrNull(modifiedGenerationIndex)?.takeIf { value -> value > 0 },
                    origin = origin, trustedFreshSource = hasTrustedPhotoOwner(origin, owner)))
            }
            items
        }
    }

    private fun queryCollection(collection: Uri, image: Boolean, cancellation: CancellationSignal, selection: MediaSelection?): Cursor? {
        // 视频也需要目录和保存应用，供实时同步按来源筛选。
        val candidates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val flag = MediaStore.MediaColumns.IS_DOWNLOAD
            listOf(sourceProjection + flag, sourceProjection, pathProjection + flag, pathProjection, projection)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            listOf(sourceProjection, pathProjection, projection)
        } else {
            @Suppress("DEPRECATION")
            listOf(projection + MediaStore.MediaColumns.DATA, projection)
        }
        // 来源信息可省略。先穷尽来源列的组合，再考虑降级实时入库信息。
        for (boundary in boundaryProjections) {
            for (columns in candidates) {
                queryOptional(collection, columns + boundary, cancellation, selection)?.let { cursor ->
                    if (boundary.all { cursor.getColumnIndex(it) >= 0 }) return cursor
                    cursor.close()
                }
            }
        }
        for (columns in candidates.dropLast(1)) {
            queryOptional(collection, columns, cancellation, selection)?.let { return it }
        }
        // 某些厂商不接受代次列的筛选，退回完整查询并由本地基准判定。
        return if (selection == null) query(collection, projection, cancellation, null)
            else queryCollection(collection, image, cancellation, null)
    }

    private fun queryOptional(collection: Uri, columns: Array<String>, cancellation: CancellationSignal, selection: MediaSelection?): Cursor? =
        try {
            query(collection, columns, cancellation, selection)
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: SQLiteException) {
            null
        }

    private fun query(collection: Uri, columns: Array<String>, cancellation: CancellationSignal, selection: MediaSelection?): Cursor? {
        val resolver = context.contentResolver
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                val args = Bundle().apply {
                    selection?.let {
                        putString(ContentResolver.QUERY_ARG_SQL_SELECTION, it.sql)
                        putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, it.args)
                    }
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_EXCLUDE)
                    putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_EXCLUDE)
                }
                resolver.query(collection, columns, args, cancellation)
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                resolver.query(collection, columns, listOfNotNull("${MediaStore.MediaColumns.IS_PENDING} IS NOT 1",
                    selection?.sql).joinToString(" AND "), selection?.args, null, cancellation)
            else -> resolver.query(collection, columns, selection?.sql, selection?.args, null, cancellation)
        }
    }

    private fun Cursor.stringOrNull(index: Int) = if (index >= 0) getString(index) else null
    private fun Cursor.longOrNull(index: Int): Long? {
        if (index < 0) return null
        return when (getType(index)) {
            Cursor.FIELD_TYPE_INTEGER -> getLong(index)
            Cursor.FIELD_TYPE_STRING -> getString(index)?.toLongOrNull()
            else -> null
        }
    }
}

internal fun galleryVolumeLabel(name: String): String = when (name) {
    MediaStore.VOLUME_EXTERNAL_PRIMARY -> "手机共享存储"
    MediaStore.VOLUME_EXTERNAL -> "共享存储"
    else -> "其他共享存储卷（$name）"
}

private val storageRoot = Regex("""^/storage/(emulated/\d+|[^/]+)/|^/sdcard/""")

/** Android 9 及以下没有 RELATIVE_PATH，从完整路径推算与新系统相同格式的相对目录（以 / 结尾）。 */
internal fun legacyRelativePath(fullPath: String?): String? {
    val path = fullPath ?: return null
    val root = storageRoot.find(path) ?: return null
    val rest = path.substring(root.range.last + 1)
    return if ('/' in rest) rest.substringBeforeLast('/') + "/" else ""
}
