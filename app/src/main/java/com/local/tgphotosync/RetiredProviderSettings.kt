package com.local.tgphotosync

import android.content.Context
import java.security.KeyStore

internal fun removeRetiredProviderSettings(context: Context) {
    val migrations = context.getSharedPreferences("app_migrations", Context.MODE_PRIVATE)
    val migration = "retired_provider_removed"
    if (migrations.getBoolean(migration, false)) return

    // Include the configurable provider used by older versions and the later Gemini provider.
    val preferences = listOf("tg_ai_provider", "tg_ai_provider_gemini", "tg_ai_plugin")
    val filesRemoved = preferences.map { name ->
        runCatching { context.deleteSharedPreferences(name) }.getOrDefault(false)
    }.all { it }
    val keysRemoved = runCatching {
        val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keystore.deleteEntry("tgphotosync_ai_provider_v1")
        keystore.deleteEntry("tgphotoly_ai_gemini_v1")
    }.isSuccess
    // Retry on the next process start if storage or Keystore was unavailable.
    if (filesRemoved && keysRemoved) migrations.edit().putBoolean(migration, true).apply()
}
