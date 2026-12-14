package com.local.tgphotosync

import android.content.Context
import java.io.File
import java.io.IOException

internal object MotionPhotoDelivery {
    private const val NATIVE = "send_native_motion_photos"
    private fun prefs(context: Context) =
        context.getSharedPreferences(SyncConfig.PREFS_NAME, Context.MODE_PRIVATE)

    fun nativeEnabled(context: Context) = prefs(context).getBoolean(NATIVE, true)
    fun setNative(context: Context, enabled: Boolean) = prefs(context).edit().putBoolean(NATIVE, enabled).apply()
}

internal fun sendStagedPhotoOrDocument(
    transport: TelegramSender, target: String, name: String, caption: String, file: File,
    parts: MotionParts?, nativeLive: Boolean, arm: () -> Unit, clear: () -> Unit,
    onStart: () -> Unit, videoMime: String? = null, fallbackCaption: String? = null,
    beforeGalleryAttempt: () -> Unit = {},
    onRetry: (UploadLogStage, UploadIssue) -> Unit
) {
    var nextCaption = caption
    fun withCaption(send: (String, Boolean) -> Unit) {
        try {
            send(nextCaption, true)
        } catch (failure: MediaFailure) {
            // 仅在 Telegram 明确拒绝 HTML 实体时做一次降级。每次仍走原授权和发送检查点。
            if (!failure.captionRejected) throw failure
            onRetry(UploadLogStage.RESPONSE, UploadIssue.fromLegacyDetail(failure.diagnostic))
            // 此处只转换本应用 formatMediaCaption 实际生成的标签和转义，且只解码一层。
            val plain = (fallbackCaption ?: nextCaption).replace("<u>", "").replace("</u>", "")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
            send(plain, false)
        }
    }
    if (nativeLive && parts != null) {
        try {
            withCaption { text, html ->
                transport.sendLivePhoto(target, text, file, parts, arm, clear, onStart, onRetry,
                    htmlCaption = html, beforeGalleryAttempt = beforeGalleryAttempt)
            }
            return
        } catch (failure: LivePhotoRejected) {
            onRetry(UploadLogStage.RESPONSE, failure.issue)
            nextCaption = fallbackCaption ?: caption
        }
    }
    withCaption { text, html ->
        transport.sendDocument(target, name, text, file.length(), arm, clear, onStart, onRetry,
            galleryOriginal = true, videoMime = videoMime, htmlCaption = html, beforeGalleryAttempt = beforeGalleryAttempt) {
            try { file.inputStream() } catch (_: IOException) {
                throw MediaFailure("无法打开本机媒体暂存文件，请检查存储空间后重试。", code = "MEDIA-STAGE")
            }
        }
    }
}
