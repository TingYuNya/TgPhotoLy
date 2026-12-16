package com.local.tgphotosync

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process as AndroidProcess
import android.os.SystemClock
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Authenticator
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal data class ClashNodes(val all: List<String>, val selected: String?)

/**
 * 内置代理核心 mihomo 的运行管理。核心作为子进程运行，只监听本机 127.0.0.1：
 * 一个代理入口给本软件的 Telegram 请求使用，一个带随机口令的控制接口用于列出、选择和测速节点。
 * 不接管整机网络，不需要 VPN 权限。
 */
internal object ClashCore {
    const val GROUP = "TELEGRAM"
    private const val CORE = "libmihomo.so"
    private const val PID_FILE = ".pid"
    private const val READY_TIMEOUT_MS = 15_000L
    /** 节点文件由核心在接口就绪后异步读取，最多再等这么久。 */
    private const val NODES_TIMEOUT_MS = 5_000L
    private const val PLACEHOLDER = "COMPATIBLE"
    private const val MAX_CONTROL_RESPONSE_BYTES = 2 * 1024 * 1024
    /** 测速访问的地址：直接测到 Telegram 机器人接口的连通时间。 */
    private const val DELAY_URL = "https://api.telegram.org"

    /** 核心只监听 IPv4 的 127.0.0.1；安卓的 getLoopbackAddress() 返回 IPv6 的 ::1，不能混用。 */
    val LOOPBACK: InetAddress = InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1))

    /** 仅离线测试开启，允许本机回环回声转发检查。正式环境恒为 false。 */
    @Volatile internal var allowLoopbackForTest: Boolean = false

    private class Running(
        val generation: Long,
        val process: Process,
        val pidFile: File,
        val mixedPort: Int,
        val controllerPort: Int,
        val secret: String,
        val proxyUser: String?,
        val proxyPass: String?
    )

    private val pidRegex = Regex("pid=(\\d+)")
    private val generationCounter = AtomicLong(0L)
    private val authenticatorInstalled = AtomicBoolean(false)

    @Volatile private var running: Running? = null
    @Volatile private var starting: Boolean = false
    private val output = ArrayDeque<String>()
    private val recentStarts = ArrayDeque<Long>()

    fun binary(context: Context): File = File(context.applicationInfo.nativeLibraryDir, CORE)

    /** 本机原生处理器是否支持且带有可执行核心（仅提供 64 位 ARM 版本）。 */
    fun available(context: Context): Boolean =
        Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" && binary(context).canExecute()

    /** 非阻塞状态检查，供服务退出路径判断是否需要启动后台停止线程（包含启动中状态，防止孤儿进程泄漏）。 */
    @get:JvmName("getRunningFlag")
    val isRunning: Boolean
        get() = starting || running?.process?.isAlive == true

    fun isRunning(): Boolean = isRunning

    /** 当前本机代理端口，未运行时为 null。 */
    fun currentPort(): Int? = running?.takeIf { it.process.isAlive }?.mixedPort

    /** 当前会话的本机代理认证凭据；未运行或测试回环模式未启用认证时返回 null。 */
    fun proxyCredentials(): Pair<String, String>? {
        val current = running?.takeIf { it.process.isAlive } ?: return null
        val user = current.proxyUser ?: return null
        val pass = current.proxyPass ?: return null
        return user to pass
    }

    /** 离线检查用：模拟核心意外退出。 */
    internal fun killForTest() {
        running?.process?.destroyForcibly()?.waitFor()
    }

    /** 确保核心在运行并返回本机代理端口。核心意外退出时自动重新启动。 */
    fun ensureRunning(context: Context): Int = ensureProcess(context).mixedPort

    /** 原子获取当前运行实例的端口与会话认证凭据。 */
    internal fun ensureRunningWithCredentials(context: Context): Pair<Int, Pair<String, String>?> {
        val current = ensureProcess(context)
        val creds = if (current.proxyUser != null && current.proxyPass != null) {
            current.proxyUser to current.proxyPass
        } else null
        return current.mixedPort to creds
    }

    @Synchronized
    private fun ensureProcess(context: Context): Running {
        val existing = running
        if (existing != null) {
            if (existing.process.isAlive) return existing
            // 核心意外退出：清理旧状态并记一次失败后再尝试重启。
            running = null
            runCatching { existing.pidFile.delete() }
            recordFailureNow()
        }
        val app = context.applicationContext
        if (!available(app)) throw IOException("这台手机的处理器不支持内置代理（只支持 64 位 ARM 手机）。")
        if (!ClashProfile.exists(app)) throw IOException("还没有导入内置代理的订阅或节点。")
        pruneRecentFailures()
        if (recentStarts.size >= 5) throw IOException("内置代理一分钟内多次启动失败，请检查节点后重试。")
        return try {
            start(app)
        } catch (error: IOException) {
            recordFailureNow()
            throw error
        } catch (error: RuntimeException) {
            recordFailureNow()
            throw error
        }
    }

    @Synchronized
    fun stop() {
        val current = running ?: return
        running = null
        stopInstance(current)
    }

    private fun stopInstance(target: Running) {
        val process = target.process
        runCatching { process.destroy() }
        val exited = try {
            waitExit(process, 2_000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!exited) runCatching { process.destroyForcibly() }
        if (running == null || running?.generation == target.generation) {
            runCatching { target.pidFile.delete() }
        }
    }

    /** 节点内容变化后重新启动，让核心读取新的节点。 */
    @Synchronized
    fun restart(context: Context): Int {
        stop()
        recentStarts.clear()
        return ensureProcess(context).mixedPort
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
        starting = true
        try {
            val work = ClashProfile.dir(context)
            val pidFile = File(work, PID_FILE)
            cleanupStalePid(pidFile)
            val (mixed, controller) = allocatePortPair()
            val random = SecureRandom()
            val secret = randomHex(random, 24)
            val allowLoopback = isLoopbackTestAllowed(context)
            val proxyUser = if (allowLoopback) null else "tg_${randomHex(random, 8)}"
            val proxyPass = if (allowLoopback) null else randomHex(random, 24)
            if (proxyUser != null && proxyPass != null) ensureLoopbackAuthenticator()
            val configFile = File(work, "config.yaml")
            configFile.writeText(config(mixed, controller, secret, proxyUser, proxyPass, allowLoopback), Charsets.UTF_8)
            synchronized(output) { output.clear() }
            val generation = generationCounter.incrementAndGet()
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val process = ProcessBuilder(binary(context).path, "-d", work.path, "-f", configFile.path)
                .directory(work).redirectErrorStream(true).start()
            var published = false
            try {
                // 核心不需要标准输入，立即关闭以释放管道句柄。
                runCatching { process.outputStream.close() }
                extractPid(process)?.let { pid -> runCatching { pidFile.writeText(pid.toString(), Charsets.UTF_8) } }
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
                val candidate = Running(generation, process, pidFile, mixed, controller, secret, proxyUser, proxyPass)
                val deadline = SystemClock.elapsedRealtime() + READY_TIMEOUT_MS
                while (SystemClock.elapsedRealtime() < deadline) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    if (!process.isAlive) throw IOException("内置代理启动失败：${failureHint()}")
                    val ready = try {
                        raw(candidate, "GET", "/version", null, 2_000).contains("version")
                    } catch (_: IOException) { false }
                    if (ready && listening(mixed)) {
                        awaitNodes(candidate)
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        if (!process.isAlive) throw IOException("内置代理启动失败：${failureHint()}")
                        running = candidate
                        published = true
                        return candidate
                    }
                    Thread.sleep(150)
                }
                throw IOException("内置代理启动超时，请稍后重试。")
            } catch (t: Throwable) {
                if (!published) {
                    runCatching { process.destroyForcibly() }
                    runCatching { pidFile.delete() }
                }
                throw t
            }
        } finally {
            starting = false
        }
    }

    /** 接口就绪时节点文件可能还没读完，组里只有占位节点；等到出现真实节点或超时（文件里确实没有可用节点）。 */
    private fun awaitNodes(candidate: Running) {
        val end = SystemClock.elapsedRealtime() + NODES_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < end && candidate.process.isAlive) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val loaded = try {
                val all = JSONObject(raw(candidate, "GET", "/proxies/$GROUP", null, 2_000)).optJSONArray("all")
                all != null && (0 until all.length()).any { all.getString(it) != PLACEHOLDER }
            } catch (_: IOException) { false } catch (_: org.json.JSONException) { false }
            if (loaded) return
            Thread.sleep(100)
        }
    }

    /** 将核心内部错误映射为固定中文文案，避免把原始日志里的路径、口令或节点细节泄露到界面。 */
    private fun failureHint(): String {
        val lines = synchronized(output) { output.toList() }
        val combined = lines.joinToString("\n").lowercase(Locale.ROOT)
        return when {
            combined.isBlank() -> "核心没有输出原因，请重试"
            "address already in use" in combined || "bind:" in combined -> "本机代理端口被占用，请重试"
            "permission denied" in combined -> "无法启动代理核心，请检查应用安装完整性"
            "no such file" in combined -> "缺少节点配置文件，请重新导入"
            "yaml" in combined || "unmarshal" in combined || "parse" in combined || "proxy" in combined ->
                "节点配置格式无法识别，请检查订阅或节点内容"
            "unsupported" in combined || "cipher" in combined || "protocol" in combined ->
                "包含不支持的节点协议或加密方式，请更换节点"
            "timeout" in combined -> "代理核心初始化超时，请稍后重试"
            else -> "代理核心异常退出，请检查节点配置后重试"
        }
    }

    private fun config(
        mixed: Int,
        controller: Int,
        secret: String,
        proxyUser: String?,
        proxyPass: String?,
        allowLoopback: Boolean
    ): String = buildString {
        appendLine("# 由 TgPhotoLy 生成，只供本软件连接 Telegram 使用，只监听本机。")
        appendLine("mixed-port: $mixed")
        appendLine("allow-lan: false")
        appendLine("bind-address: 127.0.0.1")
        if (proxyUser != null && proxyPass != null) {
            appendLine("authentication:")
            appendLine("  - \"$proxyUser:$proxyPass\"")
        }
        appendLine("mode: rule")
        appendLine("log-level: warning")
        appendLine("ipv6: true")
        appendLine("unified-delay: true")
        appendLine("external-controller: 127.0.0.1:$controller")
        appendLine("secret: \"$secret\"")
        appendLine("profile:")
        appendLine("  store-selected: true")
        appendLine("proxy-providers:")
        appendLine("  subscription:")
        appendLine("    type: file")
        appendLine("    path: ./profile.yaml")
        appendLine("    health-check:")
        appendLine("      enable: false")
        appendLine("proxy-groups:")
        appendLine("  - name: $GROUP")
        appendLine("    type: select")
        appendLine("    use:")
        appendLine("      - subscription")
        appendLine("rules:")
        appendLine("  - DOMAIN,api.telegram.org,$GROUP")
        appendLine("  - DOMAIN-SUFFIX,telegram.org,$GROUP")
        appendLine("  - DOMAIN-SUFFIX,t.me,$GROUP")
        appendLine("  - DOMAIN-SUFFIX,telegram.me,$GROUP")
        appendLine("  - IP-CIDR,91.105.192.0/23,$GROUP,no-resolve")
        appendLine("  - IP-CIDR,91.108.4.0/22,$GROUP,no-resolve")
        appendLine("  - IP-CIDR,91.108.8.0/22,$GROUP,no-resolve")
        appendLine("  - IP-CIDR,91.108.12.0/22,$GROUP,no-resolve")
        appendLine("  - IP-CIDR,91.108.16.0/22,$GROUP,no-resolve")
        appendLine("  - IP-CIDR,91.108.20.0/22,$GROUP,no-resolve")
        appendLine("  - IP-CIDR,91.108.56.0/22,$GROUP,no-resolve")
        appendLine("  - IP-CIDR,149.154.160.0/20,$GROUP,no-resolve")
        appendLine("  - IP-CIDR,185.76.151.0/24,$GROUP,no-resolve")
        appendLine("  - IP-CIDR6,2001:b28:f23c::/48,$GROUP,no-resolve")
        appendLine("  - IP-CIDR6,2001:b28:f23d::/48,$GROUP,no-resolve")
        appendLine("  - IP-CIDR6,2001:b28:f23f::/48,$GROUP,no-resolve")
        appendLine("  - IP-CIDR6,2001:67c:4e8::/48,$GROUP,no-resolve")
        appendLine("  - IP-CIDR6,2a0a:f280::/32,$GROUP,no-resolve")
        if (allowLoopback) {
            appendLine("  - IP-CIDR,127.0.0.1/32,$GROUP,no-resolve")
        }
        appendLine("  - MATCH,REJECT")
    }

    /** 仅当处于可调试的 preview 包内，且显式测试标志打开或处于离线仪器化测试进程中时，允许本机回环测试规则。 */
    private fun isLoopbackTestAllowed(context: Context): Boolean {
        val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable || context.packageName != "com.local.tgphotosync.preview") return false
        if (allowLoopbackForTest) return true
        return try {
            Class.forName("com.local.tgphotosync.SyncRecoveryInstrumentation", false, ClashCore::class.java.classLoader)
            true
        } catch (_: ClassNotFoundException) {
            false
        }
    }

    /** 仅对本机回环且命中当前内置代理端口的 407 质询提供会话凭据，绝不向外部主机或手动代理发送。 */
    private fun ensureLoopbackAuthenticator() {
        if (!authenticatorInstalled.compareAndSet(false, true)) return
        Authenticator.setDefault(object : Authenticator() {
            override fun getPasswordAuthentication(): PasswordAuthentication? {
                if (requestorType != RequestorType.PROXY) return null
                val current = running?.takeIf { it.process.isAlive } ?: return null
                val user = current.proxyUser ?: return null
                val pass = current.proxyPass ?: return null
                if (requestingPort != current.mixedPort) return null
                val isLoopback = requestingSite?.isLoopbackAddress == true ||
                    requestingHost.equals("127.0.0.1", ignoreCase = true) ||
                    requestingHost.equals("localhost", ignoreCase = true)
                if (!isLoopback) return null
                return PasswordAuthentication(user, pass.toCharArray())
            }
        })
    }

    /** 同时持有两个回环套接字分配端口，确保 mixedPort 与 controllerPort 必然不同。 */
    private fun allocatePortPair(): Pair<Int, Int> {
        ServerSocket(0, 1, LOOPBACK).use { first ->
            ServerSocket(0, 1, LOOPBACK).use { second ->
                return first.localPort to second.localPort
            }
        }
    }

    private fun randomHex(random: SecureRandom, bytes: Int): String =
        ByteArray(bytes).also(random::nextBytes).joinToString("") { "%02x".format(Locale.ROOT, it) }

    private fun extractPid(process: Process): Int? =
        pidRegex.find(process.toString())?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }

    private fun cleanupStalePid(pidFile: File) {
        if (!pidFile.isFile) return
        val pid = runCatching { pidFile.readText(Charsets.UTF_8).trim().toIntOrNull() }.getOrNull()
        if (pid != null && pid > 0 && pid != AndroidProcess.myPid()) {
            val cmdline = runCatching { File("/proc/$pid/cmdline").readText(Charsets.ISO_8859_1) }.getOrNull()
            if (cmdline != null && CORE in cmdline) {
                runCatching { AndroidProcess.killProcess(pid) }
            }
        }
        runCatching { pidFile.delete() }
    }

    private fun pruneRecentFailures() {
        val now = SystemClock.elapsedRealtime()
        while (recentStarts.isNotEmpty() && now - recentStarts.first > 60_000L) recentStarts.removeFirst()
    }

    private fun recordFailureNow() {
        pruneRecentFailures()
        recentStarts.addLast(SystemClock.elapsedRealtime())
    }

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
        val current = ensureProcess(context)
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
            val response = readBounded(socket.getInputStream(), MAX_CONTROL_RESPONSE_BYTES)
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

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw IOException("内置代理控制接口返回数据过大。")
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    /** 按字节还原分块传输的内容，避免中文节点名被拆在两块之间时出现乱码。 */
    private fun unchunk(value: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var position = 0
        val crlf = "\r\n".toByteArray()
        while (position < value.size) {
            val lineEnd = indexOf(value, crlf, position)
            if (lineEnd < 0) break
            val size = String(value, position, lineEnd - position, Charsets.ISO_8859_1).substringBefore(';').trim()
                .toIntOrNull(16) ?: break
            if (size <= 0) break
            val start = lineEnd + 2
            val remaining = value.size - start
            if (remaining <= 0) break
            val chunkLen = minOf(size.toLong(), remaining.toLong()).toInt()
            out.write(value, start, chunkLen)
            val nextPos = start.toLong() + chunkLen + 2L
            if (nextPos > value.size) break
            position = nextPos.toInt()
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
