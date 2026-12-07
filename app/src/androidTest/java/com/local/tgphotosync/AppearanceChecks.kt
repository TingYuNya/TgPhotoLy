package com.local.tgphotosync

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView

/** 在无账号的预览模拟器检查真实窗口的重建、响应式导航、设置页独占主题切换与每个应用内入口。 */
internal fun checkAppearance(test: Instrumentation, result: Bundle) {
    val app = test.targetContext.applicationContext as Application
    check(app.packageName == "com.local.tgphotosync.preview")
    val resumed = java.util.concurrent.atomic.AtomicReference<Activity>()
    val observer = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(a: Activity) { resumed.set(a) }
        override fun onActivityCreated(a: Activity, b: Bundle?) = Unit
        override fun onActivityPaused(a: Activity) = Unit
        override fun onActivityStopped(a: Activity) = Unit
        override fun onActivityStarted(a: Activity) = Unit
        override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
        override fun onActivityDestroyed(a: Activity) = Unit
    }
    fun onMain(block: () -> Unit) {
        var outcome = Result.success(Unit)
        test.runOnMainSync { outcome = runCatching(block) }
        outcome.getOrThrow()
    }
    fun await(label: String, condition: (Activity) -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 15000
        do {
            var passed = false
            onMain { resumed.get()?.let { passed = !it.isDestroyed && condition(it) } }
            if (passed) return
            Thread.sleep(100)
        } while (SystemClock.elapsedRealtime() < end)
        error("等待界面超时：$label")
    }
    fun click(id: Int) = onMain {
        val view = resumed.get().findViewById<View>(id)
        check(view != null && view.isShown && view.isEnabled && view.performClick()) {
            "控件不可用：${app.resources.getResourceEntryName(id)}"
        }
    }
    fun awaitHome() = await("主页及导航入口") {
        it is MainActivity && it.findViewById<View>(R.id.homeScreen).isShown &&
            !it.findViewById<View>(R.id.realtimeTargetCard).isShown &&
            it.findViewById<View>(R.id.bottomNavBar).isShown &&
            it.findViewById<View>(R.id.btnLiveNarutomaki).isShown
    }
    fun awaitTab(page: Int) = await(app.resources.getResourceEntryName(page)) {
        it is MainActivity && it.findViewById<View>(page).isShown &&
            it.findViewById<View>(R.id.bottomNavBar).isShown
    }
    fun awaitSubpage(page: Int) = await(app.resources.getResourceEntryName(page)) {
        it is MainActivity && it.findViewById<View>(page).isShown &&
            it.findViewById<View>(R.id.btnNavigateUp).isShown
    }
    fun awaitWindow(page: Class<out Activity>, control: Int) = await(page.simpleName) {
        page.isInstance(it) && it.hasWindowFocus() && it.findViewById<View>(control).isShown
    }
    fun systemBack() = test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    fun themeButtonId(state: Appearance): Int = when (state) {
        Appearance.FLAG -> R.id.btnSettingsThemeFlag
        Appearance.LIGHT -> R.id.btnSettingsThemeLight
        Appearance.DARK -> R.id.btnSettingsThemeDark
    }
    fun checkSettingsThemeSelection(expected: Appearance) = onMain {
        val activity = resumed.get()
        for (item in Appearance.entries) {
            val button = activity.findViewById<Button>(themeButtonId(item))
            check(button != null && button.isShown) { "设置页缺少主题按钮：$item" }
            check(button.isSelected == (item == expected)) {
                "主题按钮选中状态不符：expected=$expected, button=$item, selected=${button.isSelected}"
            }
        }
    }
    app.registerActivityLifecycleCallbacks(observer)
    try {
        test.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        awaitHome()

        // Open Settings tab and verify exclusive theme switcher across FLAG / LIGHT / DARK
        click(R.id.navTabSettings)
        awaitTab(R.id.settingsScreen)
        val original = Appearance.current(app)
        val sequence = listOf(Appearance.FLAG, Appearance.LIGHT, Appearance.DARK)
        val startIdx = sequence.indexOf(original).coerceAtLeast(0)
        for (step in 0..sequence.size) {
            val expected = sequence[(startIdx + step) % sequence.size]
            val next = sequence[(startIdx + step + 1) % sequence.size]
            checkSettingsThemeSelection(expected)
            check(Appearance.current(app) == expected) { "主题保存失败：$expected" }
            val night = resumed.get().resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            if (expected == Appearance.DARK) check(night == Configuration.UI_MODE_NIGHT_YES)
            if (expected == Appearance.LIGHT || expected == Appearance.FLAG) {
                check(night == Configuration.UI_MODE_NIGHT_NO)
            }
            if (step == sequence.size) break
            val old = resumed.get()
            click(themeButtonId(next))
            await("主题 ${next.name} 切换完成") { activity ->
                activity !== old && activity is MainActivity &&
                    activity.findViewById<View>(R.id.settingsScreen).isShown &&
                    activity.findViewById<View>(themeButtonId(next)).isLaidOut
            }
        }
        click(R.id.navTabLive)
        awaitHome()

        val tabs = listOf(
            R.id.navTabHistory to R.id.overviewScreen,
            R.id.navTabRecords to R.id.recordsScreen,
            R.id.navTabSettings to R.id.settingsScreen
        )
        for ((entry, page) in tabs) {
            click(entry)
            awaitTab(page)
            systemBack()
            awaitHome()
        }

        // History -> RecordingActivity
        click(R.id.navTabHistory)
        awaitTab(R.id.overviewScreen)
        click(R.id.btnHistoryAudioTab)
        awaitWindow(RecordingActivity::class.java, R.id.recordingAddress)
        click(R.id.recordingHome)
        awaitTab(R.id.overviewScreen)
        click(R.id.navTabLive)
        awaitHome()

        // Settings -> Guides -> User Guide -> Return to Token -> Recreate -> Back stack -> Dev Guide -> Live Tab
        click(R.id.navTabSettings)
        awaitTab(R.id.settingsScreen)
        click(R.id.btnSettingsGuides)
        awaitSubpage(R.id.guidesLandingScreen)
        click(R.id.btnUserGuide)
        awaitSubpage(R.id.helpScreen)
        click(R.id.btnGuideReturnToToken)
        awaitTab(R.id.overviewScreen)
        val beforeRecreation = resumed.get()
        onMain { beforeRecreation.recreate() }
        await("重建后仍显示历史相册与令牌设置") {
            it !== beforeRecreation && it.findViewById<View>(R.id.overviewScreen).isShown
        }
        systemBack()
        awaitSubpage(R.id.helpScreen)
        systemBack()
        awaitSubpage(R.id.guidesLandingScreen)
        click(R.id.btnDeveloperGuide)
        awaitSubpage(R.id.developerGuideScreen)
        click(R.id.navTabLive)
        awaitHome()

        // Settings -> Realtime target draft preservation across Bot Token & Guide
        click(R.id.navTabSettings)
        awaitTab(R.id.settingsScreen)
        val targetDraft = "-10000000000001"
        var savedAddress = ""
        onMain {
            val targetCard = resumed.get().findViewById<View>(R.id.realtimeTargetCard)
            check(targetCard.isShown && targetCard.containsText("实时转发方向"))
            val input = targetCard.findViewById<EditText>(R.id.etHomeRealtimeTarget)
            check(input.isShown && targetCard.findViewById<View>(R.id.btnHomeRealtimeTarget).isShown)
            savedAddress = input.text.toString()
            input.setText(targetDraft)
        }
        click(R.id.btnSettingsBotToken)
        awaitSubpage(R.id.botTokenScreen)
        click(R.id.btnRealtimeTokenGuide)
        awaitSubpage(R.id.helpScreen)
        click(R.id.btnGuideReturnToToken)
        awaitSubpage(R.id.botTokenScreen)
        click(R.id.btnNavigateUp)
        awaitTab(R.id.settingsScreen)
        onMain {
            val input = resumed.get().findViewById<EditText>(R.id.etHomeRealtimeTarget)
            check(input.isShown && input.text.toString() == targetDraft) { "切换设置页后应保留转发方向草稿" }
            input.setText(savedAddress)
        }

        onMain {
            val settings = resumed.get().findViewById<View>(R.id.settingsScreen)
            check(!settings.containsText("云端 AI 插件"))
        }

        // CustomizeActivity back & return home
        click(R.id.btnSettingsCustomize)
        awaitWindow(CustomizeActivity::class.java, R.id.customizeHome)
        click(R.id.customizeHome)
        awaitTab(R.id.settingsScreen)
        click(R.id.btnSettingsCustomize)
        awaitWindow(CustomizeActivity::class.java, R.id.btnReturnHome)
        click(R.id.btnReturnHome)
        awaitHome()

        // Settings -> Advanced -> TelegramNetwork -> Permissions
        click(R.id.navTabSettings)
        awaitTab(R.id.settingsScreen)
        click(R.id.btnSettingsAdvanced)
        await("高级功能或风险确认") { activity ->
            if (activity.findViewById<View>(R.id.advancedSettingsScreen).isShown) return@await true
            val confirm = WindowInspector.getGlobalWindowViews().asSequence()
                .mapNotNull { it.findViewById<Button>(android.R.id.button1) }.firstOrNull { it.isShown }
            confirm?.performClick() == true
        }
        awaitSubpage(R.id.advancedSettingsScreen)
        click(R.id.btnAdvancedTelegramNetwork)
        awaitWindow(TelegramNetworkActivity::class.java, R.id.btnNetworkBack)
        onMain { checkNetworkCards(resumed.get()) }
        click(R.id.btnNetworkBack)
        awaitSubpage(R.id.advancedSettingsScreen)

        click(R.id.btnAdvancedPermissions)
        awaitSubpage(R.id.permissionsScreen)
        click(R.id.btnNavigateUp)
        awaitSubpage(R.id.advancedSettingsScreen)

        onMain {
            val advanced = resumed.get().findViewById<View>(R.id.advancedSettingsScreen)
            check(listOf("开发者日志", "回执诊断", "锁屏测试").none(advanced::containsText))
        }
        click(R.id.btnNavigateUp)
        awaitTab(R.id.settingsScreen)
        click(R.id.navTabLive)
        awaitHome()
        result.putString("appearance", "PASS: exclusive settings theme switcher (FLAG/LIGHT/DARK), floating nav, narutomaki, target drafts, and network cards")
        result.putString("navigation", "PASS: exact previous page after recreation, system back, and return-home from separate activities")
    } finally {
        test.finishPreviewTask(resumed.get())
        app.unregisterActivityLifecycleCallbacks(observer)
    }
}

