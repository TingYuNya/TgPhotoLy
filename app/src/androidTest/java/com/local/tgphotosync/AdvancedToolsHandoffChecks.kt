package com.local.tgphotosync

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout

internal fun checkAdvancedToolsHandoff(test: Instrumentation, result: Bundle, relaunch: Boolean) {
    val app = test.targetContext.applicationContext as Application
    check(app.packageName.endsWith(".preview") && Build.HARDWARE == "ranchu")
    check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(!AdvancedToolsGate.enabled)
    val ui = AdvancedToolsHandoffUi(test)
    app.registerActivityLifecycleCallbacks(ui)
    try {
        test.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        ui.page(R.id.homeScreen)
        ui.settings()
        ui.click(R.id.btnSettingsAdvanced)
        ui.warning()
        ui.dialogButton(android.R.id.button2)
        ui.page(R.id.settingsScreen)
        check(!AdvancedToolsGate.enabled)
        ui.enterAdvanced()
        if (relaunch) {
            result.putString("advanced_tools_process_relocked", "PASS: fresh process requires confirmation again")
            return
        }

        ui.click(R.id.btnAdvancedPermissions)
        ui.page(R.id.permissionsScreen)
        ui.onMain {
            AdvancedToolsGate.lock()
            ui.current.recreate()
        }
        ui.page(R.id.settingsScreen)
        ui.click(R.id.btnNavigateUp)
        ui.page(R.id.homeScreen)
        ui.settings()
        ui.enterAdvanced()
        ui.click(R.id.btnLockAdvanced)
        ui.page(R.id.settingsScreen)
        check(!AdvancedToolsGate.enabled)
        ui.enterAdvanced()
        result.putString("advanced_tools_explicit_unlock", "PASS: caution, cancel, consent, explicit lock, restored settings and single Back")

        checkTelegramHandoffIntents(app)
        ui.click(R.id.btnAdvancedLargeFile)
        ui.await("超限文件页面") { it is LargeFileActivity && it.hasWindowFocus() }
        ui.onMain {
            check(ui.current.findViewById<RadioGroup>(R.id.largeFileMethod).checkedRadioButtonId == R.id.largeFileBot)
            check(!ui.current.findViewById<View>(R.id.btnLargeFilePick).isShown)
            check(!ui.current.findViewById<View>(R.id.btnLargeFileHandoff).isShown)
            ui.expectText(R.id.largeFileMethodDetail, R.string.large_files_bot_help)
        }
        ui.click(R.id.largeFileAccount)
        ui.onMain {
            check(!ui.current.findViewById<View>(R.id.btnLargeFileHandoff).isEnabled)
            ui.expectText(R.id.largeFileMethodDetail, R.string.large_files_instructions)
        }
        ui.click(R.id.btnLargeFilePick)
        ui.cancelDocumentPicker()
        ui.onMain { ui.expectText(R.id.largeFileSelection, R.string.large_files_no_file) }

        val name = "TgPhotoLy-offline-handoff.png"
        val originalReceipts = handoffReceiptCounts(app)
        val photo = createHandoffPhoto(app, name)
        try {
            ui.click(R.id.btnLargeFilePick)
            ui.selectDocument(name)
            ui.await("选中的本机文件") { activity ->
                activity is LargeFileActivity && activity.hasWindowFocus() &&
                    activity.findViewById<TextView>(R.id.largeFileSelection).text.startsWith("$name\n")
            }
            val outgoing = test.addMonitor(IntentFilter(Intent.ACTION_SEND).apply {
                addDataType("application/octet-stream")
            }, null, false)
            try {
                ui.click(R.id.btnLargeFileHandoff)
                ui.onMain {
                    ui.expectText(R.id.largeFileSelection, R.string.large_files_telegram_unavailable)
                    check(outgoing.hits == 0)
                }
            } finally {
                test.removeMonitor(outgoing)
            }
            check(handoffReceiptCounts(app) == originalReceipts)
            ui.click(R.id.largeFileBot)
            ui.click(R.id.largeFileAccount)
            ui.onMain {
                ui.expectText(R.id.largeFileSelection, R.string.large_files_no_file)
                check(!ui.current.findViewById<View>(R.id.btnLargeFileHandoff).isEnabled)
            }
        } finally {
            app.contentResolver.delete(photo, null, null)
        }
        ui.click(R.id.btnLargeFileBack)
        ui.page(R.id.advancedSettingsScreen)
        // Leave the gate enabled to verify that the separate invocation starts locked.
        check(AdvancedToolsGate.enabled)
        result.putString("manual_file_handoff", "PASS: Bot default, local media selection, official package and read-only intent, no client or receipt")
    } finally {
        ui.finish()
        app.unregisterActivityLifecycleCallbacks(ui)
    }
}

