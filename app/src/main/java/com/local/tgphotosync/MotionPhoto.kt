package com.local.tgphotosync

import android.media.MediaMetadataRetriever
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

internal data class MotionParts(val photoLength: Long, val videoOffset: Long, val videoLength: Long, val photoMime: String)

private const val JPEG = "image/jpeg"
private const val HEIC = "image/heic"
private const val MP4 = "video/mp4"
private const val MAX_CLIP_BYTES = 10_000_000L
private const val MAX_CLIP_MILLIS = 10_000L
private const val MOTION_WRITE_GRACE_SECONDS = 20L
private const val ZERO_TAIL_BYTES = 1024 * 1024
private const val CAMERA_RESERVATION_MIN_BYTES = 16L * 1024 * 1024
private const val CAMERA_NS = "http://ns.google.com/photos/1.0/camera/"
private const val CONTAINER_NS = "http://ns.google.com/photos/1.0/container/"
private const val ITEM_NS = "http://ns.google.com/photos/1.0/container/item/"
private val xmpIdentifier = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
private val heicBrands = setOf("heic", "heix", "heim", "heis", "hevc", "hevx", "hevm", "hevs")
private val movieBoxes = setOf("moov", "mdat", "moof", "styp", "sidx", "free", "skip", "wide", "mfra", "uuid")

/** Inspects the staged bytes shared by realtime sync and historical backups. */
internal fun inspectMotionPhoto(file: File, item: MediaItem): MotionParts? {
    if (!item.image) return null
    val camera = item.origin == PhotoOrigin.CAMERA
    return try {
        RandomAccessFile(file, "r").use { input ->
            val size = input.length()
            if (size < 2) {
                if (camera && size == 1L && input.readUnsignedByte() == 0) changingCameraFile()
                return null
            }
            val candidate = if (input.readUnsignedShort() == 0xffd8) {
                input.jpegMotion(file, size, item)
            } else {
                val heic = input.heicMotion(size)
                // Some camera providers expose a preallocated stream before the first image bytes appear.
                if ((camera || size >= ZERO_TAIL_BYTES) && heic == null && input.isZeroFilled(0, size)) changingCameraFile()
                if (camera && heic?.complete == false && input.hasZeroTail(size)) changingCameraFile()
                heic?.parts
            }
            candidate?.takeIf { it.videoLength <= MAX_CLIP_BYTES && it.canSendClip(file) }
        }
    } catch (_: IOException) {
        throw MediaFailure("无法读取暂存的媒体，请重试。", code = "MEDIA-READ")
    }
}

private fun changingCameraFile(): Nothing =
    throw MediaFailure("文件内容尚不完整，请等待相册里的原片保存完成后重试。", code = "MEDIA-CHANGED")

private data class MotionXmp(val disabled: Boolean, val declaredLength: Long?, val hasMotionDirectory: Boolean)

private fun RandomAccessFile.jpegMotion(file: File, size: Long, item: MediaItem): MotionParts? {
    val xmp = jpegMotionXmp(size)
    val declared = xmp?.declaredLength
    val coverEnd = jpegEnd(file, size)
    val offset = if (coverEnd != null && startsWithJpeg(coverEnd, size)) {
        // The second JPEG can be an HDR gain map. Include it when delivering the cover.
        jpegEnd(file, size, coverEnd) ?: return null
    } else coverEnd
    if (declared != null && declared in 12 until size) {
        val declaredStart = size - declared
        // The preceding JPEG or HDR gain map may have padding. Keep every byte before the video.
        if (offset != null && offset <= declaredStart && inspectMp4(declaredStart, size) == Mp4State.COMPLETE) {
            return MotionParts(declaredStart, declaredStart, declared, JPEG)
        }
    }

    if (offset != null) {
        val remaining = size - offset
        // Only inspect a movie at a verified JPEG boundary; image data itself can contain "ftyp".
        when (inspectMp4(offset, size)) {
            Mp4State.TRUNCATED -> changingCameraFile()
            Mp4State.COMPLETE -> return if (item.origin == PhotoOrigin.CAMERA && xmp?.disabled != true &&
                xmp?.hasMotionDirectory != true && declared == null) MotionParts(offset, offset, remaining, JPEG) else null
            Mp4State.OTHER -> Unit
        }
        if (declared != null && remaining < declared &&
            (startsDeclaredMp4(offset, size, declared) || (remaining == 0L && item.wasJustPublished()))) {
            changingCameraFile()
        }
        if (remaining == 0L) return null
    }
    if (isPaddedCameraJpeg(size, offset, item.origin == PhotoOrigin.CAMERA)) changingCameraFile()
    return null
}

