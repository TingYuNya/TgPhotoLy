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
    fun telegramCaption(): String = formatMediaCaption(time, city, source)
}

internal class MediaAnnotations(private val context: Context) {
    private val cities by lazy { OfflineCityLookup(context) }

    fun describe(
        item: MediaItem,
        modified: LocalDateTime,
        rules: SyncRules,
        staged: File? = null,
        accessOriginal: Boolean = false
    ): MediaAnnotation {
        if (!item.image) return MediaAnnotation(modified)
        val withLocation = rules.includeLocation && MainActivity.hasPhotoLocationAccess(context)
        if (staged != null && (!withLocation || accessOriginal)) {
            val stagedExif = readExif(staged)
            val time = captureTime(stagedExif) ?: modified
            val city = if (withLocation) city(stagedExif) else null
            return MediaAnnotation(time, city, item.source.takeIf { rules.includeSource })
        }
        val original = if (withLocation && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            readExif(item.uri, requireOriginal = true)
        } else null
        val regular by lazy {
            if (staged != null) readExif(staged) else readExif(item.uri)
        }
        val time = captureTime(original) ?: captureTime(regular) ?: modified
        val city = if (withLocation) city(original) ?: city(regular) else null
        return MediaAnnotation(time, city, item.source.takeIf { rules.includeSource })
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

    private fun readExif(file: File): ExifInterface? = try {
        ExifInterface(file.path)
    } catch (_: IOException) { null } catch (_: SecurityException) { null }
        catch (_: UnsupportedOperationException) { null }
        catch (_: IllegalArgumentException) { null }

    private fun readExif(uri: Uri, requireOriginal: Boolean = false): ExifInterface? = try {
        val source = if (requireOriginal && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.setRequireOriginal(uri)
        else uri
        context.contentResolver.openInputStream(source)?.use(::ExifInterface)
    } catch (_: IOException) { null } catch (_: SecurityException) { null }
        catch (_: UnsupportedOperationException) { null }
        catch (_: IllegalArgumentException) { null }

    private companion object {
        val exifDateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT)
    }
}
