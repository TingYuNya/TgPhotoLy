package com.local.tgphotosync

import android.content.Context
import android.os.Build
import android.os.SystemClock
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** TDLib 返回的错误，message 已转成给用户看的中文。 */
internal class TdlibFailure(val code: Int, val raw: String, message: String) : IOException(message)

/** 增强通道连接结果。 */
internal data class TdlibConnection(val bot: String, val route: String, val pingMs: Int?)

/**
 * 增强通道：Telegram 官方 TDLib（MTProto 协议），以机器人身份登录。
 * 和标准通道（Bot API）相比，可以走 MTProxy，机器人一次可发最大 2 GB 的文件。
 * 全进程只保留一个客户端；令牌或应用编号改变时关闭旧客户端，数据库按令牌分开存放。
 */
internal object TdlibEngine {
    private const val READY_TIMEOUT_MS = 30_000L
    private const val QUERY_TIMEOUT_MS = 20_000L

    private class Session(val key: String) {
        /** 客户端创建后才赋值。TDLib 的首个状态更新可能早于创建函数返回，处理更新前先等它就位。 */
        @Volatile private var created: Client? = null
        private val clientSet = CountDownLatch(1)
        val client: Client get() {
            created?.let { return it }
            clientSet.await(10, TimeUnit.SECONDS)
            return checkNotNull(created) { "增强通道客户端没有创建成功" }
        }
        fun attach(value: Client) {
            created = value
            clientSet.countDown()
        }
        val auth = AtomicReference<TdApi.AuthorizationState?>(null)
        val connection = AtomicReference<TdApi.ConnectionState?>(null)
        @Volatile var authError: TdlibFailure? = null
        @Volatile var dbEncryptionError = false
        @Volatile var closed = false
        val paramsReady = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
    }

    @Volatile private var session: Session? = null
    @Volatile private var loaded: Boolean? = null

    /** 本机能否加载 TDLib（只提供 64 位 ARM 版本）。加载后静默内部日志流避免敏感内容进入 logcat。 */
    fun available(): Boolean = loaded ?: try {
        System.loadLibrary("tdjni")
        try { Client.execute(TdApi.SetLogStream(TdApi.LogStreamEmpty())) } catch (_: Client.ExecutionException) {}
        try { Client.execute(TdApi.SetLogVerbosityLevel(0)) } catch (_: Client.ExecutionException) {}
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }.also { loaded = it }

    fun authorizationState(): TdApi.AuthorizationState? = session?.auth?.get()

    fun connectionState(): TdApi.ConnectionState? = session?.connection?.get()

    /**
     * 确保已登录并配置好网络路线，返回机器人用户名。失败时抛出带中文说明的异常。
     * 在后台线程调用。
     */
    @Synchronized
    fun connect(context: Context, timeoutMs: Long = READY_TIMEOUT_MS): TdlibConnection {
        val app = context.applicationContext
        if (!available()) throw TdlibFailure(0, "NO_LIBRARY", "这台手机的处理器不支持增强通道（只支持 64 位 ARM 手机）")
        if (!TdlibSettings.configured(app)) throw TdlibFailure(0, "NO_API", "请先填写应用编号（api_id）和应用密钥（api_hash）")
        val token = try {
            ForwardingRoutes.usableToken(app, ForwardingRoutes.botToken(app))
        } catch (_: IllegalArgumentException) {
            throw TdlibFailure(0, "NO_TOKEN", "请先在主页填写并验证机器人令牌")
        }
        val dbKey = try {
            TdlibSettings.databaseEncryptionKey(app)
        } catch (_: BotTokenVault.VaultUnavailable) {
            throw TdlibFailure(0, "VAULT_UNAVAILABLE", "无法使用安卓安全存储，请在手机解锁后重试")
        }
        val apiId = TdlibSettings.apiId(app)
        val apiHash = TdlibSettings.apiHash(app)
        val key = digest("$apiId:$apiHash:$token")
        var retriedEncryption = false
        while (true) {
            // 上次登录出错（如网络中断、请求过于频繁）时客户端停在等待登录的状态，不会自己再试；重新建立会话才能真正重试。
            val current = session?.takeIf { !it.closed && it.key == key && (it.authError == null || it.ready.count == 0L) }
                ?: open(app, key, apiId, apiHash, token, dbKey)
            val end = SystemClock.elapsedRealtime() + timeoutMs
            var retryOldUnencryptedDb = false
            // 等待 SetTdlibParameters 完成后再调用 GetProxies/配置代理，避免旧版未加密库报错时绕过重建逻辑。
            while (!current.paramsReady.await(200, TimeUnit.MILLISECONDS)) {
                val error = current.authError
                if (error != null) {
                    if (current.dbEncryptionError && !retriedEncryption) {
                        retriedEncryption = true
                        retryOldUnencryptedDb = true
                        break
                    }
                    throw error
                }
                if (current.closed) throw TdlibFailure(0, "CLOSED", "增强通道已关闭，请重试")
                if (SystemClock.elapsedRealtime() > end) throw TdlibFailure(0, "TIMEOUT", timeoutReason(current.connection.get()))
            }
            if (retryOldUnencryptedDb) {
                // 旧版未加密数据库无法使用新密钥打开：清空该哈希目录后重建一次加密库。
                close()
                File(app.filesDir, "tdlib/${key.take(16)}").deleteRecursively()
                continue
            }
            val route = applyRoute(app, current)
            while (!current.ready.await(200, TimeUnit.MILLISECONDS)) {
                val error = current.authError
                if (error != null) {
                    if (current.dbEncryptionError && !retriedEncryption) {
                        retriedEncryption = true
                        retryOldUnencryptedDb = true
                        break
                    }
                    throw error
                }
                if (current.closed) throw TdlibFailure(0, "CLOSED", "增强通道已关闭，请重试")
                if (SystemClock.elapsedRealtime() > end) throw TdlibFailure(0, "TIMEOUT", timeoutReason(current.connection.get()))
            }
            if (retryOldUnencryptedDb) {
                close()
                File(app.filesDir, "tdlib/${key.take(16)}").deleteRecursively()
                continue
            }
            val me = query(current, TdApi.GetMe(), QUERY_TIMEOUT_MS)
            val username = (me.usernames?.activeUsernames?.firstOrNull())?.let { "@$it" } ?: me.firstName
            val ping = (route as? RouteChoice.Mt)?.let { mt ->
                try {
                    (query(current, TdApi.PingProxy(mt.proxy), QUERY_TIMEOUT_MS).seconds * 1000).toInt()
                } catch (_: IOException) { null }
            }
            return TdlibConnection(username, route.label, ping)
        }
    }

