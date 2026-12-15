package com.local.tgphotosync

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.ArrayDeque

internal data class ClashNodes(val all: List<String>, val selected: String?)

/**
 * 内置代理核心 mihomo 的运行管理。核心作为子进程运行，只监听本机 127.0.0.1：
 * 一个代理入口给本软件的 Telegram 请求使用，一个带随机口令的控制接口用于列出、选择和测速节点。
 * 不接管整机网络，不需要 VPN 权限。
 */
internal object ClashCore {
    const val GROUP = "TELEGRAM"
    private const val CORE = "libmihomo.so"
    private const val READY_TIMEOUT_MS = 15_000L
    /** 节点文件由核心在接口就绪后异步读取，最多再等这么久。 */
    private const val NODES_TIMEOUT_MS = 5_000L
    private const val PLACEHOLDER = "COMPATIBLE"
    /** 测速访问的地址：直接测到 Telegram 机器人接口的连通时间。 */
    private const val DELAY_URL = "https://api.telegram.org"

    /** 核心只监听 IPv4 的 127.0.0.1；安卓的 getLoopbackAddress() 返回 IPv6 的 ::1，不能混用。 */
    val LOOPBACK: InetAddress = InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1))

    private class Running(val process: Process, val mixedPort: Int, val controllerPort: Int, val secret: String)

    @Volatile private var running: Running? = null
    private val output = ArrayDeque<String>()
    private val recentStarts = ArrayDeque<Long>()

    fun binary(context: Context): File = File(context.applicationInfo.nativeLibraryDir, CORE)

    /** 本机型号是否带有核心（只打包了 64 位 ARM 版本）。 */
    fun available(context: Context): Boolean = binary(context).canExecute()

    fun isRunning(): Boolean = running?.process?.isAlive == true

    /** 当前本机代理端口，未运行时为 null。 */
    fun currentPort(): Int? = running?.takeIf { it.process.isAlive }?.mixedPort

    /** 离线检查用：模拟核心意外退出。 */
    internal fun killForTest() {
        running?.process?.destroyForcibly()?.waitFor()
    }

    /** 确保核心在运行并返回本机代理端口。核心意外退出时自动重新启动。 */
    @Synchronized
    fun ensureRunning(context: Context): Int {
        running?.takeIf { it.process.isAlive }?.let { return it.mixedPort }
        running = null
        val app = context.applicationContext
        if (!available(app)) throw IOException("这台手机的处理器不支持内置代理（只支持 64 位 ARM 手机）。")
        if (!ClashProfile.exists(app)) throw IOException("还没有导入内置代理的订阅或节点。")
        val now = SystemClock.elapsedRealtime()
        while (recentStarts.isNotEmpty() && now - recentStarts.first > 60_000L) recentStarts.removeFirst()
        if (recentStarts.size >= 5) throw IOException("内置代理一分钟内多次启动失败，请检查节点后重试。")
        recentStarts.addLast(now)
        return start(app).mixedPort
    }

    @Synchronized
    fun stop() {
        running?.process?.let { process ->
            process.destroy()
            if (!waitExit(process, 2_000)) process.destroyForcibly()
        }
        running = null
    }

    /** 节点内容变化后重新启动，让核心读取新的节点。 */
    @Synchronized
    fun restart(context: Context): Int {
        stop()
        recentStarts.clear()
        return ensureRunning(context)
    }

    fun nodes(context: Context): ClashNodes {
        val body = request(context, "GET", "/proxies/$GROUP")
        val json = JSONObject(body)
        // 节点组为空时核心会放一个占位节点 COMPATIBLE（等同直连），不展示给用户。
        val all = json.optJSONArray("all")?.let { array -> (0 until array.length()).map(array::getString) }.orEmpty()
            .filter { it != PLACEHOLDER }
        return ClashNodes(all, json.optString("now").takeIf { it.isNotEmpty() && it != PLACEHOLDER })
    }

    fun select(context: Context, name: String) {
        request(context, "PUT", "/proxies/$GROUP", JSONObject().put("name", name).toString())
    }

    /** 返回毫秒延迟；不通时返回 null。 */
    fun delay(context: Context, name: String, timeoutMs: Int = 5_000): Int? = try {
        val path = "/proxies/${encode(name)}/delay?timeout=$timeoutMs&url=${encode(DELAY_URL)}"
        JSONObject(request(context, "GET", path, readTimeoutMs = timeoutMs + 3_000)).optInt("delay", -1).takeIf { it > 0 }
    } catch (_: IOException) {
        null
    } catch (_: org.json.JSONException) {
        // 核心返回的不是 JSON（例如节点名在核心里已不存在），按不通处理。
        null
    }

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun start(context: Context): Running {
        val work = ClashProfile.dir(context)
        val mixed = freePort()
        val controller = freePort()
        val secret = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        File(work, "config.yaml").writeText(config(mixed, controller, secret), Charsets.UTF_8)
        synchronized(output) { output.clear() }
        val process = ProcessBuilder(binary(context).path, "-d", work.path, "-f", File(work, "config.yaml").path)
            .directory(work).redirectErrorStream(true).start()
        Thread({
            try {
                process.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(output) {
                        output.addLast(line.take(300))
                        while (output.size > 30) output.removeFirst()
                    }
                }
            } catch (_: IOException) {
            }
        }, "TgPhotoLy-clash-log").apply { isDaemon = true }.start()
        val candidate = Running(process, mixed, controller, secret)
        val deadline = SystemClock.elapsedRealtime() + READY_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!process.isAlive) throw IOException("内置代理启动失败：${failureHint()}")
            val ready = try {
                raw(candidate, "GET", "/version", null, 2_000).contains("version")
            } catch (_: IOException) { false }
            if (ready && listening(mixed)) {
                awaitNodes(candidate)
                running = candidate
                return candidate
            }
            Thread.sleep(150)
        }
        process.destroyForcibly()
        throw IOException("内置代理启动超时，请稍后重试。")
    }

    /** 接口就绪时节点文件可能还没读完，组里只有占位节点；等到出现真实节点或超时（文件里确实没有可用节点）。 */
    private fun awaitNodes(candidate: Running) {
        val end = SystemClock.elapsedRealtime() + NODES_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < end && candidate.process.isAlive) {
            val loaded = try {
                val all = JSONObject(raw(candidate, "GET", "/proxies/$GROUP", null, 2_000)).optJSONArray("all")
                all != null && (0 until all.length()).any { all.getString(it) != PLACEHOLDER }
            } catch (_: IOException) { false } catch (_: org.json.JSONException) { false }
            if (loaded) return
            Thread.sleep(100)
        }
    }

    /** 从核心输出里找出最有用的一行，去掉时间等噪声。 */
    private fun failureHint(): String {
        val lines = synchronized(output) { output.toList() }
        val line = lines.lastOrNull { "level=fatal" in it || "level=error" in it } ?: lines.lastOrNull()
        val message = line?.let { Regex("msg=\"?([^\"]*)").find(it)?.groupValues?.get(1) ?: it }?.take(160)
        return when {
            message == null -> "核心没有输出原因"
            "proxy" in message.lowercase() || "parse" in message.lowercase() -> "节点内容无法识别（$message）"
            else -> message
        }
    }

    private fun config(mixed: Int, controller: Int, secret: String) = """
        |# 由 TgPhotoLy 生成，只供本软件连接 Telegram 使用，只监听本机。
        |mixed-port: $mixed
        |allow-lan: false
        |bind-address: 127.0.0.1
        |mode: rule
        |log-level: warning
        |ipv6: true
        |unified-delay: true
        |external-controller: 127.0.0.1:$controller
        |secret: "$secret"
        |profile:
        |  store-selected: true
        |proxy-providers:
        |  subscription:
        |    type: file
        |    path: ./profile.yaml
        |    health-check:
        |      enable: false
        |proxy-groups:
        |  - name: $GROUP
        |    type: select
        |    use:
        |      - subscription
        |rules:
        |  - MATCH,$GROUP
        |""".trimMargin()

    private fun freePort(): Int = ServerSocket(0, 1, LOOPBACK).use { it.localPort }

    private fun listening(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(LOOPBACK, port), 500); true }
    } catch (_: IOException) { false }

    private fun waitExit(process: Process, timeoutMs: Long): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (process.isAlive && SystemClock.elapsedRealtime() < end) Thread.sleep(50)
        return !process.isAlive
    }

    private fun request(context: Context, method: String, path: String, body: String? = null,
                        readTimeoutMs: Int = 5_000): String {
        ensureRunning(context)
        val current = running ?: throw IOException("内置代理没有运行。")
        return raw(current, method, path, body, readTimeoutMs)
    }

    /**
     * 访问本机控制接口。软件全局禁止明文连接，这里只对 127.0.0.1 发最简单的 HTTP/1.1 请求，不放宽安全设置。
     */
    private fun raw(target: Running, method: String, path: String, body: String?, readTimeoutMs: Int): String {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(LOOPBACK, target.controllerPort), 2_000)
            socket.soTimeout = readTimeoutMs
            val payload = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
            val head = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: 127.0.0.1\r\n")
                append("Authorization: Bearer ${target.secret}\r\n")
                append("Connection: close\r\n")
                if (body != null) append("Content-Type: application/json\r\n")
                append("Content-Length: ${payload.size}\r\n\r\n")
            }
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.ISO_8859_1))
                write(payload)
                flush()
            }
            val response = socket.getInputStream().readBytes()
            val split = indexOf(response, "\r\n\r\n".toByteArray(), 0)
            if (split < 0) throw IOException("内置代理控制接口没有回应。")
            val headers = String(response, 0, split, Charsets.ISO_8859_1)
            val status = headers.substringBefore("\r\n").split(' ').getOrNull(1)?.toIntOrNull()
                ?: throw IOException("内置代理控制接口没有回应。")
            var content = response.copyOfRange(split + 4, response.size)
            if (headers.contains("Transfer-Encoding: chunked", ignoreCase = true)) content = unchunk(content)
            if (status !in 200..299) throw IOException("内置代理控制接口返回 $status")
            return content.toString(Charsets.UTF_8)
        }
    }

    /** 按字节还原分块传输的内容，避免中文节点名被拆在两块之间时出现乱码。 */
    private fun unchunk(value: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var position = 0
        val crlf = "\r\n".toByteArray()
        while (position < value.size) {
            val lineEnd = indexOf(value, crlf, position)
            if (lineEnd < 0) break
            val size = String(value, position, lineEnd - position, Charsets.ISO_8859_1).substringBefore(';').trim()
                .toIntOrNull(16) ?: break
            if (size == 0) break
            val start = lineEnd + 2
            val end = minOf(start + size, value.size)
            out.write(value, start, end - start)
            position = end + 2
        }
        return out.toByteArray()
    }

    private fun indexOf(data: ByteArray, pattern: ByteArray, from: Int): Int {
        outer@ for (i in from..data.size - pattern.size) {
            for (j in pattern.indices) if (data[i + j] != pattern[j]) continue@outer
            return i
        }
        return -1
    }
}
