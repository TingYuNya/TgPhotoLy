package com.local.tgphotosync

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import java.io.File
import java.util.UUID

/** A persisted job alone cannot authorize recording uploads in a new process. */
internal object RecordingConsent {
    private const val RUN = "recording_consent_run"
    private const val BOOT = "recording_consent_boot"
    private const val SHUTDOWN = "recording_clean_shutdown"
    private const val LIVE_ROUTE = "recording_verified_live_route"
    private const val LAST_TICKET = "recording_last_process_ticket"
    @Volatile private var granted: String? = null
    @Volatile private var revoked: String? = null

    data class LiveRoute(
        val bot: String,
        val targets: Map<String, Set<HomeRecordingOrigin>>,
        val credential: Long,
        val route: Long
    ) {
        val sources: Set<HomeRecordingOrigin> = targets.values.flatten().toSet()
        val key: String = buildString {
            append("$bot/$credential/$route")
            for ((target, sources) in targets.toSortedMap()) {
                append('/')
                append(target)
                append(':')
                append(sources.sortedBy { it.ordinal }.joinToString(",") { it.name })
            }
        }
    }

    fun liveRoute(context: Context): LiveRoute {
        val credential = HomeAudioDestination.revision(context)
        val token = HomeAudioDestination.token(context)
        val settings = LiveForwardRoutes.recordingSnapshot(context)
        require(settings.routes.isNotEmpty()) {
            context.getString(R.string.home_audio_target_needed)
        }
        require(credential == HomeAudioDestination.revision(context)) {
            context.getString(R.string.home_audio_target_needed)
        }
        return LiveRoute(token.substringBefore(':'), settings.routes, credential, settings.revision)
    }

    fun sameLiveRoute(context: Context, route: LiveRoute) =
        RecordingSettings.prefs(context).getString(LIVE_ROUTE, null) == route.key

    // A separate, unlinkable grant protects against the preferences writer retaining an old session.
    private fun permit(context: Context) = File(context.noBackupFilesDir, "recording_resume_permit")

    @Synchronized
    fun grant(context: Context, run: String, edit: SharedPreferences.Editor, route: LiveRoute? = null): Boolean {
        val boot = SyncContinuity.bootCount(context)
        if (boot < 0) return false
        val file = permit(context)
        try {
            file.outputStream().use { it.write(run.toByteArray()); it.fd.sync() }
        } catch (_: java.io.IOException) { return false }
        val ticket = UUID.randomUUID().toString()
        if (!edit.putString(RUN, run).putInt(BOOT, boot).remove(SHUTDOWN).putString(LAST_TICKET, ticket)
                .putString(LIVE_ROUTE, route?.key).commit()) {
            revoke(context, run)
            return false
        }
        granted = run
        tagProcess(context, ticket)
        return true
    }

    @Synchronized
    fun revoke(context: Context, run: String): Boolean {
        revoked = run
        if (granted == run) granted = null
        tagProcess(context, null)
        val file = permit(context)
        return !file.exists() || file.delete()
    }

    fun grantedHere(run: String) = granted == run && revoked != run

    @Synchronized
    fun noteShutdown(context: Context, run: String) {
        if (grantedHere(run) && SyncContinuity.isEnabled(context))
            RecordingSettings.prefs(context).edit().putString(SHUTDOWN, run).commit()
    }

    @Synchronized
    fun allowProcess(context: Context, run: String): Boolean {
        if (revoked == run) return false
        val prefs = RecordingSettings.prefs(context)
        if (prefs.getString(RUN, null) != run) return false
        val boot = SyncContinuity.bootCount(context)
        val previous = prefs.getInt(BOOT, -1)
        if (boot < 0 || previous < 0) return false
        if (boot == previous && grantedHere(run)) return true
        if (runCatching { permit(context).readText() }.getOrNull() != run) return false
        if (boot == previous) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
            val exit = runCatching { context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull() }.getOrNull()
            val previousTicket = prefs.getString(LAST_TICKET, null) ?: return false
            if (!mayRecoverExit(previousTicket, exit?.reason, exit?.processStateSummary)) return false
        } else {
            if (boot <= previous || !SyncContinuity.isEnabled(context) || prefs.getString(SHUTDOWN, null) != run)
                return false
        }
        val nextTicket = UUID.randomUUID().toString()
        if (!prefs.edit().putInt(BOOT, boot).remove(SHUTDOWN).putString(LAST_TICKET, nextTicket).commit()) return false
        granted = run
        tagProcess(context, nextTicket)
        return true
    }

    internal fun mayRecoverExit(ticket: String, reason: Int?, summary: ByteArray?): Boolean =
        reason == ApplicationExitInfo.REASON_LOW_MEMORY && summary?.contentEquals(ticket.toByteArray()) == true

    private fun tagProcess(context: Context, ticket: String?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            runCatching { context.getSystemService(ActivityManager::class.java).setProcessStateSummary(ticket?.toByteArray()) }
    }
}
