package com.local.tgphotosync

import android.content.Context
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException

internal enum class TelegramRoute { DIRECT, NODE }

internal enum class TelegramRouteMode(val routes: List<TelegramRoute>) {
    DIRECT_ONLY(listOf(TelegramRoute.DIRECT)),
    DIRECT_FIRST(listOf(TelegramRoute.DIRECT, TelegramRoute.NODE)),
    NODE_FIRST(listOf(TelegramRoute.NODE, TelegramRoute.DIRECT)),
    NODE_ONLY(listOf(TelegramRoute.NODE))
}

internal data class TelegramRouteConfig(val mode: TelegramRouteMode, val host: String, val port: Int)

/** 节点类型：手动填写的 HTTP 代理，或内置代理（mihomo，订阅 / 节点链接 / 二维码导入）。 */
internal enum class TelegramNodeKind { HTTP, BUILTIN }

internal fun parseTelegramRouteConfig(mode: TelegramRouteMode, host: String, port: String): TelegramRouteConfig {
    val address = host.trim()
    val number = port.trim()
    if (mode == TelegramRouteMode.DIRECT_ONLY && address.isEmpty() && number.isEmpty()) {
        return TelegramRouteConfig(mode, "", 0)
    }
    require(address.isNotEmpty()) { "请填写 HTTP CONNECT 节点的主机地址，例如域名或 IP 地址。" }
    val normalized = address.removeSurrounding("[", "]").lowercase(Locale.ROOT)
    val validHost = when {
        ':' in normalized -> {
            // Verify the literal without resolving a name or contacting a network.
            normalized.matches(Regex("[0-9a-f:.]+")) && try {
                URI("http://[$normalized]").host != null
            } catch (_: URISyntaxException) { false }
        }
        address.startsWith('[') -> false
        normalized.all { it in '0'..'9' || it == '.' } -> {
            val parts = normalized.split('.')
            parts.size == 4 && parts.all {
                it.length in 1..3 && (it.length == 1 || !it.startsWith('0')) && it.toInt() <= 255
            }
        }
        else -> normalized.length in 1..253 && normalized.split('.').all {
            it.matches(Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"))
        }
    }
    require(validHost) {
        "节点地址只填域名、IPv4 或 IPv6。请去掉协议、账号密码、路径和端口，端口填在下一栏。"
    }
    val proxyPort = number.takeIf { it.matches(Regex("[0-9]{1,5}")) }?.toIntOrNull()
    require(proxyPort != null && proxyPort in 1..65535) { "请填写 1 至 65535 的数字端口。" }
    return TelegramRouteConfig(mode, normalized, proxyPort)
}

internal class TelegramRouteSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("telegram_network", Context.MODE_PRIVATE)

    fun read(): TelegramRouteConfig {
        val saved = prefs.all
        val storedMode = saved["mode"]
        val mode = if (storedMode == null) TelegramRouteMode.DIRECT_ONLY else
            TelegramRouteMode.values().firstOrNull { it.name == storedMode } ?: TelegramRouteMode.NODE_ONLY
        return TelegramRouteConfig(mode, (saved["host"] as? String).orEmpty(), saved["port"] as? Int ?: 0)
    }

    fun save(config: TelegramRouteConfig) {
        val valid = parseTelegramRouteConfig(config.mode, config.host, config.port.takeIf { it != 0 }?.toString().orEmpty())
        prefs.edit().putString("mode", valid.mode.name).putString("host", valid.host).putInt("port", valid.port)
            .putString(KEY_NODE_KIND, NODE_HTTP).apply()
    }

    fun nodeKind(): TelegramNodeKind =
        if (prefs.getString(KEY_NODE_KIND, null) == NODE_BUILTIN) TelegramNodeKind.BUILTIN else TelegramNodeKind.HTTP

    /** 使用内置代理作为节点。保留已填写的 HTTP 代理地址，切回时不用重填。 */
    fun saveBuiltin(mode: TelegramRouteMode) {
        prefs.edit().putString("mode", mode.name).putString(KEY_NODE_KIND, NODE_BUILTIN).apply()
    }

    private companion object {
        const val KEY_NODE_KIND = "node_kind"
        const val NODE_HTTP = "http"
        const val NODE_BUILTIN = "builtin"
    }

    fun lastConnectedRoute(): TelegramRoute? = recordedRoute("connected")
    fun lastUploadRoute(): TelegramRoute? = recordedRoute("upload")
    fun recordConnection(route: TelegramRoute) = record("connected", route)
    fun recordUpload(route: TelegramRoute) = record("upload", route)

    private fun recordedRoute(key: String): TelegramRoute? =
        prefs.getString(key, null)?.let { saved -> TelegramRoute.values().firstOrNull { it.name == saved } }

    private fun record(key: String, route: TelegramRoute) {
        if (prefs.getString(key, null) != route.name) prefs.edit().putString(key, route.name).apply()
    }
}

