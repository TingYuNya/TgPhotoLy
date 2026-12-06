package com.local.tgphotosync

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.provider.BaseColumns
import android.provider.MediaStore
import android.util.Size
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

internal class RecordMediaInspector(private val context: Context) {
    internal data class Inspection(
        val media: Media? = null,
        val thumbnail: Bitmap? = null,
        val unavailable: Int? = null
    )

    internal data class Media(
        val uri: Uri,
        val isImage: Boolean,
        val displayName: String?,
        val mimeType: String?,
        val bytes: Long,
        val added: Long,
        val modified: Long,
        val taken: Long,
        val width: Int,
        val height: Int,
        val duration: Long,
        val orientation: Int
    )

    private data class Reference(val id: Long, val isImage: Boolean, val volume: String?, val epoch: String?)

    fun inspect(mediaId: String, name: String?, recordTime: Long, signal: CancellationSignal,
        selected: MediaItem? = null): Inspection {
        if (!MainActivity.hasFullMediaAccess(context)) return Inspection(unavailable = R.string.record_media_permission)
        val reference = parseReference(mediaId) ?: return Inspection(unavailable = R.string.record_media_unverified)
        val resolver = context.contentResolver
        try {
            val media = findMedia(resolver, reference, signal)
                ?: return Inspection(unavailable = R.string.record_media_unavailable)
            val recordedSeconds = recordTime / 1_000
            val matches = if (selected == null) media.added in 1..recordedSeconds && media.modified <= recordedSeconds
                else selected.id == mediaId && selected.uri == media.uri && selected.modified == media.modified &&
                    selected.size == media.bytes && selected.matchesMediaIndex(context)
            if ((name != null && name != media.displayName) || !matches) {
                return Inspection(unavailable = R.string.record_media_unverified)
            }
            val thumbnail = try {
                if (media.isImage) {
                    readImage(resolver, media, signal)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    resolver.loadThumbnail(media.uri, Size(PREVIEW_EDGE, PREVIEW_EDGE), signal)
                } else {
                    @Suppress("DEPRECATION")
                    MediaStore.Video.Thumbnails.getThumbnail(resolver, ContentUris.parseId(media.uri),
                        MediaStore.Video.Thumbnails.MINI_KIND, null)
                }
            } catch (_: IOException) {
                null
            }
            // 查询与解码之间文件可能变化，重新核对当前索引后再显示。
            if (findMedia(resolver, reference, signal) != media) {
                return Inspection(unavailable = R.string.record_media_unverified)
            }
            return Inspection(media, thumbnail)
        } catch (_: SecurityException) {
            return Inspection(unavailable = R.string.record_media_permission)
        } catch (cancelled: OperationCanceledException) {
            throw cancelled
        } catch (_: RuntimeException) {
            return Inspection(unavailable = R.string.record_media_unavailable)
        }
    }

