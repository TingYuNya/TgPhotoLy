package com.local.tgphotosync

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 机器人令牌在 SharedPreferences 中只保存 Android Keystore 加密后的密文。
 * 旧版明文仍可读取，由 [ForwardingRoutes] 在首次读取时改写为密文。
 */
internal object BotTokenVault {
    private const val PREFIX = "tgv1:"
    private const val ALIAS = "tgphotoly_bot_token_v1"
    private const val KEY_STORE = "AndroidKeyStore"
    private const val CIPHER = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private val associatedData = "tgphotoly:telegram-bot-token".toByteArray(Charsets.UTF_8)

    class VaultUnavailable : Exception("无法使用 Android 安全存储，请在手机解锁后重试。")

    sealed interface OpenResult {
        data class Plain(val value: String) : OpenResult
        data object Empty : OpenResult
        data object Unavailable : OpenResult
    }

    fun isSealed(stored: String?): Boolean = stored?.startsWith(PREFIX) == true

    /** 空字符串表示未设置，保持为空，不加密。 */
    @Throws(VaultUnavailable::class)
    fun seal(token: String): String {
        if (token.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            cipher.updateAAD(associatedData)
            val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
            check(cipher.iv.size == IV_BYTES)
            PREFIX + Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
        } catch (_: GeneralSecurityException) {
            throw VaultUnavailable()
        } catch (_: IOException) {
            throw VaultUnavailable()
        } catch (_: RuntimeException) {
            throw VaultUnavailable()
        }
    }

    /** 区分未设置（Empty）、正常可读（Plain）与 Keystore/密文暂不可用（Unavailable），避免误把不可解密旧值当空串覆写。 */
    fun openDetailed(stored: String?): OpenResult {
        if (stored.isNullOrEmpty()) return OpenResult.Empty
        if (!isSealed(stored)) return OpenResult.Plain(stored)
        return try {
            val raw = Base64.decode(stored.substring(PREFIX.length), Base64.NO_WRAP)
            if (raw.size <= IV_BYTES) return OpenResult.Unavailable
            val key = keyStore().getKey(ALIAS, null) as? SecretKey ?: return OpenResult.Unavailable
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, raw, 0, IV_BYTES))
            cipher.updateAAD(associatedData)
            val plain = cipher.doFinal(raw, IV_BYTES, raw.size - IV_BYTES).toString(Charsets.UTF_8)
            if (plain.isEmpty()) OpenResult.Empty else OpenResult.Plain(plain)
        } catch (_: GeneralSecurityException) {
            OpenResult.Unavailable
        } catch (_: IOException) {
            OpenResult.Unavailable
        } catch (_: RuntimeException) {
            OpenResult.Unavailable
        }
    }

    /** 旧版明文原样返回。密文无法解开（密钥被系统清除或数据损坏）时返回空字符串，等待用户重新填写。 */
    fun open(stored: String?): String? {
        if (stored == null) return null
        return when (val result = openDetailed(stored)) {
            is OpenResult.Plain -> result.value
            OpenResult.Empty, OpenResult.Unavailable -> ""
        }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEY_STORE).apply { load(null) }

    private fun getOrCreateKey(): SecretKey {
        (keyStore().getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEY_STORE).run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            generateKey()
        }
    }
}
