package com.local.tgphotosync

import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

internal enum class RealtimeTargetKind { PERSON, GROUP, CHANNEL }

internal data class RealtimeTarget(
    val chatId: Long,
    val kind: RealtimeTargetKind,
    val title: String,
    val username: String?
)

internal sealed interface RealtimeTargetCheckResult {
    data class Verified(val target: RealtimeTarget) : RealtimeTargetCheckResult
    data class Rejected(val reason: String, val credentialError: Int? = null) : RealtimeTargetCheckResult
}

private const val MAX_CHAT_ID = (1L shl 52) - 1
private const val CHECK_DURATION_MS = 40_000L
private const val CHECK_INTERVAL_MS = 1_050L
private const val MAX_UPDATES = 100
private const val MAX_RESPONSE_CHARS = 256 * 1024
private const val NO_MATCHING_UPDATE =
    "当前待处理更新里找不到这个个人用户名。请让对方刚刚私聊机器人后重试，或填写对方的数字 ID。Telegram 最多保留约 24 小时，且其他客户端可能已处理该更新。"
private const val INCOMPLETE_TARGET = "Telegram 返回的目标资料不完整，无法安全确认。"
private val botTokenPattern = Regex("[0-9]+:[A-Za-z0-9_-]+")
private val usernamePattern = Regex("[A-Za-z0-9_]{1,32}")
private val numericIdPattern = Regex("-?[1-9][0-9]{0,15}")
private val unsafeLabelCharacters = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+")
private val checkRunning = AtomicBoolean()
private val activeTargetConnection = AtomicReference<HttpsURLConnection?>(null)
@Volatile private var nextRequestAt = 0L
@Volatile private var cooldownUntil = 0L

internal fun cancelActiveTargetCheck() {
    activeTargetConnection.getAndSet(null)?.let { connection ->
        NetworkCancelExecutor.executeDisconnect { connection.disconnect() }
    }
}

private enum class UsernameLookup { PUBLIC, PRIVATE, AUTOMATIC }

internal fun normalizeHomeRealtimeTarget(input: String): String? {
    val value = input.trim()
    if (value.isEmpty() || value.length > 80) return null
    if (numericIdPattern.matches(value)) return value.toLongOrNull()?.takeIf(::isChatId)?.toString()

    val username = when {
        value.startsWith('@') -> value.drop(1)
        value.startsWith("t.me/", ignoreCase = true) -> telegramLinkUsername("https://$value")
        value.startsWith("https://", ignoreCase = true) -> telegramLinkUsername(value)
        else -> value
    } ?: return null
    return username.takeIf { usernamePattern.matches(it) && it.any { character -> !character.isDigit() } }
        ?.lowercase(Locale.ROOT)?.let { "@$it" }
}

private fun telegramLinkUsername(value: String): String? {
    val uri = try { URI(value) } catch (_: URISyntaxException) { return null }
    if (!uri.scheme.equals("https", ignoreCase = true) || !uri.host.equals("t.me", ignoreCase = true) ||
        uri.rawUserInfo != null || uri.port != -1 || uri.rawQuery != null || uri.rawFragment != null) return null
    return uri.rawPath.removePrefix("/").removeSuffix("/")
}

internal fun RealtimeTarget.homeDisplayAddress(): String =
    username?.takeIf { usernamePattern.matches(it) && it.any { character -> !character.isDigit() } }
        ?.lowercase(Locale.ROOT)?.let { "t.me/$it" } ?: chatId.toString()

internal fun checkHomeRealtimeTarget(
    context: Context,
    token: String,
    input: String,
    cancelled: () -> Boolean = { false }
): RealtimeTargetCheckResult {
    val address = normalizeHomeRealtimeTarget(input) ?: return RealtimeTargetCheckResult.Rejected(
        "请填写 Telegram 用户名、t.me/用户名或数字会话 ID。"
    )
    return checkTarget(context, token, address, UsernameLookup.AUTOMATIC, cancelled)
}

internal fun checkForwardingTarget(
    context: Context,
    token: String,
    input: String,
    searchPersonalUsername: Boolean = false,
    cancelled: () -> Boolean = { false }
): RealtimeTargetCheckResult =
    checkTarget(context, token, input,
        if (searchPersonalUsername) UsernameLookup.PRIVATE else UsernameLookup.PUBLIC, cancelled)

