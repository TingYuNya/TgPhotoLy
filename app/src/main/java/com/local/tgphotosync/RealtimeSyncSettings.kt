package com.local.tgphotosync

import android.content.Context
import android.content.SharedPreferences

internal enum class LiveRouteSlot {
    FIRST, SECOND;

    fun key(name: String): String = if (this == FIRST) name else "second_$name"
}

internal data class RealtimeOptions(
    val enabled: Boolean,
    val target: String?,
    val revision: Long,
    internal val verifiedBotId: String?,
    val displayAddress: String?,
    internal val historyChoice: Boolean? = null,
    internal val verifiedCredentialRevision: Long = 0L,
    val targetTitle: String? = null
) {
    val useHistory: Boolean get() = historyChoice == true

    fun allowsHistory(token: String, restoring: Boolean): Boolean = when (historyChoice) {
        true -> verifiedBotId != null && verifiedBotId == botId(token)
        false -> false
        null -> restoring
    }

    fun needsVerification(token: String): Boolean = target != null &&
        (chatId(target) == null || verifiedBotId == null || verifiedBotId != botId(token))

    fun dedicatedTarget(history: SyncConfig?): String? =
        // 旧版的统一目标优先于其隐藏的实时设置。新版仅对重新确认的独立目标应用覆盖。
        target.takeIf { displayAddress != null || (history != null && !history.unified && history.channels.isNotEmpty()) }
}

internal object RealtimeSyncSettings {
    private const val PREFS = "tg_realtime_sync"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_TARGET = "target"
    private const val KEY_VERIFIED_BOT = "verified_bot"
    private const val KEY_CREDENTIAL_REVISION = "verified_credential_revision"
    private const val KEY_DISPLAY_ADDRESS = "display_address"
    private const val KEY_TARGET_TITLE = "target_title"
    private const val KEY_REVISION = "revision"
    private const val KEY_USE_HISTORY = "use_history_target"
    private const val KEY_PHOTO_SOURCES = "photo_sources"
    private const val KEY_RECORDING_SOURCES = "recording_sources"
    private const val KEY_RECORDING_REVISION = "recording_route_revision"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // All destination or source edits by this version persist the recording revision,
    // even when its value stays unchanged. Older installations have no such key.
    fun editedSinceDualRouteUpgrade(context: Context): Boolean = prefs(context).contains(KEY_RECORDING_REVISION)

    @Synchronized
    fun load(context: Context, slot: LiveRouteSlot = LiveRouteSlot.FIRST): RealtimeOptions {
        val preferences = prefs(context)
        val target = preferences.getString(slot.key(KEY_TARGET), null)
        val address = preferences.getString(slot.key(KEY_DISPLAY_ADDRESS), null)
        val currentRevision = ForwardingRoutes.credentialRevision(context, history = false)
        val verifiedRevision = preferences.getLong(slot.key(KEY_CREDENTIAL_REVISION), 0L)
        val verifiedBot = preferences.getString(slot.key(KEY_VERIFIED_BOT), null)
            .takeIf { verifiedRevision == currentRevision }
        val historyChoice = when {
            slot == LiveRouteSlot.SECOND -> false
            preferences.contains(KEY_USE_HISTORY) -> preferences.getBoolean(KEY_USE_HISTORY, false)
            else -> null
        }
        return RealtimeOptions(
            preferences.getBoolean(KEY_ENABLED, true), target,
            preferences.getLong(KEY_REVISION, 0L), verifiedBot,
            address?.takeIf { target != null && isDisplayAddress(it, target) },
            historyChoice, verifiedRevision,
            target?.let { forwardingTargetTitle(preferences.getString(slot.key(KEY_TARGET_TITLE), null), it) }
        )
    }

    @Synchronized
    fun activeConfig(context: Context, restoring: Boolean = false): SyncConfig {
        val token = ForwardingRoutes.usableToken(context, ForwardingRoutes.botToken(context))
        return try {
            primaryConfig(context, token, load(context), restoring)
        } catch (primaryIssue: IllegalArgumentException) {
            if (load(context, LiveRouteSlot.SECOND).verifiedDedicatedTarget(token, null) == null) throw primaryIssue
            SyncConfig(token, emptyMap())
        }
    }

