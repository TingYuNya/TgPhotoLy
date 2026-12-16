package com.local.tgphotosync

import android.content.Context
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MalformedURLException
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/** 用户粘贴或扫码得到的内容识别结果。 */
internal sealed interface ClashImport {
    /** 订阅链接，需要下载。 */
    data class Subscription(val url: String) : ClashImport
    /** 直接给出的节点链接、Base64 订阅内容或 Clash 配置文本。 */
    data class Inline(val text: String, val nodes: Int) : ClashImport
    /** 不能导入，附带给用户看的原因。 */
    data class Unsupported(val reason: String) : ClashImport
}

/**
 * 内置代理的节点来源。内容原样保存为 mihomo 的节点提供文件（profile.yaml），
 * 由 mihomo 自己解析 Clash 配置、Base64 订阅和各类节点链接，与 Clash Verge 的识别方式一致。
 */
internal object ClashProfile {
    private const val PREFS = "clash_proxy"
    private const val KEY_URL = "subscription_url"
    private const val KEY_UPDATED = "updated_at"
    private const val KEY_SOURCE = "source"
    private const val VAULT_PURPOSE = "clash-sub"
    private const val MAX_BYTES = 4L * 1024 * 1024
    private const val MAX_NODES = 500
    const val USER_AGENT = "clash.meta"

    /** mihomo 能识别的节点链接前缀。 */
    private val nodeSchemes = setOf("ss", "ssr", "vmess", "vless", "trojan", "hysteria", "hysteria2", "hy2", "tuic",
        "socks", "socks5", "socks5h", "http", "https", "wireguard", "wg", "anytls", "mieru")
    private val linkOnlyNodeSchemes = nodeSchemes - setOf("http", "https")
    private val oneClickSchemes = setOf("clash", "clash-verge", "clashmeta", "mihomo", "flclash")

    private val mtProxyWebRegex = Regex("^https?://(www\\.)?(t|telegram)\\.(me|dog)/(proxy|socks)\\?")
    private val yamlProxiesRegex = Regex("(?m)^proxies\\s*:")
    private val dangerousYamlKeyRegex = Regex(
        "(?im)(?:^|[\\{,])\\s*(?:-\\s+)?['\"]?(?:ca|certificate|private-key|dialer-proxy|interface-name|routing-mark)['\"]?\\s*:"
    )
    private val dangerousSshTypeRegex = Regex(
        "(?im)(?:^|[\\{,])\\s*(?:-\\s+)?['\"]?type['\"]?\\s*:\\s*['\"]?ssh['\"]?(?:\\s*(?:\$|[,}#]))"
    )
    private val ipv6LiteralRegex = Regex("[0-9a-f:.]+")
    private val numericSegmentRegex = Regex("(?:0x[0-9a-f]+|[0-9]+)")
    private val strictIpv4SegmentRegex = Regex("(?:0|[1-9][0-9]{0,2})")
    private val safeSubscriptionSslSocketFactory: SSLSocketFactory by lazy {
        SafeSubscriptionSslSocketFactory(HttpsURLConnection.getDefaultSSLSocketFactory())
    }

    internal fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun dir(context: Context): File = File(context.filesDir, "clash").apply { mkdirs() }

    fun file(context: Context): File = File(dir(context), "profile.yaml")

    fun exists(context: Context): Boolean = file(context).let { it.isFile && it.length() > 0 }

    fun subscriptionUrl(context: Context): String? {
        val raw = prefs(context).getString(KEY_URL, null)?.takeIf { it.isNotEmpty() } ?: return null
        if (!BotTokenVault.isSealed(raw)) {
            // 兼容旧版明文：尽力迁移为密文，安全存储暂不可用时绝不覆盖原值。
            try {
                val sealed = BotTokenVault.seal(context, raw, VAULT_PURPOSE)
                if (sealed.isNotEmpty()) prefs(context).edit().putString(KEY_URL, sealed).apply()
            } catch (_: BotTokenVault.VaultUnavailable) {
            }
            return raw
        }
        return when (val opened = BotTokenVault.openDetailed(context, raw, VAULT_PURPOSE)) {
            is BotTokenVault.OpenResult.Plain -> opened.value.takeIf { it.isNotEmpty() }
            BotTokenVault.OpenResult.Empty, BotTokenVault.OpenResult.Unavailable -> null
        }
    }

