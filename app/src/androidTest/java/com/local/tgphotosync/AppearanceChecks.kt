package com.local.tgphotosync

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout

/** 在无账号的预览模拟器检查真实窗口的重建、侧栏状态与每个应用内入口。 */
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
    fun Activity.drawerLayout() = findViewById<DrawerLayout>(R.id.mainDrawer)
    fun drawer() {
        click(R.id.btnOpenDrawer)
        await("侧栏已打开") { it.drawerLayout().isDrawerOpen(GravityCompat.START) }
    }
    fun awaitHome() = await("主页及侧栏入口") {
        it is MainActivity && it.findViewById<View>(R.id.homeScreen).isShown &&
            !it.findViewById<View>(R.id.realtimeTargetCard).isShown &&
            it.findViewById<View>(R.id.btnOpenDrawer).isShown && !it.drawerLayout().isDrawerVisible(GravityCompat.START)
    }
    fun awaitPage(page: Int) = await(app.resources.getResourceEntryName(page)) {
        it is MainActivity && it.findViewById<View>(page).isShown &&
            it.findViewById<View>(R.id.btnNavigateUp).isShown && !it.drawerLayout().isDrawerVisible(GravityCompat.START)
    }
    fun awaitWindow(page: Class<out Activity>, control: Int) = await(page.simpleName) {
        page.isInstance(it) && it.hasWindowFocus() && it.findViewById<View>(control).isShown
    }
    fun systemBack() = test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    fun checkTheme(state: Appearance, next: Appearance) = onMain {
        val activity = resumed.get()
        val icon = activity.findViewById<ImageButton>(R.id.btnCycleTheme)
        val close = activity.findViewById<View>(R.id.btnCloseDrawer)
        val iconBounds = Rect()
        val closeBounds = Rect()
        check(icon.getGlobalVisibleRect(iconBounds) && close.getGlobalVisibleRect(closeBounds) &&
            iconBounds.right <= closeBounds.left && iconBounds.centerY() in closeBounds.top until closeBounds.bottom) {
            "主题图标应位于关闭按钮左侧：$iconBounds、$closeBounds"
        }
        check(icon.contentDescription == activity.getString(R.string.theme_switch_description,
            activity.getString(state.label), activity.getString(next.label))) { "主题图标读屏提示与当前主题不符：$state" }
        val iconId = when (state) {
            Appearance.LIGHT -> R.drawable.ic_theme_light
            Appearance.DARK -> R.drawable.ic_theme_dark
            Appearance.FLAG -> R.drawable.ic_theme_palette
        }
        val expected = checkNotNull(AppCompatResources.getDrawable(activity, iconId))
        check(drawableMask(checkNotNull(icon.drawable)).contentEquals(drawableMask(expected))) {
            "显示的主题图标与当前主题不符：$state"
        }
    }
    app.registerActivityLifecycleCallbacks(observer)
    try {
        test.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        awaitHome()
        val original = Appearance.current(app)
        val cycle = listOf(Appearance.LIGHT, Appearance.DARK, Appearance.FLAG)
        val startingIndex = cycle.indexOf(original)
        drawer()
        onMain {
            val menu = resumed.get().findViewById<View>(R.id.drawerNavigation)
            val removed = listOf("主页", "机器人令牌", "云端 AI 插件", "自定义", "Telegram 网络", "权限", "开发者日志")
            for (label in removed) check(!menu.containsText(label)) { "侧栏仍有入口：$label" }
            check(menu.containsText("设置")) { "侧栏缺少设置入口" }
        }
        for (step in 0..cycle.size) {
            val expected = cycle[(startingIndex + step) % cycle.size]
            val next = cycle[(startingIndex + step + 1) % cycle.size]
            checkTheme(expected, next)
            check(Appearance.current(app) == expected) { "主题保存失败：$expected" }
            val night = resumed.get().resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            if (expected == Appearance.DARK) check(night == Configuration.UI_MODE_NIGHT_YES)
            if (expected == Appearance.LIGHT) check(night == Configuration.UI_MODE_NIGHT_NO)
            if (step == cycle.size) break
            val old = resumed.get()
            click(R.id.btnCycleTheme)
            await("主题 ${next.name} 切换后仍打开侧栏") { activity ->
                activity !== old && activity is MainActivity &&
                    activity.drawerLayout().isDrawerOpen(GravityCompat.START) &&
                    activity.findViewById<View>(R.id.btnCycleTheme).isLaidOut
            }
        }
        click(R.id.btnCloseDrawer)
        awaitHome()

        val pages = listOf(
            R.id.navOverview to R.id.overviewScreen,
            R.id.navRecords to R.id.recordsScreen,
            R.id.navHelp to R.id.guidesLandingScreen
        )
        for ((entry, page) in pages) {
            drawer()
            click(entry)
            awaitPage(page)
            click(R.id.btnNavigateUp)
            awaitHome()
        }

        drawer()
        click(R.id.navHelp)
        awaitPage(R.id.guidesLandingScreen)
        click(R.id.btnUserGuide)
        awaitPage(R.id.helpScreen)
        click(R.id.btnGuideReturnToToken)
        awaitPage(R.id.overviewScreen)
        val beforeRecreation = resumed.get()
        onMain { beforeRecreation.recreate() }
        await("重建后仍显示历史相册与令牌设置") {
            it !== beforeRecreation && it.findViewById<View>(R.id.overviewScreen).isShown
        }
        click(R.id.btnNavigateUp)
        awaitPage(R.id.helpScreen)
        systemBack()
        awaitPage(R.id.guidesLandingScreen)
        click(R.id.btnDeveloperGuide)
        awaitPage(R.id.developerGuideScreen)
        click(R.id.btnOpenDrawer)
        awaitHome()

        drawer()
        click(R.id.navSettings)
        awaitPage(R.id.settingsScreen)
        val targetDraft = "-10000000000001"
        var savedAddress = ""
        onMain {
            // 界面优化后「实时转发方向」是卡片上方的分组标题，卡片自身标题为「实时窗口 1」。
            val settingsRoot = resumed.get().findViewById<View>(R.id.settingsScreen)
            check(settingsRoot.containsText("实时转发方向")) { "设置页应显示「实时转发方向」分组标题" }
            val targetCard = resumed.get().findViewById<View>(R.id.realtimeTargetCard)
            check(targetCard.isShown && targetCard.containsText("实时窗口 1")) { "第一张转发卡片应显示「实时窗口 1」" }
            val input = targetCard.findViewById<EditText>(R.id.etHomeRealtimeTarget)
            check(input.isShown && targetCard.findViewById<View>(R.id.btnHomeRealtimeTarget).isShown)
            savedAddress = input.text.toString()
            input.setText(targetDraft)
        }
        click(R.id.btnSettingsBotToken)
        awaitPage(R.id.botTokenScreen)
        click(R.id.btnRealtimeTokenGuide)
        awaitPage(R.id.helpScreen)
        click(R.id.btnGuideReturnToToken)
        awaitPage(R.id.botTokenScreen)
        click(R.id.btnNavigateUp)
        awaitPage(R.id.settingsScreen)
        onMain {
            val input = resumed.get().findViewById<EditText>(R.id.etHomeRealtimeTarget)
            check(input.isShown && input.text.toString() == targetDraft) { "切换设置页后应保留转发方向草稿" }
            input.setText(savedAddress)
        }

        onMain {
            val settings = resumed.get().findViewById<View>(R.id.settingsScreen)
            check(!settings.containsText("云端 AI 插件"))
        }

        click(R.id.btnSettingsCustomize)
        awaitWindow(CustomizeActivity::class.java, R.id.customizeHome)
        click(R.id.customizeHome)
        awaitPage(R.id.settingsScreen)
        click(R.id.btnSettingsCustomize)
        awaitWindow(CustomizeActivity::class.java, R.id.btnOpenDrawer)
        click(R.id.btnOpenDrawer)
        awaitHome()
        drawer()
        click(R.id.navSettings)
        awaitPage(R.id.settingsScreen)

        click(R.id.btnSettingsAdvanced)
        await("高级功能或风险确认") { activity ->
            if (activity.findViewById<View>(R.id.advancedSettingsScreen).isShown) return@await true
            val confirm = WindowInspector.getGlobalWindowViews().asSequence()
                .mapNotNull { it.findViewById<Button>(android.R.id.button1) }.firstOrNull { it.isShown }
            confirm?.performClick() == true
        }
        awaitPage(R.id.advancedSettingsScreen)
        click(R.id.btnAdvancedTelegramNetwork)
        awaitWindow(TelegramNetworkActivity::class.java, R.id.btnNetworkBack)
        onMain { checkNetworkCards(resumed.get()) }
        click(R.id.btnNetworkBack)
        awaitPage(R.id.advancedSettingsScreen)

        click(R.id.btnAdvancedPermissions)
        awaitPage(R.id.permissionsScreen)
        click(R.id.btnNavigateUp)
        awaitPage(R.id.advancedSettingsScreen)

        onMain {
            val advanced = resumed.get().findViewById<View>(R.id.advancedSettingsScreen)
            check(listOf("开发者日志", "回执诊断", "锁屏测试").none(advanced::containsText))
        }
        click(R.id.btnNavigateUp)
        awaitPage(R.id.settingsScreen)
        click(R.id.btnOpenDrawer)
        awaitHome()
        result.putString("appearance", "PASS: themes, drawer, target drafts, and network cards")
        result.putString("navigation", "PASS: exact previous page after recreation, system back, and fish from separate activities")
    } finally {
        test.finishPreviewTask(resumed.get())
        app.unregisterActivityLifecycleCallbacks(observer)
    }
}

private fun drawableMask(drawable: Drawable): ByteArray {
    val size = 48
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val previousBounds = Rect(drawable.bounds)
    try {
        drawable.setBounds(0, 0, size, size)
        drawable.draw(Canvas(bitmap))
        return ByteArray(size * size) { (bitmap.getPixel(it % size, it / size) ushr 24).toByte() }
    } finally {
        drawable.bounds = previousBounds
        bitmap.recycle()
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
