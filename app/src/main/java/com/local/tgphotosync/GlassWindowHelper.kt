package com.local.tgphotosync

import android.app.Activity
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.CompoundButton
import android.widget.EditText
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import com.local.tgphotosync.ui.FlagWindowBackdrop

/**
 * 统一配置沉浸式透明状态栏 / 导航栏、轻量静态蓝粉白/深色底图（无持续帧重绘）、
 * 手机浮动底栏 / 折叠屏与平板左侧浮动轨道安全区 Inset 边距、键盘点击空白收起及轻触震动反馈。
 */
internal object GlassWindowHelper {

    fun enableEdgeToEdge(activity: Activity) {
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val lightBars = activity.resources.getBoolean(R.bool.app_light_bars)
        window.decorView.doOnAttach { decor ->
            val controller = WindowCompat.getInsetsController(window, decor)
            controller.isAppearanceLightStatusBars = lightBars
            controller.isAppearanceLightNavigationBars = lightBars
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        val appearance = Appearance.current(activity)
        val backdrop = if (appearance == Appearance.FLAG || appearance == Appearance.DARK) {
            FlagWindowBackdrop(activity)
        } else {
            ColorDrawable(ContextCompat.getColor(activity, R.color.app_background))
        }
        window.setBackgroundDrawable(backdrop)
    }

    fun dismissKeyboardOnOutsideTap(activity: Activity, event: MotionEvent) {
        if (event.action != MotionEvent.ACTION_DOWN) return
        val focused = activity.currentFocus as? EditText ?: return
        val x = event.rawX.toInt()
        val y = event.rawY.toInt()
        val rect = Rect()
        focused.getGlobalVisibleRect(rect)
        if (rect.contains(x, y)) return
        // 点击按钮/开关等可交互控件时不提前收起键盘，避免 adjustResize 在 ACTION_UP 前移动按钮导致误触失效
        val decor = activity.window?.decorView
        if (decor != null && isInsideInteractiveControl(decor, x, y, rect)) return
        focused.clearFocus()
        activity.getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(focused.windowToken, 0)
    }

    private fun isInsideInteractiveControl(view: View, rawX: Int, rawY: Int, rect: Rect): Boolean {
        if (view.visibility != View.VISIBLE) return false
        if (!view.getGlobalVisibleRect(rect) || !rect.contains(rawX, rawY)) return false
        if (view is ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                if (isInsideInteractiveControl(view.getChildAt(i), rawX, rawY, rect)) return true
            }
        }
        return view !is EditText && (view.isClickable || view is CompoundButton)
    }

    fun tapFeedback(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    fun applyScrollInsets(scrollContent: View, floatingClearance: Int = 0) {
        val initialLeft = scrollContent.paddingLeft
        val initialTop = scrollContent.paddingTop
        val initialRight = scrollContent.paddingRight
        val initialBottom = scrollContent.paddingBottom
        val scroller = (scrollContent.parent as? View)?.takeIf {
            it is android.widget.ScrollView || it is androidx.core.widget.NestedScrollView
        } as? ViewGroup
        scroller?.clipToPadding = true
        ViewCompat.setOnApplyWindowInsetsListener(scrollContent) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            scroller?.updatePadding(top = bars.top)
            view.updatePadding(
                left = initialLeft + bars.left,
                top = initialTop + if (scroller == null) bars.top else 0,
                right = initialRight + bars.right,
                bottom = initialBottom + maxOf(bars.bottom + floatingClearance, ime.bottom)
            )
            insets
        }
        ViewCompat.requestApplyInsets(scrollContent)
    }

    fun applyMainInsets(
        insetHost: View,
        headerContainer: View,
        pageContainer: View,
        navBar: View
    ) {
        val isRail = navBar.tag?.toString() == "rail"
        val headerTop = headerContainer.paddingTop
        val headerLeft = headerContainer.paddingLeft
        val headerRight = headerContainer.paddingRight
        val pageLeft = pageContainer.paddingLeft
        val pageRight = pageContainer.paddingRight
        val pageBottom = pageContainer.paddingBottom
        val lp = navBar.layoutParams as? ViewGroup.MarginLayoutParams
        val navMarginLeft = lp?.leftMargin ?: 0
        val navMarginTop = lp?.topMargin ?: 0
        val navMarginRight = lp?.rightMargin ?: 0
        val navMarginBottom = lp?.bottomMargin ?: 0

        ViewCompat.setOnApplyWindowInsetsListener(insetHost) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val imeOpen = insets.isVisible(WindowInsetsCompat.Type.ime())

            if (isRail) {
                navBar.isVisible = true
                if (navBar.layoutParams is ViewGroup.MarginLayoutParams) {
                    navBar.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                        leftMargin = navMarginLeft + bars.left
                        topMargin = navMarginTop + bars.top
                        bottomMargin = navMarginBottom + bars.bottom
                    }
                }
                headerContainer.updatePadding(
                    left = headerLeft,
                    top = headerTop + bars.top,
                    right = headerRight + bars.right
                )
                pageContainer.updatePadding(
                    left = pageLeft,
                    right = pageRight + bars.right,
                    bottom = pageBottom + maxOf(bars.bottom, ime.bottom)
                )
            } else {
                headerContainer.updatePadding(
                    left = headerLeft + bars.left,
                    top = headerTop + bars.top,
                    right = headerRight + bars.right
                )
                navBar.isVisible = !imeOpen
                if (navBar.layoutParams is ViewGroup.MarginLayoutParams) {
                    navBar.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                        leftMargin = navMarginLeft + bars.left
                        rightMargin = navMarginRight + bars.right
                        bottomMargin = navMarginBottom + bars.bottom
                    }
                }
                pageContainer.updatePadding(
                    left = pageLeft + bars.left,
                    right = pageRight + bars.right,
                    bottom = pageBottom + if (imeOpen) ime.bottom else bars.bottom
                )
            }
            insets
        }
        ViewCompat.requestApplyInsets(insetHost)
    }
}
