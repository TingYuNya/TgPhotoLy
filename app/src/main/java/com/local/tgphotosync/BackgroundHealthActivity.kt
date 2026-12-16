package com.local.tgphotosync

import android.Manifest
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

internal class BackgroundHealthActivity : AppCompatActivity() {
    private enum class HealthStatus(
        @DrawableRes val icon: Int,
        @ColorRes val surface: Int,
        @ColorRes val textColor: Int
    ) {
        READY(R.drawable.ic_background_health_ready, R.color.health_ready_surface, R.color.health_ready_text),
        BLOCKED(R.drawable.ic_background_health_blocked, R.color.health_blocked_surface, R.color.health_check_text),
        CHECK(R.drawable.ic_background_health_check, R.color.health_check_surface, R.color.health_check_text)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val exitHistoryWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TgPhotoLy-exit-history").apply { isDaemon = true }
    }
    private lateinit var syncStatus: TextView
    private lateinit var bootStatus: TextView
    private lateinit var lastExitStatus: TextView
    private lateinit var mediaStatus: TextView
    private lateinit var notificationsStatus: TextView
    private lateinit var reminderStatus: TextView
    private lateinit var batteryStatus: TextView
    private lateinit var restrictionStatus: TextView
    private lateinit var powerSaverStatus: TextView
    private lateinit var networkStatus: TextView
    private lateinit var btnDataSaver: View

