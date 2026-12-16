package com.local.tgphotosync

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

/** 由系统择机提示用户回到应用。此任务只发本地提醒，不读取媒体。 */
class BackupResumeReminder : JobService() {
    companion object {
        private const val ID = 1038

        @JvmStatic fun schedule(context: Context) {
            if (!SyncContinuity.canShowSyncNotification(context)) return
            val job = JobInfo.Builder(ID, ComponentName(context, BackupResumeReminder::class.java))
                .setMinimumLatency(1000).setOverrideDeadline(60_000).build()
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler == null || runCatching { scheduler.schedule(job) }.getOrNull() != JobScheduler.RESULT_SUCCESS) {
                show(context)
            }
        }

        fun dismiss(context: Context) {
            runCatching { context.getSystemService(JobScheduler::class.java)?.cancel(ID) }
            runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(ID) }
        }

        private fun show(context: Context) {
            if (!SyncContinuity.canShowSyncNotification(context)) return
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val open = PendingIntent.getActivity(context, ID, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notice = NotificationCompat.Builder(context, SyncService.CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(context.getString(R.string.resume_reminder_title))
                .setContentText(context.getString(R.string.resume_reminder_body))
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setContentIntent(open).setAutoCancel(true).setSilent(true).build()
            runCatching { manager.notify(ID, notice) }
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        show(this)
        return false
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}