private fun View.containsText(text: String): Boolean {
    val matches = ArrayList<View>()
    findViewsWithText(matches, text, View.FIND_VIEWS_WITH_TEXT)
    return matches.any { it is TextView && it.text.toString() == text }
}

private fun checkNetworkCards(activity: Activity) {
    val targetCard = activity.findViewById<View>(R.id.networkTargetCard)
    val checkCard = activity.findViewById<View>(R.id.networkCheckCard)
    val container = targetCard.parent as ViewGroup
    check(container.indexOfChild(checkCard) == container.indexOfChild(targetCard) + 1) {
        "错误排查卡片应在排查目标卡片的下方"
    }
    check(targetCard.containsText("排查目标") && targetCard.findViewById<Spinner>(R.id.networkTargetChoice)?.isShown == true) {
        "排查目标卡片缺少目标选择器"
    }
    check(checkCard.containsText("错误排查") && checkCard.findViewById<View>(R.id.networkTargetChoice) == null) {
        "错误排查卡片应与目标选择器分开"
    }
    val checkButton = checkCard.findViewById<Button>(R.id.btnNetworkCheck)
    check(checkButton != null && checkButton.isShown && checkButton.text.toString() == "开始排查") {
        "错误排查卡片缺少开始排查按钮"
    }
    val results = listOf(R.id.networkCheckConnection, R.id.networkCheckHttps, R.id.networkCheckToken, R.id.networkCheckTarget)
    for (id in results) {
        check(checkCard.findViewById<TextView>(id)?.isShown == true && targetCard.findViewById<View>(id) == null) {
            "检测结果应显示在错误排查卡片内：${activity.resources.getResourceEntryName(id)}"
        }
    }
}