private fun RandomAccessFile.isPaddedCameraJpeg(size: Long, jpegEnd: Long?, camera: Boolean): Boolean {
    if (!hasZeroTail(size)) return false
    val verifiedZeroStart = size - ZERO_TAIL_BYTES
    if (jpegEnd == null) return camera
    if (jpegEnd <= verifiedZeroStart && isZeroFilled(jpegEnd, verifiedZeroStart)) return true
    // Camera metadata can follow EOI before reserved space. Require 95% zero fill for this case.
    return size >= CAMERA_RESERVATION_MIN_BYTES && jpegEnd <= size / 20 && isZeroFilled(size / 20, verifiedZeroStart)
}

private fun MediaItem.wasJustPublished(): Boolean {
    val indexedTime = maxOf(modified, added ?: 0)
    return System.currentTimeMillis() / 1000 - indexedTime in 0..MOTION_WRITE_GRACE_SECONDS
}

private fun RandomAccessFile.jpegMotionXmp(size: Long): MotionXmp? {
    // APP1 is bounded by a 16-bit segment length. Only the primary JPEG header can describe its trailer.
    seek(2)
    while (filePointer <= size - 4 && readUnsignedByte() == 0xff) {
        var marker = readUnsignedByte()
        while (marker == 0xff && filePointer < size) marker = readUnsignedByte()
        if (marker == 0xda || marker == 0xd9 || filePointer > size - 2) break
        val length = readUnsignedShort() - 2
        val next = filePointer + length
        if (length < 0 || next > size) break
        if (marker == 0xe1 && length > xmpIdentifier.size) {
            val identifier = ByteArray(xmpIdentifier.size)
            readFully(identifier)
            if (identifier.contentEquals(xmpIdentifier)) {
                val xml = ByteArray(length - identifier.size)
                readFully(xml)
                readMotionXmp(xml)?.let { return it }
            }
        }
        seek(next)
    }
    return null
}

// Android Motion Photo 1.0 uses a directory with an end-relative item length. Older cameras use MicroVideoOffset.
private fun readMotionXmp(xml: ByteArray): MotionXmp? {
    var motion: String? = null
    var microVideo: String? = null
    var microOffset: Long? = null
    var directoryDepth = -1
    var hasMotionDirectory = false
    var itemCount = 0
    var primaryJpeg = false
    var lastItemLength: Long? = null
    try {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        if (parser.getFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL)) {
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        }
        parser.setInput(xml.inputStream(), null)
        while (parser.nextToken() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.DOCDECL) return null
            if (parser.eventType == XmlPullParser.END_TAG && parser.depth == directoryDepth) directoryDepth = -1
            if (parser.eventType != XmlPullParser.START_TAG) continue
            motion = parser.getAttributeValue(CAMERA_NS, "MotionPhoto") ?: motion
            microVideo = parser.getAttributeValue(CAMERA_NS, "MicroVideo") ?: microVideo
            microOffset = parser.getAttributeValue(CAMERA_NS, "MicroVideoOffset")?.toLongOrNull() ?: microOffset
            if (parser.namespace == CONTAINER_NS && parser.name == "Directory") directoryDepth = parser.depth
            if (directoryDepth < 0 || parser.getAttributeValue(ITEM_NS, "Semantic") == null) continue
            val semantic = parser.getAttributeValue(ITEM_NS, "Semantic")
            val mime = parser.getAttributeValue(ITEM_NS, "Mime")
            if (itemCount++ == 0) primaryJpeg = semantic == "Primary" && mime == JPEG
            lastItemLength = if (semantic == "MotionPhoto" && mime == MP4 && !hasMotionDirectory) {
                parser.getAttributeValue(ITEM_NS, "Length")?.toLongOrNull()?.takeIf { it > 0 }
            } else null
            if (semantic == "MotionPhoto") hasMotionDirectory = true
        }
    } catch (_: XmlPullParserException) {
        return null
    }
    val disabled = if (motion != null) motion != "1" else microVideo != null && microVideo != "1"
    val enabled = motion == "1" || microVideo == "1"
    val length = when {
        disabled || !enabled -> null
        hasMotionDirectory -> lastItemLength?.takeIf { primaryJpeg }
        else -> microOffset?.takeIf { it > 0 }
    }
    return if (motion != null || microVideo != null || hasMotionDirectory) {
        MotionXmp(disabled, length, hasMotionDirectory)
    } else null
}

