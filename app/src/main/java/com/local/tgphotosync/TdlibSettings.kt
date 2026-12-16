package com.local.tgphotosync

import android.content.Context
import android.net.Uri
import android.util.Base64
import java.io.File
import java.net.URI
import java.net.URISyntaxException
import java.security.SecureRandom
import java.util.Locale

/** 增强通道走哪条网络路线。 */
internal enum class TdlibProxyMode {
    /** 跟随「Telegram 网络」页：直连、手动 HTTP 代理或内置代理。 */
    FOLLOW_NETWORK,
    /** 使用 MTProxy。 */
    MTPROXY
}

internal data class MtProxy(val server: String, val port: Int, val secret: String)

private val apiHashRegex = Regex("[0-9a-f]{32}")
private val ipv6HostRegex = Regex("[0-9a-f:.]+")
private val hostLabelRegex = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
private val mtHexSecretRegex = Regex("(?:[0-9a-fA-F]{32}|[dD]{2}[0-9a-fA-F]{32}|[eE]{2}[0-9a-fA-F]{32}(?:[0-9a-fA-F]{2})+)")
private val mtBase64SecretRegex = Regex("[A-Za-z0-9+/_-]{22,512}={0,2}")
private val mtProxyWebHosts = setOf(
    "t.me", "www.t.me", "telegram.me", "www.telegram.me",
    "t.dog", "www.t.dog", "telegram.dog", "www.telegram.dog"
)

/**
 * 增强通道（TDLib）的设置。应用编号与密钥由用户在 my.telegram.org 申请后自己填写；
 * 密钥与机器人令牌一样用安卓安全存储加密保存，不写入安装包、不进仓库。
 */
internal object TdlibSettings {
    private const val PREFS = "tdlib_engine"
    private const val KEY_API_ID = "api_id"
    private const val KEY_API_HASH = "api_hash"
    private const val KEY_PROXY_MODE = "proxy_mode"
    private const val KEY_MT_SERVER = "mtproxy_server"
    private const val KEY_MT_PORT = "mtproxy_port"
    private const val KEY_MT_SECRET = "mtproxy_secret"
    private const val KEY_DB_KEY = "db_key"

    private const val PURPOSE_API_HASH = "tdlib-api-hash"
    private const val PURPOSE_MT_SECRET = "tdlib-mt-secret"
    private const val PURPOSE_DB_KEY = "tdlib-db-key"
    private const val DB_KEY_BYTES = 32

    internal fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun apiId(context: Context): Int = prefs(context).getInt(KEY_API_ID, 0)

    fun apiHash(context: Context): String =
        when (val opened = BotTokenVault.openDetailed(
            context,
            prefs(context).getString(KEY_API_HASH, null),
            PURPOSE_API_HASH,
            allowLegacyDefaultPurpose = true
        )) {
            is BotTokenVault.OpenResult.Plain -> opened.value
            BotTokenVault.OpenResult.Empty, BotTokenVault.OpenResult.Unavailable -> ""
        }

    fun configured(context: Context): Boolean = apiId(context) > 0 && apiHash(context).isNotEmpty()

    /** 返回问题说明；null 表示已保存。 */
    fun saveCredentials(context: Context, rawId: String, rawHash: String): String? {
        val id = rawId.trim().toIntOrNull()?.takeIf { it > 0 } ?: return "应用编号（api_id）应为一串数字"
        val hash = rawHash.trim().lowercase(Locale.ROOT)
        if (!apiHashRegex.matches(hash)) return "应用密钥（api_hash）应为 32 位字母和数字"
        val sealed = try {
            BotTokenVault.seal(context, hash, PURPOSE_API_HASH)
        } catch (_: BotTokenVault.VaultUnavailable) {
            return "无法使用安卓安全存储，请在手机解锁后重试"
        }
        return if (prefs(context).edit().putInt(KEY_API_ID, id).putString(KEY_API_HASH, sealed).commit()) null
        else "保存失败，请重试"
    }

    fun proxyMode(context: Context): TdlibProxyMode =
        if (prefs(context).getString(KEY_PROXY_MODE, null) == "mtproxy") TdlibProxyMode.MTPROXY else TdlibProxyMode.FOLLOW_NETWORK

