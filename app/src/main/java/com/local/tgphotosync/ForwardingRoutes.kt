package com.local.tgphotosync

import android.content.Context
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

internal enum class ForwardingMode { BY_YEAR, UNIFIED }

internal data class ForwardingOptions(
    val mode: ForwardingMode,
    val years: Map<String, RealtimeTarget>,
    val unified: RealtimeTarget?
)

internal object ForwardingRoutes {
    private const val PREFS = "tg_forwarding_routes"
    private const val KEY = "routes_v1"
    private const val LEGACY_BOT = "legacy_history_bot"
    private const val HISTORY_CREDENTIAL_REVISION = "history_credential_revision"
    private const val LIVE_CREDENTIAL_REVISION = "live_credential_revision"
    private const val REJECTED_PREFIX = "rejected_"
    private const val REJECTED_ORDER_KEY = "credential_rejected_order"
    private const val MAX_REJECTED_CREDENTIALS = 32
    private const val MAX_CHAT_ID = 4_503_599_627_370_495L
    private const val INVALID = "请到「历史相册同步 → 转发方向」核验并保存目标"
    private val yearPattern = Regex("[0-9]{4}")
    private val rejectionLock = Any()

    private data class Saved(val bot: String, val options: ForwardingOptions, val credentialRevision: Long)

    private fun credentialPrefs(context: Context) =
        context.getSharedPreferences(SyncConfig.PREFS_NAME, Context.MODE_PRIVATE)

    fun credentialRevision(context: Context, history: Boolean): Long =
        credentialPrefs(context).getLong(if (history) HISTORY_CREDENTIAL_REVISION else LIVE_CREDENTIAL_REVISION, 0L)

