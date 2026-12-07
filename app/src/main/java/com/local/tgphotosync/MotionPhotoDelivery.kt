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
    onStart: () -> Unit, onRetry: (UploadLogStage, UploadIssue) -> Unit
) {
    if (nativeLive && parts != null) {
        try {
            transport.sendLivePhoto(target, caption, file, parts, arm, clear, onStart, onRetry)
            return
        } catch (failure: LivePhotoRejected) {
            onRetry(UploadLogStage.RESPONSE, failure.issue)
        }
    }
    transport.sendDocument(target, name, caption, file.length(), arm, clear, onStart, onRetry, galleryOriginal = true) {
        try { file.inputStream() } catch (_: IOException) {
            throw MediaFailure("无法打开本机媒体暂存文件，请检查存储空间后重试。", code = "MEDIA-STAGE")
        }
    }
}
