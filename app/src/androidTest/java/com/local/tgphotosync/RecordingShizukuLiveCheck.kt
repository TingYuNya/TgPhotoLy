package com.local.tgphotosync

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.widget.Button
import android.widget.TextView
import java.security.MessageDigest

/**
 * 手动场景（不在离线全套里）：模拟器上装好并启动真实 Shizuku、在录音机目录放好测试录音后运行。
 * 打开真实引导页，等待操作者在 Shizuku 弹窗里点「允许」，然后经真实 Shizuku 读取录音机私有目录。
 */
internal fun checkRecordingShizukuLive(test: Instrumentation, output: Bundle) {
    val ctx = test.targetContext
    check(Build.HARDWARE == "ranchu") { "只能在模拟器运行" }
    val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMIUI%2Fsound_recorder")
    RecordingAccess.source = object : RecordingAccess.Source {
        override fun granted(context: Context, tree: Uri) = true
        override fun list(context: Context, tree: Uri) = emptyList<RecordingDocument>()
    }
    check(RecordingAccess.prefs(ctx).edit().putString("folder", tree.toString()).commit())
    LockedRecordings.prefs(ctx).edit().clear().commit()
    try {
        check(LockedRecordings.state(ctx) == LockedRecordingState.NO_PERMISSION) { "开始时应为待授权：${LockedRecordings.state(ctx)}" }
        val page = test.startActivitySync(Intent(ctx, RecordingAccessActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val button = page.findViewById<Button>(R.id.btnLockedAction)
        check(button.text == ctx.getString(R.string.locked_action_permission)) { "引导按钮不符：${button.text}" }
        test.runOnMainSync { button.performClick() }
        val end = SystemClock.elapsedRealtime() + 120_000
        while (LockedRecordings.state(ctx) != LockedRecordingState.READY) {
            check(SystemClock.elapsedRealtime() < end) { "等待 Shizuku 授权超时" }
            Thread.sleep(300)
        }
        test.waitForIdleSync()
        Thread.sleep(500)
        check(page.findViewById<TextView>(R.id.lockedSteps).text == ctx.getString(R.string.locked_step_enable))
        test.runOnMainSync { page.findViewById<Button>(R.id.btnLockedAction).performClick() }
        check(LockedRecordings.enabled(ctx)) { "点击开启后没有生效" }
        output.putString("shizuku_live_guide", "PASS: 真实引导页弹出 Shizuku 授权，点允许后进入下一步，开启按钮生效")

        val files = LockedRecordings.files(ctx)
        val names = files.map { it.name }.sorted()
        check(names == listOf("root_test.mp3", "标准录音 测试01.m4a")) { "列出的录音不符：$names" }
        check(files.all { it.kind == RecordingKind.RECORDER && it.documentId == recorderDocumentId(it.name, it.size) })
        val doc = files.single { it.name.startsWith("标准录音") }
        val md5 = LockedRecordings.open(ctx, doc.uri).use { input ->
            MessageDigest.getInstance("MD5").digest(input.readBytes()).joinToString("") { "%02x".format(it) }
        }
        check(doc.size == 4321L)
        // 越界和非录音文件一律拒绝。
        for (bad in listOf("../../../../../data/local/tmp/x.m4a", "notes.txt", ".hidden.m4a", "Recordings/../../../obb/a.mp3")) {
            val rejected = runCatching {
                LockedRecordings.open(ctx, Uri.Builder().scheme(LockedRecordings.SCHEME).authority("files").appendPath(bad).build())
            }.isFailure
            check(rejected) { "应拒绝读取：$bad" }
        }
        output.putString("shizuku_live_read", "PASS: 经真实 Shizuku 列出 2 条录音（跳过隐藏和非录音文件），内容校验值 $md5，越界路径被拒绝")
        test.runOnMainSync { page.finish() }
    } finally {
        LockedRecordings.setEnabled(ctx, false)
        RecordingAccess.prefs(ctx).edit().clear().commit()
    }
}