private fun checkTarget(
    context: Context,
    token: String,
    input: String,
    lookup: UsernameLookup,
    cancelled: () -> Boolean
): RealtimeTargetCheckResult {
    val credential = token.trim()
    if (credential.length !in 3..512 || !botTokenPattern.matches(credential)) {
        return RealtimeTargetCheckResult.Rejected("请先保存有效的 Telegram 机器人令牌。")
    }
    val address = input.trim()
    val numeric = address.takeIf(numericIdPattern::matches)?.toLongOrNull()?.takeIf(::isChatId)
    val username = address.takeIf { it.startsWith('@') }?.drop(1)?.takeIf(usernamePattern::matches)
    if (numeric == null && username == null) {
        return RealtimeTargetCheckResult.Rejected("请填写 Telegram 数字会话 ID 或 @用户名。")
    }
    if (lookup == UsernameLookup.PRIVATE && username == null) {
        return RealtimeTargetCheckResult.Rejected("个人查找仅适用于个人会话的 @用户名。")
    }
    if (!checkRunning.compareAndSet(false, true)) {
        return RealtimeTargetCheckResult.Rejected("已有一次目标检查正在进行，请稍后重试。")
    }
    return try {
        RealtimeTargetCheckResult.Verified(
            RealtimeTargetChecker(TelegramRouteTransport(context), credential, cancelled, TelegramRateGate(context))
                .verify(numeric, username, lookup)
        )
    } catch (failure: TargetCheckFailure) {
        RealtimeTargetCheckResult.Rejected(failure.message.orEmpty(), failure.credentialError)
    } catch (_: InterruptedException) {
        RealtimeTargetCheckResult.Rejected("已取消目标检查。")
    } finally {
        checkRunning.set(false)
    }
}

private class TargetCheckFailure(message: String, val targetUnavailable: Boolean = false, val credentialError: Int? = null) : Exception(message)