    fun updatedAt(context: Context): Long = prefs(context).getLong(KEY_UPDATED, 0L)

    fun fromSubscription(context: Context): Boolean = prefs(context).getString(KEY_SOURCE, null) == "url"

    /** 识别粘贴或扫码得到的文字，不联网。 */
    fun classify(raw: String): ClashImport {
        val text = raw.trim().removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return ClashImport.Unsupported("请先粘贴订阅链接或节点链接，或者扫描二维码。")
        if (exceedsMaxBytes(text)) return ClashImport.Unsupported("内容超过 4 MB，无法导入。")
        val firstLine = text.lineSequence().first().trim()
        val scheme = firstLine.substringBefore("://", "").lowercase(Locale.ROOT)
        if (isMtProxy(firstLine)) return ClashImport.Unsupported(
            "这是 Telegram 专用的 MTProxy 链接，内置代理不能使用。请到「Telegram 网络」页的「增强通道」里导入。")
        // 「一键导入」链接，例如 clash://install-config?url=…
        if (scheme in oneClickSchemes) {
            val url = oneClickUrl(firstLine)
            return when {
                url == null -> ClashImport.Unsupported("这个一键导入链接里没有订阅地址。")
                url.startsWith("http://", ignoreCase = true) -> ClashImport.Unsupported("订阅链接必须以 https:// 开头。")
                isWebUrl(url) -> ClashImport.Subscription(url)
                else -> ClashImport.Unsupported("这个一键导入链接里的订阅地址无效，仅支持 https:// 链接。")
            }
        }
        val singleLine = text.lineSequence().count { it.isNotBlank() } == 1
        if (singleLine && firstLine.startsWith("http://", ignoreCase = true)) {
            return ClashImport.Unsupported("订阅链接必须以 https:// 开头。")
        }
        if (singleLine && isWebUrl(firstLine)) return ClashImport.Subscription(firstLine)
        return parseInline(text)
    }

    /**
     * 取出一键导入链接里的订阅地址，只解码一次。
     * 系统自带的取参数方法会把「+」当成空格，再解码一次又会把地址里本来的 %2B 等字符解坏，订阅口令里常有这些字符。
     */
    internal fun oneClickUrl(link: String): String? {
        val query = link.substringAfter('?', "").substringBefore('#')
        val raw = query.split('&').firstOrNull { it.substringBefore('=').equals("url", true) && '=' in it }
            ?.substringAfter('=') ?: return null
        return Uri.decode(raw).trim().takeIf { it.isNotEmpty() }
    }

    /** 下载订阅内容，只走直连。返回识别结果，不保存。 */
    fun download(url: String): ClashImport.Inline {
        var target = try {
            URL(url)
        } catch (_: MalformedURLException) {
            throw IOException("订阅链接格式不正确。")
        }
        repeat(5) {
            validateSubscriptionTarget(target)
            val connection = target.openConnection(Proxy.NO_PROXY) as? HttpsURLConnection
                ?: throw IOException("订阅链接必须以 https:// 开头。")
            try {
                connection.sslSocketFactory = safeSubscriptionSslSocketFactory
                connection.connectTimeout = 15_000
                connection.readTimeout = 20_000
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("User-Agent", USER_AGENT)
                connection.setRequestProperty("Accept", "*/*")
                val code = connection.responseCode
                if (code in 300..399) {
                    val next = connection.getHeaderField("Location") ?: throw IOException("订阅服务器的跳转缺少地址。")
                    target = try {
                        URL(target, next)
                    } catch (_: MalformedURLException) {
                        throw IOException("订阅服务器的跳转地址无效。")
                    }
                    return@repeat
                }
                if (code !in 200..299) throw IOException("订阅服务器返回错误（HTTP $code），请确认链接没有过期。")
                val body = connection.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        if (out.size() > MAX_BYTES) throw IOException("订阅内容超过 4 MB，无法导入。")
                    }
                    out.toString("UTF-8")
                }
                return when (val parsed = parseInline(body)) {
                    is ClashImport.Inline -> parsed
                    is ClashImport.Unsupported -> throw IOException(parsed.reason)
                    is ClashImport.Subscription -> throw IOException("订阅内容里没有识别到节点，请确认链接是 Clash 或通用订阅。")
                }
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("订阅链接跳转次数过多。")
    }

