package com.local.tgphotosync

import android.content.Context

private val controls = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+")
private val channelIdInLabel = Regex("-100[0-9]+")

internal fun forwardingTargetTitle(title: String?, id: String): String? =
    title?.replace(controls, " ")?.replace(channelIdInLabel, "…")?.trim()?.take(100)
        ?.takeUnless { it.isEmpty() || it == id || it == "…" }

internal fun Context.forwardingTargetLabel(address: String?, id: String, title: String? = null): String {
    val publicAddress = address?.takeIf {
        it.startsWith('@') || it.startsWith("t.me/", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
    }?.let(::normalizeHomeRealtimeTarget)?.takeIf { it.startsWith('@') }
    if (publicAddress != null) return "t.me/${publicAddress.drop(1)}"
    val digits = id.removePrefix("-").takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
        ?: return getString(R.string.forwarding_target_unknown)
    val name = forwardingTargetTitle(title, id) ?: getString(R.string.forwarding_target_private)
    if (digits.length == 1) return name
    return getString(R.string.forwarding_target_ending, name, digits.takeLast(minOf(4, digits.length - 1)))
}

internal fun Context.forwardingTargetDetails(target: RealtimeTarget): String {
    val id = target.chatId.toString()
    val address = target.homeDisplayAddress()
    val label = forwardingTargetLabel(address, id, target.title)
    val kind = getString(when (target.kind) {
        RealtimeTargetKind.PERSON -> R.string.realtime_kind_person
        RealtimeTargetKind.GROUP -> R.string.realtime_kind_group
        RealtimeTargetKind.CHANNEL -> R.string.realtime_kind_channel
    })
    val publicTitle = forwardingTargetTitle(target.title, id).takeIf { address != id }
    val heading = getString(R.string.forwarding_target_type, kind, publicTitle ?: label)
    return if (publicTitle == null) heading else "$heading\n$label"
}

internal fun Context.savedForwardingTargetLabel(id: String): String {
    for (slot in LiveRouteSlot.entries) {
        val route = RealtimeSyncSettings.load(this, slot)
        if (route.target == id && (route.targetTitle != null ||
                (route.displayAddress != null && route.displayAddress != id))) {
            return forwardingTargetLabel(route.displayAddress, id, route.targetTitle)
        }
    }
    val historical = ForwardingRoutes.load(this)
    val photo = historical?.unified?.takeIf { it.chatId.toString() == id }
        ?: historical?.years?.values?.firstOrNull { it.chatId.toString() == id }
    if (photo != null) return forwardingTargetLabel(photo.homeDisplayAddress(), id, photo.title)
    val recording = HistoricalRecordingSettings.savedDestination(this)?.takeIf { it.id == id }
    return forwardingTargetLabel(recording?.address ?: id, id, recording?.title)
}