    private fun rejectionKey(token: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
        return REJECTED_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    fun recordRejectedCredential(context: Context, token: String, code: Int = 401): Boolean {
        if (code != 401) return false
        synchronized(rejectionLock) {
            val prefs = credentialPrefs(context)
            val key = rejectionKey(token)
            val order = prefs.getString(REJECTED_ORDER_KEY, null)
                ?.split(',')
                ?.map { it.trim() }
                ?.filterTo(ArrayList()) { it.startsWith(REJECTED_PREFIX) }
                ?: ArrayList()
            for (existing in prefs.all.keys) {
                if (existing.startsWith(REJECTED_PREFIX) && existing !in order) {
                    order.add(existing)
                }
            }
            order.remove(key)
            order.add(key)
            val editor = prefs.edit().putInt(key, code)
            while (order.size > MAX_REJECTED_CREDENTIALS) {
                editor.remove(order.removeAt(0))
            }
            editor.putString(REJECTED_ORDER_KEY, order.joinToString(","))
            return editor.commit()
        }
    }

    fun credentialRejection(context: Context, token: String): String? {
        val code = credentialPrefs(context).getInt(rejectionKey(token), 0)
        return if (code == 401) "[TG-401] Telegram 已拒绝此令牌，请从 @BotFather 复制新的令牌，保存后重新核验转发方向。" else null
    }

    fun usableToken(context: Context, token: String): String = SyncConfig.validateToken(token).also {
        credentialRejection(context, it)?.let { reason -> throw IllegalArgumentException(reason) }
    }

    private val tokenLock = Any()
    // 录音和相册传输会频繁核对令牌是否变化。按密文缓存解密结果，避免每次都调用 Keystore。
    private val opened = HashMap<String, String>()

    fun clearDecryptedCache() = synchronized(tokenLock) {
        opened.clear()
    }

    // 令牌以 Keystore 密文保存。旧版明文在首次读取时改写为密文；安全存储暂不可用时保留原值，下次再试。
    private fun storedToken(context: Context, key: String): String? = synchronized(tokenLock) {
        val prefs = credentialPrefs(context)
        val raw = prefs.getString(key, null)
        if (!raw.isNullOrEmpty() && !BotTokenVault.isSealed(raw)) {
            try {
                prefs.edit().putString(key, BotTokenVault.seal(raw)).commit()
            } catch (_: BotTokenVault.VaultUnavailable) {
            }
            return@synchronized raw
        }
        if (raw == null || !BotTokenVault.isSealed(raw)) return@synchronized raw
        opened[raw]?.let { return@synchronized it }
        when (val result = BotTokenVault.openDetailed(raw)) {
            is BotTokenVault.OpenResult.Plain -> {
                // 解不开时不缓存，系统恢复安全存储后可以再次读取。实时与历史两个令牌各占一项。
                if (opened.size >= 4) opened.clear()
                opened[raw] = result.value
                result.value
            }
            BotTokenVault.OpenResult.Empty, BotTokenVault.OpenResult.Unavailable -> ""
        }
    }

    fun botToken(context: Context): String = storedToken(context, SyncConfig.KEY_TOKEN).orEmpty()

    fun historyBotToken(context: Context): String =
        storedToken(context, SyncConfig.KEY_HISTORY_TOKEN) ?: botToken(context)

    fun saveBotToken(context: Context, token: String, history: Boolean): Boolean =
        SyncService.withPausedSync {
            val normalized = if (token.isEmpty()) "" else runCatching { SyncConfig.validateToken(token) }.getOrNull()
                ?: return@withPausedSync false
            if (normalized.isNotEmpty() && credentialRejection(context, normalized) != null) {
                return@withPausedSync false
            }
            synchronized(tokenLock) {
                val prefs = context.getSharedPreferences(SyncConfig.PREFS_NAME, Context.MODE_PRIVATE)
                val oldRealtimeRaw = prefs.getString(SyncConfig.KEY_TOKEN, null)
                val oldHistoryRaw = prefs.getString(SyncConfig.KEY_HISTORY_TOKEN, null)
                val oldRealtimeResult = BotTokenVault.openDetailed(oldRealtimeRaw)
                val oldHistoryResult = BotTokenVault.openDetailed(oldHistoryRaw)
                // 历史令牌尚未独立保存且旧实时密文暂不可解开时，拒绝继承为空串，避免覆盖历史凭据。
                if (!history && oldHistoryRaw == null && oldRealtimeResult is BotTokenVault.OpenResult.Unavailable) {
                    return@withPausedSync false
                }
                val oldRealtime = (oldRealtimeResult as? BotTokenVault.OpenResult.Plain)?.value
                    ?: if (oldRealtimeRaw == null) null else ""
                val oldHistory = (oldHistoryResult as? BotTokenVault.OpenResult.Plain)?.value
                    ?: if (oldHistoryRaw == null) null else ""
                val oldLegacyBot = prefs.getString(LEGACY_BOT, null)
                val oldToken = if (history) oldHistory ?: oldRealtime else oldRealtime
                val revisionKey = if (history) HISTORY_CREDENTIAL_REVISION else LIVE_CREDENTIAL_REVISION
                val oldRevision = credentialRevision(context, history)
                // 加密失败时不保存，绝不退回明文。
                val sealed = try { BotTokenVault.seal(normalized) } catch (_: BotTokenVault.VaultUnavailable) {
                    return@withPausedSync false
                }
                val editor = prefs.edit()
                if (oldToken != normalized) editor.putLong(revisionKey, oldRevision + 1L)
                if (history) {
                    editor.putString(SyncConfig.KEY_HISTORY_TOKEN, sealed)
                } else {
                    editor.putString(SyncConfig.KEY_TOKEN, sealed)
                    if (oldHistoryRaw == null) {
                        val inheritedPlain = (oldRealtimeResult as? BotTokenVault.OpenResult.Plain)?.value.orEmpty()
                        val inherited = try { BotTokenVault.seal(inheritedPlain) } catch (_: BotTokenVault.VaultUnavailable) {
                            return@withPausedSync false
                        }
                        editor.putString(SyncConfig.KEY_HISTORY_TOKEN, inherited)
                    }
                }
                if (oldLegacyBot == null && legacyRaw(context).isNotBlank()) {
                    editor.putString(LEGACY_BOT, botId((oldHistory ?: oldRealtime).orEmpty()).orEmpty())
                }
                if (editor.commit()) {
                    // 令牌变更或清空后立即清除失效密文对应的明文缓存。
                    if (history) oldHistoryRaw?.let(opened::remove) else oldRealtimeRaw?.let(opened::remove)
                    if (normalized.isEmpty() && oldHistoryRaw == null) opened.clear()
                    true
                } else {
                    prefs.edit().putString(SyncConfig.KEY_TOKEN, oldRealtimeRaw)
                        .putString(SyncConfig.KEY_HISTORY_TOKEN, oldHistoryRaw)
                        .putLong(revisionKey, oldRevision)
                        .putString(LEGACY_BOT, oldLegacyBot).commit()
                    false
                }
            }
        } == true

    fun legacyDraft(context: Context): Map<String, String> = legacyRaw(context).lineSequence()
        .map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith('#') }
        .mapNotNull { line ->
            val year = line.substringBefore('=', "").trim().lowercase(Locale.ROOT)
            val target = line.substringAfter('=', "").trim()
            if (validYear(year) && target.isNotEmpty()) year to target else null
        }.toMap()

    fun load(context: Context): ForwardingOptions? = try { read(context)?.options } catch (_: IllegalArgumentException) { null }

    fun verifiedConfig(context: Context): SyncConfig = activeConfig(context, allowLegacy = false)