    private fun primaryConfig(context: Context, token: String, realtime: RealtimeOptions, restoring: Boolean): SyncConfig {
        if (realtime.useHistory) {
            require(realtime.allowsHistory(token, restoring)) { context.getString(R.string.realtime_check_stale) }
            return verifiedHistoryForRealtime(context)
        }
        val history = try {
            activeHistoryForRealtime(context, allowLegacy = true)
        } catch (_: IllegalArgumentException) {
            null
        }
        if (realtime.dedicatedTarget(history) != null) {
            require(!realtime.needsVerification(token)) { context.getString(R.string.realtime_check_stale) }
            return history ?: SyncConfig(token, emptyMap())
        }
        // 旧版已在运行的会话可以按原有方向恢复，新的启动需由用户选择方向。
        require(realtime.allowsHistory(token, restoring) && history != null) {
            context.getString(R.string.realtime_target_required)
        }
        return history
    }

    @Synchronized
    fun photoRoutes(context: Context, restoring: Boolean): LivePhotoRoutes {
        val credentialRevision = ForwardingRoutes.credentialRevision(context, history = false)
        val first = load(context)
        val second = load(context, LiveRouteSlot.SECOND)
        val firstSources = photoSources(context, LiveRouteSlot.FIRST)
        val secondSources = photoSources(context, LiveRouteSlot.SECOND)
        val token = runCatching { ForwardingRoutes.usableToken(context, ForwardingRoutes.botToken(context)) }.getOrNull()
        val primary = token?.let {
            try { primaryConfig(context, it, first, restoring) } catch (_: IllegalArgumentException) { null }
        }
        val firstTarget = if (primary == null || first.useHistory) null
            else first.verifiedDedicatedTarget(primary.token, primary)
        val history = primary?.channels?.mapNotNull { (year, target) -> chatId(target)?.let { year to it.toString() } }
            ?.toMap().orEmpty().takeIf { firstTarget == null }.orEmpty()
        val secondTarget = token?.let { second.verifiedDedicatedTarget(it, null) }
        if (credentialRevision != ForwardingRoutes.credentialRevision(context, history = false)) {
            val unverified = buildSet {
                if (firstSources.isNotEmpty()) add(LiveRouteSlot.FIRST)
                if (secondSources.isNotEmpty()) add(LiveRouteSlot.SECOND)
            }
            return LivePhotoRoutes(first.revision, first.enabled, firstSources, null, emptyMap(),
                secondSources, null, unverified)
        }
        val unverified = buildSet {
            if (firstSources.isNotEmpty() && firstTarget == null && history.isEmpty()) add(LiveRouteSlot.FIRST)
            if (secondSources.isNotEmpty() && secondTarget == null) add(LiveRouteSlot.SECOND)
        }
        return LivePhotoRoutes(first.revision, first.enabled, firstSources, firstTarget, history,
            secondSources, secondTarget, unverified)
    }

    @Synchronized
    fun recordingSnapshot(context: Context): LiveRecordingRoutes {
        val credentialRevision = ForwardingRoutes.credentialRevision(context, history = false)
        val token = runCatching { ForwardingRoutes.usableToken(context, ForwardingRoutes.botToken(context)) }.getOrNull()
        val routes = linkedMapOf<String, Set<HomeRecordingOrigin>>()
        val unverified = mutableSetOf<LiveRouteSlot>()
        for (slot in LiveRouteSlot.entries) {
            val sources = recordingSources(context, slot)
            if (sources.isEmpty()) continue
            val options = load(context, slot)
            val target = token?.let { options.verifiedDedicatedTarget(it, null) }
            if (target == null) unverified.add(slot)
            else routes[target] = routes[target].orEmpty() + sources
        }
        if (credentialRevision != ForwardingRoutes.credentialRevision(context, history = false)) {
            val selected = LiveRouteSlot.entries.filterTo(mutableSetOf()) { recordingSources(context, it).isNotEmpty() }
            return LiveRecordingRoutes(recordingRevision(context), emptyMap(), selected)
        }
        return LiveRecordingRoutes(recordingRevision(context), routes, unverified)
    }

    @Synchronized
    fun photoSources(context: Context, slot: LiveRouteSlot): Set<PhotoOrigin> =
        prefs(context).getStringSet(slot.key(KEY_PHOTO_SOURCES), null)?.mapNotNullTo(mutableSetOf(), PhotoOrigin::of)
            ?: if (slot == LiveRouteSlot.FIRST) RealtimePhotoSources.legacySelection(context) else emptySet()

