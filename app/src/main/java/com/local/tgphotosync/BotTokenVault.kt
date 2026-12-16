package com.local.tgphotosync

import android.content.Context
import android.os.UserManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.InvalidAlgorithmParameterException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.IllegalBlockSizeException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 机器人令牌及其他敏感配置在 SharedPreferences 中只保存 Android Keystore 加密后的密文。
 * 旧版明文仍可读取，由调用方在首次读取时改写为密文。
 */
internal object BotTokenVault {
    const val DEFAULT_PURPOSE = "tgphotoly:telegram-bot-token"

    private const val PREFIX = "tgv1:"
    private const val ALIAS = "tgphotoly_bot_token_v1"
    private const val KEY_STORE = "AndroidKeyStore"
    private const val CIPHER = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val GCM_TAG_BYTES = 16

    sealed interface OpenResult {
        data class Plain(val value: String) : OpenResult
        data object Empty : OpenResult
        data object Unavailable : OpenResult
    }

    class VaultUnavailable : Exception("无法使用 Android 安全存储，请在手机解锁后重试。")

    fun isSealed(stored: String?): Boolean = stored?.startsWith(PREFIX) == true

    /** 空字符串表示未设置，保持为空，不加密。 */
    @Throws(VaultUnavailable::class)
    fun seal(context: Context, plain: String, purpose: String = DEFAULT_PURPOSE): String {
        if (plain.isEmpty()) return ""
        if (!isUserUnlocked(context)) throw VaultUnavailable()
        return try {
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            cipher.updateAAD(purpose.toByteArray(Charsets.UTF_8))
            val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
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

    /**
     * 区分「确实为空或永久损坏」与「Keystore 暂不可用」：
     * - [OpenResult.Plain]：解密成功或旧版明文。
     * - [OpenResult.Empty]：未设置、格式损坏或密钥已被永久清除。
     * - [OpenResult.Unavailable]：设备未解锁或 Keystore 暂时不可用，调用方必须保持原状、不得覆盖或清空数据。
     */
    fun openDetailed(
        context: Context,
        raw: String?,
        purpose: String = DEFAULT_PURPOSE,
        allowLegacyDefaultPurpose: Boolean = false
    ): OpenResult {
        if (raw.isNullOrEmpty()) return OpenResult.Empty
        if (!isSealed(raw)) return OpenResult.Plain(raw)
        val decoded = try {
            Base64.decode(raw.substring(PREFIX.length), Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            return OpenResult.Empty
        }
        if (decoded.size <= IV_BYTES + GCM_TAG_BYTES) return OpenResult.Empty
        if (!isUserUnlocked(context)) return OpenResult.Unavailable
        val key = try {
            keyStore().getKey(ALIAS, null) as? SecretKey
        } catch (_: KeyPermanentlyInvalidatedException) {
            return OpenResult.Empty
        } catch (_: UnrecoverableKeyException) {
            return OpenResult.Unavailable
        } catch (_: GeneralSecurityException) {
            return OpenResult.Unavailable
        } catch (_: IOException) {
            return OpenResult.Unavailable
        } catch (_: RuntimeException) {
            return OpenResult.Unavailable
        } ?: return OpenResult.Empty
        return decryptWithFallback(key, decoded, purpose, allowLegacyDefaultPurpose)
    }

    /** 兼容包装：返回明文；未设置、损坏或安全存储暂不可用时返回空字符串。 */
    fun open(
        context: Context,
        raw: String?,
        purpose: String = DEFAULT_PURPOSE,
        allowLegacyDefaultPurpose: Boolean = false
    ): String =
        when (val result = openDetailed(context, raw, purpose, allowLegacyDefaultPurpose)) {
            is OpenResult.Plain -> result.value
            OpenResult.Empty, OpenResult.Unavailable -> ""
        }

    private fun decryptWithFallback(
        key: SecretKey,
        decoded: ByteArray,
        purpose: String,
        allowLegacyDefaultPurpose: Boolean
    ): OpenResult {
        return try {
            OpenResult.Plain(decrypt(key, decoded, purpose))
        } catch (_: AEADBadTagException) {
            if (allowLegacyDefaultPurpose && purpose != DEFAULT_PURPOSE) {
                return try {
                    OpenResult.Plain(decrypt(key, decoded, DEFAULT_PURPOSE))
                } catch (_: AEADBadTagException) {
                    OpenResult.Empty
                } catch (_: KeyPermanentlyInvalidatedException) {
                    OpenResult.Empty
                } catch (_: BadPaddingException) {
                    OpenResult.Empty
                } catch (_: IllegalBlockSizeException) {
                    OpenResult.Empty
                } catch (_: InvalidAlgorithmParameterException) {
                    OpenResult.Empty
                } catch (_: GeneralSecurityException) {
                    OpenResult.Unavailable
                } catch (_: IOException) {
                    OpenResult.Unavailable
                } catch (_: RuntimeException) {
                    OpenResult.Unavailable
                }
            }
            OpenResult.Empty
        } catch (_: KeyPermanentlyInvalidatedException) {
            OpenResult.Empty
        } catch (_: BadPaddingException) {
            OpenResult.Empty
        } catch (_: IllegalBlockSizeException) {
            OpenResult.Empty
        } catch (_: InvalidAlgorithmParameterException) {
            OpenResult.Empty
        } catch (_: GeneralSecurityException) {
            OpenResult.Unavailable
        } catch (_: IOException) {
            OpenResult.Unavailable
        } catch (_: RuntimeException) {
            OpenResult.Unavailable
        }
    }

    private fun decrypt(key: SecretKey, decoded: ByteArray, purpose: String): String {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, decoded, 0, IV_BYTES))
        cipher.updateAAD(purpose.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(decoded, IV_BYTES, decoded.size - IV_BYTES).toString(Charsets.UTF_8)
    }

    private fun isUserUnlocked(context: Context): Boolean = try {
        context.getSystemService(UserManager::class.java)?.isUserUnlocked != false
    } catch (_: RuntimeException) {
        true
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEY_STORE).apply { load(null) }

    @Synchronized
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