private fun RandomAccessFile.startsWithJpeg(offset: Long, end: Long): Boolean {
    if (offset > end - 2) return false
    seek(offset)
    return readUnsignedShort() == 0xffd8
}

internal fun jpegEnd(file: File, end: Long, start: Long = 0, checkActive: () -> Unit = {}): Long? {
    return FileInputStream(file).use { stream ->
        stream.channel.position(start)
        JpegMarkers(stream.buffered(), start, end, checkActive).findEnd()
    }
}

/** Entropy bytes may contain FF00 escapes and restart markers. Only FF D9 at a real marker ends an image. */
private class JpegMarkers(private val input: InputStream, private var offset: Long, private val end: Long,
    private val checkActive: () -> Unit) {
    private var nextCheck = offset

    fun findEnd(): Long? {
        if (read() != 0xff || read() != 0xd8) return null
        var inScan = false
        var hasFrame = false
        var hasScan = false
        while (offset < end) {
            var prefix = read()
            if (inScan) {
                while (prefix >= 0 && prefix != 0xff) {
                    prefix = read()
                }
            }
            if (prefix < 0 && hasFrame && hasScan) changingCameraFile()
            if (prefix != 0xff) return null
            var marker = read()
            while (marker == 0xff) {
                marker = read()
            }
            if (marker < 0) changingCameraFile()
            if (inScan && (marker == 0 || marker in 0xd0..0xd7)) continue
            if (marker == 0xd9) return offset.takeIf { hasFrame && hasScan }
            if (marker == 1) continue
            if (marker <= 0 || marker in 0xd0..0xd8) return null
            val high = read()
            val low = read()
            if (high < 0 || low < 0) changingCameraFile()
            val length = (high shl 8) + low - 2
            if (length < 0) return null
            if (length > end - offset || !skip(length.toLong())) changingCameraFile()
            if (marker in 0xc0..0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc) hasFrame = true
            inScan = marker == 0xda
            hasScan = hasScan || inScan
        }
        if (hasFrame || hasScan) changingCameraFile()
        return null
    }

    private fun read(): Int {
        if (offset >= nextCheck) {
            checkActive()
            nextCheck = offset + 64 * 1024
        }
        return if (offset >= end) -1 else input.read().also { if (it >= 0) offset++ }
    }

    private fun skip(length: Long): Boolean {
        val next = offset + length
        while (offset < next) {
            val skipped = input.skip(next - offset)
            if (skipped > 0) offset += skipped else if (read() < 0) return false
        }
        return true
    }
}

internal data class MediaBox(val type: String, val data: Long, val end: Long, val sizeToEnd: Boolean)

internal fun RandomAccessFile.box(offset: Long, end: Long): MediaBox? {
    if (offset < 0 || offset > end - 8) return null
    seek(offset)
    val shortSize = readInt().toLong() and 0xffffffffL
    val type = fourCc()
    val length = when (shortSize) {
        0L -> end - offset
        1L -> if (offset <= end - 16) readLong() else return null
        else -> shortSize
    }
    if (length < filePointer - offset || type == "\u0000\u0000\u0000\u0000") return null
    // Keep the claimed end even if bytes have not arrived yet, for camera retry detection.
    if (length > Long.MAX_VALUE - offset) return null
    return MediaBox(type, filePointer, offset + length, shortSize == 0L)
}

private fun RandomAccessFile.fourCc(): String = ByteArray(4).also { readFully(it) }.toString(Charsets.ISO_8859_1)

