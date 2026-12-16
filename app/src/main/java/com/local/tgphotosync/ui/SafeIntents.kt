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

package com.local.tgphotosync.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.annotation.StringRes
import com.local.tgphotosync.R

/**
 * S-8: Safe activity/settings/URL launchers that catch ActivityNotFoundException & SecurityException
 * across restricted or stripped Android ROMs with explicit fallback chains and user feedback.
 */
internal object SafeIntents {
    fun startWithFallback(
        context: Context,
        vararg intents: Intent,
        @StringRes unavailableMessage: Int = R.string.settings_unavailable_toast
    ): Boolean {
        for (intent in intents) {
            try {
                context.startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
                // Continue to fallback intent.
            } catch (_: SecurityException) {
                // Continue to fallback intent.
            }
        }
        Toast.makeText(context, unavailableMessage, Toast.LENGTH_LONG).show()
        return false
    }

    fun openAppDetails(context: Context): Boolean =
        startWithFallback(context, appDetailsIntent(context))

    fun openAppNotifications(context: Context): Boolean =
        startWithFallback(
            context,
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
            appDetailsIntent(context)
        )

    fun openChannelNotifications(context: Context, channelId: String): Boolean =
        startWithFallback(
            context,
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, channelId),
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
            appDetailsIntent(context)
        )

    fun openBatteryOptimization(context: Context): Boolean =
        startWithFallback(
            context,
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            appDetailsIntent(context)
        )

    fun openExternalUrl(context: Context, url: String): Boolean =
        startWithFallback(
            context,
            Intent(Intent.ACTION_VIEW, Uri.parse(url)),
            unavailableMessage = R.string.external_link_unavailable
        )

    private fun appDetailsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
}