    /** 关闭客户端（例如更换令牌、清除设置）。 */
    @Synchronized
    fun close() {
        val current = session ?: return
        session = null
        if (!current.closed) {
            current.client.send(TdApi.Close()) {}
            current.closedLatch.await(10, TimeUnit.SECONDS)
        }
    }

    private fun open(context: Context, key: String, apiId: Int, apiHash: String, token: String, dbKey: ByteArray): Session {
        session?.let { old ->
            session = null
            if (!old.closed) {
                old.client.send(TdApi.Close()) {}
                old.closedLatch.await(10, TimeUnit.SECONDS)
            }
        }
        val root = File(context.filesDir, "tdlib")
        val activeDirName = key.take(16)
        root.listFiles()?.forEach { sibling ->
            if (sibling.name != activeDirName) sibling.deleteRecursively()
        }
        val dir = File(root, activeDirName).apply { mkdirs() }
        val encryptionKey = dbKey.copyOf()
        // 先建好会话再创建客户端：回调线程可能在创建函数返回前就送来「等待参数」状态，丢掉它会一直卡到超时。
        val created = Session(key)
        created.attach(Client.create({ update -> onUpdate(created, update, context, apiId, apiHash, token, dir, encryptionKey) }, null, null))
        session = created
        return created
    }

    private fun onUpdate(
        s: Session,
        update: TdApi.Object,
        context: Context,
        apiId: Int,
        apiHash: String,
        token: String,
        dir: File,
        encryptionKey: ByteArray
    ) {
        when (update) {
            is TdApi.UpdateAuthorizationState -> {
                val state = update.authorizationState
                s.auth.set(state)
                when (state) {
                    is TdApi.AuthorizationStateWaitTdlibParameters -> s.client.send(TdApi.SetTdlibParameters(
                        false, dir.path, File(dir, "files").path, encryptionKey.copyOf(),
                        false, false, false, false, apiId, apiHash,
                        Locale.getDefault().language.ifEmpty { "zh" }, Build.MODEL ?: "Android", "Android ${Build.VERSION.RELEASE}",
                        appVersion(context)
                    )) { result ->
                        if (result is TdApi.Error) {
                            if (isDbEncryptionError(result)) s.dbEncryptionError = true
                            s.authError = failure(result)
                        } else {
                            s.paramsReady.countDown()
                        }
                    }
                    is TdApi.AuthorizationStateWaitPhoneNumber -> {
                        s.paramsReady.countDown()
                        s.client.send(TdApi.CheckAuthenticationBotToken(token)) { result ->
                            if (result is TdApi.Error) s.authError = failure(result)
                        }
                    }
                    is TdApi.AuthorizationStateReady -> {
                        s.paramsReady.countDown()
                        s.ready.countDown()
                    }
                    is TdApi.AuthorizationStateClosed -> {
                        s.closed = true
                        s.closedLatch.countDown()
                    }
                    is TdApi.AuthorizationStateLoggingOut, is TdApi.AuthorizationStateClosing -> Unit
                    else -> s.authError = TdlibFailure(0, state.javaClass.simpleName, "增强通道需要以机器人身份登录，请检查机器人令牌")
                }
            }
            is TdApi.UpdateConnectionState -> s.connection.set(update.state)
            else -> TdlibUpdates.dispatch(update)
        }
    }