    fun mtProxy(context: Context): MtProxy? {
        val p = prefs(context)
        val server = p.getString(KEY_MT_SERVER, null) ?: return null
        val secret = when (val opened = BotTokenVault.openDetailed(
            context,
            p.getString(KEY_MT_SECRET, null),
            PURPOSE_MT_SECRET,
            allowLegacyDefaultPurpose = true
        )) {
            is BotTokenVault.OpenResult.Plain -> opened.value
            BotTokenVault.OpenResult.Empty, BotTokenVault.OpenResult.Unavailable -> ""
        }
        val port = p.getInt(KEY_MT_PORT, 0)
        return if (server.isEmpty() || port !in 1..65535 || secret.isEmpty()) null else MtProxy(server, port, secret)
    }

    fun saveFollowNetwork(context: Context): Boolean =
        prefs(context).edit().putString(KEY_PROXY_MODE, "follow").commit()

    /** 返回问题说明；null 表示已保存并启用 MTProxy。 */
    fun saveMtProxy(context: Context, proxy: MtProxy): String? {
        validateMtProxy(proxy)?.let { return it }
        val sealed = try {
            BotTokenVault.seal(context, proxy.secret, PURPOSE_MT_SECRET)
        } catch (_: BotTokenVault.VaultUnavailable) {
            return "无法使用安卓安全存储，请在手机解锁后重试"
        }
        return if (prefs(context).edit().putString(KEY_PROXY_MODE, "mtproxy").putString(KEY_MT_SERVER, proxy.server)
                .putInt(KEY_MT_PORT, proxy.port).putString(KEY_MT_SECRET, sealed).commit()) null
        else "保存失败，请重试"
    }

    /** 回滚临时测试的路线设置；切回 FOLLOW_NETWORK 时同时恢复原有 MTProxy 或清理失败草稿。 */
    internal fun restoreRoute(context: Context, mode: TdlibProxyMode, mtProxy: MtProxy?) {
        when (mode) {
            TdlibProxyMode.FOLLOW_NETWORK -> {
                val edit = prefs(context).edit().putString(KEY_PROXY_MODE, "follow")
                val sealed = if (mtProxy != null) {
                    try {
                        BotTokenVault.seal(context, mtProxy.secret, PURPOSE_MT_SECRET)
                    } catch (_: BotTokenVault.VaultUnavailable) {
                        null
                    }
                } else null
                if (mtProxy != null && sealed != null) {
                    edit.putString(KEY_MT_SERVER, mtProxy.server)
                        .putInt(KEY_MT_PORT, mtProxy.port)
                        .putString(KEY_MT_SECRET, sealed)
                } else {
                    edit.remove(KEY_MT_SERVER).remove(KEY_MT_PORT).remove(KEY_MT_SECRET)
                }
                edit.commit()
            }
            TdlibProxyMode.MTPROXY -> {
                if (mtProxy != null) {
                    saveMtProxy(context, mtProxy)
                } else {
                    prefs(context).edit()
                        .putString(KEY_PROXY_MODE, "follow")
                        .remove(KEY_MT_SERVER)
                        .remove(KEY_MT_PORT)
                        .remove(KEY_MT_SECRET)
                        .commit()
                }
            }
        }
    }