private class RealtimeTargetChecker(
    private val transport: TelegramRouteTransport,
    private val token: String,
    private val cancelled: () -> Boolean,
    // 与同步服务共用 Telegram 的全局 429 冷却，避免核验和上传各自撞限流。
    private val rate: TelegramRateGate
) {
    private val deadline = SystemClock.elapsedRealtime() + CHECK_DURATION_MS

    fun verify(
        numeric: Long?,
        username: String?,
        lookup: UsernameLookup
    ): RealtimeTarget {
        var privateLookup = lookup == UsernameLookup.PRIVATE
        var sought = if (privateLookup) {
            resolvePrivateUsername(checkNotNull(username))
        } else numeric
        val chat = try {
            queryObject("getChat", "chat_id" to (sought ?: "@${checkNotNull(username)}"))
        } catch (failure: TargetCheckFailure) {
            if (lookup != UsernameLookup.AUTOMATIC || username == null || !failure.targetUnavailable) throw failure
            val privateId = resolvePrivateUsername(username)
            sought = privateId
            privateLookup = true
            queryObject("getChat", "chat_id" to privateId)
        }
        val chatId = chat.id("id") ?: fail(INCOMPLETE_TARGET)
        val type = chat.opt("type")
        val kind = when (type) {
            "private" -> RealtimeTargetKind.PERSON
            "group", "supergroup" -> RealtimeTargetKind.GROUP
            "channel" -> RealtimeTargetKind.CHANNEL
            else -> fail(INCOMPLETE_TARGET)
        }
        if ((privateLookup && kind != RealtimeTargetKind.PERSON) || ((chatId > 0) != (kind == RealtimeTargetKind.PERSON)) ||
            chat.opt("is_direct_messages") == true) {
            fail("Telegram 返回的会话类型与请求不符。请检查目标。")
        }
        if (username != null && !privateLookup && type != "supergroup" && type != "channel") {
            fail("该用户名无法作为公开频道或超级群核对。个人目标请使用数字 ID 或主动查找个人用户名。")
        }
        if (sought != null && sought != chatId) fail("Telegram 返回的数字 ID 与请求不符。")
        if (username != null && !chat.hasUsername(username)) {
            fail("无法用 Telegram 当前资料重新确认该用户名。请核对名称，或使用数字 ID。")
        }
        if (kind != RealtimeTargetKind.PERSON) verifyPosting(chat, chatId, kind)
        val title = if (kind == RealtimeTargetKind.PERSON) {
            listOf(chat.text("first_name"), chat.text("last_name")).filter(String::isNotBlank).joinToString(" ")
        } else chat.text("title")
        val shownUsername = (username ?: chat.publicUsername())?.lowercase(Locale.ROOT)
        return RealtimeTarget(
            chatId, kind, unsafeLabelCharacters.replace(title, " ").trim().take(100)
                .ifBlank { chatId.toString() },
            shownUsername
        )
    }

    private fun resolvePrivateUsername(username: String): Long {
        // 只读取当前第一页未确认更新。不提交 offset 或 allowed_updates，不确认或更改更新设置。
        val updates = query("getUpdates", "limit" to MAX_UPDATES, "timeout" to 0) as? JSONArray
            ?: fail(INCOMPLETE_TARGET)
        if (updates.length() > MAX_UPDATES) fail(INCOMPLETE_TARGET)
        var candidate: Long? = null
        val now = System.currentTimeMillis() / 1_000
        for (index in 0 until updates.length()) {
            checkActive()
            val message = updates.optJSONObject(index)?.optJSONObject("message") ?: continue
            val chat = message.optJSONObject("chat") ?: continue
            val from = message.optJSONObject("from") ?: continue
            if (chat.opt("type") != "private" || from.opt("is_bot") != false ||
                !matchesUsername(from.text("username"), username)) continue
            val id = chat.id("id") ?: continue
            val timestamp = integer(message.opt("date")) ?: continue
            if (id <= 0 || from.id("id") != id || timestamp !in (now - 86_400)..(now + 300)) continue
            if (candidate != null && candidate != id) {
                fail("待处理更新匹配了多个个人 ID。请向对方核对数字 ID。")
            }
            candidate = id
        }
        return candidate ?: fail(NO_MATCHING_UPDATE)
    }

    private fun verifyPosting(chat: JSONObject, chatId: Long, kind: RealtimeTargetKind) {
        val bot = queryObject("getMe")
        val botId = bot.id("id")?.takeIf { it > 0 } ?: fail(INCOMPLETE_TARGET)
        if (bot.opt("is_bot") != true) fail(INCOMPLETE_TARGET)
        val member = queryObject("getChatMember", "chat_id" to chatId, "user_id" to botId)
        val user = member.optJSONObject("user")
        if (user?.id("id") != botId || user.opt("is_bot") != true) fail(INCOMPLETE_TARGET)
        val granted = when (member.opt("status")) {
            "creator" -> true
            "administrator" -> kind != RealtimeTargetKind.CHANNEL || member.opt("can_post_messages") == true
            "member" -> kind == RealtimeTargetKind.GROUP &&
                chat.optJSONObject("permissions").canSendGroupMedia()
            "restricted" -> kind == RealtimeTargetKind.GROUP && member.opt("is_member") == true &&
                member.canSendGroupMedia()
            else -> false
        }
        if (!granted) {
            fail(if (kind == RealtimeTargetKind.CHANNEL) {
                "无法确认机器人可在此频道发布。请将机器人设为管理员并授予发布消息权限。"
            } else {
                "无法确认机器人可在此群发送文字和文件。请允许发送文字消息与文档后重试。"
            })
        }
    }

    private fun queryObject(method: String, vararg args: Pair<String, Any>): JSONObject =
        query(method, *args) as? JSONObject ?: fail(INCOMPLETE_TARGET)

    private fun query(method: String, vararg args: Pair<String, Any>): Any {
        awaitRequestWindow()
        val body = JSONObject().apply { args.forEach { (key, value) -> put(key, value) } }
            .toString().toByteArray(Charsets.UTF_8)
        var activeConnection: HttpsURLConnection? = null
        try {
            val connection = transport.connect(token, method) {
                activeConnection = it
                activeTargetConnection.set(it)
                checkActive()
                it.requestMethod = "POST"
                it.doOutput = true
                it.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                it.setFixedLengthStreamingMode(body.size)
            }.connection
            activeConnection = connection
            nextRequestAt = SystemClock.elapsedRealtime() + CHECK_INTERVAL_MS
            checkActive()
            connection.outputStream.use { it.write(body) }
            checkActive()
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.use { readTelegramResponse(it, status, ::checkActive) }
            checkActive()
            if (status in 200..299 && response?.opt("ok") == true) {
                return response.opt("result") ?: fail(INCOMPLETE_TARGET)
            }
            rejectResponse(method, status, response)
        } catch (error: IOException) {
            checkActive()
            fail(TelegramNetworkIssue.describe(error) + "。")
        } finally {
            activeConnection?.let { conn ->
                activeTargetConnection.compareAndSet(conn, null)
                if (cancelled() || Thread.currentThread().isInterrupted) {
                    NetworkCancelExecutor.executeDisconnect { conn.disconnect() }
                } else {
                    conn.disconnect()
                }
            }
        }
    }

    private fun rejectResponse(method: String, status: Int, response: JSONObject?): Nothing {
        val reportedCode = response?.takeIf { it.opt("ok") == false && !it.has("result") }
            ?.let { it.opt("error_code") as? Int }?.takeIf { it in 400..599 }
        val code = if (status in 200..299) reportedCode ?: status else status
        val http = if (status in 100..599) "（HTTP $status）" else ""
        if (code == 429) {
            val rawRetry = response?.optJSONObject("parameters")?.opt("retry_after")
            val seconds = (integer(rawRetry) ?: 15L).coerceIn(1L, MAX_RATE_WAIT_SECONDS.toLong()).toInt()
            cooldownUntil = SystemClock.elapsedRealtime() + seconds * 1_000L
            rate.deferAll(seconds)
            fail("[TG-429] Telegram 检查请求限流$http，请至少等 $seconds 秒后重试。")
        }
        val reason = when {
            reportedCode == 401 && code == 401 -> "机器人令牌无效或已被撤销。"
            code == 409 && method == "getUpdates" ->
                "机器人已配置 Webhook，或其他程序正在读取更新。可直接输入个人数字 ID。"
            method == "getUpdates" && code == 400 ->
                "Telegram 没有提供可读取的机器人更新。可让对方再次私聊机器人，或输入个人数字 ID。"
            code == 403 -> "机器人无权访问该会话，请检查添加、开通或封禁状态。"
            code == 400 -> "Telegram 找不到该会话或拒绝了检查。请核对会话、加入状态和 ID。"
            code == 408 || code in 500..599 -> "Telegram 暂时不可用，请稍后重试。"
            code in 200..299 -> INCOMPLETE_TARGET
            else -> "Telegram 未能完成目标检查，请检查连接后重试。"
        }
        val label = when {
            reportedCode == code -> "TG-$code"
            status in 100..199 || status in 300..599 -> "HTTP-$status"
            else -> "TG-RESPONSE"
        }
        throw TargetCheckFailure("[$label]$http $reason",
            targetUnavailable = method == "getChat" && code == 400 && response?.opt("ok") == false,
            credentialError = code.takeIf { reportedCode == 401 && code == 401 })
    }

    private fun awaitRequestWindow() {
        while (true) {
            checkActive()
            val now = SystemClock.elapsedRealtime()
            val localLimited = (cooldownUntil - now).coerceAtMost(MAX_RATE_WAIT_SECONDS * 1_000L)
            val limited = maxOf(localLimited, rate.serverWaitRemainingMs())
            if (limited > 0L) fail("[TG-429] Telegram 检查请求仍在限流，请等待 ${(limited + 999) / 1_000} 秒。")
            val wait = nextRequestAt - now
            if (wait <= 0L) return
            Thread.sleep(minOf(120L, wait))
        }
    }

    private fun checkActive() {
        if (cancelled() || Thread.currentThread().isInterrupted) {
            cancelActiveTargetCheck()
            throw InterruptedException()
        }
        if (SystemClock.elapsedRealtime() >= deadline) fail("[NET-TIMEOUT] 目标检查已超时，请稍后重试。")
    }
}

