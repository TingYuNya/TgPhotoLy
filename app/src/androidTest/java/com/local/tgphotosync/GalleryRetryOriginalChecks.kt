package com.local.tgphotosync

import android.net.Uri
import android.os.Bundle
import java.io.FileNotFoundException
import java.io.InputStream

internal fun checkGalleryRetryOriginal(output: Bundle) {
    val original = ByteArray(180_000) { index -> (index % 251).toByte() }
    val item = MediaItem("img_retry_fixture", Uri.parse("content://media/external/images/media/42"),
        "retry-fixture.jpg", original.size.toLong(), 12345, true)
    val access = GalleryAttachmentAccess(false, false)
    val staged = galleryRevisionDigest(item, access).apply { update(original) }.galleryHex()
    fun verify(input: InputStream, checkActive: () -> Unit = {}) {
        verifyGalleryRetryOriginal(item, access, staged, { selected, mode, consume ->
            check(selected == item && mode == access)
            input.use(consume)
        }, checkActive)
    }
    verify(original.inputStream())
    // 保留全部索引字段与文件长度，仅换掉最后一个字节。
    val replaced = original.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
    val mismatch = runCatching { verify(replaced.inputStream()) }.exceptionOrNull()
    check(mismatch is MediaFailure && mismatch.code == "MEDIA-CHANGED")

    val missing = runCatching {
        verifyGalleryRetryOriginal(item, access, staged, { _, _, _ ->
            readFromGalleryProvider({ true }) { throw FileNotFoundException() }
        }) {}
    }.exceptionOrNull()
    check(missing is MediaFailure && missing.code == "MEDIA-READ")
    val unstable = MediaFailure("合成索引在读取末尾变化。", code = "MEDIA-CHANGED")
    val changedIndex = runCatching {
        verifyGalleryRetryOriginal(item, access, staged, { _, _, consume ->
            original.inputStream().use(consume)
            throw unstable
        }) {}
    }.exceptionOrNull()
    check(changedIndex === unstable)
    output.putString("gallery_retry_original", "PASS: unchanged bytes verified, same-size same-second replacement, missing file and unstable index withheld")

    val source = original.inputStream()
    val paused = InterruptedException()
    val cancelled = runCatching {
        verify(source) { if (source.available() < original.size) throw paused }
    }.exceptionOrNull()
    check(cancelled === paused && source.available() in 1 until original.size)
    var permission = true
    val revoked = SecurityException()
    val stopped = runCatching {
        verifyGalleryRetryOriginal(item, access, staged, { _, _, consume ->
            original.inputStream().use(consume)
            permission = false
        }) { if (!permission) throw revoked }
    }.exceptionOrNull()
    check(stopped === revoked)
    output.putString("gallery_retry_original_interrupt", "PASS: cancellation between chunks and revoked permission after reading both stop the retry")
}
