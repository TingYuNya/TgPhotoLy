package com.local.tgphotosync

import android.content.Context
import android.os.Bundle

internal fun checkLiveForwardRoutes(base: Context, output: Bundle) {
    val context = RecoveryTestContext(base)
    try {
        val first = LiveRouteSlot.FIRST
        val second = LiveRouteSlot.SECOND
        val token = "731055101:OfflineRouteFixture"
        val rotated = "731055101:OfflineRotatedFixture"
        val chatA = "-1000000000101"
        val chatB = "-1000000000102"
        val camera = PhotoOrigin.CAMERA
        val screenshot = PhotoOrigin.SCREENSHOT
        val call = HomeRecordingOrigin.CALL
        val wechat = HomeRecordingOrigin.WECHAT
        check(ForwardingRoutes.saveBotToken(context, token, history = false))
        check(context.getSharedPreferences("tg_realtime_sources", Context.MODE_PRIVATE).edit()
            .putStringSet("photo_sources", setOf(camera.key)).commit())
        check(RecordingSettings.prefs(context).edit().putString("home_source_CALL", "legacy-marker").commit())
        check(RealtimeSyncSettings.setTarget(context, chatA, token))
        check(LiveForwardRoutes.photoSources(context, first) == setOf(camera))
        check(LiveForwardRoutes.recordingSources(context, first) == setOf(call))
        check(LiveForwardRoutes.photoSources(context, second).isEmpty())
        check(LiveForwardRoutes.recordingSources(context, second).isEmpty())
        check(LiveForwardRoutes.photoTargets(context, camera, 2026) == listOf(chatA))
        check(LiveForwardRoutes.recordingRoutes(context) == mapOf(chatA to setOf(call)))
        output.putString("live_route_legacy_selection", "PASS")

        val audioRevision = LiveForwardRoutes.recordingRevision(context)
        check(SyncContinuity.recordStarted(context, SyncMode.REALTIME_ONLY))
        check(SyncContinuity.mayRestoreLiveAuthorization(context))
        check(LiveForwardRoutes.setPhotoSources(context, second, setOf(camera, screenshot)))
        check(!SyncContinuity.mayRestoreLiveAuthorization(context))
        check(SyncContinuity.recordPaused(context))
        output.putString("live_route_restore_requires_current_consent", "PASS")
        check(LiveForwardRoutes.recordingRevision(context) == audioRevision)
        check(LiveForwardRoutes.photoRoutes(context).unverifiedSlots == setOf(second))
        check(RealtimeSyncSettings.setTarget(context, chatA, token, "t.me/FixtureAlias", second))
        check(LiveForwardRoutes.setRecordingSources(context, second, setOf(call, wechat)))
        check(RecordingSettings.prefs(context).edit().putString("home_source_WECHAT", "service-marker").commit())
        check(LiveForwardRoutes.recordingSources(context, first) == setOf(call))
        check(LiveForwardRoutes.photoTargets(context, camera, 2026) == listOf(chatA))
        check(LiveForwardRoutes.recordingRoutes(context) == mapOf(chatA to setOf(call, wechat)))

        check(RealtimeSyncSettings.setTarget(context, chatB, token, slot = second))
        check(LiveForwardRoutes.photoTargets(context, camera, 2026) == listOf(chatA, chatB))
        check(LiveForwardRoutes.photoTargets(context, screenshot, 2026) == listOf(chatB))
        check(LiveForwardRoutes.recordingRoutes(context) == mapOf(chatA to setOf(call), chatB to setOf(call, wechat)))
        check(RealtimeSyncSettings.setTarget(context, null))
        check(RealtimeSyncSettings.activeConfig(context).token == token)
        check(LiveForwardRoutes.photoTargets(context, camera, 2026) == listOf(chatB))
        check(LiveForwardRoutes.recordingSnapshot(context).unverifiedSlots == setOf(first))
        output.putString("live_route_numeric_deduplication_and_second_only", "PASS")

        val credentialRevision = ForwardingRoutes.credentialRevision(context, history = false)
        val priorRevision = RealtimeSyncSettings.currentRevision(context)
        check(ForwardingRoutes.saveBotToken(context, rotated, history = false))
        check(ForwardingRoutes.saveBotToken(context, token, history = false))
        check(!RealtimeSyncSettings.setTarget(context, chatB, token, slot = second,
            expectedRevision = priorRevision, expectedCredentialRevision = credentialRevision))
        check(LiveForwardRoutes.photoRoutes(context).targets.isEmpty())
        check(LiveForwardRoutes.recordingRoutes(context).isEmpty())
        output.putString("live_route_stale_credential", "PASS")
    } finally {
        context.cleanUp()
    }
}