    @Synchronized
    fun setPhotoSources(context: Context, slot: LiveRouteSlot, sources: Set<PhotoOrigin>): Boolean {
        val key = slot.key(KEY_PHOTO_SOURCES)
        val preferences = prefs(context)
        if (preferences.contains(key) && photoSources(context, slot) == sources) return true
        val revision = currentRevision(context)
        val audioRevision = recordingRevision(context)
        val old = preferences.getStringSet(key, null)
        if (!preferences.edit().putStringSet(key, sources.mapTo(mutableSetOf()) { it.key })
                .putLong(KEY_REVISION, revision + 1).putLong(KEY_RECORDING_REVISION, audioRevision).commit()) {
            preferences.edit().putStringSet(key, old).putLong(KEY_REVISION, revision)
                .putLong(KEY_RECORDING_REVISION, audioRevision).commit()
            return false
        }
        SyncService.requestGalleryScan()
        return true
    }

    @Synchronized
    fun recordingSources(context: Context, slot: LiveRouteSlot): Set<HomeRecordingOrigin> =
        prefs(context).getStringSet(slot.key(KEY_RECORDING_SOURCES), null)?.let { names ->
            HomeRecordingOrigin.entries.filterTo(mutableSetOf()) { it.name in names }
        } ?: if (slot == LiveRouteSlot.FIRST) HomeRecordingSync.legacySelected(context) else emptySet()

    @Synchronized
    fun recordingRevision(context: Context): Long =
        prefs(context).getLong(KEY_RECORDING_REVISION, currentRevision(context))

    @Synchronized
    fun setRecordingSources(context: Context, slot: LiveRouteSlot, sources: Set<HomeRecordingOrigin>): Boolean {
        if (recordingSources(context, slot) == sources) return true
        val preferences = prefs(context)
        val firstKey = LiveRouteSlot.FIRST.key(KEY_RECORDING_SOURCES)
        val key = slot.key(KEY_RECORDING_SOURCES)
        val oldFirst = preferences.getStringSet(firstKey, null)
        val old = preferences.getStringSet(key, null)
        val audioRevision = recordingRevision(context)
        val editor = preferences.edit()
        // 录音服务继续维护各来源的开启基准。新增第二窗口前先保留旧首窗口的独立选择。
        if (slot == LiveRouteSlot.SECOND && oldFirst == null) {
            editor.putStringSet(firstKey, recordingSources(context, LiveRouteSlot.FIRST).mapTo(mutableSetOf()) { it.name })
        }
        if (!editor.putStringSet(key, sources.mapTo(mutableSetOf()) { it.name })
                .putLong(KEY_RECORDING_REVISION, audioRevision + 1).commit()) {
            preferences.edit().putStringSet(firstKey, oldFirst).putStringSet(key, old)
                .putLong(KEY_RECORDING_REVISION, audioRevision).commit()
            return false
        }
        RecordingService.wakeHome()
        return true
    }

    fun verifiedHistoryForRealtime(context: Context): SyncConfig =
        activeHistoryForRealtime(context, allowLegacy = false)

    private fun activeHistoryForRealtime(context: Context, allowLegacy: Boolean): SyncConfig {
        val liveToken = ForwardingRoutes.usableToken(context, ForwardingRoutes.botToken(context))
        val historical = ForwardingRoutes.activeConfig(context, allowLegacy)
        require(liveToken == historical.token) {
            context.getString(R.string.realtime_history_bot_mismatch)
        }
        // 沿用方向时只借用路由，实时任务仍使用自己的令牌并逐个同步新增原文件。
        return historical.copy(token = liveToken)
    }

    @Synchronized
    fun currentRevision(context: Context): Long = prefs(context).getLong(KEY_REVISION, 0L)

    @Synchronized
    fun setEnabled(context: Context, enabled: Boolean): Boolean {
        val previous = load(context)
        if (previous.enabled == enabled) return true
        val preferences = prefs(context)
        val audioRevision = recordingRevision(context)
        if (!preferences.edit().putBoolean(KEY_ENABLED, enabled).putLong(KEY_REVISION, previous.revision + 1)
                .putLong(KEY_RECORDING_REVISION, audioRevision).commit()) {
            preferences.edit().putBoolean(KEY_ENABLED, previous.enabled).putLong(KEY_REVISION, previous.revision)
                .putLong(KEY_RECORDING_REVISION, audioRevision).commit()
            return false
        }
        SyncService.onRealtimeEnabledChanged(enabled)
        return true
    }

    @Synchronized
    fun useHistory(context: Context): Boolean {
        val revision = ForwardingRoutes.credentialRevision(context, history = false)
        val config = try { verifiedHistoryForRealtime(context) } catch (_: IllegalArgumentException) { return false }
        if (revision != ForwardingRoutes.credentialRevision(context, history = false)) return false
        val bot = botId(config.token) ?: return false
        val previous = load(context)
        if (previous.useHistory && previous.verifiedBotId == bot && previous.target == null) return true
        return saveRoute(context, LiveRouteSlot.FIRST, previous, previous.copy(
            target = null, displayAddress = null, targetTitle = null, verifiedBotId = bot, historyChoice = true,
            verifiedCredentialRevision = revision, revision = previous.revision + 1
        ))
    }

