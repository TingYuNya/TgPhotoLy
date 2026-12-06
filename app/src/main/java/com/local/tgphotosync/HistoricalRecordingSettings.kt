package com.local.tgphotosync

import android.content.Context

/** Credentials for historical recording transfers. Photo and real-time recording settings are never read here. */
internal object HistoricalRecordingSettings {
    private const val PREFS = "tg_historical_recording_route"
    private const val TOKEN = "bot_token"
    private const val REVISION = "credential_revision"
    private const val TARGET = "chat_id"
    private const val ADDRESS = "address"
    private const val TITLE = "title"
    private const val VERIFIED_REVISION = "verified_revision"

    data class Destination(val id: String, val address: String, val title: String)

    private var cachedCiphertext: String? = null
    private var cachedToken = ""

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun storedToken(context: Context): String {
        val ciphertext = prefs(context).getString(TOKEN, null)
        if (!BotTokenVault.isSealed(ciphertext)) return ""
        if (ciphertext == cachedCiphertext) return cachedToken
        return BotTokenVault.open(ciphertext).orEmpty().also {
            if (it.isNotEmpty()) {
                cachedCiphertext = ciphertext
                cachedToken = it
            }
        }
    }

    @Synchronized
    fun token(context: Context): String {
        val local = storedToken(context)
        require(local.isNotBlank()) { context.getString(R.string.recording_need_token) }
        return ForwardingRoutes.usableToken(context, local)
    }

    @Synchronized
    fun revision(context: Context): Long = prefs(context).getLong(REVISION, 0L)

    @Synchronized
    fun savedDestination(context: Context): Destination? {
        val preferences = prefs(context)
        val id = preferences.getString(TARGET, null)?.takeIf {
            it.toLongOrNull() != null && normalizeHomeRealtimeTarget(it) == it
        } ?: return null
        return Destination(id, preferences.getString(ADDRESS, null).orEmpty().ifBlank { id },
            preferences.getString(TITLE, null).orEmpty().ifBlank { id })
    }

    @Synchronized
    fun target(context: Context): String {
        token(context)
        val current = savedDestination(context)
        require(current != null && revision(context) > 0 &&
            prefs(context).getLong(VERIFIED_REVISION, -1L) == revision(context)) {
            context.getString(R.string.recording_recheck)
        }
        return current.id
    }

    @Synchronized
    fun saveToken(context: Context, token: String): Boolean {
        val valid = runCatching { ForwardingRoutes.usableToken(context, token) }.getOrNull() ?: return false
        if (valid == storedToken(context)) return true
        val encrypted = try { BotTokenVault.seal(valid) } catch (_: BotTokenVault.VaultUnavailable) { return false }
        val preferences = prefs(context)
        val previous = preferences.getString(TOKEN, null)
        val previousRevision = revision(context)
        if (!preferences.edit().putString(TOKEN, encrypted).putLong(REVISION, previousRevision + 1).commit()) {
            preferences.edit().putString(TOKEN, previous).putLong(REVISION, previousRevision).commit()
            return false
        }
        cachedCiphertext = encrypted
        cachedToken = valid
        return true
    }

    @Synchronized
    fun saveTarget(context: Context, target: RealtimeTarget, verifiedToken: String, verifiedRevision: Long): Boolean {
        val id = target.chatId.toString()
        if (normalizeHomeRealtimeTarget(id) != id || verifiedRevision <= 0 || revision(context) != verifiedRevision ||
            runCatching { token(context) }.getOrNull() != verifiedToken) return false
        val preferences = prefs(context)
        val previous = savedDestination(context)
        val previousRevision = preferences.getLong(VERIFIED_REVISION, -1L)
        if (preferences.edit().putString(TARGET, id).putString(TITLE, target.title)
                .putString(ADDRESS, target.homeDisplayAddress()).putLong(VERIFIED_REVISION, verifiedRevision).commit()) return true
        preferences.edit().putString(TARGET, previous?.id).putString(TITLE, previous?.title)
            .putString(ADDRESS, previous?.address).putLong(VERIFIED_REVISION, previousRevision).commit()
        return false
    }
}
