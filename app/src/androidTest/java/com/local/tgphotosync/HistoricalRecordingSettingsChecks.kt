package com.local.tgphotosync

import android.content.Context
import android.os.Bundle
import java.util.UUID

internal fun checkHistoricalRecordingConfig(context: Context, result: Bundle) {
    val config = HistoricalRecordingSettings
    val suffix = UUID.randomUUID().toString()
    val photos = "81:PhotoFixture-$suffix"
    val original = "82:HistoryFixture-$suffix"
    val replacedSecret = "82:ReplacementFixture-$suffix"
    val anotherBot = "83:HistoryFixture-$suffix"
    val channel = RealtimeTarget(-1000000000001, RealtimeTargetKind.CHANNEL, "合成历史频道", "fixture_history")
    val nextChannel = channel.copy(chatId = -1000000000002L, title = "另一合成频道", username = null)

    check(ForwardingRoutes.saveBotToken(context, photos, history = false))
    check(RecordingSettings.prefs(context).edit().putString("target", channel.chatId.toString())
        .putString("bot", photos.substringBefore(':')).putLong("revision", ForwardingRoutes.credentialRevision(context, false))
        .commit())
    check(config.revision(context) == 0L && config.storedToken(context).isEmpty() && config.savedDestination(context) == null)
    check(runCatching { config.token(context) }.exceptionOrNull() is IllegalArgumentException)
    check(runCatching { config.target(context) }.exceptionOrNull() is IllegalArgumentException)
    check(!config.saveTarget(context, channel, photos, 0L))

    check(config.saveToken(context, original))
    val firstRevision = config.revision(context)
    check(firstRevision == 1L && config.token(context) == original)
    check(runCatching { config.target(context) }.exceptionOrNull() is IllegalArgumentException)
    check(config.saveTarget(context, channel, original, firstRevision))
    check(config.target(context) == channel.chatId.toString())
    check(config.savedDestination(context)?.address == "t.me/fixture_history")
    check(ForwardingRoutes.botToken(context) == photos)
    val protected = context.getSharedPreferences("tg_historical_recording_route", Context.MODE_PRIVATE)
    val ciphertext = protected.getString("bot_token", null).orEmpty()
    check(BotTokenVault.isSealed(ciphertext) && original.substringAfter(':') !in ciphertext)

    // Saving an unchanged token keeps the verification, but rotating its secret invalidates it even for the same bot ID.
    check(config.saveToken(context, original) && config.revision(context) == firstRevision)
    check(config.target(context) == channel.chatId.toString())
    check(config.saveToken(context, replacedSecret))
    val changedRevision = config.revision(context)
    check(changedRevision > firstRevision && config.savedDestination(context)?.id == channel.chatId.toString())
    check(runCatching { config.target(context) }.exceptionOrNull() is IllegalArgumentException)
    check(!config.saveTarget(context, channel, original, firstRevision))
    check(!config.saveTarget(context, channel, replacedSecret, firstRevision))
    check(config.saveTarget(context, nextChannel, replacedSecret, changedRevision))
    check(config.target(context) == nextChannel.chatId.toString())

    check(config.saveToken(context, anotherBot) && config.saveToken(context, replacedSecret))
    check(runCatching { config.target(context) }.exceptionOrNull() is IllegalArgumentException)
    check(!config.saveTarget(context, nextChannel, replacedSecret, changedRevision))
    check(config.saveTarget(context, nextChannel, replacedSecret, config.revision(context)))
    check(ForwardingRoutes.recordRejectedCredential(context, replacedSecret))
    check(runCatching { config.target(context) }.exceptionOrNull() is IllegalArgumentException)
    check(ForwardingRoutes.botToken(context) == photos)
    result.putString("historical_recording_config", "PASS: separate sealed credentials, no legacy fallback, verified target bound to current token")
}