    /** 获取或生成 32 字节 TDLib 本地数据库加密密钥；安全存储不可用时不覆盖旧密钥。 */
    @Synchronized
    @Throws(BotTokenVault.VaultUnavailable::class)
    fun databaseEncryptionKey(context: Context): ByteArray {
        val p = prefs(context)
        val raw = p.getString(KEY_DB_KEY, null)
        if (!raw.isNullOrEmpty()) {
            when (val opened = BotTokenVault.openDetailed(context, raw, PURPOSE_DB_KEY)) {
                is BotTokenVault.OpenResult.Plain -> {
                    val decoded = try {
                        Base64.decode(opened.value, Base64.NO_WRAP)
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                    if (decoded != null && decoded.size == DB_KEY_BYTES) return decoded
                }
                BotTokenVault.OpenResult.Unavailable -> throw BotTokenVault.VaultUnavailable()
                BotTokenVault.OpenResult.Empty -> Unit
            }
        }
        val generated = ByteArray(DB_KEY_BYTES).also { SecureRandom().nextBytes(it) }
        val encoded = Base64.encodeToString(generated, Base64.NO_WRAP)
        val sealed = BotTokenVault.seal(context, encoded, PURPOSE_DB_KEY)
        if (!p.edit().putString(KEY_DB_KEY, sealed).commit()) {
            throw BotTokenVault.VaultUnavailable()
        }
        return generated
    }

    fun clear(context: Context): Boolean {
        File(context.filesDir, "tdlib").deleteRecursively()
        return prefs(context).edit().clear().commit()
    }
}

internal fun validateMtProxy(proxy: MtProxy): String? {
    if (!isValidHostOrIp(proxy.server)) return "服务器地址不正确"
    if (proxy.port !in 1..65535) return "端口应为 1 到 65535 之间的数字"
    // 密钥：长度限定 22..512，支持偶数位十六进制（含 dd/ee 前缀）或有效 Base64（含 URL 安全写法）。
    val secret = proxy.secret
    if (secret.length !in 22..512) return "密钥（secret）格式不正确"
    val hex = secret.length % 2 == 0 && mtHexSecretRegex.matches(secret)
    val base64 = !hex && isValidMtProxyBase64(secret)
    if (!hex && !base64) return "密钥（secret）格式不正确"
    return null
}

private fun isValidHostOrIp(raw: String): Boolean {
    val address = raw.trim()
    if (address.isEmpty() || address != raw) return false
    val normalized = address.removeSurrounding("[", "]").lowercase(Locale.ROOT)
    if (normalized.isEmpty() || normalized.length > 253) return false
    return when {
        ':' in normalized -> {
            ipv6HostRegex.matches(normalized) && try {
                URI("http://[$normalized]").host != null
            } catch (_: URISyntaxException) {
                false
            }
        }
        address.startsWith('[') || address.endsWith(']') -> false
        normalized.all { it in '0'..'9' || it == '.' } -> {
            val parts = normalized.split('.')
            parts.size == 4 && parts.all {
                it.length in 1..3 && (it.length == 1 || !it.startsWith('0')) && (it.toIntOrNull() ?: 256) <= 255
            }
        }
        else -> normalized.split('.').all { hostLabelRegex.matches(it) }
    }
}

private fun isValidMtProxyBase64(secret: String): Boolean {
    if (!mtBase64SecretRegex.matches(secret)) return false
    val hasStandard = '+' in secret || '/' in secret
    val hasUrlSafe = '-' in secret || '_' in secret
    if (hasStandard && hasUrlSafe) return false
    val flags = if (hasUrlSafe) Base64.URL_SAFE else Base64.DEFAULT
    val decoded = try {
        Base64.decode(secret, flags)
    } catch (_: IllegalArgumentException) {
        return false
    }
    return decoded.size >= 16
}

/** 解析 tg://proxy 与 https://t.me/proxy 等 MTProxy 链接；不是 MTProxy 链接时返回 null。 */
internal fun parseMtProxyLink(raw: String): MtProxy? {
    val text = raw.trim()
    val uri = try { Uri.parse(text) } catch (_: RuntimeException) { return null }
    val isTg = uri.scheme.equals("tg", true) && uri.host.equals("proxy", true)
    val isWeb = uri.scheme?.lowercase(Locale.ROOT) in setOf("http", "https") &&
        uri.host?.lowercase(Locale.ROOT) in mtProxyWebHosts && uri.path?.trim('/').equals("proxy", true)
    if (!isTg && !isWeb) return null
    val server = uri.getQueryParameter("server")?.trim().orEmpty()
    val port = uri.getQueryParameter("port")?.trim()?.toIntOrNull() ?: return null
    // 系统取参数时会把「+」变成空格，而 Base64 写法的密钥里可能有「+」，这里还原回来。
    val secret = uri.getQueryParameter("secret")?.trim()?.replace(' ', '+').orEmpty()
    if (server.isEmpty() || secret.isEmpty()) return null
    return MtProxy(server, port, secret)
}