    private val refresh = object : Runnable {
        override fun run() {
            renderHealth()
            handler.postDelayed(this, 1_500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Appearance.applyThemeOverlay(this)
        setContentView(R.layout.activity_background_health)
        GlassWindowHelper.enableEdgeToEdge(this)
        bindPageNavigation(R.id.btnBackgroundHealthBack, R.id.backgroundHealthScrollContent)

        syncStatus = findViewById(R.id.backgroundHealthSyncState)
        bootStatus = findViewById(R.id.backgroundHealthBootState)
        lastExitStatus = findViewById(R.id.backgroundHealthLastExit)
        mediaStatus = findViewById(R.id.backgroundHealthMediaState)
        notificationsStatus = findViewById(R.id.backgroundHealthNotificationState)
        reminderStatus = findViewById(R.id.backgroundHealthReminderState)
        batteryStatus = findViewById(R.id.backgroundHealthBatteryState)
        restrictionStatus = findViewById(R.id.backgroundHealthRestrictionState)
        powerSaverStatus = findViewById(R.id.backgroundHealthPowerSaverState)
        networkStatus = findViewById(R.id.backgroundHealthNetworkState)
        btnDataSaver = findViewById(R.id.btnBackgroundHealthDataSaver)
        lastExitStatus.isVisible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        bindMultiOemGuide()
        findViewById<View>(R.id.backgroundHealthRedmiCard).isVisible = false
        SyncContinuity.ensureSyncNotificationChannel(this)

        findViewById<View>(R.id.btnBackgroundHealthMedia).setOnClickListener { openSettings(appDetails()) }
        findViewById<View>(R.id.btnBackgroundHealthNotifications).setOnClickListener { openNotificationSettings() }
        findViewById<View>(R.id.btnBackgroundHealthBattery).setOnClickListener {
            openSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), appDetails())
        }
        findViewById<View>(R.id.btnBackgroundHealthNetwork).setOnClickListener {
            val wireless = Intent(Settings.ACTION_WIRELESS_SETTINGS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                openSettings(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY), wireless)
            } else openSettings(wireless)
        }
        btnDataSaver.setOnClickListener {
            openSettings(Intent(Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS, appUri()), appDetails())
        }
        findViewById<View>(R.id.btnBackgroundHealthRedmi).setOnClickListener { openSettings(appDetails()) }
    }

    private fun bindMultiOemGuide() {
        val guide = OemBackgroundGuide.detectGuide(this)
        findViewById<TextView>(R.id.tvOemBrandPill).text = guide.brandLabel
        findViewById<TextView>(R.id.tvOemRomLabel).text = guide.romLabel
        findViewById<TextView>(R.id.tvOemStepsChecklist).text = guide.steps
            .mapIndexed { idx, step -> "${idx + 1}. $step" }
            .joinToString("\n")
        findViewById<TextView>(R.id.tvOemLiveCapsuleNote).text = guide.liveCapsuleNote

        val btnAutoStart = findViewById<View>(R.id.btnOemAutoStart)
        btnAutoStart.isVisible = guide.hasAutoStartIntent
        btnAutoStart.setOnClickListener {
            if (!OemBackgroundGuide.openAutoStartSettings(this)) {
                Toast.makeText(this, R.string.background_health_settings_unavailable, Toast.LENGTH_LONG).show()
            }
        }
        val btnBgPolicy = findViewById<View>(R.id.btnOemBackgroundPolicy)
        btnBgPolicy.isVisible = guide.hasBackgroundIntent
        btnBgPolicy.setOnClickListener {
            if (!OemBackgroundGuide.openBackgroundPolicySettings(this)) {
                Toast.makeText(this, R.string.background_health_settings_unavailable, Toast.LENGTH_LONG).show()
            }
        }
        findViewById<View>(R.id.btnOemBattery).setOnClickListener {
            if (!OemBackgroundGuide.openBatteryOptimizationSettings(this)) {
                Toast.makeText(this, R.string.background_health_settings_unavailable, Toast.LENGTH_LONG).show()
            }
        }
        findViewById<View>(R.id.btnOemNotifications).setOnClickListener {
            if (!OemBackgroundGuide.openNotificationSettings(this)) {
                openNotificationSettings()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        BackgroundAccessReminder.check(this)
        handler.post(refresh)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            exitHistoryWorker.execute {
                val status = describeLastExit()
                runOnUiThread { if (!isFinishing && !isDestroyed) lastExitStatus.update(status) }
            }
        }
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onDestroy() {
        exitHistoryWorker.shutdownNow()
        super.onDestroy()
    }

    private fun renderHealth() {
        val snapshot = SyncService.snapshot
        val access = BackgroundAccessState.read(this)
        syncStatus.update(
            if (snapshot.running) getString(R.string.background_health_sync_running, snapshot.status)
            else getString(R.string.background_health_sync_stopped)
        )
        val hasAnyConfig = snapshot.running ||
            runCatching { ForwardingRoutes.activeConfig(this) }.isSuccess ||
            runCatching { RealtimeSyncSettings.activeConfig(this) }.isSuccess
        when {
            !access.resumeEnabled -> bootStatus.updateStatus(HealthStatus.CHECK, R.string.background_resume_off)
            !hasAnyConfig -> bootStatus.updateStatus(HealthStatus.CHECK, R.string.background_resume_needs_config)
            !access.fullMedia -> bootStatus.updateStatus(HealthStatus.BLOCKED, R.string.background_resume_needs_media)
            access.notificationStatus == SyncContinuity.NotificationStatus.UNAVAILABLE ->
                bootStatus.updateStatus(HealthStatus.CHECK, R.string.background_health_notification_unavailable)
            access.notificationStatus != SyncContinuity.NotificationStatus.READY ->
                bootStatus.updateStatus(HealthStatus.BLOCKED, R.string.background_resume_needs_notification)
            access.backgroundRestricted == true ->
                bootStatus.updateStatus(HealthStatus.BLOCKED, R.string.background_health_boot_restricted)
            snapshot.running && SyncContinuity.wasArmed(this) ->
                bootStatus.updateStatus(HealthStatus.READY, R.string.background_health_boot_ready)
            snapshot.running -> bootStatus.updateStatus(HealthStatus.CHECK, R.string.background_resume_unavailable)
            SyncContinuity.hasDeferredBoot(this) -> bootStatus.updateStatus(HealthStatus.CHECK, R.string.background_resume_deferred)
            else -> bootStatus.updateStatus(HealthStatus.CHECK, R.string.background_resume_waiting)
        }
        renderMediaAccess(access.fullMedia)
        when (access.notificationStatus) {
            SyncContinuity.NotificationStatus.READY ->
                notificationsStatus.updateStatus(HealthStatus.READY, R.string.background_health_notification_ready)
            SyncContinuity.NotificationStatus.APP_DISABLED ->
                notificationsStatus.updateStatus(HealthStatus.BLOCKED, R.string.background_health_notification_app_blocked)
            SyncContinuity.NotificationStatus.CHANNEL_DISABLED ->
                notificationsStatus.updateStatus(HealthStatus.BLOCKED, R.string.background_health_notification_channel_blocked)
            SyncContinuity.NotificationStatus.UNAVAILABLE ->
                notificationsStatus.updateStatus(HealthStatus.CHECK, R.string.background_health_notification_unavailable)
        }
        reminderStatus.isVisible = access.reminderChannelDisabled
        if (access.reminderChannelDisabled) {
            reminderStatus.updateStatus(HealthStatus.BLOCKED, R.string.background_access_reminder_channel_disabled)
        }
        renderBattery(access)
        renderNetwork()
    }

    private fun renderMediaAccess(fullMedia: Boolean) {
        if (fullMedia) {
            mediaStatus.updateStatus(HealthStatus.READY, R.string.background_health_media_ready)
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            mediaStatus.updateStatus(HealthStatus.BLOCKED, R.string.background_health_media_missing_storage)
            return
        }
        val photos = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) ==
            PackageManager.PERMISSION_GRANTED
        val videos = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) ==
            PackageManager.PERMISSION_GRANTED
        when {
            photos && !videos ->
                mediaStatus.updateStatus(HealthStatus.CHECK, R.string.background_health_media_missing_videos)
            videos && !photos ->
                mediaStatus.updateStatus(HealthStatus.CHECK, R.string.background_health_media_missing_photos)
            MainActivity.hasPartialMediaAccess(this) ->
                mediaStatus.updateStatus(HealthStatus.CHECK, R.string.background_health_media_partial)
            else -> mediaStatus.updateStatus(HealthStatus.BLOCKED, R.string.background_health_media_missing)
        }
    }

    private fun renderBattery(access: BackgroundAccessState) {
        when (access.batteryExempt) {
            true -> batteryStatus.updateStatus(HealthStatus.READY, R.string.background_health_battery_exempt)
            false -> batteryStatus.updateStatus(HealthStatus.CHECK, R.string.background_health_battery_optimized)
            null -> batteryStatus.updateStatus(HealthStatus.CHECK, R.string.background_health_battery_unknown)
        }
        when (access.backgroundRestricted) {
            true -> restrictionStatus.updateStatus(HealthStatus.BLOCKED, R.string.background_health_battery_restricted)
            false -> restrictionStatus.updateStatus(HealthStatus.READY, R.string.background_health_battery_not_restricted)
            null -> restrictionStatus.updateStatus(HealthStatus.CHECK, R.string.background_health_battery_restriction_unknown)
        }
        powerSaverStatus.update(getString(when (access.powerSaving) {
            true -> R.string.background_health_saver_on
            false -> R.string.background_health_saver_off
            null -> R.string.background_health_saver_unknown
        }))
    }

    private fun renderNetwork() {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        try {
            val active = connectivity?.activeNetwork
            val features = active?.let { connectivity.getNetworkCapabilities(it) }
            val status = when {
                connectivity == null -> R.string.background_health_network_unknown
                active == null -> R.string.background_health_network_offline
                features?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true ->
                    R.string.background_health_network_ready
                else -> R.string.background_health_network_unvalidated
            }
            val dataSaver = connectivity?.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
            btnDataSaver.isVisible = dataSaver
            val message = getString(status)
            networkStatus.update(if (dataSaver) message + "\n" + getString(R.string.background_health_data_saver) else message)
        } catch (_: SecurityException) {
            btnDataSaver.isVisible = false
            networkStatus.update(getString(R.string.background_health_network_unknown))
        }
    }

    private companion object {
        const val REASON_PACKAGE_UPDATED = 16
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun describeLastExit(): String {
        val info = try {
            getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(packageName, 0, 1)?.firstOrNull()
        } catch (_: SecurityException) {
            null
        } ?: return getString(R.string.background_health_exit_unknown)
        val reason = when (info.reason) {
            ApplicationExitInfo.REASON_USER_REQUESTED -> R.string.background_health_exit_user
            ApplicationExitInfo.REASON_LOW_MEMORY -> R.string.background_health_exit_memory
            ApplicationExitInfo.REASON_ANR -> R.string.background_health_exit_anr
            ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE ->
                R.string.background_health_exit_crash
            // 以下几种常见原因也翻译成大白话，避免只显示看不懂的数字代码。
            ApplicationExitInfo.REASON_EXIT_SELF -> R.string.background_health_exit_self
            ApplicationExitInfo.REASON_USER_STOPPED -> R.string.background_health_exit_stopped
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> R.string.background_health_exit_permission
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> R.string.background_health_exit_resource
            ApplicationExitInfo.REASON_FREEZER -> R.string.background_health_exit_freezer
            // REASON_PACKAGE_UPDATED（16）是 Android 14 新增的常量，这里直接用数值以兼容旧版系统。
            REASON_PACKAGE_UPDATED -> R.string.background_health_exit_updated
            else -> null
        }
        val reasonText = reason?.let(::getString) ?: getString(R.string.background_health_exit_other, info.reason)
        val whenText = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(info.timestamp))
        return getString(R.string.background_health_exit_format, reasonText, whenText)
    }

    private fun openNotificationSettings() {
        val access = BackgroundAccessState.read(this)
        val appNotifications = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        val channelNotifications = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, if (access.reminderChannelDisabled) BackgroundAccessReminder.CHANNEL
                else SyncService.CHANNEL)
        when {
            access.notificationStatus == SyncContinuity.NotificationStatus.APP_DISABLED ||
                (access.notificationStatus == SyncContinuity.NotificationStatus.CHANNEL_DISABLED && access.reminderChannelDisabled) ->
                openSettings(appNotifications, appDetails())
            access.reminderChannelDisabled || access.notificationStatus == SyncContinuity.NotificationStatus.READY ||
                access.notificationStatus == SyncContinuity.NotificationStatus.CHANNEL_DISABLED ->
                openSettings(channelNotifications, appNotifications, appDetails())
            else -> openSettings(appNotifications, appDetails())
        }
    }

    private fun appUri(): Uri = Uri.fromParts("package", packageName, null)
    private fun appDetails(): Intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, appUri())

    private fun openSettings(vararg intents: Intent) {
        for (intent in intents) {
            try {
                startActivity(intent)
                return
            } catch (_: ActivityNotFoundException) {
                // 部分厂商系统没有这一入口，继续尝试公开的备选入口。
            } catch (_: SecurityException) { }
        }
        Toast.makeText(this, R.string.background_health_settings_unavailable, Toast.LENGTH_LONG).show()
    }

    private fun TextView.update(value: String) {
        if (text.toString() != value) text = value
    }

    private fun TextView.updateStatus(status: HealthStatus, @StringRes message: Int) {
        update(context.getString(message))
        if (tag == status) return
        tag = status
        background = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, status.surface))
            cornerRadius = resources.getDimension(R.dimen.ui_tag_radius)
        }
        setTextColor(ContextCompat.getColor(context, status.textColor))
        setCompoundDrawablesRelativeWithIntrinsicBounds(status.icon, 0, 0, 0)
    }
}
