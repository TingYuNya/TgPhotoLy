package com.local.tgphotosync

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale
import java.util.zip.CRC32

private const val PNG_SIGNATURE = "\u0089PNG\r\n\u001a\n"
private const val MAX_BOXES = 8_192
private val commonImages = setOf("jpg", "jpeg", "jpe", "png", "webp", "gif", "bmp")
private val commonMovies = setOf("mp4", "m4v", "3gp", "3gpp", "mov")
private val contentBoxes = setOf("ftyp", "moov", "moof", "meta", "mdat", "mpvd")

private fun incomplete(): Nothing =
    throw MediaFailure("媒体数据不完整，请等文件保存或下载完成后重试。", "skip", code = "MEDIA-INCOMPLETE")

private fun corrupt(reason: String): Nothing =
    throw MediaFailure("$reason，请在相册中检查原件能否正常打开。", "skip", code = "MEDIA-CORRUPT")

/** 只读本次要发送的字节。相册索引大小可能与系统实际提供的附件不同。 */
internal fun checkGalleryIntegrity(staged: File, item: MediaItem, checkActive: () -> Unit) {
    checkActive()
    try {
        RandomAccessFile(staged, "r").use { input ->
            val size = input.length()
            if (size == 0L) incomplete()
            val header = ByteArray(minOf(12L, size).toInt()).also(input::readFully).toString(Charsets.ISO_8859_1)
            val ext = item.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (item.image) {
                input.checkImage(staged, size, header, ext, checkActive)
            } else {
                input.checkVideo(size, header, ext, checkActive)
            }
        }
    } catch (_: EOFException) {
        incomplete()
    } catch (_: IOException) {
        throw MediaFailure("无法读取暂存的媒体，请重试。", code = "MEDIA-READ")
    }
    checkActive()
}

private fun RandomAccessFile.checkImage(
    file: File, size: Long, header: String, ext: String, checkActive: () -> Unit
) {
    when {
        header.startsWith("\u00ff\u00d8") -> {
            // 只要求主图有完整的帧与扫描段。其后可以有 HDR 增益图、视频或厂商数据。
            try {
                if (jpegEnd(file, size, checkActive = checkActive) == null) corrupt("JPEG 图像结构损坏")
            } catch (failure: MediaFailure) {
                if (failure.code == "MEDIA-CHANGED") incomplete()
                throw failure
            }
        }
        header.startsWith(PNG_SIGNATURE) -> checkPng(file, checkActive)
        header.length == 12 && header.startsWith("RIFF") && header.startsWith("WEBP", 8) -> {
            seek(4)
            val length = Integer.reverseBytes(readInt()).toLong() and 0xffffffffL
            if (length + 8 > size) incomplete()
        }
        header.startsWith("GIF87a") || header.startsWith("GIF89a") || header.startsWith("BM") -> Unit
        // HEIC、AVIF、RAW 的系统解码能力随设备而异，不能凭缩略图失败就判坏。
        header.startsWith("ftyp", 4) -> {
            checkContainer(size, video = false, checkActive)
            return
        }
        header.startsWith("II*\u0000") || header.startsWith("MM\u0000*") -> return
        ext !in commonImages -> return
        size < 12 -> incomplete()
        else -> corrupt("图片文件头损坏或格式无法识别")
    }

    checkActive()
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    val edge = maxOf(bounds.outWidth, bounds.outHeight)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) corrupt("无法读取图片尺寸")
    // 沿用相册预览的安全边界。超大图只查结构，跳过可能耗尽内存的解码。
    if (edge > 32_768 || bounds.outWidth.toLong() * bounds.outHeight > 200_000_000) return
    var sample = 1
    while (edge > 512 * sample) sample *= 2
    checkActive()
    val preview = try {
        BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        })
    } catch (_: OutOfMemoryError) {
        return
    } ?: corrupt("图片内容无法解码")
    preview.recycle()
}

