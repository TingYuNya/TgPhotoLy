package com.local.tgphotosync

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/** Both the selected attachment and Android's location grant affect the bytes returned by MediaStore. */
internal data class GalleryAttachmentAccess(val original: Boolean, val locationGranted: Boolean) {
    fun source(uri: Uri): Uri {
        if (!original) return uri
        if (!locationGranted || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw MediaFailure("读取完整原件需要照片地点权限。请在设置中授权，或关闭「要求完整原件」。", code = "MEDIA-PERMISSION")
        }
        return MediaStore.setRequireOriginal(uri)
    }

    companion object {
        private const val ORIGINAL = "gallery_require_original_attachment"
        fun current(context: Context) = GalleryAttachmentAccess(
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                context.getSharedPreferences(SyncConfig.PREFS_NAME, Context.MODE_PRIVATE).getBoolean(ORIGINAL, false),
            MainActivity.hasPhotoLocationAccess(context)
        )
        fun select(context: Context, original: Boolean) =
            context.getSharedPreferences(SyncConfig.PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(ORIGINAL, original).apply()
    }
}

internal class StableMediaReader(private val context: Context) {
    private data class Revision(val name: String, val modified: Long, val indexedSize: Long, val generation: Long?)

    fun read(item: MediaItem, access: GalleryAttachmentAccess, consume: (InputStream) -> Unit) {
        if (!item.matchesMediaIndex(context)) throw changed()
        val before = revision(item)
        if (before.name != item.name || before.modified != item.modified || before.indexedSize != item.size ||
            (before.generation != null && item.generationModified != null && before.generation != item.generationModified)) {
            throw changed()
        }
        val fullAccess = { MainActivity.hasFullMediaAccess(context) }
        val opened = readFromGalleryProvider(fullAccess) {
            context.contentResolver.openInputStream(access.source(item.uri)) ?: throw MediaFailure("无法打开媒体。")
        }
        val input = object : FilterInputStream(opened) {
            override fun read(): Int = readFromGalleryProvider(fullAccess) { opened.read() }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                readFromGalleryProvider(fullAccess) { opened.read(buffer, offset, length) }
        }
        try {
            consume(input)
        } finally {
            try { input.close() } catch (_: IOException) { } catch (_: IllegalStateException) { }
        }
        // 索引大小可能与应用可读取的字节数不同。只比较同一个索引行的读取前后状态。
        if (access != GalleryAttachmentAccess.current(context) || revision(item) != before || !item.matchesMediaIndex(context)) {
            throw changed()
        }
    }

    private fun changed() = MediaFailure("相册中的文件仍在更新，请等手机保存完成后重试。", code = "MEDIA-CHANGED")

    private fun revision(item: MediaItem): Revision {
        val uri = item.uri
        val basic = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.SIZE)
        val cursor = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    query(uri, basic + MediaStore.MediaColumns.GENERATION_MODIFIED)
                } catch (_: IllegalArgumentException) {
                    query(uri, basic)
                } catch (_: SQLiteException) {
                    query(uri, basic)
                }
            } else query(uri, basic)
        } catch (error: SecurityException) {
            if (!MainActivity.hasFullMediaAccess(context)) throw error
            throw MediaFailure("系统禁止核对此媒体，请检查相册访问权限。", code = "MEDIA-PERMISSION")
        } catch (_: RuntimeException) {
            throw MediaFailure("暂时无法核对系统媒体索引，请刷新后重试。")
        } ?: throw MediaFailure("暂时无法读取系统媒体索引，请刷新后重试。")
        return cursor.use {
            if (!it.moveToFirst()) throw changed()
            val generation = it.getColumnIndex(MediaStore.MediaColumns.GENERATION_MODIFIED)
            // 按与扫描器相同的规则命名。部分媒体提供方不返回展示名称，但内容 URI 仍可正常读取。
            Revision(galleryDisplayName(it.getString(0), item.image, android.content.ContentUris.parseId(uri)), it.getLong(1), it.getLong(2),
                if (generation >= 0 && !it.isNull(generation)) it.getLong(generation) else null)
        }
    }

    private fun query(uri: Uri, columns: Array<String>): Cursor? {
        val resolver = context.contentResolver
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> resolver.query(uri, columns, Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_EXCLUDE)
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_EXCLUDE)
            }, null)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                resolver.query(uri, columns, "${MediaStore.MediaColumns.IS_PENDING} IS NOT 1", null, null)
            else -> resolver.query(uri, columns, null, null, null)
        }
    }
}

/** 仅包围本机媒体提供方的调用。单条 URI 不可读时继续其他文件，全局相册授权撤销时仍立即停发。 */
internal inline fun <T> readFromGalleryProvider(fullAccess: () -> Boolean, read: () -> T): T {
    try {
        return read()
    } catch (cancelled: java.util.concurrent.CancellationException) {
        throw cancelled
    } catch (_: UnsupportedOperationException) {
        throw MediaFailure("系统无法按所选方式提供此附件，请在设置中核对附件方式后重试。", code = "MEDIA-PERMISSION")
    } catch (error: SecurityException) {
        if (!fullAccess()) throw error
        throw MediaFailure("系统禁止读取此文件，请核对文件是否仍在共享相册。", code = "MEDIA-PERMISSION")
    } catch (_: IllegalArgumentException) {
        throw MediaFailure("系统相册暂时无法打开此文件，请等待相册索引更新。", code = "MEDIA-READ")
    } catch (_: IllegalStateException) {
        throw MediaFailure("系统相册暂时未能提供此文件，请等待保存完成。", code = "MEDIA-READ")
    } catch (_: IOException) {
        throw MediaFailure("无法读取此媒体，文件可能尚未保存完成或已移除。", code = "MEDIA-READ")
    }
}
