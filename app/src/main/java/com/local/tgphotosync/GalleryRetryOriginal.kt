package com.local.tgphotosync

import java.io.InputStream

/** 在实时补发首块请求体前，按暂存时的附件方式重开原件，复核实际字节和媒体索引。 */
internal fun verifyGalleryRetryOriginal(
    item: MediaItem, access: GalleryAttachmentAccess, stagedRevision: String,
    read: (MediaItem, GalleryAttachmentAccess, (InputStream) -> Unit) -> Unit,
    checkActive: () -> Unit
) {
    checkActive()
    val digest = galleryRevisionDigest(item, access)
    read(item, access) { input ->
        val buffer = ByteArray(64 * 1024)
        var bytes = 0L
        while (true) {
            checkActive()
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) throw MediaFailure("补发前暂时无法读完相册原件，请等待文件保存完成。", code = "MEDIA-READ")
            bytes += count
            if (bytes > MAX_MEDIA_BYTES) throw changedRetryOriginal()
            digest.update(buffer, 0, count)
        }
    }
    checkActive()
    if (digest.galleryHex() != stagedRevision) throw changedRetryOriginal()
}

private fun changedRetryOriginal() =
    MediaFailure("补发前重新读取的相册原件与暂存内容不同。", code = "MEDIA-CHANGED")
