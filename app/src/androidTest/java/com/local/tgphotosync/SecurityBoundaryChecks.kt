package com.local.tgphotosync

import android.Manifest
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import org.json.JSONArray

@Suppress("DEPRECATION")
internal fun checkSecurityBoundaries(ctx: Context, result: Bundle) {
    val info = ctx.packageManager.getPackageInfo(ctx.packageName,
        PackageManager.GET_PERMISSIONS or PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES)
    val requested = info.requestedPermissions.orEmpty().toSet()
    check(Manifest.permission.READ_MEDIA_IMAGES in requested && Manifest.permission.READ_MEDIA_VIDEO in requested)
    check(Manifest.permission.READ_MEDIA_AUDIO !in requested && Manifest.permission.RECORD_AUDIO !in requested)
    check(info.activities.orEmpty().none { it.name.endsWith(".RecordingActivity") })
    check(info.services.orEmpty().none { it.name.endsWith(".RecordingService") })
    val sensitiveActivities = setOf(
        ".ClashProxyActivity",
        ".TdlibActivity",
        ".TelegramNetworkActivity",
        ".LargeFileActivity"
    )
    for (suffix in sensitiveActivities) {
        val activityInfo = info.activities.orEmpty().singleOrNull { it.name.endsWith(suffix) }
        check(activityInfo != null && !activityInfo.exported) {
            "敏感页面必须声明 exported=false：$suffix"
        }
    }
    val appInfo = checkNotNull(info.applicationInfo)
    check((appInfo.flags and ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC) == 0) {
        "应用必须禁用明文网络流量（usesCleartextTraffic=false）"
    }
    check((appInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP) == 0) {
        "应用必须禁用系统云端/ADB 备份（allowBackup=false）"
    }
    result.putString("gallery_only_package", "PASS")
    result.putString("manifest_security_boundaries", "PASS")

    val old = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AQAFolder")
    val other = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AOther")
    val ignored = Uri.parse("content://invalid.example/tree/unused")
    val legacy = ctx.getSharedPreferences("recorder_sync", Context.MODE_PRIVATE)
    val key = "recording_folders"
    val grants = { setOf(old, other, ignored) }
    val released = mutableListOf<Uri>()
    check(legacy.edit().putString(key, JSONArray(listOf(old, old, ignored).map { it.toString() }).toString()).commit())
    releaseRetiredFolderAccess(ctx, grants) { throw SecurityException() }
    check(legacy.contains(key))
    repeat(2) { releaseRetiredFolderAccess(ctx, grants) { released.add(it) } }
    check(released == listOf(old) && !legacy.contains(key))
    val live = ctx.getSharedPreferences("tg_realtime_sync", Context.MODE_PRIVATE)
    check(live.edit().putLong("recording_route_revision", 1).commit())
    check(!SyncContinuity.mayRestoreLiveAuthorization(ctx))
    result.putString("retired_folder_release", "PASS")

    SyncDbHelper(ctx).use { helper ->
        helper.markRecord("img_qa", "synthetic.jpg", "ok", "", LogMediaScope.REALTIME)
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            repeat(8700) { db.insertUploadEvent("img_qa", "realtime", "observed", UploadLogStage.DISCOVERED) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val count = db.rawQuery("SELECT COUNT(*) FROM developer_upload_events", null)
            .use { it.moveToFirst(); it.getInt(0) }
        check(count in 8192..8447 && "img_qa" in helper.getDoneRecords())
        result.putString("bounded_diagnostics", "PASS")
    }
}