internal data class TelegramRoutedConnection(val connection: HttpsURLConnection, val route: TelegramRoute, val config: TelegramRouteConfig)

internal class TelegramRouteFailure(val attempts: List<TelegramRoute>, val underlying: IOException) : IOException(
    "无法建立 Telegram 安全连接", underlying
)

internal class TelegramRouteTransport(context: Context) {
    private val settings = TelegramRouteSettings(context)
    private val appContext = context.applicationContext

    // Fallback ends at connect(). Callers open the request body only on the returned connection.
    fun connect(
        token: String?,
        method: String?,
        configure: (HttpsURLConnection) -> Unit = {}
    ): TelegramRoutedConnection {
        val path = if (token == null && method == null) "/" else {
            require(token != null && token.length <= 512 && BOT_TOKEN.matches(token) && method in METHODS) {
                "Telegram 机器人令牌或请求方法无效。"
            }
            "/bot$token/$method"
        }
        val endpoint = URL("https://api.telegram.org$path")
        val config = settings.read()
        val kind = settings.nodeKind()
        for ((index, route) in config.mode.routes.withIndex()) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("已取消网络连接。")
            if (index > 0 && (settings.read() != config || settings.nodeKind() != kind))
                throw IOException("网络设置已变更，请按新设置重新连接。")
            val proxy = when (route) {
                TelegramRoute.DIRECT -> Proxy.NO_PROXY
                // 内置代理在下方连接时启动，启动失败按普通网络故障处理，可回退到另一条线路。
                TelegramRoute.NODE -> if (kind == TelegramNodeKind.BUILTIN) null else {
                    val valid = try {
                        parseTelegramRouteConfig(config.mode, config.host, config.port.toString())
                    } catch (error: IllegalArgumentException) {
                        throw IOException("请先检查并保存 Telegram 网络节点。", error)
                    }
                    Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(valid.host, valid.port))
                }
            }
            var connection: HttpsURLConnection? = null
            var ready = false
            try {
                val selected = proxy ?: Proxy(Proxy.Type.HTTP,
                    InetSocketAddress(ClashCore.LOOPBACK, ClashCore.ensureRunning(appContext)))
                connection = endpoint.openConnection(selected) as HttpsURLConnection
                connection.connectTimeout = 7_000
                connection.readTimeout = 8_000
                configure(connection)
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connect()
                settings.recordConnection(route)
                ready = true
                return TelegramRoutedConnection(connection, route, config)
            } catch (error: IOException) {
                if (error is InterruptedIOException && error !is SocketTimeoutException ||
                    Thread.currentThread().isInterrupted) throw error
                // 只有证书或主机名校验失败才停止回退。握手途中被重置、超时等网络干扰可以换下一条线路，
                // 两条线路都做端到端校验，令牌在 TLS 建立后才发出。
                val securityFailure = generateSequence<Throwable>(error) { it.cause }.take(8).any {
                    it is CertificateException || it is CertPathValidatorException || it is SSLPeerUnverifiedException
                }
                if (index == config.mode.routes.lastIndex || securityFailure) {
                    throw TelegramRouteFailure(config.mode.routes.take(index + 1), error)
                }
            } finally {
                if (!ready) connection?.disconnect()
            }
        }
        error("未设置 Telegram 连接路线")
    }

    companion object {
        private val BOT_TOKEN = Regex("[0-9]+:[A-Za-z0-9_-]+")
        private val METHODS = setOf("getMe", "getChat", "getChatMember", "getUpdates", "sendMessage", "sendDocument", SEND_LIVE_PHOTO)
    }
}