    @Synchronized
    fun setTarget(
        context: Context, target: String?, verifiedToken: String? = null, displayAddress: String? = null,
        slot: LiveRouteSlot = LiveRouteSlot.FIRST, expectedRevision: Long? = null,
        expectedCredentialRevision: Long? = null, targetTitle: String? = null
    ): Boolean {
        val revision = ForwardingRoutes.credentialRevision(context, history = false)
        if (expectedRevision != null && expectedRevision != currentRevision(context)) return false
        if (expectedCredentialRevision != null && expectedCredentialRevision != revision) return false
        val address = target?.let { displayAddress ?: it }
        val verifiedBot = if (target == null) null else {
            if (chatId(target) == null || address == null || !isDisplayAddress(address, target) ||
                verifiedToken == null || ForwardingRoutes.botToken(context) != verifiedToken ||
                ForwardingRoutes.credentialRevision(context, history = false) != revision ||
                ForwardingRoutes.credentialRejection(context, verifiedToken) != null) return false
            botId(verifiedToken) ?: return false
        }
        val previous = load(context, slot)
        val title = target?.let { forwardingTargetTitle(targetTitle, it) }
            ?: previous.targetTitle.takeIf { target != null && target == previous.target }
        if (previous.target == target && previous.verifiedBotId == verifiedBot &&
            previous.displayAddress == address && previous.historyChoice == false) {
            if (title == previous.targetTitle) return true
            val preferences = prefs(context)
            val key = slot.key(KEY_TARGET_TITLE)
            if (preferences.edit().putString(key, title).commit()) return true
            preferences.edit().putString(key, previous.targetTitle).commit()
            return false
        }
        return saveRoute(context, slot, previous, previous.copy(
            target = target, verifiedBotId = verifiedBot, displayAddress = address, targetTitle = title,
            historyChoice = false, verifiedCredentialRevision = revision, revision = previous.revision + 1
        ))
    }

    private fun saveRoute(context: Context, slot: LiveRouteSlot, previous: RealtimeOptions, next: RealtimeOptions): Boolean {
        val preferences = prefs(context)
        val audioRevision = recordingRevision(context)
        val touchesAudio = recordingSources(context, slot).isNotEmpty()
        val previousBot = preferences.getString(slot.key(KEY_VERIFIED_BOT), null)
        if (!preferences.edit().writeRoute(slot, next, next.verifiedBotId)
                .putLong(KEY_RECORDING_REVISION, audioRevision + if (touchesAudio) 1L else 0L).commit()) {
            preferences.edit().writeRoute(slot, previous, previousBot)
                .putLong(KEY_RECORDING_REVISION, audioRevision).commit()
            return false
        }
        SyncService.requestGalleryScan()
        if (touchesAudio) RecordingService.wakeHome()
        return true
    }

    private fun SharedPreferences.Editor.writeRoute(slot: LiveRouteSlot, options: RealtimeOptions, bot: String?) =
        putString(slot.key(KEY_TARGET), options.target)
            .putString(slot.key(KEY_VERIFIED_BOT), bot)
            .putLong(KEY_REVISION, options.revision)
            .putLong(slot.key(KEY_CREDENTIAL_REVISION), options.verifiedCredentialRevision)
            .putString(slot.key(KEY_DISPLAY_ADDRESS), options.displayAddress)
            .putString(slot.key(KEY_TARGET_TITLE), options.targetTitle)
            .apply {
                if (slot == LiveRouteSlot.FIRST) {
                    if (options.historyChoice == null) remove(KEY_USE_HISTORY)
                    else putBoolean(KEY_USE_HISTORY, options.historyChoice)
                }
            }
}

private fun RealtimeOptions.verifiedDedicatedTarget(token: String, history: SyncConfig?): String? =
    if (useHistory || needsVerification(token)) null else dedicatedTarget(history)

private const val MAX_CHAT_ID = (1L shl 52) - 1
private val publicAddress = Regex("t\\.me/[A-Za-z0-9_]{1,32}")
private fun isDisplayAddress(value: String, target: String): Boolean = value == target || publicAddress.matches(value)
private fun chatId(target: String): Long? =
    target.toLongOrNull()?.takeIf { it != 0L && it in -MAX_CHAT_ID..MAX_CHAT_ID && it.toString() == target }
private fun botId(token: String): String? = token.substringBefore(':').toLongOrNull()?.takeIf { it > 0 }?.toString()
