package com.local.tgphotosync

import android.content.Context
import android.net.Uri
import java.util.Locale

/** 增强通道走哪条网络路线。 */
internal enum class TdlibProxyMode {
    /** 跟随「Telegram 网络」页：直连、手动 HTTP 代理或内置代理。 */
    FOLLOW_NETWORK,
    /** 使用 MTProxy。 */
    MTPROXY
}

internal data class MtProxy(val server: String, val port: Int, val secret: String)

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

    internal fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun apiId(context: Context): Int = prefs(context).getInt(KEY_API_ID, 0)

    fun apiHash(context: Context): String = BotTokenVault.open(prefs(context).getString(KEY_API_HASH, null)).orEmpty()

    fun configured(context: Context): Boolean = apiId(context) > 0 && apiHash(context).isNotEmpty()

    /** 返回问题说明；null 表示已保存。 */
    fun saveCredentials(context: Context, rawId: String, rawHash: String): String? {
        val id = rawId.trim().toIntOrNull()?.takeIf { it > 0 } ?: return "应用编号（api_id）应为一串数字"
        val hash = rawHash.trim().lowercase(Locale.ROOT)
        if (!Regex("[0-9a-f]{32}").matches(hash)) return "应用密钥（api_hash）应为 32 位字母和数字"
        val sealed = try { BotTokenVault.seal(hash) } catch (_: BotTokenVault.VaultUnavailable) {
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
        val secret = BotTokenVault.open(p.getString(KEY_MT_SECRET, null)).orEmpty()
        val port = p.getInt(KEY_MT_PORT, 0)
        return if (server.isEmpty() || port !in 1..65535 || secret.isEmpty()) null else MtProxy(server, port, secret)
    }

    fun saveFollowNetwork(context: Context): Boolean =
        prefs(context).edit().putString(KEY_PROXY_MODE, "follow").commit()

    /** 返回问题说明；null 表示已保存并启用 MTProxy。 */
    fun saveMtProxy(context: Context, proxy: MtProxy): String? {
        validateMtProxy(proxy)?.let { return it }
        val sealed = try { BotTokenVault.seal(proxy.secret) } catch (_: BotTokenVault.VaultUnavailable) {
            return "无法使用安卓安全存储，请在手机解锁后重试"
        }
        return if (prefs(context).edit().putString(KEY_PROXY_MODE, "mtproxy").putString(KEY_MT_SERVER, proxy.server)
                .putInt(KEY_MT_PORT, proxy.port).putString(KEY_MT_SECRET, sealed).commit()) null
        else "保存失败，请重试"
    }

    fun clear(context: Context) = prefs(context).edit().clear().commit()
}

internal fun validateMtProxy(proxy: MtProxy): String? {
    if (!Regex("[A-Za-z0-9.:\\[\\]-]{1,253}").matches(proxy.server)) return "服务器地址不正确"
    if (proxy.port !in 1..65535) return "端口应为 1 到 65535 之间的数字"
    // 密钥：32 位十六进制，或带 dd/ee 前缀的十六进制，或 Base64（含 URL 安全写法）。
    val secret = proxy.secret
    val hex = Regex("(dd|ee)?[0-9a-fA-F]{32}([0-9a-fA-F]{2,})?").matches(secret)
    val base64 = Regex("[A-Za-z0-9+/_=-]{22,}").matches(secret)
    if (!hex && !base64) return "密钥（secret）格式不正确"
    return null
}

/** 解析 tg://proxy 与 https://t.me/proxy 链接；不是 MTProxy 链接时返回 null。 */
internal fun parseMtProxyLink(raw: String): MtProxy? {
    val text = raw.trim()
    val uri = try { Uri.parse(text) } catch (_: RuntimeException) { return null }
    val isTg = uri.scheme.equals("tg", true) && uri.host.equals("proxy", true)
    val isWeb = uri.scheme?.lowercase(Locale.ROOT) in setOf("http", "https") &&
        uri.host?.lowercase(Locale.ROOT) in setOf("t.me", "telegram.me") && uri.path?.trim('/').equals("proxy", true)
    if (!isTg && !isWeb) return null
    val server = uri.getQueryParameter("server")?.trim().orEmpty()
    val port = uri.getQueryParameter("port")?.trim()?.toIntOrNull() ?: return null
    // 系统取参数时会把「+」变成空格，而 Base64 写法的密钥里可能有「+」，这里还原回来。
    val secret = uri.getQueryParameter("secret")?.trim()?.replace(' ', '+').orEmpty()
    if (server.isEmpty() || secret.isEmpty()) return null
    return MtProxy(server, port, secret)
}
