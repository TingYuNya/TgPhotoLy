package com.local.tgphotosync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

internal enum class NetworkCheckStage(val title: Int) {
    CONNECTION(R.string.network_check_connection), HTTPS(R.string.network_check_https),
    TOKEN(R.string.network_check_bot), TARGET(R.string.network_check_destination)
}

internal enum class DiagnosticMethod(val apiName: String) {
    BOT("getMe"), CHAT("getChat"), MEMBER("getChatMember")
}

internal interface TelegramDiagnosticProbe {
    fun hasNetwork(): Boolean
    fun officialHttps(): TelegramRoute
    fun read(method: DiagnosticMethod, token: String, arguments: JSONObject): JSONObject
}

private class DiagnosticApiError(val code: Int, val retryAfter: Int) : Exception()
private class UnusableReply : Exception()

// Bot API IDs are exact integers. JSONObject.optLong also accepts strings and truncates fractions.
private fun JSONObject.exactId(): Long? = when (val id = opt("id")) {
    is Int -> id.toLong()
    is Long -> id
    else -> null
}

internal class DeviceTelegramProbe(private val context: Context) : TelegramDiagnosticProbe {
    private val transport = TelegramRouteTransport(context)
    private val cancelled = AtomicBoolean(false)
    @Volatile private var active: HttpsURLConnection? = null

    fun cancel() {
        cancelled.set(true)
        active?.let { connection ->
            NetworkCancelExecutor.executeDisconnect { connection.disconnect() }
        }
    }

    private fun ensureActive() {
        if (cancelled.get()) throw CancellationException()
    }

    override fun hasNetwork(): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        return manager.getNetworkCapabilities(manager.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    override fun officialHttps(): TelegramRoute {
        ensureActive()
        val routed = try {
            transport.connect(null, null) {
                active = it
                ensureActive()
                it.requestMethod = "HEAD"
                it.instanceFollowRedirects = false
            }
        } catch (error: Throwable) {
            active = null
            throw error
        }
        active = routed.connection
        try {
            ensureActive()
            // The official root can redirect to Telegram documentation. The TLS response itself is sufficient.
            if (routed.connection.responseCode !in 100..599) throw UnusableReply()
            return routed.route
        } finally {
            routed.connection.disconnect()
            active = null
        }
    }

    override fun read(method: DiagnosticMethod, token: String, arguments: JSONObject): JSONObject {
        ensureActive()
        val body = arguments.toString().toByteArray(Charsets.UTF_8)
        val connection = try {
            transport.connect(token, method.apiName) {
                active = it
                ensureActive()
                it.requestMethod = "POST"
                it.instanceFollowRedirects = false
                it.doOutput = true
                it.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                it.setFixedLengthStreamingMode(body.size)
            }.connection
        } catch (error: Throwable) {
            active = null
            throw error
        }
        active = connection
        try {
            ensureActive()
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val payload = stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                val response = StringBuilder()
                val buffer = CharArray(2048)
                while (true) {
                    ensureActive()
                    val n = reader.read(buffer)
                    if (n < 0) break
                    if (response.length + n > 128 * 1024) throw UnusableReply()
                    response.append(buffer, 0, n)
                }
                try { JSONObject(response.toString()) } catch (_: org.json.JSONException) { null }
            }
            if (status !in 200..299 || payload?.opt("ok") == false) {
                val code = payload?.optInt("error_code")?.takeIf { it in 400..599 }
                    ?: status.takeIf { it in 400..599 } ?: throw UnusableReply()
                val retryAfter = payload?.optJSONObject("parameters")?.optLong("retry_after", 0L)
                    ?.takeIf { it > 0L }?.coerceAtMost(MAX_RATE_WAIT_SECONDS.toLong())?.toInt() ?: 0
                throw DiagnosticApiError(code, retryAfter)
            }
            if (payload?.opt("ok") != true) throw UnusableReply()
            return payload.optJSONObject("result") ?: throw UnusableReply()
        } finally {
            connection.disconnect()
            active = null
        }
    }
}

internal data class DiagnosticChoice(val label: String, val history: Boolean, val chatId: Long?) {
    override fun toString(): String = label
}

internal fun diagnosticChoices(context: Context): List<DiagnosticChoice> = buildList {
    fun addScope(history: Boolean, channels: Map<String, String>) {
        val scope = context.getString(if (history) R.string.network_history_scope else R.string.network_realtime_scope)
        val before = size
        channels.toSortedMap().forEach { (key, rawId) ->
            val id = rawId.toLongOrNull()?.takeIf { it != 0L } ?: return@forEach
            val target = context.savedForwardingTargetLabel(rawId)
            val label = if (key == "default") context.getString(R.string.network_choice_target, scope, target)
                else context.getString(R.string.network_choice_year_target, scope, key, target)
            add(DiagnosticChoice(label, history, id))
        }
        if (size == before) add(DiagnosticChoice(context.getString(R.string.network_choice_without_target, scope), history, null))
    }
    val live = try { RealtimeSyncSettings.activeConfig(context) } catch (_: IllegalArgumentException) { null }
    val options = RealtimeSyncSettings.load(context)
    val dedicated = if (options.useHistory || live == null) null else options.dedicatedTarget(live)
    addScope(false, if (dedicated != null) mapOf("default" to dedicated) else live?.channels.orEmpty())
    val history = try { ForwardingRoutes.activeConfig(context) } catch (_: IllegalArgumentException) { null }
    addScope(true, history?.channels.orEmpty())
}

