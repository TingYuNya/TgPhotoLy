package com.local.tgphotosync

import android.content.Context
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class MediaAnnotation(val time: LocalDateTime, val city: String? = null, val source: String? = null) {
    fun telegramCaption(resend: Boolean = false, compressed: Boolean = false): String =
        formatMediaCaption(time, city, source, resend, compressed)
}

internal class MediaAnnotations(private val context: Context) {
    private val cities by lazy { OfflineCityLookup(context) }

    fun describe(
        item: MediaItem,
        modified: LocalDateTime,
        rules: SyncRules,
        stagedFile: File? = null,
        stagedIsOriginal: Boolean = false
    ): MediaAnnotation {
        if (!item.image) return MediaAnnotation(modified)
        val source = item.source.takeIf { rules.includeSource }
        val ext = item.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext in noExifExtensions) {
            return MediaAnnotation(modified, null, source)
        }
        val withLocation = rules.includeLocation && MainActivity.hasPhotoLocationAccess(context)
        val exif = when {
            stagedFile != null && (!withLocation || stagedIsOriginal) -> readExifFile(stagedFile)
            withLocation && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                // 原图成功打开即只读这一次（无 GPS 也不重复打开脱敏流）；仅在原图打不开时回退。
                readExif(item.uri, requireOriginal = true)
                    ?: stagedFile?.let(::readExifFile)
                    ?: readExif(item.uri)
            }
            stagedFile != null -> readExifFile(stagedFile)
            else -> readExif(item.uri)
        }
        val time = optionalExifValue { captureTime(exif) } ?: modified
        val city = if (withLocation) optionalExifValue { city(exif) } else null
        return MediaAnnotation(time, city, source)
    }

    private fun captureTime(exif: ExifInterface?): LocalDateTime? {
        if (exif == null) return null
        for (tag in listOf(ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME)) {
            val value = exif.getAttribute(tag)?.trim() ?: continue
            try { return LocalDateTime.parse(value, exifDateFormat) } catch (_: DateTimeException) { }
        }
        return null
    }

    private fun city(exif: ExifInterface?): String? {
        val coordinates = FloatArray(2)
        if (exif?.getLatLong(coordinates) != true) return null
        return cities.cityFor(coordinates[0].toDouble(), coordinates[1].toDouble())
    }

    private fun readExifFile(file: File): ExifInterface? = optionalExifValue {
        ExifInterface(file.path)
    }

    private fun readExif(uri: Uri, requireOriginal: Boolean = false): ExifInterface? = optionalExifValue {
        val source = if (requireOriginal && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.setRequireOriginal(uri)
        else uri
        context.contentResolver.openInputStream(source)?.use(::ExifInterface)
    }

    private companion object {
        val noExifExtensions = setOf("gif", "bmp")
        val exifDateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT)
    }
}

/** 可选的说明文字无法读取时，仍走原有的附件权限和完整性检查。 */
internal inline fun <T> optionalExifValue(read: () -> T?): T? = try {
    read()
} catch (cancelled: java.util.concurrent.CancellationException) {
    throw cancelled
} catch (_: IOException) { null } catch (_: SecurityException) { null }
    catch (_: UnsupportedOperationException) { null } catch (_: IllegalArgumentException) { null }
    catch (_: IllegalStateException) { null }
