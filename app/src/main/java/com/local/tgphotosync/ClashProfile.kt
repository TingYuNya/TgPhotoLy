package com.local.tgphotosync

import android.content.Context
import android.net.Uri
import android.util.Base64
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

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
    private const val MAX_BYTES = 8L * 1024 * 1024
    const val USER_AGENT = "clash.meta"

    /** mihomo 能识别的节点链接前缀。 */
    private val nodeSchemes = setOf("ss", "ssr", "vmess", "vless", "trojan", "hysteria", "hysteria2", "hy2", "tuic",
        "socks", "socks5", "socks5h", "http", "https", "wireguard", "wg", "anytls", "mieru")
    private val oneClickSchemes = setOf("clash", "clash-verge", "clashmeta", "mihomo", "flclash")

    internal fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun dir(context: Context): File = File(context.filesDir, "clash").apply { mkdirs() }

    fun file(context: Context): File = File(dir(context), "profile.yaml")

    fun exists(context: Context): Boolean = file(context).let { it.isFile && it.length() > 0 }

    fun subscriptionUrl(context: Context): String? = prefs(context).getString(KEY_URL, null)

    fun updatedAt(context: Context): Long = prefs(context).getLong(KEY_UPDATED, 0L)

    fun fromSubscription(context: Context): Boolean = prefs(context).getString(KEY_SOURCE, null) == "url"

    /** 识别粘贴或扫码得到的文字，不联网。 */
    fun classify(raw: String): ClashImport {
        val text = raw.trim().removePrefix("\uFEFF")
        if (text.isEmpty()) return ClashImport.Unsupported("请先粘贴订阅链接或节点链接，或者扫描二维码。")
        val firstLine = text.lineSequence().first().trim()
        val scheme = firstLine.substringBefore("://", "").lowercase(Locale.ROOT)
        if (isMtProxy(firstLine)) return ClashImport.Unsupported(
            "这是 Telegram 专用的 MTProxy 链接，内置代理不能使用。请到「Telegram 网络」页的「增强通道」里导入。")
        // 「一键导入」链接，例如 clash://install-config?url=…
        if (scheme in oneClickSchemes) {
            val url = oneClickUrl(firstLine)
            return if (url != null && isWebUrl(url)) ClashImport.Subscription(url)
                else ClashImport.Unsupported("这个一键导入链接里没有订阅地址。")
        }
        if (isWebUrl(firstLine) && text.lines().count { it.isNotBlank() } == 1) return ClashImport.Subscription(firstLine)
        return inline(text) ?: ClashImport.Unsupported(
            "没有识别出订阅链接或节点链接。支持：订阅链接（https://…）、节点链接（ss://、vmess://、vless://、trojan://、" +
                "hysteria2://、tuic:// 等）和 Clash 配置文本。")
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
        var target = URL(url)
        repeat(5) {
            val connection = target.openConnection() as HttpURLConnection
            if (connection !is HttpsURLConnection) throw IOException("订阅链接必须以 https:// 开头。")
            try {
                connection.connectTimeout = 15_000
                connection.readTimeout = 20_000
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("User-Agent", USER_AGENT)
                connection.setRequestProperty("Accept", "*/*")
                val code = connection.responseCode
                if (code in 300..399) {
                    val next = connection.getHeaderField("Location") ?: throw IOException("订阅服务器的跳转缺少地址。")
                    target = URL(target, next)
                    return@repeat
                }
                if (code !in 200..299) throw IOException("订阅服务器返回错误（HTTP $code），请确认链接没有过期。")
                val body = connection.inputStream.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        if (out.size() > MAX_BYTES) throw IOException("订阅内容超过 8 MB，无法导入。")
                    }
                    out.toString("UTF-8")
                }
                return inline(body) ?: throw IOException("订阅内容里没有识别到节点，请确认链接是 Clash 或通用订阅。")
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("订阅链接跳转次数过多。")
    }

    /** 保存节点内容。url 为 null 表示手动导入。 */
    fun save(context: Context, content: ClashImport.Inline, url: String?): Boolean {
        val target = file(context)
        val partial = File(target.path + ".part")
        partial.writeText(content.text, Charsets.UTF_8)
        if (!partial.renameTo(target)) return false
        return prefs(context).edit().putString(KEY_SOURCE, if (url == null) "inline" else "url")
            .putString(KEY_URL, url).putLong(KEY_UPDATED, System.currentTimeMillis()).commit()
    }

    fun clear(context: Context): Boolean {
        file(context).delete()
        return prefs(context).edit().clear().commit()
    }

    private fun isWebUrl(value: String) = value.startsWith("https://", true) || value.startsWith("http://", true)

    private fun isMtProxy(value: String): Boolean {
        val lower = value.lowercase(Locale.ROOT)
        return lower.startsWith("tg://proxy") || lower.startsWith("tg://socks") ||
            Regex("^https?://(www\\.)?(t|telegram)\\.(me|dog)/(proxy|socks)\\?").containsMatchIn(lower)
    }

    /** 粗略识别可导入的内容并估算节点数，最终以 mihomo 实际解析结果为准。 */
    private fun inline(raw: String): ClashImport.Inline? {
        val text = raw.trim().removePrefix("\uFEFF")
        if (Regex("(?m)^proxies\\s*:").containsMatchIn(text)) {
            val count = Regex("(?m)^\\s*-\\s*(\\{\\s*)?name\\s*:").findAll(text).count()
            return ClashImport.Inline(text, count).takeIf { count > 0 }
        }
        fun links(value: String) = value.lines().map { it.trim() }.filter { line ->
            val scheme = line.substringBefore("://", "").lowercase(Locale.ROOT)
            scheme in nodeSchemes && scheme !in setOf("http", "https") && line.length > scheme.length + 3
        }
        links(text).takeIf { it.isNotEmpty() }?.let { return ClashImport.Inline(it.joinToString("\n"), it.size) }
        // 通用订阅常把整份节点链接用 Base64 编码。
        val compact = text.replace(Regex("\\s"), "")
        for (flags in intArrayOf(Base64.DEFAULT, Base64.URL_SAFE)) {
            val decoded = runCatching { String(Base64.decode(compact, flags), Charsets.UTF_8) }.getOrNull() ?: continue
            links(decoded).takeIf { it.isNotEmpty() }?.let { return ClashImport.Inline(it.joinToString("\n"), it.size) }
        }
        return null
    }
}
