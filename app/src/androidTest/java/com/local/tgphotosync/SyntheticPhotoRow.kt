package com.local.tgphotosync

import android.app.Instrumentation
import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.UserHandle
import android.provider.MediaStore
import android.provider.Settings

/** Only constructed from the exact URI returned by insertion of this test's synthetic image. */
internal class SyntheticPhotoRow(val uri: Uri, private val name: String, private val path: String) {
    fun remove(test: Instrumentation) {
        val app = test.targetContext
        val resolver = app.contentResolver
        check(app.packageName == "com.local.tgphotosync.preview" && Build.HARDWARE == "ranchu")
        check(Settings.Global.getInt(resolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(app.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
        check(name.matches(fixtureName))
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val collection = when {
            // 视频压缩用例的合成视频位于视频集合。
            path == "DCIM/Camera/" && name.endsWith(".mp4") -> MediaStore.Video.Media.getContentUri(volume)
            path == "DCIM/Camera/" || path == "Pictures/Screenshots/" -> MediaStore.Images.Media.getContentUri(volume)
            path == "Download/" -> MediaStore.Downloads.getContentUri(volume)
            else -> error("合成照片目录不匹配")
        }
        check(uri == ContentUris.withAppendedId(collection, ContentUris.parseId(uri)))
        val columns = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH)
        val options = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE) }
        fun exists(): Boolean = checkNotNull(resolver.query(uri, columns, options, null)).use {
            if (!it.moveToFirst()) return@use false
            check(it.count == 1 && it.getString(0) == name && it.getString(1) == path) {
                "合成照片的名称或目录已改变，停止清理"
            }
            true
        }
        if (!exists()) return
        try {
            resolver.delete(uri, null, null)
        } catch (failure: RecoverableSecurityException) {
            // MediaProvider can reindex the fixture and drop app ownership. Keep the same
            // exact-row cleanup used by the motion-photo test on disposable AVDs only.
            if (!exists()) return
            fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
                test.uiAutomation.executeShellCommand(command)
            ).bufferedReader().use { it.readText().trim() }
            val user = shell("am get-current-user").toInt()
            check(UserHandle.getUserHandleForUid(user * 100_000) == Process.myUserHandle())
            val where = "(_display_name='$name')AND(relative_path='$path')"
            shell("content delete --user $user --uri $uri --where $where")
            if (exists()) throw IllegalStateException("同一合成照片仍在媒体库中", failure)
            return
        }
        check(!exists()) { "合成照片未清除" }
    }

    private companion object {
        val fixtureName = Regex(
            "tg-(?:motion-qa|gallery|timeout|sources-all|video-compress)-" +
                "[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}-[a-z0-9-]+\\.(?:jpg|png|mp4)"
        )
    }
}
