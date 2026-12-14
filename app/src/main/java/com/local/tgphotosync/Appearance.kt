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
    LIGHT(R.string.theme_light, AppCompatDelegate.MODE_NIGHT_NO, R.drawable.ic_theme_light),
    DARK(R.string.theme_dark, AppCompatDelegate.MODE_NIGHT_YES, R.drawable.ic_theme_dark),
    FLAG(R.string.theme_flag, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, R.drawable.ic_theme_palette);

    val next: Appearance get() = entries[(ordinal + 1) % entries.size]

    fun select(activity: AppCompatActivity) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY, name).apply()
        val currentNight = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val targetNight = when (this) {
            LIGHT -> Configuration.UI_MODE_NIGHT_NO
            DARK -> Configuration.UI_MODE_NIGHT_YES
            FLAG -> activity.applicationContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        }
        AppCompatDelegate.setDefaultNightMode(nightMode)
        // 明暗未变时 AppCompat 不会重建窗口，但旗帜底图和卡片仍需重新加载。
        if (currentNight == targetNight) activity.recreate()
    }

    companion object {
        private const val PREFS = "appearance"
        private const val KEY = "palette"
        fun current(context: Context): Appearance {
            val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            return entries.firstOrNull { it.name == saved } ?: FLAG
        }
    }
}