    /** 保存节点内容。url 为 null 表示手动导入。 */
    fun save(context: Context, content: ClashImport.Inline, url: String?): Boolean {
        val text = content.text.trim().removePrefix("\uFEFF").trim()
        if (text.isEmpty() || content.nodes !in 1..MAX_NODES) return false
        val bytesToWrite = if (yamlProxiesRegex.containsMatchIn(text)) {
            if (exceedsMaxBytes(text)) return false
            val rawBytes = text.toByteArray(Charsets.UTF_8)
            if (rawBytes.isEmpty() || rawBytes.size > MAX_BYTES) return false
            if (validateYamlAndCount(text).first != null) return false
            rawBytes
        } else {
            val links = collectNodeLinks(text) ?: return false
            if (links.isEmpty()) return false
            val joined = links.joinToString("\n").toByteArray(Charsets.UTF_8)
            if (joined.isEmpty() || joined.size > MAX_BYTES) return false
            joined
        }
        val sealedUrl = if (url == null) null else {
            if (!isWebUrl(url)) return false
            try {
                BotTokenVault.seal(context, url, VAULT_PURPOSE)
            } catch (_: BotTokenVault.VaultUnavailable) {
                return false
            }
        }
        val target = file(context)
        val partial = File(target.path + ".part")
        var renamed = false
        try {
            partial.writeBytes(bytesToWrite)
            renamed = partial.renameTo(target)
            if (!renamed) return false
        } finally {
            if (!renamed) partial.delete()
        }
        return prefs(context).edit().putString(KEY_SOURCE, if (url == null) "inline" else "url")
            .putString(KEY_URL, sealedUrl).putLong(KEY_UPDATED, System.currentTimeMillis()).commit()
    }

    fun clear(context: Context): Boolean {
        val directory = File(context.filesDir, "clash")
        if (directory.exists()) {
            directory.listFiles()?.forEach { child ->
                if (child.isDirectory) child.deleteRecursively() else child.delete()
            }
            for (name in listOf("profile.yaml", "profile.yaml.part", "config.yaml", "cache.db", ".pid")) {
                File(directory, name).delete()
            }
        }
        return prefs(context).edit().clear().commit()
    }

    private fun isWebUrl(value: String): Boolean {
        if (!value.startsWith("https://", ignoreCase = true)) return false
        if (value.any { it.isWhitespace() || it.isISOControl() }) return false
        val parsed = try {
            URL(value)
        } catch (_: MalformedURLException) {
            return false
        }
        return parsed.protocol.equals("https", ignoreCase = true) &&
            parsed.userInfo == null &&
            !parsed.host.isNullOrBlank()
    }

    private fun validateSubscriptionTarget(target: URL) {
        if (target.toString().any { it.isWhitespace() || it.isISOControl() }) {
            throw IOException("订阅链接格式不正确。")
        }
        if (!target.protocol.equals("https", ignoreCase = true)) {
            throw IOException("订阅链接必须以 https:// 开头。")
        }
        if (target.userInfo != null) {
            throw IOException("订阅链接不能包含用户名或密码。")
        }
        val host = target.host?.trim().orEmpty()
        if (host.isEmpty()) {
            throw IOException("订阅链接缺少主机地址。")
        }
        val normalized = host.removeSurrounding("[", "]").trimEnd('.').lowercase(Locale.ROOT)
        if (normalized.isEmpty() || normalized == "localhost" ||
            normalized.endsWith(".localhost") || normalized.endsWith(".local")) {
            throw IOException("订阅链接不能指向本机或内网地址。")
        }
        if (isRestrictedLiteralIp(normalized)) {
            throw IOException("订阅链接不能指向本机或内网地址。")
        }
        val addrs = try {
            InetAddress.getAllByName(normalized)
        } catch (_: IOException) {
            throw IOException("无法解析订阅服务器地址。")
        }
        if (addrs.isEmpty() || addrs.any(::isRestrictedAddress)) {
            throw IOException("订阅链接不能指向本机或内网地址。")
        }
    }