    private fun findMedia(resolver: ContentResolver, reference: Reference, signal: CancellationSignal): Media? {
        val volumes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.getExternalVolumeNames(context)
        } else {
            setOf("external")
        }
        var match: Media? = null
        for (volume in volumes) {
            signal.throwIfCanceled()
            if (reference.volume != null && volume != reference.volume) continue
            if (reference.epoch != null && mediaIndexVersion(context, volume)?.let(::mediaIndexEpoch) != reference.epoch) continue
            val collection = if (reference.isImage) MediaStore.Images.Media.getContentUri(volume)
                else MediaStore.Video.Media.getContentUri(volume)
            val uri = ContentUris.withAppendedId(collection, reference.id)
            val extra = if (reference.isImage) MediaStore.Images.ImageColumns.ORIENTATION
                else MediaStore.Video.VideoColumns.DURATION
            val candidate = try {
                query(resolver, uri, mediaColumns + arrayOf(MediaStore.Images.ImageColumns.DATE_TAKEN, extra), signal)
            } catch (_: IllegalArgumentException) {
                query(resolver, uri, mediaColumns, signal)
            } ?: throw IllegalStateException("媒体索引不可用")
            candidate.use { cursor ->
                if (cursor.moveToFirst()) {
                    require(match == null && cursor.number(BaseColumns._ID) == reference.id)
                    match = Media(
                        uri, reference.isImage, cursor.text(MediaStore.MediaColumns.DISPLAY_NAME),
                        cursor.text(MediaStore.MediaColumns.MIME_TYPE)?.takeIf(mimeType::matches),
                        cursor.number(MediaStore.MediaColumns.SIZE), cursor.number(MediaStore.MediaColumns.DATE_ADDED),
                        cursor.number(MediaStore.MediaColumns.DATE_MODIFIED),
                        cursor.number(MediaStore.Images.ImageColumns.DATE_TAKEN),
                        cursor.number(MediaStore.MediaColumns.WIDTH).toInt(),
                        cursor.number(MediaStore.MediaColumns.HEIGHT).toInt(),
                        cursor.number(MediaStore.Video.VideoColumns.DURATION),
                        cursor.number(MediaStore.Images.ImageColumns.ORIENTATION).toInt()
                    )
                    require(!cursor.moveToNext())
                }
            }
        }
        return match
    }

    private fun query(resolver: ContentResolver, uri: Uri, projection: Array<String>, signal: CancellationSignal): Cursor? =
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> resolver.query(uri, projection, Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_EXCLUDE)
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_EXCLUDE)
            }, signal)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> resolver.query(
                uri, projection, "${MediaStore.MediaColumns.IS_PENDING} IS NOT 1", null, null, signal
            )
            else -> resolver.query(uri, projection, null, null, null, signal)
        }

    private fun readImage(resolver: ContentResolver, media: Media, signal: CancellationSignal): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(media.uri)?.use { BitmapFactory.decodeStream(PreviewInput(it, signal), null, options) }
        val size = maxOf(options.outWidth, options.outHeight)
        if (options.outWidth <= 0 || options.outHeight <= 0 || size > 32_768 ||
            options.outWidth.toLong() * options.outHeight > 200_000_000) return null
        var sample = 1
        while ((size + sample - 1) / sample > PREVIEW_EDGE) sample *= 2
        signal.throwIfCanceled()
        val bitmap = resolver.openInputStream(media.uri)?.use {
            BitmapFactory.decodeStream(PreviewInput(it, signal), null,
                BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        if (media.orientation !in listOf(90, 180, 270)) return bitmap
        val rotation = Matrix().apply { postRotate(media.orientation.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, rotation, true)
    }

    private class PreviewInput(input: InputStream, private val signal: CancellationSignal) : FilterInputStream(input) {
        private var remaining = 64 * 1024 * 1024

        override fun read(): Int {
            signal.throwIfCanceled()
            if (remaining == 0) return -1
            return super.read().also { if (it >= 0) remaining-- }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            signal.throwIfCanceled()
            if (length == 0) return 0
            if (remaining == 0) return -1
            return super.read(buffer, offset, minOf(remaining, length)).also { if (it > 0) remaining -= it }
        }

        override fun skip(count: Long): Long {
            signal.throwIfCanceled()
            return super.skip(count.coerceIn(0, remaining.toLong())).also { remaining -= it.toInt() }
        }
    }

    private fun Cursor.number(column: String): Long = getColumnIndex(column).let { if (it < 0) 0 else getLong(it) }
    private fun Cursor.text(column: String): String? = getColumnIndex(column).let { if (it < 0) null else getString(it) }

    private fun parseReference(mediaId: String): Reference? {
        val match = mediaKey.matchEntire(mediaId) ?: return null
        val id = match.groupValues[2].toLongOrNull() ?: return null
        return Reference(id, match.groupValues[1] == "img", match.groups[3]?.value, match.groups[4]?.value)
    }

    private companion object {
        const val PREVIEW_EDGE = 560
        val mediaKey = Regex("(img|vid)_([1-9][0-9]{0,18})(?:@([a-zA-Z0-9_-]{1,64})(?:!([0-9a-f]{64}))?)?")
        val mimeType = Regex("[a-zA-Z0-9!#$&^_.+-]{1,64}/[a-zA-Z0-9!#$&^_.+-]{1,64}")
        val mediaColumns = arrayOf(
            BaseColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT
        )
    }
}