    private fun isDbEncryptionError(error: TdApi.Error): Boolean {
        if (error.code == 401) return true
        val lower = error.message.orEmpty().lowercase(Locale.ROOT)
        return "password" in lower || "encryption" in lower || "wrong key" in lower || "database" in lower
    }

    private sealed class RouteChoice(val label: String) {
        object Direct : RouteChoice("直连")
        class Mt(val proxy: TdApi.Proxy) : RouteChoice("MTProxy")
        class Node(val proxy: TdApi.Proxy, label: String) : RouteChoice(label)
    }

    /** 按设置配置 TDLib 的代理：MTProxy，或跟随「Telegram 网络」页（直连 / HTTP 代理 / 内置代理）。 */
    private fun applyRoute(context: Context, s: Session): RouteChoice {
        val choice = when (TdlibSettings.proxyMode(context)) {
            TdlibProxyMode.MTPROXY -> {
                val mt = TdlibSettings.mtProxy(context) ?: throw TdlibFailure(0, "NO_MTPROXY", "请先填写或导入 MTProxy")
                RouteChoice.Mt(TdApi.Proxy(mt.server, mt.port, TdApi.ProxyTypeMtproto(mt.secret)))
            }
            TdlibProxyMode.FOLLOW_NETWORK -> {
                val settings = TelegramRouteSettings(context)
                val config = settings.read()
                if (config.mode == TelegramRouteMode.DIRECT_ONLY || config.mode == TelegramRouteMode.DIRECT_FIRST) {
                    RouteChoice.Direct
                } else if (settings.nodeKind() == TelegramNodeKind.BUILTIN) {
                    val (port, creds) = ClashCore.ensureRunningWithCredentials(context)
                    val user = creds?.first.orEmpty()
                    val pass = creds?.second.orEmpty()
                    RouteChoice.Node(TdApi.Proxy("127.0.0.1", port, TdApi.ProxyTypeSocks5(user, pass)), "内置代理")
                } else {
                    val valid = try {
                        parseTelegramRouteConfig(config.mode, config.host, config.port.toString())
                    } catch (_: IllegalArgumentException) {
                        throw TdlibFailure(0, "BAD_HTTP_PROXY", "请先在「Telegram 网络」页填写并保存有效的 HTTP 代理地址和端口")
                    }
                    RouteChoice.Node(TdApi.Proxy(valid.host, valid.port, TdApi.ProxyTypeHttp("", "", false)), "HTTP 代理")
                }
            }
        }
        val existing = query(s, TdApi.GetProxies(), QUERY_TIMEOUT_MS).proxies
        val wanted = when (choice) {
            is RouteChoice.Mt -> choice.proxy
            is RouteChoice.Node -> choice.proxy
            RouteChoice.Direct -> null
        }
        if (wanted == null) {
            query(s, TdApi.DisableProxy(), QUERY_TIMEOUT_MS)
        } else {
            val same = existing.firstOrNull { sameProxy(it.proxy, wanted) }
            if (same == null) query(s, TdApi.AddProxy(wanted, true, "TgPhotoLy"), QUERY_TIMEOUT_MS)
            else if (!same.isEnabled) query(s, TdApi.EnableProxy(same.id), QUERY_TIMEOUT_MS)
        }
        for (old in existing) if (wanted == null || !sameProxy(old.proxy, wanted)) {
            try { query(s, TdApi.RemoveProxy(old.id), QUERY_TIMEOUT_MS) } catch (_: IOException) {}
        }
        return choice
    }

    private fun sameProxy(a: TdApi.Proxy, b: TdApi.Proxy): Boolean {
        if (a.server != b.server || a.port != b.port || a.type.constructor != b.type.constructor) return false
        val ta = a.type
        val tb = b.type
        return when {
            ta is TdApi.ProxyTypeMtproto && tb is TdApi.ProxyTypeMtproto -> ta.secret == tb.secret
            ta is TdApi.ProxyTypeSocks5 && tb is TdApi.ProxyTypeSocks5 ->
                ta.username == tb.username && ta.password == tb.password
            ta is TdApi.ProxyTypeHttp && tb is TdApi.ProxyTypeHttp ->
                ta.username == tb.username && ta.password == tb.password && ta.httpOnly == tb.httpOnly
            else -> true
        }
    }