    private fun isRestrictedLiteralIp(host: String): Boolean {
        if ('%' in host) return true
        if (':' in host) {
            if (!ipv6LiteralRegex.matches(host)) return true
            val addr = try {
                InetAddress.getByName("[$host]")
            } catch (_: IOException) {
                return true
            }
            return isRestrictedAddress(addr)
        }
        val segments = host.split('.')
        if (segments.all { numericSegmentRegex.matches(it) }) {
            if (segments.size != 4 || !segments.all { strictIpv4SegmentRegex.matches(it) }) return true
            val octets = segments.map { it.toIntOrNull() ?: return true }
            if (octets.any { it !in 0..255 }) return true
            return isRestrictedIpv4(octets[0], octets[1])
        }
        return false
    }

    private fun isRestrictedAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress ||
            address.isAnyLocalAddress || address.isMulticastAddress) return true
        return when (address) {
            is Inet4Address -> {
                val b = address.address
                isRestrictedIpv4(b[0].toInt() and 0xff, b[1].toInt() and 0xff)
            }
            is Inet6Address -> {
                val b = address.address
                fun u8(index: Int) = b[index].toInt() and 0xff
                // Unique Local Address fc00::/7
                if ((u8(0) and 0xfe) == 0xfc) return true
                // IPv4-compatible ::a.b.c.d
                if ((0 until 12).all { u8(it) == 0 }) {
                    return isRestrictedIpv4(u8(12), u8(13))
                }
                // IPv4-mapped ::ffff:0:0/96
                if ((0 until 10).all { u8(it) == 0 } && u8(10) == 0xff && u8(11) == 0xff) {
                    return isRestrictedIpv4(u8(12), u8(13))
                }
                // SIIT IPv4-translated ::ffff:0:0:0/96
                if ((0 until 8).all { u8(it) == 0 } && u8(8) == 0xff && u8(9) == 0xff && u8(10) == 0 && u8(11) == 0) {
                    return isRestrictedIpv4(u8(12), u8(13))
                }
                // NAT64 Well-Known Prefix 64:ff9b::/96
                if (u8(0) == 0x00 && u8(1) == 0x64 && u8(2) == 0xff && u8(3) == 0x9b && (4 until 12).all { u8(it) == 0 }) {
                    return isRestrictedIpv4(u8(12), u8(13))
                }
                // NAT64 Local-Use Prefix 64:ff9b:1::/48 (RFC 8215)
                if (u8(0) == 0x00 && u8(1) == 0x64 && u8(2) == 0xff && u8(3) == 0x9b && u8(4) == 0x00 && u8(5) == 0x01) {
                    return true
                }
                // 6to4 2002::/16 (embedded IPv4 at bytes 2..5)
                if (u8(0) == 0x20 && u8(1) == 0x02) {
                    return isRestrictedIpv4(u8(2), u8(3))
                }
                false
            }
            else -> true
        }
    }

    private fun isRestrictedIpv4(a: Int, b: Int): Boolean =
        a == 0 ||
            a == 10 ||
            (a == 100 && b in 64..127) ||
            a == 127 ||
            (a == 169 && b == 254) ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            a >= 224

    /** 在 TLS 握手前校验真实连接的对端地址，防止 DNS 重绑定绕过 SSRF 防护。 */
    private class SafeSubscriptionSslSocketFactory(
        private val delegate: SSLSocketFactory
    ) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket {
            val addr = s.inetAddress
            if (addr == null || isRestrictedAddress(addr)) {
                runCatching { s.close() }
                throw IOException("订阅链接不能指向本机或内网地址。")
            }
            return delegate.createSocket(s, host, port, autoClose)
        }

        override fun createSocket(host: String, port: Int): Socket =
            connectChecked(host, port, null, 0)

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            connectChecked(host, port, localHost, localPort)

        override fun createSocket(host: InetAddress, port: Int): Socket {
            if (isRestrictedAddress(host)) throw IOException("订阅链接不能指向本机或内网地址。")
            val socket = delegate.createSocket(host, port)
            val peer = socket.inetAddress
            if (peer == null || isRestrictedAddress(peer)) {
                runCatching { socket.close() }
                throw IOException("订阅链接不能指向本机或内网地址。")
            }
            return socket
        }

        override fun createSocket(
            address: InetAddress,
            port: Int,
            localAddress: InetAddress,
            localPort: Int
        ): Socket {
            if (isRestrictedAddress(address)) throw IOException("订阅链接不能指向本机或内网地址。")
            val socket = delegate.createSocket(address, port, localAddress, localPort)
            val peer = socket.inetAddress
            if (peer == null || isRestrictedAddress(peer)) {
                runCatching { socket.close() }
                throw IOException("订阅链接不能指向本机或内网地址。")
            }
            return socket
        }

        private fun connectChecked(
            host: String,
            port: Int,
            localHost: InetAddress?,
            localPort: Int
        ): Socket {
            val addrs = try {
                InetAddress.getAllByName(host)
            } catch (_: IOException) {
                throw IOException("无法解析订阅服务器地址。")
            }
            if (addrs.isEmpty() || addrs.any(::isRestrictedAddress)) {
                throw IOException("订阅链接不能指向本机或内网地址。")
            }
            var lastError: IOException? = null
            for (addr in addrs) {
                val plain = Socket(Proxy.NO_PROXY)
                try {
                    if (localHost != null) plain.bind(InetSocketAddress(localHost, localPort))
                    plain.connect(InetSocketAddress(addr, port), 15_000)
                    val peer = plain.inetAddress
                    if (peer == null || isRestrictedAddress(peer)) {
                        runCatching { plain.close() }
                        throw IOException("订阅链接不能指向本机或内网地址。")
                    }
                    return delegate.createSocket(plain, host, port, true)
                } catch (e: IOException) {
                    runCatching { plain.close() }
                    lastError = e
                }
            }
            throw lastError ?: IOException("无法连接订阅服务器。")
        }
    }

    private fun isMtProxy(value: String): Boolean {
        val lower = value.lowercase(Locale.ROOT)
        return lower.startsWith("tg://proxy") || lower.startsWith("tg://socks") ||
            mtProxyWebRegex.containsMatchIn(lower)
    }

    private fun exceedsMaxBytes(text: String): Boolean =
        text.length > MAX_BYTES || text.toByteArray(Charsets.UTF_8).size > MAX_BYTES

    /**
     * 单遍校验 YAML 语法安全性并构建仅供安全正则检查的规范化副本：
     * - 拒绝锚点/别名/合并键、未闭合或跨行引号、YAML 标签（!! / !<）及显式键（?）。
     * - 剥离未加引号的注释，并解码双引号中的 \x/\u/\U 转义，防止通过转义或注释绕过危险字段检测。
     */
    private sealed interface YamlScanResult {
        data class Ok(val normalized: String) : YamlScanResult
        data class Rejected(val reason: String) : YamlScanResult
    }

    private fun validateYamlAndCount(text: String): Pair<String?, Int> {
        val normalized = when (val scan = scanAndNormalizeYaml(text)) {
            is YamlScanResult.Rejected -> return scan.reason to 0
            is YamlScanResult.Ok -> scan.normalized
        }
        if (dangerousYamlKeyRegex.containsMatchIn(normalized) || dangerousSshTypeRegex.containsMatchIn(normalized)) {
            return "配置包含不支持或存在安全风险的代理字段，无法导入。" to 0
        }
        val count = countYamlProxies(normalized)
        if (count == 0) return "配置里没有识别到有效节点。" to 0
        if (count > MAX_NODES) return "节点数量超过 $MAX_NODES 个上限，请精简后再导入。" to count
        return null to count
    }

    private fun scanAndNormalizeYaml(text: String): YamlScanResult {
        val out = StringBuilder(text.length)
        var inSingle = false
        var inDouble = false
        var inComment = false
        val len = text.length
        var i = 0
        while (i < len) {
            val c = text[i]
            if (c == '\n' || c == '\r') {
                if (inSingle || inDouble) {
                    return YamlScanResult.Rejected("配置包含不支持的多行引号语法，无法导入。")
                }
                inComment = false
                out.append(c)
                i++
                continue
            }
            if (inComment) {
                i++
                continue
            }
            if (inDouble) {
                if (c == '\\') {
                    val decoded = decodeYamlDoubleEscape(text, i)
                    if (decoded == null) {
                        out.append(c)
                        i++
                    } else {
                        out.append(decoded.first)
                        i = decoded.second
                    }
                    continue
                }
                if (c == '"') inDouble = false
                out.append(c)
                i++
                continue
            }
            if (inSingle) {
                if (c == '\'') {
                    if (i + 1 < len && text[i + 1] == '\'') {
                        out.append('\'')
                        i += 2
                        continue
                    }
                    inSingle = false
                }
                out.append(c)
                i++
                continue
            }
            val prev = if (i == 0) '\n' else text[i - 1]
            val afterBoundary = prev == '\n' || prev == '\r' || prev == ' ' || prev == '\t' ||
                prev == ':' || prev == ',' || prev == '[' || prev == '{' || prev == '-' || prev == '?'
            val atKeyBoundary = prev == '\n' || prev == '\r' || prev == ' ' || prev == '\t' ||
                prev == '{' || prev == ',' || prev == '[' || prev == '-'
            when (c) {
                '#' -> if (prev == '\n' || prev == '\r' || prev == ' ' || prev == '\t') {
                    inComment = true
                    i++
                    continue
                }
                '"' -> if (afterBoundary) inDouble = true
                '\'' -> if (afterBoundary) inSingle = true
                '&', '*' -> if (afterBoundary && i + 1 < len) {
                    val next = text[i + 1]
                    if (!next.isWhitespace() && next !in ",[]{}") {
                        return YamlScanResult.Rejected("配置包含不支持的 YAML 锚点或别名语法，无法导入。")
                    }
                }
                '<' -> if (afterBoundary && i + 2 < len && text[i + 1] == '<') {
                    var j = i + 2
                    while (j < len && (text[j] == ' ' || text[j] == '\t' || text[j] == '\r' || text[j] == '\n')) j++
                    if (j < len && text[j] == ':') {
                        return YamlScanResult.Rejected("配置包含不支持的 YAML 锚点或别名语法，无法导入。")
                    }
                }
                '!' -> if (afterBoundary && i + 1 < len && (text[i + 1] == '!' || text[i + 1] == '<')) {
                    return YamlScanResult.Rejected("配置包含不支持或存在安全风险的代理字段，无法导入。")
                }
                '?' -> if (atKeyBoundary && (i + 1 == len || text[i + 1] == ' ' || text[i + 1] == '\t' ||
                        text[i + 1] == '\r' || text[i + 1] == '\n')) {
                    return YamlScanResult.Rejected("配置包含不支持或存在安全风险的代理字段，无法导入。")
                }
            }
            out.append(c)
            i++
        }
        if (inSingle || inDouble) {
            return YamlScanResult.Rejected("配置包含未闭合的引号语法，无法导入。")
        }
        return YamlScanResult.Ok(out.toString())
    }

    private fun decodeYamlDoubleEscape(text: String, slashIndex: Int): Pair<String, Int>? {
        val len = text.length
        if (slashIndex + 1 >= len) return null
        return when (val next = text[slashIndex + 1]) {
            'x' -> parseHexEscape(text, slashIndex + 2, 2)
            'u' -> parseHexEscape(text, slashIndex + 2, 4)
            'U' -> parseHexEscape(text, slashIndex + 2, 8)
            '"' -> "\\\"" to (slashIndex + 2)
            '\\' -> "\\\\" to (slashIndex + 2)
            '/' -> "/" to (slashIndex + 2)
            ' ' -> " " to (slashIndex + 2)
            't' -> "\t" to (slashIndex + 2)
            'n' -> "\n" to (slashIndex + 2)
            'r' -> "\r" to (slashIndex + 2)
            '0' -> "\u0000" to (slashIndex + 2)
            else -> next.toString() to (slashIndex + 2)
        }
    }

    private fun parseHexEscape(text: String, start: Int, digits: Int): Pair<String, Int>? {
        if (start + digits > text.length) return null
        val hex = text.substring(start, start + digits)
        val codePoint = hex.toIntOrNull(16) ?: return null
        if (!Character.isValidCodePoint(codePoint)) return null
        return String(Character.toChars(codePoint)) to (start + digits)
    }

    /** 仅统计顶层 proxies: 区块内的代理节点数（兼容块序列与流式数组），上限 MAX_NODES + 1。 */
    private fun countYamlProxies(normalizedYaml: String): Int {
        val lines = normalizedYaml.lines()
        var total = 0
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (!isTopLevelProxiesKey(line)) {
                i++
                continue
            }
            val afterColon = line.substringAfter(':').trim()
            i++
            if (afterColon.startsWith("[")) {
                val (flowCount, nextIdx) = countFlowProxies(afterColon, lines, i, MAX_NODES + 1 - total)
                total += flowCount
                if (total > MAX_NODES) return MAX_NODES + 1
                i = nextIdx
                continue
            }
            // 找到 proxies: 下首个非空行，判断块序列缩进或流式数组起始。
            var seqIndent = -1
            while (i < lines.size) {
                val cur = lines[i]
                if (cur.isBlank()) {
                    i++
                    continue
                }
                val indent = cur.indexOfFirst { it != ' ' }.let { if (it < 0) cur.length else it }
                val trimmed = cur.trimStart()
                if (seqIndent < 0) {
                    if (trimmed.startsWith("[")) {
                        val (flowCount, nextIdx) = countFlowProxies(trimmed, lines, i + 1, MAX_NODES + 1 - total)
                        total += flowCount
                        if (total > MAX_NODES) return MAX_NODES + 1
                        i = nextIdx
                        break
                    }
                    if (!isYamlSequenceDash(trimmed)) {
                        // 不是列表项（例如遇到下一个顶层键或空映射）
                        break
                    }
                    seqIndent = indent
                    total++
                    if (total > MAX_NODES) return MAX_NODES + 1
                    i++
                    continue
                }
                if (indent == 0 && !isYamlSequenceDash(trimmed)) break
                if (indent < seqIndent) break
                if (indent == seqIndent && isYamlSequenceDash(trimmed)) {
                    total++
                    if (total > MAX_NODES) return MAX_NODES + 1
                }
                i++
            }
        }
        return total
    }

    private fun isTopLevelProxiesKey(line: String): Boolean {
        if (!line.startsWith("proxies")) return false
        var j = "proxies".length
        while (j < line.length && (line[j] == ' ' || line[j] == '\t')) j++
        return j < line.length && line[j] == ':'
    }

    private fun isYamlSequenceDash(trimmed: String): Boolean =
        trimmed == "-" || trimmed.startsWith("- ") || trimmed.startsWith("-\t")

    private fun countFlowProxies(
        firstFragment: String,
        lines: List<String>,
        startLineIndex: Int,
        limit: Int
    ): Pair<Int, Int> {
        var count = 0
        var bracketDepth = 0
        var braceDepth = 0
        var inSingle = false
        var inDouble = false
        var escaped = false

        fun scanFragment(fragment: String): Boolean {
            for (k in fragment.indices) {
                val c = fragment[k]
                if (inDouble) {
                    if (escaped) escaped = false
                    else if (c == '\\') escaped = true
                    else if (c == '"') inDouble = false
                    continue
                }
                if (inSingle) {
                    if (c == '\'') inSingle = false
                    continue
                }
                when (c) {
                    '"' -> inDouble = true
                    '\'' -> inSingle = true
                    '[' -> bracketDepth++
                    ']' -> {
                        bracketDepth--
                        if (bracketDepth <= 0) return true
                    }
                    '{' -> {
                        if (bracketDepth == 1 && braceDepth == 0) {
                            count++
                            if (count >= limit) return true
                        }
                        braceDepth++
                    }
                    '}' -> if (braceDepth > 0) braceDepth--
                }
            }
            return false
        }

        if (scanFragment(firstFragment)) return count to startLineIndex
        var idx = startLineIndex
        while (idx < lines.size) {
            val line = lines[idx]
            if (line.isNotBlank() && line[0] != ' ' && line[0] != '\t' && line[0] != ']' && line[0] != '}' && line[0] != ',') {
                break
            }
            idx++
            if (scanFragment(line)) break
        }
        return count to idx
    }

    /** 提取可导入的节点链接列表；超过 MAX_NODES 返回 null。 */
    private fun collectNodeLinks(value: String): List<String>? {
        val result = ArrayList<String>()
        for (rawLine in value.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val scheme = line.substringBefore("://", "").lowercase(Locale.ROOT)
            if (scheme in linkOnlyNodeSchemes && line.length > scheme.length + 3) {
                if (result.size >= MAX_NODES) return null
                result.add(line)
            }
        }
        return result
    }

    /** 粗略识别可导入的内容并估算节点数，最终以 mihomo 实际解析结果为准。 */
    private fun parseInline(raw: String): ClashImport {
        val text = raw.trim().removePrefix("\uFEFF").trim()
        if (exceedsMaxBytes(text)) return ClashImport.Unsupported("内容超过 4 MB，无法导入。")
        if (yamlProxiesRegex.containsMatchIn(text)) {
            val (error, count) = validateYamlAndCount(text)
            if (error != null) return ClashImport.Unsupported(error)
            return ClashImport.Inline(text, count)
        }
        val directLinks = collectNodeLinks(text)
            ?: return ClashImport.Unsupported("节点数量超过 $MAX_NODES 个上限，请精简后再导入。")
        if (directLinks.isNotEmpty()) {
            return ClashImport.Inline(directLinks.joinToString("\n"), directLinks.size)
        }
        // 通用订阅常把整份节点链接用 Base64 编码；直接原地校验并解码，避免额外的大字符串拷贝。
        decodeBase64Subscription(text)?.let { decoded ->
            if (exceedsMaxBytes(decoded)) return ClashImport.Unsupported("订阅内容超过 4 MB，无法导入。")
            val decodedLinks = collectNodeLinks(decoded)
                ?: return ClashImport.Unsupported("节点数量超过 $MAX_NODES 个上限，请精简后再导入。")
            if (decodedLinks.isNotEmpty()) {
                return ClashImport.Inline(decodedLinks.joinToString("\n"), decodedLinks.size)
            }
        }
        return ClashImport.Unsupported(
            "没有识别出订阅链接或节点链接。支持：订阅链接（https://…）、节点链接（ss://、vmess://、vless://、trojan://、" +
                "hysteria2://、tuic:// 等）和 Clash 配置文本。")
    }

    private fun decodeBase64Subscription(text: String): String? {
        var nonSpace = 0
        var hasUrlSafe = false
        var hasStandard = false
        for (i in 0 until text.length) {
            val c = text[i]
            if (c.isWhitespace()) continue
            nonSpace++
            when {
                c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '=' -> Unit
                c == '+' || c == '/' -> hasStandard = true
                c == '-' || c == '_' -> hasUrlSafe = true
                else -> return null
            }
        }
        if (nonSpace < 8 || (hasUrlSafe && hasStandard)) return null
        val flags = if (hasUrlSafe) Base64.URL_SAFE else Base64.DEFAULT
        val bytes = try {
            Base64.decode(text, flags)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return null
        return String(bytes, Charsets.UTF_8)
    }
}
