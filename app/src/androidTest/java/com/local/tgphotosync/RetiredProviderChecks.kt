package com.local.tgphotosync

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator

internal fun checkRetiredProviderCleanup(context: Context, output: Bundle, seed: Boolean) {
    val names = listOf("tg_ai_provider", "tg_ai_provider_gemini", "tg_ai_plugin")
    val aliases = listOf("tgphotosync_ai_provider_v1", "tgphotoly_ai_gemini_v1")
    val migrations = context.getSharedPreferences("app_migrations", Context.MODE_PRIVATE)
    val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val token = "local-upgrade-fixture"
    val previous = SyncRules(includeLocation = false)
    val current = previous.copy(
        includeVideos = false, includeSource = false, excludeScreenshots = true, yearMedia = mapOf(2025 to "off")
    )

    val deadline = SystemClock.elapsedRealtime() + 10_000L
    while (!migrations.getBoolean("retired_provider_removed", false) && SystemClock.elapsedRealtime() < deadline) {
        Thread.sleep(50)
    }
    check(migrations.getBoolean("retired_provider_removed", false)) { "应用启动后未完成清理" }

    if (seed) {
        for (name in names) {
            val fixture = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            check(fixture.edit().putString("key_ciphertext", "synthetic-data").commit())
        }
        for (alias in aliases) {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build())
                generateKey()
            }
            check(keystore.containsAlias(alias))
        }
        check(ForwardingRoutes.saveBotToken(context, token, history = false))
        check(SyncRulesStore.saveIfUnchanged(context, SyncRules(), previous))
        check(SyncRulesStore.saveIfUnchanged(context, previous, current))
        // Recreate an existing saved choice on disk before the test force-stops the process.
        val syncPreferences = context.getSharedPreferences(SyncConfig.PREFS_NAME, Context.MODE_PRIVATE)
        check(syncPreferences.edit().putBoolean("gallery_require_original_attachment", true).commit())
        check(migrations.edit().remove("retired_provider_removed").commit())
        output.putString("retired_provider_fixture", "PASS")
        return
    }

    for (name in names) {
        val file = context.dataDir.resolve("shared_prefs").resolve("$name.xml")
        check(!file.exists() && !file.resolveSibling("${file.name}.bak").exists()) { "旧设置文件未删除" }
    }
    check(aliases.none(keystore::containsAlias)) { "旧密钥未删除" }
    check(ForwardingRoutes.botToken(context) == token)
    val rules = SyncRulesStore.load(context)
    check(rules == current && SyncRulesStore.previous(context) == previous)
    check(rules.allows(2024, image = true, screenshot = false))
    check(!rules.allows(2024, image = false, screenshot = false))
    check(!rules.allows(2024, image = true, screenshot = true))
    check(!rules.allows(2025, image = true, screenshot = false))
    check(GalleryAttachmentAccess.current(context).original)
    output.putString("retired_provider_settings_removed", "PASS")
    output.putString("local_rules_and_consent_restored", "PASS")
}
