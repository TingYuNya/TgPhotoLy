package com.local.tgphotosync

import android.content.Context
import android.os.Bundle
import org.json.JSONObject
import java.util.UUID
import javax.net.ssl.SSLHandshakeException

/** No sockets or real data; execute with the network-health instrumentation case. */
internal fun checkNetworkHealth(context: Context, output: Bundle) {
    val botId = 41L
    val credential = botId.toString() + ":" + UUID.randomUUID().toString()
    val channelId = -42L
    val probe = object : TelegramDiagnosticProbe {
        val reads = mutableListOf<DiagnosticMethod>()
        var online = true
        var tls = true
        var tlsTries = 0
        var chat = JSONObject().put("id", channelId).put("type", "channel")
        var member = JSONObject().put("user", JSONObject().put("id", botId).put("is_bot", true))
            .put("status", "administrator").put("can_post_messages", true)
        var bot = JSONObject().put("id", botId).put("is_bot", true)

        override fun hasNetwork() = online
        override fun officialHttps(): TelegramRoute {
            tlsTries++
            if (!tls) throw TelegramRouteFailure(listOf(TelegramRoute.NODE), SSLHandshakeException("test"))
            return TelegramRoute.NODE
        }
        override fun read(method: DiagnosticMethod, token: String, arguments: JSONObject): JSONObject {
            check(token == credential)
            reads.add(method)
            return when (method) {
                DiagnosticMethod.BOT -> bot.also { check(arguments.length() == 0) }
                DiagnosticMethod.CHAT -> chat.also { check(arguments.length() == 1 && arguments.has("chat_id")) }
                DiagnosticMethod.MEMBER -> member.also { check(arguments.length() == 2 && arguments.getLong("user_id") == botId) }
            }
        }
    }
    val tones = mutableMapOf<NetworkCheckStage, FieldFeedback>()
    val messages = mutableMapOf<NetworkCheckStage, String>()
    fun checkCase(token: String = credential, target: Long? = channelId) {
        probe.reads.clear()
        probe.tlsTries = 0
        tones.clear()
        messages.clear()
        TelegramNetworkDiagnostics(context, probe).check(token, target) { stage, message, tone ->
            check(!tones.containsKey(stage) && !message.contains(credential))
            tones[stage] = tone
            messages[stage] = message
        }
        check(tones.size == NetworkCheckStage.values().size)
    }

    probe.online = false
    checkCase()
    check(probe.tlsTries == 0 && probe.reads.isEmpty())
    check(tones[NetworkCheckStage.CONNECTION] == FieldFeedback.ERROR && messages.getValue(NetworkCheckStage.CONNECTION).contains("NET-OFFLINE"))
    check(tones[NetworkCheckStage.HTTPS] == FieldFeedback.INFO)
    probe.online = true
    probe.tls = false
    checkCase()
    check(probe.tlsTries == 1 && probe.reads.isEmpty())
    check(messages.getValue(NetworkCheckStage.HTTPS).contains("NET-TLS") && tones[NetworkCheckStage.TOKEN] == FieldFeedback.INFO)
    probe.tls = true
    checkCase("")
    check(probe.reads.isEmpty() && messages.getValue(NetworkCheckStage.TOKEN).contains("BOT-CONFIG"))
    checkCase(target = null)
    check(probe.reads == listOf(DiagnosticMethod.BOT) && messages.getValue(NetworkCheckStage.TARGET).contains("TARGET-CONFIG"))
    checkCase()
    check(probe.reads == DiagnosticMethod.values().toList() && tones.values.all { it == FieldFeedback.SUCCESS })
    check(messages.getValue(NetworkCheckStage.HTTPS).contains(context.getString(R.string.network_route_node)))
    probe.member.put("can_post_messages", false)
    checkCase()
    check(tones[NetworkCheckStage.TARGET] == FieldFeedback.ERROR)
    probe.member.remove("can_post_messages")
    checkCase()
    check(tones[NetworkCheckStage.TARGET] == FieldFeedback.INFO)
    probe.chat.put("type", "supergroup")
    probe.member.put("status", "member")
    checkCase()
    check(tones[NetworkCheckStage.TARGET] == FieldFeedback.INFO)
    probe.chat.put("permissions", JSONObject().put("can_send_messages", true).put("can_send_documents", true))
    checkCase()
    check(tones[NetworkCheckStage.TARGET] == FieldFeedback.SUCCESS)
    probe.member.put("status", "restricted").put("is_member", true).put("can_send_messages", true).put("can_send_documents", false)
    checkCase()
    check(tones[NetworkCheckStage.TARGET] == FieldFeedback.ERROR)
    probe.member.put("status", "administrator")
    probe.chat.put("is_direct_messages", true)
    checkCase()
    check(probe.reads == listOf(DiagnosticMethod.BOT, DiagnosticMethod.CHAT))
    check(tones[NetworkCheckStage.TARGET] == FieldFeedback.ERROR && messages.getValue(NetworkCheckStage.TARGET).contains("TARGET-TOPIC"))
    probe.chat.remove("is_direct_messages")
    probe.chat.put("id", 43L)
    checkCase(target = 43L)
    check(tones[NetworkCheckStage.TARGET] == FieldFeedback.ERROR && DiagnosticMethod.MEMBER !in probe.reads)
    probe.chat.put("id", channelId).put("type", "private")
    checkCase()
    check(tones[NetworkCheckStage.TARGET] == FieldFeedback.ERROR)
    probe.chat.put("id", -42.5).put("type", "supergroup")
    checkCase()
    check(tones[NetworkCheckStage.TARGET] == FieldFeedback.ERROR)
    probe.chat.put("type", "private").put("id", 43L)
    checkCase(target = 43L)
    check(probe.reads == listOf(DiagnosticMethod.BOT, DiagnosticMethod.CHAT) && tones[NetworkCheckStage.TARGET] == FieldFeedback.INFO)
    checkCase()
    check(tones[NetworkCheckStage.TARGET] == FieldFeedback.ERROR && messages.getValue(NetworkCheckStage.TARGET).contains("TG-RESPONSE"))
    probe.bot.put("id", 99L)
    checkCase()
    check(probe.reads == listOf(DiagnosticMethod.BOT) && tones[NetworkCheckStage.TOKEN] == FieldFeedback.ERROR)
    output.putString("network_health", "PASS")
}
