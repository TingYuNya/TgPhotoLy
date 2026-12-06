package com.local.tgphotosync

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.PersistableBundle

internal object HomeAppearance {
    enum class Result { REQUESTED, UPDATED, UNSUPPORTED, FAILED }

    val icons = listOf(R.drawable.custom_icon_flag, R.drawable.custom_icon_blue, R.drawable.custom_icon_pink)
    private const val SHORTCUT = "customized_home"
    private const val BRAND = "TgPhotoLy"
    private val allowedName = Regex("[\\p{L}\\p{M}\\p{Nd} _-]*")

    fun nameError(context: Context, nickname: String): String? {
        val name = nickname.trim(' ')
        return when {
            name.codePointCount(0, name.length) > 12 -> context.getString(R.string.shortcut_name_long)
            !allowedName.matches(name) -> context.getString(R.string.shortcut_name_format)
            else -> null
        }
    }

    fun label(nickname: String): String = nickname.trim(' ').let { if (it.isEmpty()) BRAND else "$BRAND · $it" }

    fun load(context: Context): Pair<String, Int>? {
        val manager = context.getSystemService(ShortcutManager::class.java)
        val saved = try {
            manager?.pinnedShortcuts?.firstOrNull { it.id == SHORTCUT }?.extras
        } catch (_: IllegalStateException) {
            null
        } catch (_: SecurityException) {
            null
        } ?: return null
        val nickname = saved.getString("nickname").orEmpty().takeIf { nameError(context, it) == null }.orEmpty()
        val icon = saved.getInt("icon").takeIf { it in icons.indices } ?: 0
        return nickname to icon
    }

    fun apply(context: Context, nickname: String, iconIndex: Int, pinOnCurrentLauncher: Boolean = false): Result {
        if (nameError(context, nickname) != null || iconIndex !in icons.indices) return Result.FAILED
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return Result.UNSUPPORTED
        val name = nickname.trim(' ')
        val intent = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_OPEN_HOME, true)
        val info = ShortcutInfo.Builder(context, SHORTCUT)
            .setActivity(ComponentName(context, MainActivity::class.java))
            .setShortLabel(label(name))
            .setIcon(Icon.createWithResource(context, icons[iconIndex]))
            .setIntent(intent)
            .setExtras(PersistableBundle().apply { putString("nickname", name); putInt("icon", iconIndex) })
            .build()
        return try {
            when {
                !pinOnCurrentLauncher && manager.pinnedShortcuts.any { it.id == SHORTCUT } ->
                    if (manager.updateShortcuts(listOf(info))) Result.UPDATED else Result.FAILED
                !manager.isRequestPinShortcutSupported -> Result.UNSUPPORTED
                manager.requestPinShortcut(info, null) -> Result.REQUESTED
                else -> Result.FAILED
            }
        } catch (_: IllegalStateException) {
            Result.FAILED
        } catch (_: SecurityException) {
            Result.FAILED
        }
    }
}