// 有的解码器会容忍缺尾或只解出半张图。分块核对关键数据，不因附加元数据被系统脱敏而误判。
private fun checkPng(file: File, checkActive: () -> Unit) {
    DataInputStream(file.inputStream().buffered()).use { input ->
        input.readLong() // 已核对过 PNG 签名
        val type = ByteArray(4)
        val buffer = ByteArray(64 * 1024)
        val crc = CRC32()
        var first = true
        var pixels = false
        while (true) {
            checkActive()
            var remaining = input.readInt()
            input.readFully(type)
            val name = type.toString(Charsets.US_ASCII)
            if (remaining < 0 || (name == "IHDR") != first || (first && remaining != 13)) corrupt("PNG 数据块异常")
            first = false
            if (name == "IDAT" && remaining > 0) pixels = true
            val end = name == "IEND"
            if (end && (!pixels || remaining != 0)) corrupt("PNG 图像数据异常")
            crc.reset()
            crc.update(type)
            while (remaining > 0) {
                checkActive()
                val count = minOf(remaining, buffer.size)
                input.readFully(buffer, 0, count)
                crc.update(buffer, 0, count)
                remaining -= count
            }
            val expected = input.readInt()
            if (name[0] in 'A'..'Z' && crc.value.toInt() != expected) corrupt("PNG 图像校验失败")
            if (end) return
        }
    }
}

private fun RandomAccessFile.checkVideo(size: Long, header: String, ext: String, checkActive: () -> Unit) {
    val iso = header.startsWith("ftyp", 4) || header.startsWith("moov", 4) ||
        header.startsWith("mdat", 4) || header.startsWith("wide", 4) || header.startsWith("free", 4)
    val webm = header.startsWith("\u001aE\u00df\u00a3")
    when {
        iso -> checkContainer(size, video = true, checkActive)
        webm -> Unit
        ext !in commonMovies -> return
        size < 12 -> incomplete()
        else -> corrupt("视频文件头损坏或格式无法识别")
    }
    checkActive()
    val reader = MediaMetadataRetriever()
    try {
        reader.setDataSource(fd, 0, size)
        val video = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
        val duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        if (video != "yes" && (duration != null || iso)) corrupt("未找到可读的视频轨道")
        if (duration == null && iso && ext in commonMovies) corrupt("无法读取视频时长")
        if (duration != null && duration <= 0L) incomplete()
    } catch (_: RuntimeException) {
        // 部分机型无法解析非标准容器，保留未知格式原件。
        if (iso && ext in commonMovies) corrupt("视频轨道信息损坏或无法读取")
    } finally {
        reader.release()
    }
}

/** 跳过媒体负载，只核对顶层长度，避免有可读时长但视频末尾已经丢失。 */
private fun RandomAccessFile.checkContainer(size: Long, video: Boolean, checkActive: () -> Unit) {
    var offset = 0L
    var boxes = 0
    var movie = false
    var payload = false
    var metadata = false
    fun complete() = (movie && payload) || (!video && metadata)
    while (offset < size) {
        checkActive()
        if (++boxes > MAX_BOXES) {
            if (complete()) return
            corrupt("媒体文件结构损坏")
        }
        val atom = box(offset, size)
        // 完整主图或视频后可能还有厂商尾注。仅凭未知尾注的长度不能判坏。
        if (complete() && (atom == null || atom.end > size && atom.type !in contentBoxes)) return
        if (atom == null) {
            if (size - offset < 8) incomplete()
            corrupt("媒体文件结构损坏")
        }
        if (atom.end <= offset) corrupt("媒体文件结构损坏")
        if (atom.end > size) incomplete()
        if (atom.end > atom.data) {
            when (atom.type) {
                "moov" -> movie = true
                "mdat" -> payload = true
                "meta" -> metadata = true
            }
        }
        offset = atom.end
    }
    if (!complete()) incomplete()
}