private fun handoffReceiptCounts(app: Application): List<Int> = SyncDbHelper(app).use { helper ->
    listOf("media_records", "gallery_target_delivery", "pending_delivery").map { table ->
        helper.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use { row ->
            check(row.moveToFirst())
            row.getInt(0)
        }
    }
}

private fun checkTelegramHandoffIntents(app: Application) {
    val picker = TelegramFileShare.localFilePicker()
    check(picker.action == Intent.ACTION_OPEN_DOCUMENT && picker.categories == setOf(Intent.CATEGORY_OPENABLE))
    check(picker.type == "*/*" && picker.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
    check(picker.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toSet() == setOf("image/*", "video/*"))
    check(!picker.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
    val uri = Uri.parse("content://com.android.providers.media.documents/document/image%3A1")
    check(TelegramFileShare.isLocalDocument(uri))
    check(!TelegramFileShare.isLocalDocument(Uri.parse("content://com.example.remote.documents/document/1")))
    check(!TelegramFileShare.isLocalDocument(Uri.parse("file:///sdcard/DCIM/test.png")))

    val packages = setOf("org.telegram.messenger", "org.telegram.messenger.web")
    check(TelegramFileShare.Client.entries.map { it.packageName }.toSet() == packages)
    for (client in TelegramFileShare.Client.entries) {
        check(!TelegramFileShare.isOfficial(app.packageManager, client))
        val send = TelegramFileShare.shareIntent(client, uri)
        check(send.action == Intent.ACTION_SEND && send.`package` == client.packageName)
        check(send.type == "application/octet-stream" && send.data == null)
        check(send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) == uri)
        check(send.clipData?.itemCount == 1 && send.clipData?.getItemAt(0)?.uri == uri)
        check(send.flags == Intent.FLAG_GRANT_READ_URI_PERMISSION)
        check(send.extras?.keySet() == setOf(Intent.EXTRA_STREAM))
    }
    for (activity in listOf(LargeFileActivity::class.java, TelegramNetworkActivity::class.java)) {
        val component = Intent(app, activity).component!!
        check(!app.packageManager.getActivityInfo(component, PackageManager.ComponentInfoFlags.of(0)).exported)
    }
}

private fun createHandoffPhoto(app: Application, name: String): Uri {
    val resolver = app.contentResolver
    val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, name)
        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/TgPhotoLy-offline")
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }))
    try {
        val bitmap = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                val padding = ByteArray(1024 * 1024)
                repeat(50) { output.write(padding) }
            }
        } finally {
            bitmap.recycle()
        }
        check(resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) == 1)
        return uri
    } catch (error: Throwable) {
        resolver.delete(uri, null, null)
        throw error
    }
}

private class AdvancedToolsHandoffUi(private val test: Instrumentation) : Application.ActivityLifecycleCallbacks {
    lateinit var current: Activity
        private set

    override fun onActivityResumed(activity: Activity) { current = activity }
    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    fun finish() = test.finishPreviewTask(if (::current.isInitialized) current else null)

    fun onMain(block: () -> Unit) {
        var outcome = Result.success(Unit)
        test.runOnMainSync { outcome = runCatching(block) }
        outcome.getOrThrow()
    }

    fun await(label: String, condition: (Activity) -> Boolean) {
        poll(label) {
            var passed = false
            onMain { passed = ::current.isInitialized && !current.isDestroyed && condition(current) }
            passed
        }
    }

    fun click(id: Int) = onMain { clickVisible(current.findViewById(id), id) }

