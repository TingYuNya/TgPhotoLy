package com.local.tgphotosync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray

/** 只归还旧版明确保存的文件夹授权，不打开目录、不改动原件或相册配置。 */
internal fun releaseRetiredFolderAccess(
    context: Context,
    granted: () -> Set<Uri> = {
        context.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.mapTo(HashSet()) { it.uri }
    },
    release: (Uri) -> Unit = {
        context.contentResolver.releasePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
) {
    val legacy = context.getSharedPreferences("recorder_sync", Context.MODE_PRIVATE)
    val key = "recording_folders"
    val raw = runCatching { legacy.getString(key, null) }.getOrNull() ?: return
    val folders = runCatching { JSONArray(raw) }.getOrNull() ?: return
    val active = runCatching(granted).getOrNull() ?: return
    val matching = (0 until folders.length()).map { Uri.parse(folders.optString(it)) }.filter {
        it in active && it.scheme == "content" && it.authority == "com.android.externalstorage.documents" &&
            DocumentsContract.isTreeUri(it)
    }
    // 失败时保留标记，下一次启动重试。已经归还的授权不会再出现在 active 中。
    if (matching.distinct().all { runCatching { release(it) }.isSuccess }) {
        legacy.edit().remove(key).apply()
    }
}
