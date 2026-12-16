package com.local.tgphotosync

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate

class TgPhotoLyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppCompatDelegate.setDefaultNightMode(Appearance.current(this).nightMode)
        Thread({
            releaseRetiredFolderAccess(this)
            removeRetiredProviderSettings(this)
        }, "retired-settings-cleanup").start()
    }
}

internal enum class Appearance(@StringRes val label: Int, val nightMode: Int, @DrawableRes val icon: Int) {
    FLAG(R.string.theme_flag, AppCompatDelegate.MODE_NIGHT_NO, R.drawable.ic_theme_palette),
    LIGHT(R.string.theme_light, AppCompatDelegate.MODE_NIGHT_NO, R.drawable.ic_theme_light),
    DARK(R.string.theme_dark, AppCompatDelegate.MODE_NIGHT_YES, R.drawable.ic_theme_dark);

    val next: Appearance get() = entries[(ordinal + 1) % entries.size]

    fun select(activity: AppCompatActivity) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY, name).apply()
        val currentNight = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val targetNight = when (this) {
            FLAG, LIGHT -> Configuration.UI_MODE_NIGHT_NO
            DARK -> Configuration.UI_MODE_NIGHT_YES
        }
        AppCompatDelegate.setDefaultNightMode(nightMode)
        // 明暗未变（例如 蓝粉白 <-> 浅色）时 AppCompat 不会重建窗口，需要手动重建以刷新主题覆盖和底图。
        if (currentNight == targetNight) activity.recreate()
    }

    companion object {
        private const val PREFS = "appearance"
        private const val KEY = "palette"

        fun current(context: Context): Appearance {
            val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            return entries.firstOrNull { it.name == saved } ?: FLAG
        }

        fun applyThemeOverlay(activity: AppCompatActivity) {
            if (current(activity) == FLAG) {
                activity.theme.applyStyle(R.style.ThemeOverlay_TgPhotoLy_Flag, true)
            }
        }
    }
}