private fun RandomAccessFile.startsDeclaredMp4(offset: Long, end: Long, declared: Long): Boolean {
    val available = end - offset
    if (available >= 8) return box(offset, end)?.type == "ftyp"
    if (available <= 0 || declared < 16) return false
    if (available < 4) return isZeroFilled(offset, end)
    seek(offset)
    val boxSize = readInt().toLong() and 0xffffffffL
    if (boxSize != 1L && boxSize !in 16..declared) return false
    // Compare every type byte that has actually arrived. Vendor trailers need not be MP4.
    for (i in 0 until (available - 4).toInt()) if (readUnsignedByte() != "ftyp"[i].code) return false
    return true
}

private enum class Mp4State { COMPLETE, TRUNCATED, OTHER }

private fun RandomAccessFile.inspectMp4(start: Long, end: Long): Mp4State {
    val ftyp = box(start, end) ?: return Mp4State.OTHER
    if (ftyp.type != "ftyp" || ftyp.end - ftyp.data < 8) return Mp4State.OTHER
    if (ftyp.end > end) return Mp4State.TRUNCATED
    var offset = ftyp.end
    var movie = false
    var data = false
    repeat(1024) {
        if (offset == end) return if (movie && data) Mp4State.COMPLETE else Mp4State.OTHER
        if (end - offset < 8) return Mp4State.OTHER
        val atom = box(offset, end) ?: return Mp4State.OTHER
        if (atom.end > end) return if (atom.type in movieBoxes) Mp4State.TRUNCATED else Mp4State.OTHER
        if (atom.sizeToEnd && hasZeroTail(end)) return Mp4State.OTHER
        if (atom.end > atom.data) {
            movie = movie || atom.type == "moov"
            data = data || atom.type == "mdat"
        }
        offset = atom.end
    }
    return Mp4State.OTHER
}

private data class HeicInspection(val complete: Boolean, val parts: MotionParts? = null)

private fun RandomAccessFile.heicMotion(size: Long): HeicInspection? {
    val ftyp = box(0, size) ?: return null
    if (ftyp.type != "ftyp" || ftyp.end > size || ftyp.end - ftyp.data !in 8..1024) return null
    seek(ftyp.data)
    var heic = fourCc() in heicBrands
    readInt() // Minor version is an integer, not a compatible brand.
    while (!heic && filePointer <= ftyp.end - 4) heic = fourCc() in heicBrands
    if (!heic) return null

    var offset = ftyp.end
    var hasMetadata = false
    repeat(1024) {
        if (offset == size) return HeicInspection(hasMetadata)
        val atom = box(offset, size) ?: return HeicInspection(false)
        if (atom.type == "mpvd" && hasMetadata && !atom.sizeToEnd) {
            if (atom.end > size) changingCameraFile()
            if (atom.end == size) {
                when (inspectMp4(atom.data, size)) {
                    Mp4State.TRUNCATED -> changingCameraFile()
                    Mp4State.COMPLETE -> return HeicInspection(true, MotionParts(offset, atom.data, size - atom.data, HEIC))
                    Mp4State.OTHER -> Unit
                }
            }
            return HeicInspection(false)
        }
        if (atom.end > size || (atom.sizeToEnd && hasZeroTail(size))) return HeicInspection(false)
        hasMetadata = hasMetadata || atom.type == "meta"
        offset = atom.end
    }
    return HeicInspection(false)
}

private fun RandomAccessFile.hasZeroTail(size: Long): Boolean =
    size >= ZERO_TAIL_BYTES && isZeroFilled(size - ZERO_TAIL_BYTES, size)

private fun RandomAccessFile.isZeroFilled(start: Long, end: Long): Boolean {
    val buffer = ByteArray(8192)
    seek(start)
    while (filePointer < end) {
        val length = minOf(buffer.size.toLong(), end - filePointer).toInt()
        readFully(buffer, 0, length)
        for (index in 0 until length) if (buffer[index] != 0.toByte()) return false
    }
    return true
}

private fun MotionParts.canSendClip(file: File): Boolean = try {
    FileInputStream(file).use { stream ->
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(stream.fd, videoOffset, videoLength)
            val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            val millis = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            hasVideo && millis != null && millis in 1..MAX_CLIP_MILLIS
        } finally {
            retriever.release()
        }
    }
} catch (_: RuntimeException) {
    false
} catch (_: IOException) {
    false
}
