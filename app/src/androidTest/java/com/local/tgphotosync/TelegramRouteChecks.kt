package com.local.tgphotosync

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Bundle
import java.io.ByteArrayOutputStream
import java.io.IOException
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
        val attempts = mutableListOf<TelegramRoute>()
        val writes = mutableListOf<TelegramRoute>()
        URL.setURLStreamHandlerFactory { protocol -> if (protocol != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL): URLConnection = error("未指定明确的传输路线")
            override fun openConnection(url: URL, proxy: Proxy): URLConnection {
                check(url.protocol == "https" && url.host == "api.telegram.org" && url.port == -1)
                val route = if (proxy == Proxy.NO_PROXY) direct else {
                    check(proxy.type() == Proxy.Type.HTTP && (proxy.address() as InetSocketAddress).hostString == "127.0.0.1")
                    node
                }
                return object : HttpsURLConnection(url) {
                    override fun connect() {
                        attempts += route
                        check(!instanceFollowRedirects)
                        failConnect(route)
                    }
                    override fun disconnect() {}
                    override fun usingProxy() = route == node
                    override fun getCipherSuite() = "offline-test"
                    override fun getLocalCertificates(): Array<Certificate>? = null
                    override fun getServerCertificates(): Array<Certificate> = emptyArray()
                    override fun getOutputStream(): java.io.OutputStream {
                        writes += route
                        val limit = persistentBodyBreak ?: breakBodyAt
                        val closeFails = failOnClose
                        breakBodyAt = null
                        failOnClose = false
                        return object : ByteArrayOutputStream() {
                            override fun write(b: ByteArray, off: Int, len: Int) {
                                if (limit != null && size() + len > limit) {
                                    super.write(b, off, limit - size())
                                    throw IOException("模拟上传途中断网")
                                }
                                super.write(b, off, len)
                            }
                            override fun close() {
                                if (closeFails) throw IOException("模拟请求体写完后断网")
                            }
                        }
                    }
                    override fun getResponseCode(): Int {
                        if (loseReceipt) throw IOException("模拟回执丢失")
                        return responseStatus
                    }
                    override fun getInputStream() = (targetReplies[url.path.substringAfterLast('/')] ?: receipt).byteInputStream()
                    override fun getErrorStream() = receipt.byteInputStream()
                }
            }
        } }
        fun set(mode: TelegramRouteMode, unavailable: TelegramRoute? = null) {
            settings.save(TelegramRouteConfig(mode, "127.0.0.1", 3128))
            attempts.clear()
            writes.clear()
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
        val fastRetry = TelegramConnectionRetry({}, now = { fakeNow += 600_000L; fakeNow })
        var armed = 0
        var cleared = 0
        val retrying = TelegramSender(isolated, token, {}, {}, connectionRetry = fastRetry)
        fun uploadTracked(channel: String) = retrying.sendDocument(channel, "test.jpg", "", 3L,
            beforeTransmit = { armed++ }, definitelyNotDelivered = { cleared++ }, galleryOriginal = true) { byteArrayOf(1, 2, 3).inputStream() }
        set(TelegramRouteMode.DIRECT_ONLY)
        loseReceipt = false
        receipt = TelegramReceiptFixtures.document(123, -10003)
        breakBodyAt = 40
        uploadTracked("-10003")
        check(writes.size == 2 && armed == 2 && cleared == 1)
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
        check(writes.size == 3 && armed == 3 && cleared == 3) { "同一文件的残缺请求只能尝试三次，均应解除待核对" }
        receipt = TelegramReceiptFixtures.document(124, -10203, 3)
        uploadTracked("-10203")
        check(writes.size == 4 && armed == 4 && cleared == 3)
        set(TelegramRouteMode.DIRECT_ONLY)
        armed = 0
        cleared = 0
        receipt = TelegramReceiptFixtures.document(128, -10204)
        retrying.sendDocument("-10204", "test.m4a", "", 3L, beforeTransmit = { armed++ },
            definitelyNotDelivered = { cleared++ }, onRequestStart = { if (armed <= 3) breakBodyAt = 40 }) {
            byteArrayOf(1, 2, 3).inputStream()
        }
        check(writes.size == 4 && armed == 4 && cleared == 3) { "录音应保留原有的分片重试预算" }
        output.putString("gallery_body_retry_limit", "PASS: partial gallery body stopped after three attempts; the next document and a recording after three interruptions succeeded")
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
        setReceipt(200, TelegramReceiptFixtures.document(876, -10006, 3))
        uploadTracked("-10006")
        check(writes.size == 1 && armed == 1 && cleared == 0)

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
