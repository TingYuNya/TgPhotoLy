package com.local.tgphotosync

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.doOnAttach
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding

/**
 * 统一配置沉浸式透明状态栏 / 导航栏、高性能缓存背景底图、安全区 Inset 边距与主流应用级无感交互：
 * - 将多层苹果风蓝粉白弥散渐变底图按 1/2 分辨率预渲染为单帧缓存位图，避免每次光标闪烁/输入/滚动重绘多层全屏径向渐变；
 * - 点击输入框外部空白区域自动收起键盘并释放焦点，同时避免点击按钮时提前触发布局位移；
 * - 为高频控制项提供克制的轻触震动反馈。
 */
internal object GlassWindowHelper {

    private class CachedBackdrop(val width: Int, val height: Int, val nightMask: Int, val bitmap: Bitmap)

    // 窗口和主页的底图各保留一份缓存。绘制、缩放与主题切换均在界面线程处理。
    private val cachedBackdrops = mutableMapOf<Int, CachedBackdrop>()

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
        val backdrop = if (Appearance.current(activity) == Appearance.FLAG) {
            cachedBackdrop(activity, R.drawable.flag_soft_wallpaper)
        } else if (activity.resources.getBoolean(R.bool.app_flat_surfaces)) {
            ColorDrawable(ContextCompat.getColor(activity, R.color.app_background))
        } else {
            cachedBackdrop(activity, R.drawable.main_flag_background)
        }
        window.setBackgroundDrawable(backdrop)
        val glow = AuroraGlowView(activity)
        glow.lightButton(activity.findViewById(R.id.btnOverviewRealtime))
        glow.lightButton(activity.findViewById(R.id.btnStart))
        activity.findViewById<FrameLayout>(android.R.id.content).addView(
            glow, 0,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    fun cachedBackdrop(context: Context, @DrawableRes resource: Int): Drawable =
        CachedMeshWindowDrawable(context, resource)

    private class CachedMeshWindowDrawable(
        private val context: Context,
        @DrawableRes private val resource: Int
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width()
            val h = b.height()
            if (w <= 0 || h <= 0) return
            val nightMask = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            val bmp = obtainBackdropBitmap(context, resource, w, h, nightMask)
            if (bmp != null) {
                canvas.drawBitmap(bmp, null, b, paint)
            } else {
                val fallback = ContextCompat.getDrawable(context, resource)
                fallback?.bounds = b
                fallback?.draw(canvas)
            }
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.OPAQUE
    }

    private fun obtainBackdropBitmap(
        context: Context, @DrawableRes resource: Int, width: Int, height: Int, nightMask: Int
    ): Bitmap? {
        val current = cachedBackdrops[resource]
        if (current != null && current.width == width && current.height == height && current.nightMask == nightMask && !current.bitmap.isRecycled) {
            return current.bitmap
        }
        val scaledW = (width / 2).coerceIn(180, 720)
        val scaledH = (height / 2).coerceIn(320, 1440)
        return try {
            val bitmap = Bitmap.createBitmap(scaledW, scaledH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val drawable = ContextCompat.getDrawable(context, resource)
            drawable?.setBounds(0, 0, scaledW, scaledH)
            drawable?.draw(canvas)
            cachedBackdrops[resource] = CachedBackdrop(width, height, nightMask, bitmap)
            bitmap
        } catch (_: OutOfMemoryError) {
            null
        }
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
        // 状态栏高度留在外层滚动框上并裁掉越界部分：内容往上滑时停在状态栏下方，不会和时间、信号图标叠在一起。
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
        floatingMenuButton: View,
        drawerContent: View
    ) {
        val headerTop = headerContainer.paddingTop
        val headerLeft = headerContainer.paddingLeft
        val headerRight = headerContainer.paddingRight
        val pageLeft = pageContainer.paddingLeft
        val pageRight = pageContainer.paddingRight
        val pageBottom = pageContainer.paddingBottom
        val drawerTop = drawerContent.paddingTop
        val drawerBottom = drawerContent.paddingBottom
        val drawerLeft = drawerContent.paddingLeft
        val drawerRight = drawerContent.paddingRight
        val fabParams = floatingMenuButton.layoutParams as? ViewGroup.MarginLayoutParams
        val fabBottomMargin = fabParams?.bottomMargin ?: 0
        val fabEndMargin = fabParams?.marginEnd ?: 0
        val menuClearance = (fabParams?.height ?: 0).coerceAtLeast(0) + fabBottomMargin +
            insetHost.resources.getDimensionPixelSize(R.dimen.ui_space_8)
        // 底部留白放进每个页面自己的滚动区，并允许内容画进留白：页面一直延伸到屏幕底部，
        // 滑到最后也能完整露出，不会在悬浮按钮上方被一刀切断。
        val pages = (pageContainer as? ViewGroup)?.let { group -> (0 until group.childCount).map(group::getChildAt) }.orEmpty()
        val pageBottoms = pages.associateWith { it.paddingBottom }
        pages.forEach { (it as? ViewGroup)?.clipToPadding = false }

        ViewCompat.setOnApplyWindowInsetsListener(insetHost) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val extraBottom = maxOf(bars.bottom + menuClearance, ime.bottom)
            headerContainer.updatePadding(
                left = headerLeft + bars.left, top = headerTop + bars.top, right = headerRight + bars.right
            )
            pageContainer.updatePadding(left = pageLeft + bars.left, right = pageRight + bars.right, bottom = pageBottom)
            pageBottoms.forEach { (page, bottom) -> page.updatePadding(bottom = bottom + extraBottom) }
            drawerContent.updatePadding(
                left = drawerLeft + bars.left,
                top = drawerTop + bars.top,
                right = drawerRight + bars.right,
                bottom = drawerBottom + bars.bottom
            )
            floatingMenuButton.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = fabBottomMargin + bars.bottom
                marginEnd = fabEndMargin + bars.right
            }
            insets
        }
        ViewCompat.requestApplyInsets(insetHost)
    }
}
