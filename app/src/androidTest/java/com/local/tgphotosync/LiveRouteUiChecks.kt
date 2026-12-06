package com.local.tgphotosync

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.Proxy
import java.net.URL
import java.net.URLStreamHandler
import java.security.cert.Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

internal fun checkLiveRouteUi(test: Instrumentation, output: Bundle) {
    val app = test.targetContext.applicationContext as Application
    check(Build.VERSION.SDK_INT >= 30 && Build.HARDWARE == "ranchu" && app.packageName.endsWith(".preview"))
    check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(app.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
    check(!SyncService.snapshot.running && !HomeRecordingSync.isActive(app))
    check(ForwardingRoutes.botToken(app).isEmpty()) { "请在干净的备用模拟器运行双窗口界面测试" }

    val botId = 700113609
    val token = "$botId:OfflineLiveWindowFixture"
    val firstTarget = "-1000000073601"
    val secondTarget = "-1000000073602"
    val first = LiveRouteSlot.FIRST
    val second = LiveRouteSlot.SECOND
    check(ForwardingRoutes.saveBotToken(app, token, history = false))
    installLiveTargetFixture(botId, firstTarget, secondTarget)

    val activity = AtomicReference<Activity>()
    val observer = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(a: Activity) { activity.set(a) }
        override fun onActivityCreated(a: Activity, state: Bundle?) = Unit
        override fun onActivityPaused(a: Activity) = Unit
        override fun onActivityStopped(a: Activity) = Unit
        override fun onActivityStarted(a: Activity) = Unit
        override fun onActivitySaveInstanceState(a: Activity, state: Bundle) = Unit
        override fun onActivityDestroyed(a: Activity) = Unit
    }
    fun onMain(block: () -> Unit) {
        var result = Result.success(Unit)
        test.runOnMainSync { result = runCatching(block) }
        result.getOrThrow()
    }
    fun await(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        do {
            var passed = false
            onMain { passed = condition() }
            if (passed) return
            Thread.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("等待界面超时 $label")
    }
    fun card(slot: LiveRouteSlot): View = activity.get().findViewById(
        if (slot == first) R.id.realtimeTargetCard else R.id.secondRealtimeTargetCard
    )
    fun input(slot: LiveRouteSlot): EditText = card(slot).findViewById(
        if (slot == first) R.id.etHomeRealtimeTarget else R.id.etSecondRealtimeTarget
    )
    fun click(id: Int, parent: View? = null) =
        check((parent ?: activity.get().window.decorView).findViewById<View>(id).performClick())
    fun visibleText(label: String): List<TextView> = WindowInspector.getGlobalWindowViews().flatMap { root ->
        val nodes = arrayListOf<View>()
        root.findViewsWithText(nodes, label, View.FIND_VIEWS_WITH_TEXT)
        nodes.filterIsInstance<TextView>().filter { it.isShown && it.text.toString() == label }
    }
    fun targetReviewMessage(): String = WindowInspector.getGlobalWindowViews().asSequence()
        .mapNotNull { it.findViewById<TextView>(android.R.id.message) }
        .first { it.isShown }.text.toString()
    fun clickDialog(label: Int) {
        val text = app.getString(label)
        await(text) { visibleText(text).any { it is Button && it.id == android.R.id.button1 } }
        onMain { check(visibleText(text).first { it.id == android.R.id.button1 }.performClick()) }
        test.waitForIdleSync()
    }
    fun verify(slot: LiveRouteSlot, address: String) {
        onMain {
            input(slot).setText(address)
            click(if (slot == first) R.id.btnHomeRealtimeTarget else R.id.btnSecondRealtimeTarget, card(slot))
        }
        val label = app.getString(if (slot == first) R.string.live_route_first else R.string.live_route_second)
        val heading = app.getString(R.string.live_route_review_title, label)
        await(heading) { visibleText(heading).isNotEmpty() }
    }

    app.registerActivityLifecycleCallbacks(observer)
    try {
        test.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        await("主页") { activity.get()?.findViewById<View>(R.id.homeScreen)?.isShown == true }
        onMain { click(R.id.btnHomeLiveRouteSettings) }
        verify(first, firstTarget)
        onMain {
            val details = targetReviewMessage()
            check("离线测试窗口" in details && "73601" !in details && "3601" in details && "t.me/" !in details)
            val person = app.forwardingTargetDetails(RealtimeTarget(701234L, RealtimeTargetKind.PERSON, "测试联系人", null))
            check("测试联系人" in person && "701234" !in person && "t.me/" !in person)
        }
        clickDialog(R.string.realtime_save_target)
        check(RealtimeSyncSettings.load(app).target == firstTarget)
        check(RealtimeSyncSettings.load(app).targetTitle == "离线测试窗口")
        check(RealtimeSyncSettings.load(app, second).target == null)
        check(LiveForwardRoutes.photoRoutes(app).targets == setOf(firstTarget))
        output.putString("window_a_only", "PASS")

        onMain {
            click(R.id.btnLiveRouteSources, card(second))
            click(R.id.cbRealtimeSourceScreenshot, card(second))
            click(R.id.cbHomeRecordingQq, card(second))
            input(second).setText(secondTarget)
        }
        check(LiveForwardRoutes.photoSources(app, second) == setOf(PhotoOrigin.SCREENSHOT))
        check(LiveForwardRoutes.recordingSources(app, second) == setOf(HomeRecordingOrigin.QQ))
        check(LiveForwardRoutes.recordingSources(app, first).isEmpty())
        check(!HomeRecordingSync.isActive(app))

        val before = activity.get()
        onMain { before.recreate() }
        await("保留两个目标及第二窗口草稿") {
            activity.get() !== before && card(second).isShown &&
                input(first).text.toString() == firstTarget && input(second).text.toString() == secondTarget &&
                card(second).findViewById<CheckBox>(R.id.cbHomeRecordingQq).let { it.isShown && it.isChecked }
        }
        onMain {
            click(R.id.btnOpenDrawer)
            check(!activity.get().findViewById<CheckBox>(R.id.cbHomeRecordingQq).isChecked)
            click(R.id.btnOverviewRealtime)
        }
        val draftMessage = app.getString(R.string.live_route_edit_pending, app.getString(R.string.live_route_second))
        await("拦截未核验的窗口二草稿") { visibleText(draftMessage).isNotEmpty() }
        clickDialog(R.string.start_guard_confirm_realtime)
        await("回到对应窗口") { input(second).hasFocus() && input(second).text.toString() == secondTarget }
        verify(second, secondTarget)
        clickDialog(R.string.realtime_save_target)
        check(LiveForwardRoutes.photoTargets(app, PhotoOrigin.SCREENSHOT, 2026) == listOf(firstTarget, secondTarget))
        check(LiveForwardRoutes.recordingRoutes(app) == mapOf(secondTarget to setOf(HomeRecordingOrigin.QQ)))
        output.putString("window_b_sources_recreation_and_draft_guard", "PASS")

        verify(second, "@window_fixture")
        onMain { check("t.me/window_fixture" in targetReviewMessage() && firstTarget !in targetReviewMessage()) }
        check(LiveForwardRoutes.setPhotoSources(app, first, setOf(PhotoOrigin.SCREENSHOT)))
        clickDialog(R.string.realtime_save_target)
        check(RealtimeSyncSettings.load(app, second).target == secondTarget)
        onMain {
            val status = card(second).findViewById<TextView>(R.id.tvSecondRealtimeTargetStatus)
            check(status.text.toString() == app.getString(R.string.realtime_check_stale))
        }
        verify(second, "@window_fixture")
        clickDialog(R.string.realtime_save_target)
        check(RealtimeSyncSettings.load(app, second).target == firstTarget)
        check(LiveForwardRoutes.photoTargets(app, PhotoOrigin.SCREENSHOT, 2026) == listOf(firstTarget))
        onMain { click(R.id.btnRealtimeResetTarget, card(first)) }
        clickDialog(R.string.live_route_clear)
        check(RealtimeSyncSettings.load(app, first).target == null)
        check(LiveForwardRoutes.photoRoutes(app).targets == setOf(firstTarget))
        output.putString("window_b_only_and_numeric_dedup", "PASS")

        verify(second, secondTarget)
        check(ForwardingRoutes.saveBotToken(app, "$botId:OfflineLiveWindowRotated", history = false))
        check(ForwardingRoutes.saveBotToken(app, token, history = false))
        clickDialog(R.string.realtime_save_target)
        check(RealtimeSyncSettings.load(app, second).target == firstTarget)
        output.putString("target_review_stale_revision", "PASS")
        output.putString("friendly_target_labels_and_private_id_preserved", "PASS")
    } finally {
        test.finishPreviewTask(activity.get())
        app.unregisterActivityLifecycleCallbacks(observer)
    }
}

private fun installLiveTargetFixture(botId: Int, firstTarget: String, secondTarget: String) {
    URL.setURLStreamHandlerFactory { protocol ->
        if (protocol != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL) = error("目标核验需要显式指定线路")
            override fun openConnection(url: URL, proxy: Proxy): HttpsURLConnection {
                check(url.host == "api.telegram.org" && proxy == Proxy.NO_PROXY)
                val method = url.path.substringAfterLast('/')
                return object : HttpsURLConnection(url) {
                    private val body = ByteArrayOutputStream()
                    override fun connect() = Unit
                    override fun disconnect() = Unit
                    override fun usingProxy() = false
                    override fun getCipherSuite() = "offline-test"
                    override fun getLocalCertificates(): Array<Certificate>? = null
                    override fun getServerCertificates(): Array<Certificate> = emptyArray()
                    override fun getOutputStream() = body
                    override fun getResponseCode() = HTTP_OK
                    override fun getInputStream() = when (method) {
                        "getChat" -> {
                            val requested = JSONObject(body.toString("UTF-8")).getString("chat_id")
                            val id = if (requested == "@window_fixture") firstTarget else requested
                            check(id in listOf(firstTarget, secondTarget))
                            val chat = JSONObject().put("id", id.toLong()).put("type", "channel")
                                .put("title", "离线测试窗口")
                            if (requested == "@window_fixture") chat.put("username", "window_fixture")
                            JSONObject().put("ok", true).put("result", chat).toString()
                        }
                        "getMe" -> """{"ok":true,"result":{"id":$botId,"is_bot":true}}"""
                        "getChatMember" ->
                            """{"ok":true,"result":{"status":"administrator","can_post_messages":true,"user":{"id":$botId,"is_bot":true}}}"""
                        else -> error("收到非核验请求 $method")
                    }.byteInputStream()
                }
            }
        }
    }
}