    internal fun <T : TdApi.Object> query(function: TdApi.Function<T>, timeoutMs: Long = QUERY_TIMEOUT_MS): T {
        val current = session ?: throw TdlibFailure(0, "CLOSED", "增强通道还没有连接")
        return query(current, function, timeoutMs)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : TdApi.Object> query(s: Session, function: TdApi.Function<T>, timeoutMs: Long): T {
        if (s.closed) throw TdlibFailure(0, "CLOSED", "增强通道已关闭，请重试")
        val result = AtomicReference<TdApi.Object?>(null)
        val done = CountDownLatch(1)
        s.client.send(function, { value -> result.set(value); done.countDown() }, { error ->
            result.set(TdApi.Error(500, error.javaClass.simpleName)); done.countDown()
        })
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!done.await(200, TimeUnit.MILLISECONDS)) {
            if (s.closed) throw TdlibFailure(0, "CLOSED", "增强通道已关闭，请重试")
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw TdlibFailure(0, "TIMEOUT", timeoutReason(s.connection.get()))
            }
        }
        val value = result.get()
        if (value is TdApi.Error) throw failure(value)
        return value as T
    }

    private fun timeoutReason(state: TdApi.ConnectionState?): String = when (state) {
        is TdApi.ConnectionStateWaitingForNetwork -> "手机没有网络，请连接网络后重试"
        is TdApi.ConnectionStateConnectingToProxy -> "连不上代理，请检查 MTProxy 或代理设置"
        is TdApi.ConnectionStateConnecting -> "连不上 Telegram 服务器，可能需要使用代理"
        is TdApi.ConnectionStateUpdating -> "正在和 Telegram 同步，请稍后重试"
        else -> "连接超时，请稍后重试"
    }

    /** 把 TDLib 的内部错误映射为固定中文说明与错误码，绝不把原始 error.message 直接展示给用户。 */
    internal fun failure(error: TdApi.Error): TdlibFailure {
        val raw = error.message.orEmpty()
        val lower = raw.lowercase(Locale.ROOT)
        val text = when {
            // TDLib 406 属于内部或不可直接展示的错误码，严格屏蔽原始详情。
            error.code == 406 -> "增强通道暂时无法完成请求，请稍后重试（406）"
            "API_ID" in raw || "API_HASH" in raw || "api_id" in lower -> "应用编号或应用密钥不正确，请到 my.telegram.org 核对"
            "ACCESS_TOKEN" in raw || "BOT_TOKEN" in raw -> "机器人令牌无效，请在主页重新填写"
            error.code == 401 && ("password" in lower || "encryption" in lower || "wrong key" in lower || "database" in lower) ->
                "本地增强通道数据库密钥不匹配，请重试（401）"
            error.code == 401 -> "机器人令牌无效，请在主页重新填写"
            "FLOOD_WAIT" in raw || error.code == 429 -> "发送太频繁，Telegram 要求稍等一会儿"
            "CHAT_NOT_FOUND" in raw || "PEER_ID_INVALID" in raw || "chat not found" in lower ->
                "找不到接收方，请确认机器人已加入频道或群组"
            "CHAT_WRITE_FORBIDDEN" in raw || "not enough rights" in lower -> "机器人没有在接收方发消息的权限"
            "FILE_PARTS_INVALID" in raw || "too big" in lower -> "文件太大，超过 2 GB"
            "proxy" in lower || "socks" in lower || "mtproto" in lower -> "代理配置无效或无法连接（${error.code}）"
            error.code in 500..599 -> "Telegram 服务器暂时异常，请稍后重试（${error.code}）"
            error.code > 0 -> "增强通道出错（错误码 ${error.code}），请检查设置后重试"
            else -> "增强通道出错，请检查设置后重试"
        }
        val safeCodeTag = if (error.code == 406) "ERR_406" else "ERR_${error.code}"
        return TdlibFailure(error.code, safeCodeTag, text)
    }

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(Locale.ROOT, it) }

    private fun appVersion(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1"
    } catch (_: Exception) { "1" }
}

/** 其余更新（发送结果、文件上传进度）分发给发送端。 */
internal object TdlibUpdates {
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(TdApi.Object) -> Unit>()

    fun add(listener: (TdApi.Object) -> Unit) = listeners.add(listener)

    fun remove(listener: (TdApi.Object) -> Unit) = listeners.remove(listener)

    fun dispatch(update: TdApi.Object) {
        for (listener in listeners) {
            try {
                listener(update)
            } catch (_: RuntimeException) {
                // 单个监听器异常不得影响其余监听器或终止 TDLib 回调线程。
            }
        }
    }
}