    fun activeConfig(context: Context, allowLegacy: Boolean = true): SyncConfig {
        val token = usableToken(context, historyBotToken(context))
        val revision = credentialRevision(context, history = true)
        val saved = read(context)
        if (saved == null) {
            require(allowLegacy && revision == 0L) { INVALID }
            val legacyText = legacyRaw(context)
            require(legacyText.isNotBlank()) { INVALID }
            val legacyBot = context.getSharedPreferences(SyncConfig.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(LEGACY_BOT, null)
            require(legacyBot == null || legacyBot == botId(token)) { INVALID }
            val legacy = SyncConfig.parse(token, legacyText)
            require(legacy.channels.values.all { it.toLongOrNull() != null }) { "旧版公开用户名须在转发方向中重新核验" }
            return legacy
        }
        require(saved.bot == botId(token) && saved.credentialRevision == revision) { "机器人令牌已更换，请重新核验转发方向" }
        val options = saved.options
        val unified = options.mode == ForwardingMode.UNIFIED
        val channels = if (unified) mapOf("default" to checkNotNull(options.unified).chatId.toString())
            else options.years.mapValues { it.value.chatId.toString() }
        require(channels.isNotEmpty()) { context.getString(R.string.forwarding_history_year_required) }
        return SyncConfig(token, channels, unified)
    }

    fun save(context: Context, options: ForwardingOptions, verifiedToken: String): Boolean =
        SyncService.withPausedSync {
            val bot = botId(verifiedToken) ?: return@withPausedSync false
            if (historyBotToken(context) != verifiedToken || credentialRejection(context, verifiedToken) != null ||
                !validate(options)) return@withPausedSync false
            val previous = try { read(context) } catch (_: IllegalArgumentException) { null }
            // 更换机器人后，无法把旧机器人核验的另一种模式作为已确认配置保存。
            val trusted = if (previous != null && previous.bot != bot) {
                if (options.mode == ForwardingMode.UNIFIED) options.copy(years = emptyMap()) else options.copy(unified = null)
            } else options
            val years = JSONObject()
            for ((year, destination) in trusted.years) years.put(year, encode(destination))
            val value = JSONObject().put("bot", bot).put("mode", trusted.mode.name)
                .put("credential_revision", credentialRevision(context, history = true))
                .put("years", years)
                .put("unified", trusted.unified?.let(::encode) ?: JSONObject.NULL)
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val old = prefs.getString(KEY, null)
            if (prefs.edit().putString(KEY, value.toString()).commit()) true
            else { prefs.edit().putString(KEY, old).commit(); false }
        } == true

    private fun legacyRaw(context: Context): String = context.getSharedPreferences(SyncConfig.PREFS_NAME, Context.MODE_PRIVATE)
        .getString(SyncConfig.KEY_CHANNEL_MAP, "").orEmpty()

    private fun read(context: Context): Saved? {
        try {
            val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return null
            val json = JSONObject(raw)
            val years = json.getJSONObject("years")
            // 旧配置的发送方式已停用，继续使用其已核验的转发目标。
            val options = ForwardingOptions(
                ForwardingMode.valueOf(json.getString("mode")),
                years.keys().asSequence().associateWith { decode(years.getJSONObject(it)) },
                if (json.isNull("unified")) null else decode(json.getJSONObject("unified"))
            )
            val bot = json.getString("bot")
            require(validate(options) && bot.toLongOrNull()?.let { it > 0 } == true) { INVALID }
            return Saved(bot, options, json.optLong("credential_revision", 0L))
        } catch (_: JSONException) {
            throw IllegalArgumentException(INVALID)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException(INVALID)
        } catch (_: ClassCastException) {
            throw IllegalArgumentException(INVALID)
        }
    }

    private fun validYear(year: String) = year == "default" || (year != "0000" && yearPattern.matches(year))

    private fun validate(options: ForwardingOptions): Boolean =
        (options.mode != ForwardingMode.UNIFIED || options.unified != null) &&
            options.years.all { (year, target) -> validYear(year) && validTarget(target) } &&
            (options.unified == null || validTarget(options.unified))

    private fun validTarget(target: RealtimeTarget): Boolean = target.chatId in -MAX_CHAT_ID..MAX_CHAT_ID &&
        target.chatId != 0L && (target.chatId > 0) == (target.kind == RealtimeTargetKind.PERSON)

    private fun encode(target: RealtimeTarget) = JSONObject().put("id", target.chatId).put("kind", target.kind.name)
        .put("title", target.title).put("username", target.username ?: JSONObject.NULL)

    private fun decode(json: JSONObject) = RealtimeTarget(json.getLong("id"),
        RealtimeTargetKind.valueOf(json.getString("kind")), json.getString("title"),
        if (json.isNull("username")) null else json.getString("username"))

    private fun botId(token: String): String? = token.substringBefore(':').toLongOrNull()?.takeIf { it > 0 }?.toString()
}
