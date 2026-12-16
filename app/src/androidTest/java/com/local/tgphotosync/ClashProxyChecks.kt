package com.local.tgphotosync

import android.app.Instrumentation
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Base64
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.security.cert.Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

/**
 * 内置代理：导入识别规则；真实 mihomo 核心在模拟器上启动、识别 Clash 配置与节点链接、选择节点；
 * 经本机代理入口转发到本机测试服务；Telegram 请求改走本机代理；核心意外退出后自动重启。全程离线，节点均为保留测试地址。
 */
internal fun checkClashProxy(test: Instrumentation, output: Bundle) {
    val ctx = test.targetContext
    check(Build.VERSION.SDK_INT >= 30 && Build.HARDWARE == "ranchu")
    check(ctx.packageName == "com.local.tgphotosync.preview")
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork == null)

    checkClashImportRules()
    output.putString("clash_import_rules", "PASS: 订阅链接、一键导入链接、节点链接、Base64 订阅、Clash 配置均能识别，MTProxy 链接给出说明")

    // 内置的 mihomo 只有 64 位 ARM 版。x86 模拟器（例如 GitHub 托管的模拟器）虽能转译 App 里的 ARM 库，
    // 但核心作为独立程序运行时无法转译、启动即崩溃。此时只做上面的链接识别检查，核心相关检查明确记为跳过，
    // 在 ARM 设备（含 Apple 芯片电脑上的模拟器）上仍完整执行。
    val nativeAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
    if (nativeAbi != "arm64-v8a") {
        val skipped = "PASS: 跳过（本机处理器为 $nativeAbi，ARM 版代理核心无法在此运行，核心相关检查只在 ARM 设备上执行）"
        for (key in listOf("clash_core_nodes", "clash_forwarding", "clash_route_transport", "clash_links_and_restart")) {
            output.putString(key, skipped)
        }
        return
    }
    check(ClashCore.available(ctx)) { "预览包里没有可执行的内置代理核心" }
    val yaml = """
        |proxies:
        |  - {name: "本机直连测试", type: direct}
        |  - {name: "SS 示例", type: ss, server: 192.0.2.1, port: 8388, cipher: aes-128-gcm, password: offline}
        |  - {name: "Trojan 示例", type: trojan, server: 192.0.2.2, port: 443, password: offline, sni: example.com}
        |  - {name: "Hysteria2 示例", type: hysteria2, server: 192.0.2.3, port: 443, password: offline}
        |""".trimMargin()
    val echo = ServerSocket(0, 4, ClashCore.LOOPBACK)
    val echoThread = thread(isDaemon = true) {
        while (!echo.isClosed) {
            val client = try { echo.accept() } catch (_: Exception) { break }
            thread(isDaemon = true) { client.use { it.getInputStream().copyTo(it.getOutputStream()) } }
        }
    }
    val proxies = AtomicReference<Proxy?>()
    interceptTelegramProxy(proxies)
    ClashCore.allowLoopbackForTest = true
    Closeable {
        ClashCore.allowLoopbackForTest = false
        ClashCore.stop()
        ClashProfile.clear(ctx)
        echo.close()
        echoThread.join(2_000)
        ctx.getSharedPreferences("telegram_network", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }.use {
        // Clash 配置：核心识别中文节点名，并能选择节点。
        val parsed = ClashProfile.classify(yaml) as ClashImport.Inline
        check(parsed.nodes == 4) { "Clash 配置节点数估算不符：${parsed.nodes}" }
        check(ClashProfile.save(ctx, parsed, null))
        ClashCore.restart(ctx)
        val nodes = ClashCore.nodes(ctx)
        check(nodes.all.containsAll(listOf("本机直连测试", "SS 示例", "Trojan 示例", "Hysteria2 示例"))) { "核心识别的节点不符：$nodes" }
        ClashCore.select(ctx, "本机直连测试")
        check(ClashCore.nodes(ctx).selected == "本机直连测试")
        output.putString("clash_core_nodes", "PASS: mihomo 核心在模拟器上启动，Clash 配置里的中文节点名能列出并选择")

        // 经本机代理入口转发：HTTP CONNECT 隧道到本机测试服务，往返数据一致。
        val port = checkNotNull(ClashCore.currentPort())
        Socket().use { socket ->
            socket.connect(InetSocketAddress(ClashCore.LOOPBACK, port), 3_000)
            socket.soTimeout = 5_000
            val out = socket.getOutputStream()
            out.write("CONNECT 127.0.0.1:${echo.localPort} HTTP/1.1\r\nHost: 127.0.0.1:${echo.localPort}\r\n\r\n".toByteArray())
            out.flush()
            val head = StringBuilder()
            val input = socket.getInputStream()
            while (!head.endsWith("\r\n\r\n")) {
                val b = input.read()
                check(b >= 0) { "代理入口提前断开：$head" }
                head.append(b.toChar())
            }
            check(head.startsWith("HTTP/1.1 200")) { "代理入口没有建立隧道：${head.lineSequence().first()}" }
            val payload = "TgPhotoLy-内置代理往返".toByteArray()
            out.write(payload)
            out.flush()
            val back = ByteArray(payload.size)
            var read = 0
            while (read < back.size) {
                val n = input.read(back, read, back.size - read)
                check(n > 0)
                read += n
            }
            check(back.contentEquals(payload)) { "经内置代理往返的数据不一致" }
        }
        output.putString("clash_forwarding", "PASS: 经本机代理入口建立隧道到本机测试服务，往返数据一致")

        // Telegram 请求改走本机代理入口。
        TelegramRouteSettings(ctx).saveBuiltin(TelegramRouteMode.NODE_ONLY)
        check(TelegramRouteSettings(ctx).nodeKind() == TelegramNodeKind.BUILTIN)
        TelegramRouteTransport(ctx).connect(null, null).connection.disconnect()
        val used = checkNotNull(proxies.get()) { "Telegram 请求没有经过代理" }
        val address = used.address() as InetSocketAddress
        check(used.type() == Proxy.Type.HTTP && address.address.isLoopbackAddress && address.port == ClashCore.currentPort()) {
            "Telegram 请求没有走内置代理：$used"
        }
        output.putString("clash_route_transport", "PASS: Telegram 连接走了本机内置代理")

        // 核心意外退出：下次请求自动重启并换用新端口。
        ClashCore.killForTest()
        check(!ClashCore.isRunning())
        proxies.set(null)
        TelegramRouteTransport(ctx).connect(null, null).connection.disconnect()
        check(ClashCore.isRunning() && (proxies.get()?.address() as? InetSocketAddress)?.port == ClashCore.currentPort())

        // 节点链接：交给核心解析，与 Clash Verge 的识别方式一致。
        val vmess = "vmess://" + Base64.encodeToString(
            """{"v":"2","ps":"VMess 示例","add":"192.0.2.4","port":"443","id":"0b6b8c3e-4a2b-4f3a-9b1c-1d2e3f405162","aid":"0","net":"tcp","type":"none","tls":"tls"}"""
                .toByteArray(), Base64.NO_WRAP)
        val links = listOf(
            "ss://" + Base64.encodeToString("aes-128-gcm:offline".toByteArray(), Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING) +
                "@192.0.2.5:8388#SS%20链接",
            "trojan://offline@192.0.2.6:443?sni=example.com#Trojan%20链接",
            "vless://0b6b8c3e-4a2b-4f3a-9b1c-1d2e3f405162@192.0.2.7:443?encryption=none&security=tls&sni=example.com#VLESS%20链接",
            "hysteria2://offline@192.0.2.8:443?sni=example.com#Hy2%20链接",
            vmess
        )
        val subscription = Base64.encodeToString(links.joinToString("\n").toByteArray(), Base64.NO_WRAP)
        val fromBase64 = ClashProfile.classify(subscription) as ClashImport.Inline
        check(fromBase64.nodes == 5) { "Base64 订阅识别不符：${fromBase64.nodes}" }
        check(ClashProfile.save(ctx, fromBase64, null))
        ClashCore.restart(ctx)
        val linked = ClashCore.nodes(ctx).all
        check(linked.size == 5 && "VMess 示例" in linked && "Hy2 链接" in linked) { "核心识别的节点链接不符：$linked" }
        output.putString("clash_links_and_restart", "PASS: 核心崩溃后自动重启；ss、trojan、vless、hysteria2、vmess 节点链接均被核心识别")

        ClashCore.stop()
        check(!ClashCore.isRunning())
    }
}

