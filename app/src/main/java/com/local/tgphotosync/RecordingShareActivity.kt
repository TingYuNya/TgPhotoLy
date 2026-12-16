package com.local.tgphotosync

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 接收从录音机等 App「分享」过来的录音。不需要 Shizuku，适合偶尔手动发送录音机里直接录的录音。
 * 先弹窗请用户确认，再复制并交给录音发送线程，按勾选了录音的接收窗口发送。
 */
internal class RecordingShareActivity : AppCompatActivity() {
    private var dialog: AlertDialog? = null
    private var activeTask: Future<*>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return finish()
        val uris = sharedUris(intent).distinct().take(50)
        if (uris.isEmpty()) {
            showResultDialog("没有收到录音文件")
            return
        }
        val granted = grantedUris(intent)
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.recording_share_title)
            .setMessage("正在核对分享的录音……")
            .setCancelable(true)
            .setOnCancelListener { finish() }
            .show()
        submitTask {
            val names = try {
                SharedRecordings.previewNames(applicationContext, uris, granted)
            } catch (_: RuntimeException) {
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (names == null) showResultDialog("无法核对分享的录音，请重试")
                else showConfirmDialog(uris, names, granted)
            }
        }
    }

    private fun showConfirmDialog(uris: List<Uri>, names: List<String>, grantedUris: Set<Uri>) {
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        val shown = names.take(MAX_PREVIEW_LINES)
        val preview = buildString {
            append("确认将以下 ${uris.size} 条录音发送到 Telegram？\n")
            shown.forEach { name ->
                append("\n· ")
                append(name)
            }
            if (uris.size > shown.size) {
                append("\n…等共 ${uris.size} 条录音")
            }
        }
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.recording_share_title)
            .setMessage(preview)
            .setPositiveButton("发送") { _, _ -> startAccept(uris, grantedUris) }
            .setNegativeButton(R.string.cancel_action) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun startAccept(uris: List<Uri>, grantedUris: Set<Uri>) {
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.recording_share_title)
            .setMessage(R.string.recording_share_copying)
            .setCancelable(false)
            .show()
        submitTask {
            val message = try {
                when (val result = SharedRecordings.accept(applicationContext, uris, grantedUris)) {
                    is SharedRecordings.Result.Rejected -> result.reason
                    is SharedRecordings.Result.Accepted -> when {
                        RealtimeSyncSettings.recordingTargets(applicationContext).isEmpty() ->
                            getString(R.string.recording_share_no_target, result.count)
                        !SyncService.snapshot.running -> getString(R.string.recording_share_not_running, result.count)
                        else -> getString(R.string.recording_share_sending, result.count)
                    }
                }
            } catch (_: RuntimeException) {
                "分享录音处理失败，请重试"
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                showResultDialog(message)
            }
        }
    }

    private fun showResultDialog(message: String) {
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.recording_share_title)
            .setMessage(message)
            .setPositiveButton(R.string.recording_share_ok, null)
            .setOnDismissListener { finish() }
            .show()
    }

    private fun submitTask(block: () -> Unit) {
        activeTask?.cancel(true)
        activeTask = try {
            shareExecutor.submit(block)
        } catch (_: RejectedExecutionException) {
            showResultDialog("当前分享任务过多，请稍后再试")
            null
        }
    }

    override fun onDestroy() {
        activeTask?.cancel(true)
        activeTask = null
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        super.onDestroy()
    }

    /** 仅提取确实经过系统 URI 读授权的 data 与 clipData 条目，防止通过伪造 ClipData 绕过特权 URI 校验。 */
    private fun grantedUris(intent: Intent?): Set<Uri> {
        if (intent == null || (intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) return emptySet()
        val result = LinkedHashSet<Uri>()
        try {
            intent.data?.let(result::add)
        } catch (_: RuntimeException) {
        }
        try {
            val clip = intent.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    try {
                        clip.getItemAt(i)?.uri?.let(result::add)
                    } catch (_: RuntimeException) {
                    }
                }
            }
        } catch (_: RuntimeException) {
        }
        return result
    }

    @Suppress("DEPRECATION")
    private fun sharedUris(intent: Intent?): List<Uri> = try {
        when (intent?.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_STREAM) as? Uri
            )
            Intent.ACTION_SEND_MULTIPLE -> (
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableArrayListExtra<android.os.Parcelable>(Intent.EXTRA_STREAM)
                    ?.filterIsInstance<Uri>()
            ).orEmpty()
            else -> emptyList()
        }
    } catch (_: RuntimeException) {
        emptyList()
    }

    private companion object {
        const val MAX_PREVIEW_LINES = 5
        val shareExecutor = ThreadPoolExecutor(
            0, 1, 30L, TimeUnit.SECONDS,
            ArrayBlockingQueue(8),
            { runnable -> Thread(runnable, "TgPhotoLy-recording-share").apply { isDaemon = true } }
        )
    }
}
