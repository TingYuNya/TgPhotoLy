package com.local.tgphotosync

import android.content.Context

internal class LivePhotoRoutes(
    val revision: Long,
    val enabled: Boolean,
    private val firstSources: Set<PhotoOrigin>,
    private val firstTarget: String?,
    private val historyTargets: Map<String, String>,
    private val secondSources: Set<PhotoOrigin>,
    private val secondTarget: String?,
    val unverifiedSlots: Set<LiveRouteSlot>
) {
    val targets = buildSet {
        if (firstSources.isNotEmpty()) {
            firstTarget?.let(::add)
            addAll(historyTargets.values)
        }
        if (secondSources.isNotEmpty()) secondTarget?.let(::add)
    }
    val hasConfiguredRoute: Boolean get() = targets.isNotEmpty()

    fun targetsFor(origin: PhotoOrigin, year: Int): List<String> = buildList {
        if (origin in firstSources) {
            (firstTarget ?: historyTargets[year.toString()] ?: historyTargets["default"])?.let(::add)
        }
        if (origin in secondSources && secondTarget != null && secondTarget !in this) add(secondTarget)
    }
}

internal data class LiveRecordingRoutes(
    val revision: Long,
    val routes: Map<String, Set<HomeRecordingOrigin>>,
    val unverifiedSlots: Set<LiveRouteSlot>
)

internal object LiveForwardRoutes {
    fun photoRoutes(context: Context, restoring: Boolean = false): LivePhotoRoutes =
        RealtimeSyncSettings.photoRoutes(context, restoring)

    fun photoTargets(context: Context, origin: PhotoOrigin, year: Int, restoring: Boolean = false): List<String> =
        photoRoutes(context, restoring).targetsFor(origin, year)

    fun photoSources(context: Context, slot: LiveRouteSlot): Set<PhotoOrigin> =
        RealtimeSyncSettings.photoSources(context, slot)

    fun setPhotoSources(context: Context, slot: LiveRouteSlot, sources: Set<PhotoOrigin>): Boolean =
        RealtimeSyncSettings.setPhotoSources(context, slot, sources)

    fun recordingSources(context: Context, slot: LiveRouteSlot): Set<HomeRecordingOrigin> =
        RealtimeSyncSettings.recordingSources(context, slot)

    fun setRecordingSources(context: Context, slot: LiveRouteSlot, sources: Set<HomeRecordingOrigin>): Boolean =
        RealtimeSyncSettings.setRecordingSources(context, slot, sources)

    fun recordingSnapshot(context: Context): LiveRecordingRoutes = RealtimeSyncSettings.recordingSnapshot(context)

    fun recordingRevision(context: Context): Long = RealtimeSyncSettings.recordingRevision(context)

    fun recordingRoutes(context: Context): Map<String, Set<HomeRecordingOrigin>> = recordingSnapshot(context).routes
}