private fun readTelegramResponse(input: InputStream, status: Int, checkActive: () -> Unit): JSONObject? {
    val buffer = CharArray(4096)
    val response = StringBuilder()
    val reader = input.bufferedReader(Charsets.UTF_8)
    while (true) {
        checkActive()
        val size = reader.read(buffer)
        if (size < 0) break
        if (response.length + size > MAX_RESPONSE_CHARS) return null
        response.append(buffer, 0, size)
    }
    val raw = response.toString()
    val parsed = try { JSONObject(raw) } catch (_: JSONException) { return null }
    if (parsed.opt("ok") == false && confirmedTelegramRejection(raw, status) == null) return null
    return parsed
}

private fun JSONObject?.canSendGroupMedia(): Boolean =
    this?.opt("can_send_documents") == true && opt("can_send_messages") == true

private fun JSONObject.text(key: String): String = opt(key) as? String ?: ""
private fun JSONObject.id(key: String): Long? = integer(opt(key))?.takeIf(::isChatId)

private fun JSONObject.hasUsername(wanted: String): Boolean {
    if (matchesUsername(text("username"), wanted)) return true
    val active = optJSONArray("active_usernames") ?: return false
    return (0 until active.length()).any { matchesUsername(active.opt(it) as? String ?: "", wanted) }
}

private fun JSONObject.publicUsername(): String? {
    text("username").takeIf(usernamePattern::matches)?.let { return it }
    val active = optJSONArray("active_usernames") ?: return null
    return (0 until active.length()).asSequence().mapNotNull { active.opt(it) as? String }
        .firstOrNull(usernamePattern::matches)
}

private fun matchesUsername(value: String, wanted: String): Boolean =
    usernamePattern.matches(value) && value.equals(wanted, ignoreCase = true)

private fun integer(raw: Any?): Long? = when (raw) {
    is Int -> raw.toLong()
    is Long -> raw
    else -> null
}

private fun isChatId(id: Long): Boolean = id != 0L && id in -MAX_CHAT_ID..MAX_CHAT_ID
private fun fail(message: String): Nothing = throw TargetCheckFailure(message)
