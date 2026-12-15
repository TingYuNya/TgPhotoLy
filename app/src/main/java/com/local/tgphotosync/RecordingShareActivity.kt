package com.local.tgphotosync

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/**
 * 接收从录音机等 App「分享」过来的录音。不需要 Shizuku，适合偶尔手动发送录音机里直接录的录音。
 * 复制完成后交给录音发送线程，按勾选了录音的接收窗口发送。
 */
internal class RecordingShareActivity : AppCompatActivity() {
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return finish()
        val uris = sharedUris(intent)
        dialog = AlertDialog.Builder(this).setTitle(R.string.recording_share_title)
            .setMessage(R.string.recording_share_copying).setCancelable(false).show()
        Thread({
            val result = SharedRecordings.accept(applicationContext, uris)
            val message = when (result) {
                is SharedRecordings.Result.Rejected -> result.reason
                is SharedRecordings.Result.Accepted -> when {
                    RealtimeSyncSettings.recordingTargets(this).isEmpty() ->
                        getString(R.string.recording_share_no_target, result.count)
                    !SyncService.snapshot.running -> getString(R.string.recording_share_not_running, result.count)
                    else -> getString(R.string.recording_share_sending, result.count)
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                dialog?.dismiss()
                dialog = AlertDialog.Builder(this).setTitle(R.string.recording_share_title).setMessage(message)
                    .setPositiveButton(R.string.recording_share_ok, null)
                    .setOnDismissListener { finish() }.show()
            }
        }, "TgPhotoLy-recording-share").start()
    }

    override fun onDestroy() {
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun sharedUris(intent: Intent): List<Uri> = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(
            if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else intent.getParcelableExtra(Intent.EXTRA_STREAM)
        )
        Intent.ACTION_SEND_MULTIPLE -> (
            if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
        ).orEmpty()
        else -> emptyList()
    }
}
