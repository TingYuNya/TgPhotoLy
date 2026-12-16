/*
 * Copyright (C) 2026 TingYuNya
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.local.tgphotosync

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.util.Locale

data class OemKeepAliveGuide(
    val brandLabel: String,
    val romLabel: String,
    val steps: List<String>,
    val liveCapsuleNote: String,
    val hasAutoStartIntent: Boolean,
    val hasBackgroundIntent: Boolean
)

object OemBackgroundGuide {
    private enum class OemFamily {
        XIAOMI,
        HUAWEI,
        HONOR,
        OPPO,
        VIVO,
        SAMSUNG,
        MEIZU,
        STOCK
    }

    private fun detectFamily(): OemFamily {
        val manufacturer = Build.MANUFACTURER.orEmpty().trim().lowercase(Locale.ROOT)
        val brand = Build.BRAND.orEmpty().trim().lowercase(Locale.ROOT)
        val combined = "$manufacturer $brand"
        return when {
            manufacturer in setOf("xiaomi", "redmi", "poco", "blackshark") ||
                brand in setOf("xiaomi", "redmi", "poco", "blackshark") -> OemFamily.XIAOMI
            manufacturer == "honor" || brand == "honor" -> OemFamily.HONOR
            manufacturer == "huawei" || brand == "huawei" -> OemFamily.HUAWEI
            manufacturer in setOf("oppo", "oneplus", "realme") ||
                brand in setOf("oppo", "oneplus", "realme") -> OemFamily.OPPO
            manufacturer in setOf("vivo", "iqoo") ||
                brand in setOf("vivo", "iqoo") -> OemFamily.VIVO
            manufacturer == "samsung" || brand == "samsung" -> OemFamily.SAMSUNG
            manufacturer == "meizu" || brand == "meizu" || "flyme" in combined -> OemFamily.MEIZU
            else -> OemFamily.STOCK
        }
    }

    internal fun needsOemKeepAliveCheck(): Boolean = when (detectFamily()) {
        OemFamily.XIAOMI, OemFamily.HUAWEI, OemFamily.HONOR,
        OemFamily.OPPO, OemFamily.VIVO, OemFamily.MEIZU -> true
        OemFamily.SAMSUNG, OemFamily.STOCK -> false
    }

    fun detectGuide(context: Context): OemKeepAliveGuide {
        val family = detectFamily()
        val hasAutoStart = resolveLaunchableIntent(context, autoStartIntents(context, family)) != null
        val hasBackground = resolveLaunchableIntent(context, backgroundPolicyIntents(context, family)) != null
        return when (family) {
            OemFamily.XIAOMI -> OemKeepAliveGuide(
                brandLabel = "小米 / 红米 / POCO",
                romLabel = "HyperOS / MIUI",
                steps = listOf(
                    "在「应用详情 → 省电策略」中将 TgPhotoLy 设为「无限制」。",
                    "在「应用详情 → 自启动」中允许后台自启动，并在最近任务界面锁定本应用卡片。",
                    "保持「相册同步」通知渠道开启，避免系统在息屏后回收前台同步服务。"
                ),
                liveCapsuleNote = "已启用标准常驻进度通知，并在 Android 16+ 上自动请求实时更新胶囊（Promoted Ongoing）。HyperOS 焦点通知专属胶囊样式需厂商应用商店白名单签发，当前通过标准常驻进度通知稳定显示。",
                hasAutoStartIntent = hasAutoStart,
                hasBackgroundIntent = hasBackground
            )
            OemFamily.HUAWEI -> OemKeepAliveGuide(
                brandLabel = "华为",
                romLabel = "HarmonyOS / EMUI",
                steps = listOf(
                    "在「应用启动管理」中关闭 TgPhotoLy 的「自动管理」，改为手动并开启「允许自启动」「允许关联启动」「允许后台活动」。",
                    "在「设置 → 电池 → 电池优化」中将 TgPhotoLy 设为「不允许」。",
                    "在多任务界面下拉锁定卡片，并保持同步通知常驻显示。"
                ),
                liveCapsuleNote = "已启用标准常驻进度通知，并在 Android 16+ 上自动请求实时更新胶囊（Promoted Ongoing）。HarmonyOS / EMUI 实况窗专属接口需厂商白名单授权，当前以标准前台常驻进度通知稳定展示。",
                hasAutoStartIntent = hasAutoStart,
                hasBackgroundIntent = hasBackground
            )
            OemFamily.HONOR -> OemKeepAliveGuide(
                brandLabel = "荣耀",
                romLabel = "MagicOS",
                steps = listOf(
                    "在「应用启动管理」中关闭 TgPhotoLy 的「自动管理」，手动打开「允许自启动」「允许关联启动」「允许后台活动」。",
                    "在「设置 → 电池 → 电池优化」中将 TgPhotoLy 设为「不允许」。",
                    "在多任务界面下拉锁定卡片，并保持同步通知权限开启。"
                ),
                liveCapsuleNote = "已启用标准常驻进度通知，并在 Android 16+ 上自动请求实时更新胶囊（Promoted Ongoing）。MagicOS 灵动胶囊专属富卡片接口需厂商商店白名单授权，当前以标准前台常驻进度通知稳定展示。",
                hasAutoStartIntent = hasAutoStart,
                hasBackgroundIntent = hasBackground
            )
            OemFamily.OPPO -> OemKeepAliveGuide(
                brandLabel = "OPPO / 一加 / 真我",
                romLabel = "ColorOS / OxygenOS",
                steps = listOf(
                    "在「应用管理 → TgPhotoLy → 耗电管理」中开启「允许完全后台行为」与「允许应用自启动」。",
                    "在最近任务界面点击卡片右上角菜单将 TgPhotoLy「锁定」，避免一键清理结束同步。",
                    "保持「相册同步」通知常驻开启，确保锁屏期间持续备份。"
                ),
                liveCapsuleNote = "已启用标准常驻进度通知，并在 Android 16+ 上自动请求实时更新胶囊（Promoted Ongoing）。ColorOS 流体云专属胶囊格式需开放平台白名单签约，当前通过标准常驻进度通知稳定展示。",
                hasAutoStartIntent = hasAutoStart,
                hasBackgroundIntent = hasBackground
            )
            OemFamily.VIVO -> OemKeepAliveGuide(
                brandLabel = "vivo / iQOO",
                romLabel = "OriginOS / FuntouchOS",
                steps = listOf(
                    "在「i 管家 → 应用管理 → 权限管理 → 自启动」中允许 TgPhotoLy 自启动。",
                    "在「设置 → 电池 → 后台耗电管理」中将 TgPhotoLy 设为「允许后台高耗电」。",
                    "在最近任务界面下滑锁定应用卡片，并保持同步通知开启。"
                ),
                liveCapsuleNote = "已启用标准常驻进度通知，并在 Android 16+ 上自动请求实时更新胶囊（Promoted Ongoing）。OriginOS 原子岛专属富样式接口需厂商白名单授权，当前通过标准常驻进度通知稳定展示。",
                hasAutoStartIntent = hasAutoStart,
                hasBackgroundIntent = hasBackground
            )
            OemFamily.SAMSUNG -> OemKeepAliveGuide(
                brandLabel = "三星",
                romLabel = "One UI",
                steps = listOf(
                    "在「应用信息 → 电池」中将 TgPhotoLy 设为「不受限制」。",
                    "在「设置 → 电池 → 后台使用限制 → 从不自动休眠的应用」中添加 TgPhotoLy。",
                    "保持同步通知开启，避免 One UI 深度休眠中断后台上传。"
                ),
                liveCapsuleNote = "已启用标准常驻进度通知，并在 Android 16+ / One UI 新版上自动请求系统实时更新胶囊（Promoted Ongoing）；旧版本系统以常驻进度通知展示。",
                hasAutoStartIntent = hasAutoStart,
                hasBackgroundIntent = hasBackground
            )
            OemFamily.MEIZU -> OemKeepAliveGuide(
                brandLabel = "魅族",
                romLabel = "Flyme",
                steps = listOf(
                    "在「手机管家 → 权限管理 → 后台管理」中将 TgPhotoLy 设为「允许后台运行」。",
                    "在「应用详情 → 电池」中关闭省电限制，并允许同步通知常驻。",
                    "如需重启后自动续传，请同时开启 TgPhotoLy 自启动权限。"
                ),
                liveCapsuleNote = "已启用标准常驻进度通知，并在 Android 16+ 上自动请求实时更新胶囊（Promoted Ongoing）。Flyme 实况胶囊专属接口需厂商白名单授权，当前通过标准前台进度通知稳定展示。",
                hasAutoStartIntent = hasAutoStart,
                hasBackgroundIntent = hasBackground
            )
            OemFamily.STOCK -> {
                val rawManufacturer = Build.MANUFACTURER.orEmpty().trim()
                val label = when {
                    rawManufacturer.equals("google", ignoreCase = true) -> "Google Pixel / Android"
                    rawManufacturer.isBlank() || rawManufacturer.equals("unknown", ignoreCase = true) -> "标准 Android"
                    else -> "$rawManufacturer / Android"
                }
                OemKeepAliveGuide(
                    brandLabel = label,
                    romLabel = "原生 / 标准 Android",
                    steps = listOf(
                        "在「应用信息 → 电池」中将 TgPhotoLy 设为「不受限制（忽略电池优化）」。",
                        "在「应用信息 → 通知」中保持「相册同步」通知渠道开启，避免省电模式限制后台。",
                        "若启用了流量节省程序，请允许 TgPhotoLy 在后台无限制使用网络。"
                    ),
                    liveCapsuleNote = "已启用标准常驻进度通知，并在 Android 16+（API 36+）上自动请求系统实时更新胶囊（Live Updates / Promoted Ongoing），兼容低版本系统常驻进度通知。",
                    hasAutoStartIntent = hasAutoStart,
                    hasBackgroundIntent = hasBackground
                )
            }
        }
    }

    fun openAutoStartSettings(context: Context): Boolean {
        val candidates = autoStartIntents(context, detectFamily()) + appDetailsIntent(context)
        return launchFirstAvailable(context, candidates)
    }

    fun openBackgroundPolicySettings(context: Context): Boolean {
        val candidates = backgroundPolicyIntents(context, detectFamily()) +
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) +
            appDetailsIntent(context)
        return launchFirstAvailable(context, candidates)
    }

    fun openBatteryOptimizationSettings(context: Context): Boolean {
        val candidates = listOf(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            appDetailsIntent(context)
        )
        return launchFirstAvailable(context, candidates)
    }

    fun openNotificationSettings(context: Context): Boolean {
        val access = BackgroundAccessState.read(context)
        val appNotifications = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        val channelNotifications = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(
                Settings.EXTRA_CHANNEL_ID,
                if (access.reminderChannelDisabled) BackgroundAccessReminder.CHANNEL else SyncService.CHANNEL
            )
        val candidates = when {
            access.notificationStatus == SyncContinuity.NotificationStatus.APP_DISABLED ||
                (access.notificationStatus == SyncContinuity.NotificationStatus.CHANNEL_DISABLED &&
                    access.reminderChannelDisabled) ->
                listOf(appNotifications, appDetailsIntent(context))
            access.reminderChannelDisabled ||
                access.notificationStatus == SyncContinuity.NotificationStatus.READY ||
                access.notificationStatus == SyncContinuity.NotificationStatus.CHANNEL_DISABLED ->
                listOf(channelNotifications, appNotifications, appDetailsIntent(context))
            else -> listOf(appNotifications, appDetailsIntent(context))
        }
        return launchFirstAvailable(context, candidates)
    }

    private fun autoStartIntents(context: Context, family: OemFamily): List<Intent> = when (family) {
        OemFamily.XIAOMI -> listOf(
            explicit("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            explicit("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
                .putExtra("extra_pkgname", context.packageName)
        )
        OemFamily.HONOR -> listOf(
            explicit("com.hihonor.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            explicit("com.hihonor.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"),
            explicit("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
        )
        OemFamily.HUAWEI -> listOf(
            explicit("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            explicit("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"),
            explicit("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity")
        )
        OemFamily.OPPO -> listOf(
            explicit("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"),
            explicit("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            explicit("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
            explicit("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
            explicit("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity")
        )
        OemFamily.VIVO -> listOf(
            explicit("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            explicit("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            explicit("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager")
        )
        OemFamily.MEIZU -> listOf(
            explicit("com.meizu.safe", "com.meizu.safe.permission.SmartBGActivity"),
            explicit("com.meizu.safe", "com.meizu.safe.permission.PermissionMainActivity")
        )
        OemFamily.SAMSUNG, OemFamily.STOCK -> emptyList()
    }

    private fun backgroundPolicyIntents(context: Context, family: OemFamily): List<Intent> = when (family) {
        OemFamily.XIAOMI -> listOf(
            explicit("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
                .putExtra("package_name", context.packageName)
                .putExtra("package_label", context.getString(R.string.app_name)),
            explicit("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsContainerManagementActivity"),
            explicit("com.miui.securitycenter", "com.miui.powercenter.PowerSettings")
        )
        OemFamily.HONOR -> listOf(
            explicit("com.hihonor.systemmanager", "com.huawei.systemmanager.power.ui.HwPowerManagerActivity"),
            explicit("com.huawei.systemmanager", "com.huawei.systemmanager.power.ui.HwPowerManagerActivity")
        )
        OemFamily.HUAWEI -> listOf(
            explicit("com.huawei.systemmanager", "com.huawei.systemmanager.power.ui.HwPowerManagerActivity"),
            explicit("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.bootstart.BootStartActivity")
        )
        OemFamily.OPPO -> listOf(
            explicit("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"),
            explicit("com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity")
        )
        OemFamily.VIVO -> listOf(
            explicit("com.vivo.abe", "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity"),
            explicit("com.iqoo.powersaving", "com.iqoo.powersaving.PowerSavingManagerActivity")
        )
        OemFamily.SAMSUNG -> listOf(
            explicit("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
            explicit("com.samsung.android.sm_cn", "com.samsung.android.sm.battery.ui.BatteryActivity"),
            explicit("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity")
        )
        OemFamily.MEIZU -> listOf(
            explicit("com.meizu.safe", "com.meizu.safe.powerui.PowerAppPermissionActivity"),
            explicit("com.meizu.safe", "com.meizu.safe.permission.SmartBGActivity")
        )
        OemFamily.STOCK -> emptyList()
    }

    private fun explicit(pkg: String, cls: String): Intent =
        Intent().setComponent(ComponentName(pkg, cls))

    private fun appDetailsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))

    @Suppress("DEPRECATION")
    private fun resolveActivityCompat(pm: PackageManager, intent: Intent): ResolveInfo? = runCatching {
        if (Build.VERSION.SDK_INT >= 33) {
            pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
        } else {
            pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }
    }.getOrNull()

    private fun resolveLaunchableIntent(context: Context, intents: List<Intent>): Intent? {
        val pm = context.packageManager
        for (intent in intents) {
            val resolved = resolveActivityCompat(pm, intent) ?: continue
            if (resolved.activityInfo?.exported == true) {
                return intent
            }
        }
        return null
    }

    private fun launchFirstAvailable(context: Context, intents: List<Intent>): Boolean {
        val pm = context.packageManager
        for (candidate in intents) {
            val resolved = resolveActivityCompat(pm, candidate) ?: continue
            if (resolved.activityInfo?.exported == false) continue
            val prepared = Intent(candidate).apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val started = runCatching {
                context.startActivity(prepared)
                true
            }.getOrDefault(false)
            if (started) return true
        }
        return false
    }
}