    fun dialogButton(id: Int) = onMain {
        clickVisible(WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull { it.findViewById<View>(id) }, id)
    }

    fun page(id: Int) = await(test.targetContext.resources.getResourceEntryName(id)) {
        it is MainActivity && it.hasWindowFocus() && it.findViewById<View>(id).isShown &&
            !it.findViewById<DrawerLayout>(R.id.mainDrawer).isDrawerVisible(GravityCompat.START)
    }

    fun settings() {
        click(R.id.btnOpenDrawer)
        await("侧栏") { it.findViewById<DrawerLayout>(R.id.mainDrawer).isDrawerOpen(GravityCompat.START) }
        click(R.id.navSettings)
        page(R.id.settingsScreen)
    }

    fun warning() = await("高级功能风险确认") { activity ->
        val title = activity.getString(R.string.dev_gate_title)
        val body = activity.getString(R.string.dev_gate_body)
        WindowInspector.getGlobalWindowViews().any { root ->
            val texts = ArrayList<View>()
            root.findViewsWithText(texts, title, View.FIND_VIEWS_WITH_TEXT)
            root.findViewsWithText(texts, body, View.FIND_VIEWS_WITH_TEXT)
            texts.filterIsInstance<TextView>().map { it.text.toString() }.containsAll(listOf(title, body))
        }
    }

    fun enterAdvanced() {
        click(R.id.btnSettingsAdvanced)
        warning()
        dialogButton(android.R.id.button1)
        page(R.id.advancedSettingsScreen)
    }

    fun expectText(view: Int, expected: Int) {
        val text = current.findViewById<TextView>(view)
        check(text.isShown && text.text.toString() == current.getString(expected)) { "Unexpected text for ${current.resources.getResourceEntryName(view)}" }
    }

    fun cancelDocumentPicker() {
        waitForDocumentPicker()
        // A remembered folder can consume Back by moving to its parent.
        repeat(8) {
            var returned = false
            onMain { returned = current is LargeFileActivity && current.hasWindowFocus() }
            if (returned) return
            if (documentPickerRoot() != null) test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            Thread.sleep(500)
        }
        await("取消选取后回到超限文件页") { it is LargeFileActivity && it.hasWindowFocus() }
    }

    fun selectDocument(name: String) {
        waitForDocumentPicker()
        if (waitUntil(1_500) { clickDocumentLabel(name) }) return
        // Recent can show only thumbnails or omit a newly published file until it reindexes.
        poll("系统文件选择器的存储列表") {
            val root = documentPickerRoot() ?: return@poll false
            val toolbar = root.findAccessibilityNodeInfosByViewId("${root.packageName}:id/toolbar").firstOrNull()
                ?: return@poll false
            (0 until toolbar.childCount).mapNotNull(toolbar::getChild).firstOrNull {
                it.isClickable && it.className == "android.widget.ImageButton"
            }?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
        listOf(Build.MODEL, "Pictures", "TgPhotoLy-offline", name).forEach { label ->
            poll("系统文件选择器中的 $label") { clickDocumentLabel(label) }
        }
    }

    private fun clickDocumentLabel(label: String) = documentPickerRoot()?.findAccessibilityNodeInfosByText(label)?.any { node ->
        (node.text?.toString() == label || node.contentDescription?.toString() == label) &&
            generateSequence(node) { it.parent }.firstOrNull { it.isClickable }
                ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    } == true

    private fun waitForDocumentPicker() = poll("系统文件选择器") { documentPickerRoot() != null }

    private fun documentPickerRoot() = test.uiAutomation.rootInActiveWindow?.takeIf {
        it.packageName == "com.google.android.documentsui" || it.packageName == "com.android.documentsui"
    }

    private fun clickVisible(view: View?, id: Int) {
        check(view != null && view.isShown && view.isEnabled &&
            (view.performClick() || view is RadioButton && view.isChecked)) {
            "控件不可用：${current.resources.getResourceEntryName(id)}"
        }
    }

    private fun poll(label: String, condition: () -> Boolean) {
        check(waitUntil(15_000, condition)) { "等待界面超时：$label" }
    }

    private fun waitUntil(timeout: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeout
        do {
            if (condition()) return true
            Thread.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }
}
