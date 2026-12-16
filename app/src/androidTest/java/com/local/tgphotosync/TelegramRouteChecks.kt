package com.local.tgphotosync

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Bundle
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.security.cert.Certificate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

internal fun checkTelegramRoutes(context: Context, output: Bundle) {
    val prefix = "routes-test-${UUID.randomUUID()}-"
    val namespaces = mutableSetOf<String>()
    val isolated = object : ContextWrapper(context) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            namespaces.add(prefix + name)
            return super.getSharedPreferences(prefix + name, mode)
        }
    }
    try {
        val settings = TelegramRouteSettings(isolated)
        val transport = TelegramRouteTransport(isolated)
        val token = "1:" + UUID.randomUUID()
        val direct = TelegramRoute.DIRECT
        val node = TelegramRoute.NODE
        check(settings.read() == TelegramRouteConfig(TelegramRouteMode.DIRECT_ONLY, "", 0))
        check(settings.lastConnectedRoute() == null && settings.lastUploadRoute() == null)
        val mode = TelegramRouteMode.NODE_ONLY
        listOf("example.org", "127.0.0.1", "2001:db8::1", "[::1]").forEach {
            check(parseTelegramRouteConfig(mode, it, "8080").port == 8080)
        }
        listOf("user:secret@host", "http://host", "host/path", "[host]", "500.0.0.1", "host:1080",
            "127.0.0.1\n/path", "socks5://host", "fe80::zz", "").forEach {
            check(runCatching { parseTelegramRouteConfig(mode, it, "3128") }.isFailure)
        }
        listOf("", "0", "65536", "-1", "3.4").forEach {
            check(runCatching { parseTelegramRouteConfig(mode, "localhost", it) }.isFailure)
        }
        output.putString("validation", "PASS")

        // Real Android HTTP CONNECT, aimed only at a loopback listener which rejects the tunnel.
        // The plain-text proxy request must not include Bot API paths, credentials, or media.
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 4_000
            val request = FutureTask {
                listener.accept().use { socket ->
                    socket.soTimeout = 2_000
                    val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.take(32).toList()
                    socket.getOutputStream().write(
                        "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()
                    )
                    headers
                }
            }
            Thread(request, "test-http-connect").start()
            settings.save(TelegramRouteConfig(mode, "127.0.0.1", listener.localPort))
            check(runCatching { transport.connect(token, "getMe") }.exceptionOrNull() is IOException)
            val headers = request.get(5, TimeUnit.SECONDS)
            check(headers.first().startsWith("CONNECT api.telegram.org:443 HTTP/"))
            check(headers.none { "/bot" in it || token in it || "Authorization:" in it })
            check(settings.lastConnectedRoute() == null)
        }
        output.putString("android_loopback_connect", "PASS")

        // Accept CONNECT but abort the TLS handshake. Android must send a TLS ClientHello next.
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 4_000
            val tunnel = FutureTask {
                listener.accept().use { socket ->
                    socket.soTimeout = 2_000
                    val input = socket.getInputStream()
                    val reader = input.bufferedReader(Charsets.US_ASCII)
                    check(reader.readLine().startsWith("CONNECT api.telegram.org:443 HTTP/"))
                    while (!reader.readLine().isNullOrEmpty()) { }
                    val reply = socket.getOutputStream()
                    reply.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                    check(input.read() == 22 && input.read() == 3)
                    reply.write(byteArrayOf(21, 3, 3, 0, 2, 2, 40))
                }
            }
            Thread(tunnel, "test-rejected-tls").start()
            settings.save(TelegramRouteConfig(mode, "127.0.0.1", listener.localPort))
            check(runCatching { transport.connect(token, "getMe") }.exceptionOrNull() is IOException)
            tunnel.get(5, TimeUnit.SECONDS)
            check(settings.lastConnectedRoute() == null)
        }
        output.putString("android_tunnel_requires_tls", "PASS")

        var failConnect: (TelegramRoute) -> Unit = {}
        var receipt = ""
        var targetReplies = emptyMap<String, String>()
        var responseStatus = 200
        var loseReceipt = false
        // 请求体写到第几个字节时断开；failOnClose 表示字节全部写出后在关闭时断开。
        var breakBodyAt: Int? = null
        var persistentBodyBreak: Int? = null
        var failOnClose = false
        var blockedStep: String? = null
        var steadyWrites = false
        var steadyReceipt = false
        var onDividerForm: ((String) -> Unit)? = null
        var requestedDisconnects = 0
        val attempts = mutableListOf<TelegramRoute>()
        val writes = mutableListOf<TelegramRoute>()
        // 打开输出流并不表示写出了请求体，单独记录首块数据交给了哪条线路。
        val firstBlocks = mutableListOf<TelegramRoute>()
        URL.setURLStreamHandlerFactory { protocol -> if (protocol != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL): URLConnection = error("未指定明确的传输路线")
            override fun openConnection(url: URL, proxy: Proxy): URLConnection {
                check(url.protocol == "https" && url.host == "api.telegram.org" && url.port == -1)
                val route = if (proxy == Proxy.NO_PROXY) direct else {
                    check(proxy.type() == Proxy.Type.HTTP && (proxy.address() as InetSocketAddress).hostString == "127.0.0.1")
                    node
                }
                return object : HttpsURLConnection(url) {
                    private val release = CountDownLatch(1)
                    private val step = blockedStep
                    private fun stall(at: String) {
                        if (step != at) return
                        check(release.await(5, TimeUnit.SECONDS)) { "相册请求在 $at 没有获释" }
                        throw IOException("模拟系统中止无进展连接")
                    }
                    override fun connect() {
                        attempts += route
                        check(!instanceFollowRedirects)
                        failConnect(route)
                    }
                    override fun disconnect() {
                        if (Thread.currentThread().name.startsWith("TgPhotoLy-net-cancel-")) requestedDisconnects++
                        release.countDown()
                    }
                    override fun usingProxy() = route == node
                    override fun getCipherSuite() = "offline-test"
                    override fun getLocalCertificates(): Array<Certificate>? = null
                    override fun getServerCertificates(): Array<Certificate> = emptyArray()
                    override fun getOutputStream(): java.io.OutputStream {
                        writes += route
                        stall("open")
                        val limit = persistentBodyBreak ?: breakBodyAt
                        val closeFails = failOnClose
                        breakBodyAt = null
                        failOnClose = false
                        return object : ByteArrayOutputStream() {
                            override fun write(b: ByteArray, off: Int, len: Int) {
                                if (len > 0 && size() == 0) firstBlocks += route
                                stall("write")
                                if (steadyWrites) Thread.sleep(100)
                                if (limit != null && size() + len > limit) {
                                    super.write(b, off, limit - size())
                                    throw IOException("模拟上传途中断网")
                                }
                                super.write(b, off, len)
                            }
                            override fun close() {
                                stall("close")
                                if (closeFails) throw IOException("模拟请求体写完后断网")
                                if (url.path.endsWith("/sendMessage")) onDividerForm?.invoke(toString("UTF-8"))
                            }
                        }
                    }
                    override fun getResponseCode(): Int {
                        stall("receipt")
                        if (loseReceipt) throw IOException("模拟回执丢失")
                        return responseStatus
                    }
                    override fun getInputStream(): InputStream {
                        val input = (targetReplies[url.path.substringAfterLast('/')] ?: receipt).byteInputStream()
                        if (!steadyReceipt) return input
                        return object : FilterInputStream(input) {
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                Thread.sleep(100)
                                return super.read(b, off, minOf(8, len))
                            }
                        }
                    }
                    override fun getErrorStream() = receipt.byteInputStream()
                }
            }
        } }
        fun set(mode: TelegramRouteMode, unavailable: TelegramRoute? = null) {
            settings.save(TelegramRouteConfig(mode, "127.0.0.1", 3128))
            attempts.clear()
            writes.clear()
            firstBlocks.clear()
            failConnect = { if (it == unavailable) throw ConnectException("模拟建连失败") }
        }
        fun probe() = transport.connect(null, null) { it.requestMethod = "HEAD" }.also { it.connection.disconnect() }.route

        for (choice in TelegramRouteMode.values()) {
            set(choice)
            check(probe() == choice.routes.first() && attempts == listOf(choice.routes.first()))
        }
        set(TelegramRouteMode.DIRECT_FIRST, direct)
        check(probe() == node && attempts == listOf(direct, node) && settings.lastConnectedRoute() == node)
        set(TelegramRouteMode.NODE_FIRST, node)
        check(probe() == direct && attempts == listOf(node, direct))
        set(TelegramRouteMode.NODE_ONLY, node)
        val closed = runCatching { probe() }.exceptionOrNull()
        check(closed is TelegramRouteFailure && closed.attempts == listOf(node) && attempts == listOf(node))
        set(TelegramRouteMode.DIRECT_ONLY, direct)
        check(runCatching { probe() }.isFailure && attempts == listOf(direct))
        set(TelegramRouteMode.NODE_FIRST)
        failConnect = { throw SSLHandshakeException("模拟证书校验失败").apply { initCause(CertificateException("证书不受信任")) } }
        check(runCatching { probe() }.isFailure && attempts == listOf(node))
        set(TelegramRouteMode.DIRECT_FIRST)
        failConnect = { throw SSLPeerUnverifiedException("模拟主机名不匹配") }
        check(runCatching { probe() }.isFailure && attempts == listOf(direct))
        set(TelegramRouteMode.DIRECT_FIRST)
        // 握手途中被重置，没有证书校验原因，应改走节点。
        failConnect = { if (it == direct) throw SSLHandshakeException("模拟握手被重置") }
        check(probe() == node && attempts == listOf(direct, node))
        set(TelegramRouteMode.NODE_ONLY)
        failConnect = { throw SSLHandshakeException("模拟握手被重置") }
        check(runCatching { probe() }.isFailure && attempts == listOf(node))
        set(TelegramRouteMode.NODE_FIRST)
        failConnect = {
            settings.save(TelegramRouteConfig(mode, "127.0.0.1", 3128))
            throw ConnectException("节点故障同时切为仅节点")
        }
        check(runCatching { probe() }.isFailure && attempts == listOf(node))
        output.putString("four_routes_and_tls_failure", "PASS")

        set(TelegramRouteMode.NODE_FIRST, node)
        receipt = """{"ok":true,"result":{"id":1234,"type":"private","first_name":"test"}}"""
        check(checkHomeRealtimeTarget(isolated, token, "1234") is RealtimeTargetCheckResult.Verified)
        check(attempts == listOf(node, direct) && writes == listOf(direct))
        check(settings.lastUploadRoute() == null)
        output.putString("target_uses_selected_route", "PASS")

        set(TelegramRouteMode.DIRECT_ONLY)
        val group = "-10024"
        fun groupPermissions(documents: Boolean) =
            """{"ok":true,"result":{"id":$group,"type":"supergroup","title":"测试群","permissions":{"can_send_messages":true,"can_send_documents":$documents,"can_send_photos":false,"can_send_videos":false}}}"""
        targetReplies = mapOf(
            "getChat" to groupPermissions(true),
            "getMe" to """{"ok":true,"result":{"is_bot":true,"id":1}}""",
            "getChatMember" to """{"ok":true,"result":{"status":"member","user":{"id":1,"is_bot":true}}}"""
        )
        check(checkHomeRealtimeTarget(isolated, token, group) is RealtimeTargetCheckResult.Verified)
        targetReplies = targetReplies + ("getChat" to groupPermissions(false))
        check(checkHomeRealtimeTarget(isolated, token, group) is RealtimeTargetCheckResult.Rejected)
        targetReplies = emptyMap()
        output.putString("group_document_permission", "PASS: a documents-only group passes, a group denying documents fails")

        for ((status, json, credentialCode) in listOf(
            Triple(404, """{"ok":false,"error_code":404,"description":"Not Found"}""", null),
            Triple(401, """{"ok":false,"error_code":"401"}""", null),
            Triple(401, """{"ok":false,"error_code":404,"error_code":401}""", null),
            Triple(401, """{"ok":false,"error_code":401,"description":"Unauthorized"}""", 401)
        )) {
            responseStatus = status
            receipt = json
            val result = checkHomeRealtimeTarget(isolated, token, group)
            check(result is RealtimeTargetCheckResult.Rejected && result.credentialError == credentialCode)
        }
        responseStatus = 200
        output.putString("target_definite_auth_only", "PASS: only a well-formed Telegram 401 invalidates a credential")

        val sender = TelegramSender(isolated, token, {}, {})
        receipt = TelegramReceiptFixtures.document(123, -10001)
        fun upload(channel: String) {
            sender.sendDocument(channel, "test.jpg", "", 3L) { byteArrayOf(1, 2, 3).inputStream() }
        }
        set(TelegramRouteMode.DIRECT_FIRST, direct)
        upload("-10001")
        check(attempts == listOf(direct, node) && writes == listOf(node) && settings.lastUploadRoute() == node)
        set(TelegramRouteMode.DIRECT_FIRST)
        loseReceipt = true
        check(runCatching { upload("-10002") }.exceptionOrNull() is DeliveryUnconfirmed)
        check(attempts == listOf(direct) && writes == listOf(direct) && settings.lastUploadRoute() == node)
        check(settings.lastConnectedRoute() == direct)
        output.putString("media_fallback_before_body_only", "PASS")

        // 请求体未写完就断开：不留待核对，退避后自动重发。快进时钟避免真实等待。
        var fakeNow = 0L
        val cooldowns = mutableListOf<String>()
        val fastRetry = TelegramConnectionRetry({ it?.let(cooldowns::add) }, now = { fakeNow += 600_000L; fakeNow })
        var armed = 0
        var cleared = 0
        val retrying = TelegramSender(isolated, token, {}, {}, connectionRetry = fastRetry)
        fun uploadTracked(channel: String) = retrying.sendDocument(channel, "test.jpg", "", 3L,
            beforeTransmit = { armed++ }, definitelyNotDelivered = { cleared++ }, galleryOriginal = true) { byteArrayOf(1, 2, 3).inputStream() }
        set(TelegramRouteMode.DIRECT_ONLY)
        loseReceipt = false
        receipt = TelegramReceiptFixtures.document(123, -10003)
        breakBodyAt = 40
        val partial = runCatching { uploadTracked("-10003") }.exceptionOrNull()
        check(partial is MediaFailure && partial.code == "NET-BODY" && cooldowns.isEmpty())
        check(writes.size == 1 && armed == 1 && cleared == 1)
        set(TelegramRouteMode.DIRECT_ONLY)
        armed = 0
        cleared = 0
        persistentBodyBreak = 40
        val exhausted = try {
            runCatching { uploadTracked("-10203") }.exceptionOrNull()
        } finally {
            persistentBodyBreak = null
        }
        check(exhausted is MediaFailure && exhausted.code == "NET-BODY" && exhausted.scope == FailureScope.ITEM)
        check(writes.size == 1 && armed == 1 && cleared == 1 && cooldowns.isEmpty()) { "相册坏件应立即让出队列，无全局冷却" }
        receipt = TelegramReceiptFixtures.document(124, -10203, 3)
        uploadTracked("-10203")
        check(writes.size == 2 && armed == 2 && cleared == 1)
        output.putString("gallery_body_retry_limit", "PASS: one interrupted gallery body immediately yielded without shared cooldown; the next document succeeded")
        val bounded = TelegramSender(isolated, token, {}, {}, connectionRetry = fastRetry, galleryInactivityMs = 450)
        for ((index, step) in listOf("open", "write", "close", "receipt").withIndex()) {
            set(TelegramRouteMode.DIRECT_ONLY)
            blockedStep = step
            armed = 0
            cleared = 0
            val failure = try {
                runCatching {
                    bounded.sendDocument((-12020 - index).toString(), "picture.jpg", "", 3,
                        beforeTransmit = { armed++ }, definitelyNotDelivered = { cleared++ },
                        galleryOriginal = true) { byteArrayOf(1, 2, 3).inputStream() }
                }.exceptionOrNull()
            } finally {
                blockedStep = null
            }
            if (step in setOf("open", "write"))
                check(failure is MediaFailure && failure.code == "NET-BODY" && cleared == 1)
            else check(failure is DeliveryUnconfirmed && failure.diagnostic.contains("NET-TIMEOUT") && cleared == 0)
            check(armed == 1 && writes.size == 1 && requestedDisconnects == index + 1)
        }
        // 总时长超过无进展阈值，但每次写入都有进展。这条新连接不应被上一项的定时器中止。
        val steady = ByteArray(64 * 1024 * 8)
        val transferTarget = -12025L
        receipt = TelegramReceiptFixtures.document(123, transferTarget, steady.size.toLong())
        steadyWrites = true
        steadyReceipt = true
        try {
            bounded.sendDocument(transferTarget.toString(), "steady.jpg", "", steady.size.toLong(), galleryOriginal = true) {
                steady.inputStream()
            }
        } finally {
            steadyWrites = false
            steadyReceipt = false
        }
        check(requestedDisconnects == 4)
        output.putString("gallery_transfer_inactivity", "PASS: no progress opening, writing, closing and awaiting a receipt is isolated; slow progress completes; no stale timer")
        val totalLimited = TelegramSender(isolated, token, {}, {}, connectionRetry = fastRetry,
            galleryInactivityMs = 2_000, galleryTotalMs = 450)
        // 请求体与回执各自每 100 毫秒产生进展；总时限仍应结束传输，并按请求是否已交完整决定是否清除记录。
        for (slowBody in listOf(true, false)) {
            set(TelegramRouteMode.DIRECT_ONLY)
            armed = 0
            cleared = 0
            val target = if (slowBody) -12026L else -12027L
            receipt = TelegramReceiptFixtures.document(125, target, steady.size.toLong())
            steadyWrites = slowBody
            steadyReceipt = !slowBody
            val failure = try {
                runCatching {
                    totalLimited.sendDocument(target.toString(), "deadline.jpg", "", steady.size.toLong(),
                        beforeTransmit = { armed++ }, definitelyNotDelivered = { cleared++ },
                        galleryOriginal = true) { steady.inputStream() }
                }.exceptionOrNull()
            } finally {
                steadyWrites = false
                steadyReceipt = false
            }
            if (slowBody) {
                check(failure is MediaFailure && failure.code == "NET-BODY" && "总时限" in failure.reason && cleared == 1)
            } else {
                check(failure is DeliveryUnconfirmed && "NET-TIMEOUT" in failure.reason && "总时限" in failure.reason && cleared == 0)
            }
            check(armed == 1 && writes.size == 1)
        }
        val nextTarget = -12028L
        receipt = TelegramReceiptFixtures.document(126, nextTarget, 3)
        totalLimited.sendDocument(nextTarget.toString(), "next.jpg", "", 3, galleryOriginal = true) {
            byteArrayOf(1, 2, 3).inputStream()
        }
        check(writes.size == 2)
        output.putString("gallery_transfer_total_deadline", "PASS: continued writes and receipt reads reach the total deadline, preserve the correct delivery state, and the next photo succeeds")
        set(TelegramRouteMode.DIRECT_ONLY)
        armed = 0
        cleared = 0
        failOnClose = true
        check(runCatching { uploadTracked("-10004") }.exceptionOrNull() is DeliveryUnconfirmed)
        check(writes.size == 1 && armed == 1 && cleared == 0)
        output.putString("incomplete_body_retries", "PASS")

        set(TelegramRouteMode.DIRECT_ONLY)
        val gate = TelegramRateGate(isolated)
        val switchRoute = FutureTask {
            Thread.sleep(100)
            settings.save(TelegramRouteConfig(mode, "127.0.0.1", 3128))
        }
        failConnect = { route ->
            if (route == direct) {
                gate.awaitTurn("-10005") {}
                Thread(switchRoute, "queued-route-change").start()
            }
        }
        receipt = TelegramReceiptFixtures.document(125, -10005)
        armed = 0
        cleared = 0
        uploadTracked("-10005")
        switchRoute.get(2, TimeUnit.SECONDS)
        check(attempts == listOf(direct, node) && writes == listOf(node) && armed == 2 && cleared == 1)
        output.putString("queued_route_change", "PASS: connected direct route wrote zero bodies; same file sent once via proxy")

        val staged = File.createTempFile("route-gallery-", ".jpg", isolated.cacheDir)
        try {
            staged.writeBytes(byteArrayOf(1, 2, 3))
            for (native in listOf(false, true)) {
                set(TelegramRouteMode.DIRECT_ONLY)
                armed = 0
                cleared = 0
                val target = if (native) -12030L else -12029L
                receipt = if (native) TelegramReceiptFixtures.livePhoto(129, target)
                    else TelegramReceiptFixtures.document(129, target, staged.length())
                val checks = mutableListOf<TelegramRoute>()
                val starts = mutableListOf<TelegramRoute>()
                sendStagedPhotoOrDocument(retrying, target.toString(), staged.name, "", staged,
                    MotionParts(1, 1, 2, "image/jpeg"), native, { armed++ }, { cleared++ },
                    onStart = { starts += attempts.last() }, beforeGalleryAttempt = {
                        checks += attempts.last()
                        if (checks.size == 1) settings.save(TelegramRouteConfig(mode, "127.0.0.1", 3128))
                    }) { _, _ -> error("首块前改线不应触发媒体重试") }
                check(attempts == listOf(direct, node) && writes == attempts && checks == attempts)
                check(armed == 2 && cleared == 1 && starts == listOf(node) && firstBlocks == listOf(node)) {
                    "复核原件时切换线路，旧线路应清除检查点、零写入且不扣发送次数"
                }
            }
        } finally {
            staged.delete()
        }
        for (revoke in listOf(true, false)) {
            set(TelegramRouteMode.DIRECT_ONLY)
            armed = 0
            cleared = 0
            var authorized = true
            var starts = 0
            val guarded = TelegramSender(isolated, token, {}, {}, connectionRetry = fastRetry,
                galleryInactivityMs = 450, beforeBodyWrite = { if (!authorized) throw InterruptedException() })
            val failure = runCatching {
                guarded.sendDocument(if (revoke) "-12031" else "-12032", "photo.jpg", "", 3L,
                    beforeTransmit = { armed++ }, definitelyNotDelivered = { cleared++ },
                    onRequestStart = { starts++ }, galleryOriginal = true, beforeGalleryAttempt = {
                        if (revoke) authorized = false else Thread.sleep(550)
                    }) { byteArrayOf(1, 2, 3).inputStream() }
            }.exceptionOrNull()
            if (revoke) check(failure is InterruptedException)
            else check(failure is MediaFailure && failure.code == "MEDIA-READ")
            check(armed == 1 && cleared == 1 && starts == 0 && firstBlocks.isEmpty())
        }
        output.putString("gallery_preflight_route_change",
            "PASS: documents and live photos only counted and wrote on the new route; revoked or timed-out checks wrote nothing")

        // 建连后另一频道触发 429，本通道闲置超过上限：旧连接不写请求体，清除检查点后重连，只发送一次。
        set(TelegramRouteMode.DIRECT_ONLY)
        var deferred = false
        failConnect = {
            if (!deferred) {
                deferred = true
                gate.deferAll(2)
            }
        }
        val idleLimited = TelegramSender(isolated, token, {}, {}, connectionRetry = fastRetry, idleConnectionLimitMs = 500L)
        receipt = TelegramReceiptFixtures.document(126, -10006)
        armed = 0
        cleared = 0
        idleLimited.sendDocument("-10006", "test.jpg", "", 3L,
            beforeTransmit = { armed++ }, definitelyNotDelivered = { cleared++ }) { byteArrayOf(1, 2, 3).inputStream() }
        check(attempts == listOf(direct, direct) && writes == listOf(direct) && armed == 2 && cleared == 1) {
            "闲置连接重连结果不符：建连 $attempts，写出 $writes，登记 $armed，清除 $cleared"
        }
        output.putString("idle_connection_reconnects",
            "PASS: a connection idled by a 429 wait wrote zero bodies, was replaced, and the file was sent once without a pending receipt")

        fun setReceipt(status: Int, body: String) {
            set(TelegramRouteMode.DIRECT_ONLY)
            armed = 0
            cleared = 0
            responseStatus = status
            receipt = body
        }
        val month = checkNotNull(dividerFor(java.time.LocalDate.of(2026, 12, 7), null))
        val text = "🗓 【 2026年 12月 】\n2026年12月07日\n▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓"
        val badHtml = """{"ok":false,"error_code":400,"description":"Bad Request: can't parse entities: invalid tag"}"""
        for (i in 0..4) {
            val chat = -11690L - i
            setReceipt(400, badHtml)
            var retries = 0
            val forms = mutableListOf<Map<String, String>>()
            onDividerForm = { raw ->
                forms.add(raw.split('&').associate { pair ->
                    pair.substringBefore('=') to java.net.URLDecoder.decode(pair.substringAfter('='), "UTF-8")
                })
                when {
                    i == 0 && forms.size == 2 -> { responseStatus = 200; receipt = TelegramReceiptFixtures.text(11, chat) }
                    i == 2 -> { responseStatus = 403; receipt = """{"ok":false,"error_code":403,"description":"Forbidden: CHAT_SEND_PLAIN_FORBIDDEN"}""" }
                    i == 3 -> { responseStatus = 403; receipt = TelegramReceiptFixtures.forbidden }
                    i == 4 -> { responseStatus = 200; receipt = TelegramReceiptFixtures.text(11, chat - 1) }
                }
            }
            val error = try {
                runCatching {
                    sender.sendDivider(chat.toString(), month, { armed++ }, { cleared++ }) { stage, issue ->
                        check(stage == UploadLogStage.DIVIDER && issue.code == "TG-400")
                        retries++
                    }
                }.exceptionOrNull()
            } finally { onDividerForm = null }
            check(forms.first()["parse_mode"] == "HTML" && forms.first()["text"] == month)
            check(forms.all { it["chat_id"] == chat.toString() })
            if (i <= 1) check(forms.size == 2 && "parse_mode" !in forms.last() && forms.last()["text"] == text && retries == 1)
            else check(forms.size == 1 && retries == 0)
            check(armed == forms.size && cleared == when (i) { 1 -> 2; 4 -> 0; else -> 1 })
            check(when (i) {
                0 -> error == null
                1, 2 -> error is OptionalDividerRejected
                3 -> error is MediaFailure && error.scope == FailureScope.CHANNEL
                else -> error is DeliveryUnconfirmed
            })
        }
        output.putString("optional_divider_receipt", "PASS: exact dates preserved on plain retry; only explicit text failures are optional; unknown receipts and general posting forbidden retained")
        setReceipt(200, TelegramReceiptFixtures.document(876, -10006, 3))
        uploadTracked("-10006")
        check(writes.size == 1 && armed == 1 && cleared == 0)

        // 已核验的同会话、视频原名、媒体类型和精确大小缺一不可；发送照片时不能凭视频回执确认。
        val videoChat = -1_000_123_456_780L
        val videoName = "VID_摄像_001.mp4"
        fun videoReply(id: Long, name: String, bytes: Int, mime: String) =
            """{"ok":true,"result":{"message_id":876,"chat":{"id":$id},"video":{"file_id":"fixture","file_name":"$name","file_size":$bytes,"mime_type":"$mime"}}}"""
        for (i in 0..5) {
            val id = videoChat - i
            setReceipt(200, videoReply(if (i == 1) id - 1 else id, if (i == 2) "different.mp4" else videoName,
                if (i == 3) 4 else 3, if (i == 4) "video/quicktime" else "video/mp4"))
            val problem = runCatching {
                retrying.sendDocument(id.toString(), videoName, "", 3L, beforeTransmit = { armed++ },
                    definitelyNotDelivered = { cleared++ }, galleryOriginal = true, videoMime = "video/mp4".takeIf { i != 5 }) {
                    byteArrayOf(1, 2, 3).inputStream()
                }
            }.exceptionOrNull()
            check(if (i == 0) problem == null else problem is DeliveryUnconfirmed)
            check(writes.size == 1 && armed == 1 && cleared == 0)
        }

        setReceipt(200, TelegramReceiptFixtures.document(0, -10007))
        val scheduled = runCatching { uploadTracked("-10007") }.exceptionOrNull()
        check(scheduled is DeliveryUnconfirmed && scheduled.code == "SEND-SCHEDULED")
        check(writes.size == 1 && armed == 1 && cleared == 0) { "排程回执应保留待核对且不自动重发" }

        val target = -10100L
        val invalidReceipts = listOf<(Long) -> String>(
            { TelegramReceiptFixtures.duplicateMessageId }, { TelegramReceiptFixtures.document(876, it).dropLast(1) },
            { TelegramReceiptFixtures.document(876, it - 1) }, { TelegramReceiptFixtures.text(876, it) },
            { TelegramReceiptFixtures.livePhoto(876, it) },
            { TelegramReceiptFixtures.document(876, it, 4) },
            { """{"ok":true,"result":{"message_id":876,"chat":{"id":$it},"video":{"file_id":"opaque","file_size":3}}}""" },
            { """{"ok":true,"result":{"message_id":876,"chat":{"id":$it},"document":{}}}""" },
            { """{"ok":true,"result":{"message_id":876,"chat":{"id":"$it"},"document":{"file_id":"f"}}}""" },
            { """{"ok":true,"result":{"message_id":876,"document":{"file_id":"f"}}}""" },
            { """{"ok":true,"result":{"message_id":876,"chat":{"id":$it},"document":{"file_id":42}}}""" },
            { """{"ok":true,"result":{"message_id":876,"chat":{"id":$it},"document":{"file_id":" "}}}""" }
        )
        for ((index, makeReceipt) in invalidReceipts.withIndex()) {
            val id = target - index
            setReceipt(200, makeReceipt(id))
            val failure = runCatching { uploadTracked(id.toString()) }.exceptionOrNull()
            check(failure is DeliveryUnconfirmed && failure.code == "SEND-UNKNOWN")
            check(writes.size == 1 && armed == 1 && cleared == 0)
        }
        output.putString("bot_api_message_receipts", "PASS")

        for ((status, body, hint) in listOf(
            Triple(400, TelegramReceiptFixtures.migrated, "群已升级"),
            Triple(403, TelegramReceiptFixtures.forbidden, "对方屏蔽了机器人")
        )) {
            setReceipt(status, body)
            val rejected = runCatching { uploadTracked((-11000 - status).toString()) }.exceptionOrNull()
            check(rejected is MediaFailure && rejected.code == "TG-$status" && rejected.scope == FailureScope.CHANNEL)
            check(hint in rejected.reason && writes.size == 1 && armed == 1 && cleared == 1)
        }

        setReceipt(429, TelegramReceiptFixtures.rateLimited)
        val cooldown = TelegramRateGate(isolated)
        val notices = mutableListOf<String>()
        val limited = TelegramSender(isolated, token,
            { if (notices.isNotEmpty()) throw InterruptedException("暂停离线限流用例") }, { notices.add(it) }, cooldown)
        val stopped = runCatching {
            limited.sendDocument("-11429", "test.jpg", "", 3L,
                beforeTransmit = { armed++ }, definitelyNotDelivered = { cleared++ }) { byteArrayOf(1, 2, 3).inputStream() }
        }.exceptionOrNull()
        check(stopped is InterruptedException && writes.size == 1 && armed == 1 && cleared == 1)
        check(notices.single().contains("等待 32 秒") && cooldown.serverWaitRemainingMs() in 1L..32_000L)
        output.putString("bot_api_rejection_receipts", "PASS")
    } finally {
        namespaces.forEach(context::deleteSharedPreferences)
    }
}