private fun checkClashImportRules() {
    check(ClashProfile.classify(" https://example.com/sub?token=x ") == ClashImport.Subscription("https://example.com/sub?token=x"))
    check(ClashProfile.classify("clash://install-config?url=https%3A%2F%2Fexample.com%2Fsub&name=a") ==
        ClashImport.Subscription("https://example.com/sub"))
    // 订阅口令里的「+」和已编码的「%2F」只能解码一次，不能变成空格或「/」。
    check(ClashProfile.classify("clash://install-config?url=https%3A%2F%2Fexample.com%2Fsub%3Ftoken%3Da%2Bb%252F&name=x") ==
        ClashImport.Subscription("https://example.com/sub?token=a+b%2F")) { "一键导入链接被重复解码" }
    check(ClashProfile.classify("clash://install-config?url=https://example.com/s?t=a+b") ==
        ClashImport.Subscription("https://example.com/s?t=a+b")) { "未编码的一键导入链接里「+」被当成空格" }
    check(ClashProfile.classify("clash://install-config?name=x") is ClashImport.Unsupported)
    for (mtproxy in listOf("tg://proxy?server=1.2.3.4&port=443&secret=dd00", "https://t.me/proxy?server=a&port=1&secret=b")) {
        val result = ClashProfile.classify(mtproxy)
        check(result is ClashImport.Unsupported && "MTProxy" in result.reason) { "MTProxy 链接应给出说明：$result" }
    }
    val links = ClashProfile.classify("ss://abc@192.0.2.1:1#a\n\ntrojan://p@192.0.2.2:443#b\nhttps://example.com")
    check(links is ClashImport.Inline && links.nodes == 2) { "节点链接识别不符：$links" }
    check(ClashProfile.classify("随便写的文字") is ClashImport.Unsupported)
    check(ClashProfile.classify("") is ClashImport.Unsupported)
}

/** 记录 Telegram 请求使用的代理，返回不联网的假连接。 */
private fun interceptTelegramProxy(seen: AtomicReference<Proxy?>) {
    URL.setURLStreamHandlerFactory { protocol ->
        if (protocol != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL): URLConnection = error("应显式指定代理")

            override fun openConnection(url: URL, proxy: Proxy): URLConnection {
                check(url.host == "api.telegram.org")
                seen.set(proxy)
                return object : HttpsURLConnection(url) {
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = proxy != Proxy.NO_PROXY
                    override fun getCipherSuite() = "offline-test"
                    override fun getLocalCertificates(): Array<Certificate>? = null
                    override fun getServerCertificates(): Array<Certificate> = emptyArray()
                }
            }
        }
    }
}