internal fun TelegramRoute.label(context: Context): String = context.getString(when (this) {
    TelegramRoute.DIRECT -> R.string.network_route_direct
    TelegramRoute.NODE -> R.string.network_route_node
})

internal class TelegramNetworkDiagnostics(private val context: Context, private val probe: TelegramDiagnosticProbe) {
    /** Calls only the four explicit steps. No credentials, addresses, server descriptions or filenames go in results. */
    fun check(token: String, targetId: Long?, show: (NetworkCheckStage, String, FieldFeedback) -> Unit) {
        var stage = NetworkCheckStage.CONNECTION
        fun showText(resource: Int, tone: FieldFeedback = FieldFeedback.SUCCESS, vararg args: Any) =
            show(stage, context.getString(resource, *args), tone)
        fun failAndSkip(message: String) {
            show(stage, message, FieldFeedback.ERROR)
            NetworkCheckStage.values().drop(stage.ordinal + 1).forEach {
                show(it, context.getString(R.string.network_skipped), FieldFeedback.INFO)
            }
        }
        try {
            if (!probe.hasNetwork()) return failAndSkip(TelegramNetworkIssue.OFFLINE.detail)
            showText(R.string.network_local_ok)
            stage = NetworkCheckStage.HTTPS
            val route = probe.officialHttps()
            showText(R.string.network_tls_ok, FieldFeedback.SUCCESS, route.label(context))
            stage = NetworkCheckStage.TOKEN
            val credential = try { SyncConfig.validateToken(token) } catch (_: IllegalArgumentException) {
                return failAndSkip(context.getString(R.string.network_bot_missing))
            }
            val bot = probe.read(DiagnosticMethod.BOT, credential, JSONObject())
            val botId = credential.substringBefore(':').toLong()
            if (bot.opt("is_bot") != true || bot.exactId() != botId) throw UnusableReply()
            showText(R.string.network_bot_ok)
            stage = NetworkCheckStage.TARGET
            if (targetId == null) return failAndSkip(context.getString(R.string.network_target_missing))
            val chatArgs = JSONObject().put("chat_id", targetId)
            val chat = probe.read(DiagnosticMethod.CHAT, credential, chatArgs)
            val type = chat.opt("type") as? String ?: throw UnusableReply()
            if (chat.exactId() != targetId || type !in setOf("private", "group", "supergroup", "channel") ||
                (targetId > 0L) != (type == "private")) throw UnusableReply()
            if (chat.has("is_direct_messages")) {
                val directMessages = chat.opt("is_direct_messages") as? Boolean ?: throw UnusableReply()
                if (directMessages) return failAndSkip(context.getString(R.string.network_target_topic_required))
            }
            if (type == "private") {
                showText(R.string.network_target_private, FieldFeedback.INFO)
                return
            }
            val member = probe.read(DiagnosticMethod.MEMBER, credential, chatArgs.put("user_id", botId))
            val user = member.optJSONObject("user")
            if (user?.exactId() != botId || user.opt("is_bot") != true) throw UnusableReply()
            when (postingRights(chat, member)) {
                true -> showText(R.string.network_target_ok)
                false -> showText(R.string.network_target_denied, FieldFeedback.ERROR)
                null -> showText(R.string.network_target_unknown, FieldFeedback.INFO)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: DiagnosticApiError) {
            val message = when {
                error.code == 429 && error.retryAfter > 0 -> context.getString(R.string.network_limited_seconds, error.retryAfter)
                error.code == 429 -> context.getString(R.string.network_limited)
                error.code == 401 || (stage == NetworkCheckStage.TOKEN && error.code == 404) ->
                    context.getString(R.string.network_bad_token, error.code)
                stage == NetworkCheckStage.TARGET && error.code in setOf(400, 403, 404) ->
                    context.getString(R.string.network_bad_target, error.code)
                else -> context.getString(R.string.network_api_failed, error.code)
            }
            failAndSkip(message)
        } catch (error: IOException) {
            failAndSkip(TelegramNetworkIssue.describe(error))
        } catch (_: UnusableReply) {
            failAndSkip(context.getString(R.string.network_bad_response))
        } catch (_: Exception) {
            failAndSkip(context.getString(R.string.network_unknown_error))
        }
    }

    private fun postingRights(chat: JSONObject, member: JSONObject): Boolean? {
        val channel = when (chat.optString("type")) {
            "channel" -> true
            "group", "supergroup" -> false
            else -> return null
        }
        fun mediaPermissions(permissions: JSONObject?): Boolean? {
            val text = permissions?.opt("can_send_messages") as? Boolean
            val files = permissions?.opt("can_send_documents") as? Boolean
            return when {
                text == false || files == false -> false
                text == true && files == true -> true
                else -> null
            }
        }
        return when (member.optString("status")) {
            "creator" -> true
            "administrator" -> if (channel) member.opt("can_post_messages") as? Boolean else true
            "member" -> if (channel) false else mediaPermissions(chat.optJSONObject("permissions"))
            "restricted" -> if (channel || member.opt("is_member") == false) false
                else if (member.opt("is_member") == true) mediaPermissions(member) else null
            "left", "kicked" -> false
            else -> null
        }
    }
}
