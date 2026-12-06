package com.local.tgphotosync

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils

/**
 * 卡片容器。实体表面使用主题中的填充色与描边。
 *
 * 结合硬件加速背景模糊（参考 Dimezis/BlurView Apache-2.0 的 RenderNode + RenderEffect 架构）
 * 与多层光学玻璃质感（Apple Liquid Glass / Telegram 现代磨砂面板风格）：
 * 1. 实时窗口坐标对齐的高斯背景模糊折射；
 * 2. 顶部微亮、底部柔和的半透明磨砂着色渐变；
 * 3. 顶部微弱漫反射高光层（Sheen）；
 * 4. 左上至右下方向性菲涅尔高光描边（Specular Rim）。
 */
class FrostedGlassLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    enum class Variant(val value: Int) {
        CARD(0),
        HERO(1),
        PILL(3),
        PANEL(4),
        DRAWER(5);

        companion object {
            fun fromAttr(v: Int): Variant = entries.firstOrNull { it.value == v } ?: CARD
        }
    }

    private val variant: Variant
    private val cornerRadiusPx: Float
    private val blurRadiusPx: Float
    private val backdropResource: Int
    private val density = resources.displayMetrics.density
    private val flatSurface = resources.getBoolean(R.bool.app_flat_surfaces)
    private val flagSurface = Appearance.current(context) == Appearance.FLAG

    private val clipPath = Path()
    private val strokePath = Path()
    private val boundsRect = RectF()
    private val strokeRect = RectF()
    private val sheenRect = RectF()
    private val windowLocation = IntArray(2)

    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private fun edgeStroke(widthDp: Float, opacity: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = widthDp * density
        alpha = opacity
    }
    private val edgeStrokes = if (flatSurface) arrayOf(
        edgeStroke(12f, 18), edgeStroke(7f, 28), edgeStroke(3.5f, 54)
    ) else emptyArray()
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = if (flatSurface) resources.getDimension(R.dimen.ui_stroke) else 1.25f * density
    }

    private var tintTopColor = 0
    private var tintBottomColor = 0
    private var sheenTopColor = 0
    private var rimTopColor = 0
    private var rimMidColor = 0
    private var rimBottomColor = 0

    private var liveBackdropSource: View? = null
    private var liveCapturer: GlassBackdropEngine.LiveBackdropCapturer? = null
    private var lastWindowX = Int.MIN_VALUE
    private var lastWindowY = Int.MIN_VALUE

    private val scrollListener = ViewTreeObserver.OnScrollChangedListener {
        if (!isAttachedToWindow || visibility != VISIBLE) return@OnScrollChangedListener
        getLocationInWindow(windowLocation)
        if (windowLocation[0] != lastWindowX || windowLocation[1] != lastWindowY) {
            invalidate()
        }
    }

    init {
        val typed = context.obtainStyledAttributes(attrs, R.styleable.FrostedGlassLayout)
        try {
            variant = Variant.fromAttr(typed.getInt(R.styleable.FrostedGlassLayout_glassVariant, Variant.CARD.value))
            val defaultCornerDp = when (variant) {
                Variant.CARD -> 24f
                Variant.HERO -> 26f
                Variant.PILL -> 18f
                Variant.PANEL -> 18f
                Variant.DRAWER -> 28f
            }
            val defaultBlurDp = when (variant) {
                Variant.CARD -> 22f
                Variant.HERO -> 24f
                Variant.PILL -> 18f
                Variant.PANEL -> 18f
                Variant.DRAWER -> 28f
            }
            cornerRadiusPx = typed.getDimension(
                R.styleable.FrostedGlassLayout_glassCornerRadius,
                if (flatSurface) resources.getDimension(R.dimen.ui_card_radius) else defaultCornerDp * density
            )
            blurRadiusPx = typed.getDimension(
                R.styleable.FrostedGlassLayout_glassBlurRadius,
                defaultBlurDp * density
            )
            backdropResource = typed.getResourceId(
                R.styleable.FrostedGlassLayout_glassBackdrop,
                R.drawable.main_flag_background
            )
            if (flatSurface) {
                tintPaint.color = typed.getColor(
                    R.styleable.FrostedGlassLayout_surfaceColor,
                    ContextCompat.getColor(context, R.color.app_surface)
                )
                rimPaint.color = ContextCompat.getColor(context, R.color.app_line)
            }
        } finally {
            typed.recycle()
        }

        setWillNotDraw(false)
        if (!flatSurface) resolveColors()
        applyElevationAndOutline()
    }

    fun bindLiveBackdrop(source: View) {
        if (flatSurface) return
        liveBackdropSource = source
        if (liveCapturer == null) {
            liveCapturer = GlassBackdropEngine.LiveBackdropCapturer()
        }
        liveCapturer?.markDirty()
        invalidate()
    }

    fun invalidateLiveBackdrop() {
        if (flatSurface) return
        liveCapturer?.markDirty()
        invalidate()
    }

    private fun resolveColors() {
        when (variant) {
            Variant.CARD -> {
                tintTopColor = ContextCompat.getColor(context, R.color.glass_card_top)
                tintBottomColor = ContextCompat.getColor(context, R.color.glass_card_bottom)
                sheenTopColor = ContextCompat.getColor(context, R.color.glass_sheen_top)
                rimTopColor = ContextCompat.getColor(context, R.color.glass_stroke_top)
                rimMidColor = ContextCompat.getColor(context, R.color.glass_stroke_mid)
                rimBottomColor = ContextCompat.getColor(context, R.color.glass_stroke_bottom)
            }
            Variant.HERO -> {
                tintTopColor = ContextCompat.getColor(context, R.color.glass_hero_top)
                tintBottomColor = ContextCompat.getColor(context, R.color.glass_hero_bottom)
                sheenTopColor = ContextCompat.getColor(context, R.color.glass_hero_sheen)
                rimTopColor = ContextCompat.getColor(context, R.color.glass_hero_stroke_top)
                rimMidColor = ContextCompat.getColor(context, R.color.glass_hero_stroke_mid)
                rimBottomColor = ContextCompat.getColor(context, R.color.glass_hero_stroke_bottom)
            }
            Variant.PILL -> {
                tintTopColor = ContextCompat.getColor(context, R.color.glass_pill_top)
                tintBottomColor = ContextCompat.getColor(context, R.color.glass_pill_bottom)
                sheenTopColor = ContextCompat.getColor(context, R.color.glass_sheen_soft)
                rimTopColor = ContextCompat.getColor(context, R.color.glass_stroke_top)
                rimMidColor = ContextCompat.getColor(context, R.color.glass_stroke_mid)
                rimBottomColor = ContextCompat.getColor(context, R.color.glass_stroke_bottom)
            }
            Variant.PANEL -> {
                tintTopColor = ContextCompat.getColor(context, R.color.glass_panel_top)
                tintBottomColor = ContextCompat.getColor(context, R.color.glass_panel_bottom)
                sheenTopColor = ContextCompat.getColor(context, R.color.glass_sheen_soft)
                rimTopColor = ContextCompat.getColor(context, R.color.glass_stroke_top)
                rimMidColor = ContextCompat.getColor(context, R.color.glass_stroke_mid)
                rimBottomColor = ContextCompat.getColor(context, R.color.glass_stroke_bottom)
            }
            Variant.DRAWER -> {
                tintTopColor = ContextCompat.getColor(context, R.color.glass_drawer_top)
                tintBottomColor = ContextCompat.getColor(context, R.color.glass_drawer_bottom)
                sheenTopColor = ContextCompat.getColor(context, R.color.glass_sheen_soft)
                rimTopColor = ContextCompat.getColor(context, R.color.glass_drawer_stroke)
                rimMidColor = ContextCompat.getColor(context, R.color.glass_drawer_stroke)
                rimBottomColor = ContextCompat.getColor(context, R.color.glass_stroke_bottom)
            }
        }
    }

    private fun applyElevationAndOutline() {
        val defaultElevationDp = when (variant) {
            Variant.CARD -> 6f
            Variant.HERO -> 10f
            Variant.PILL -> 2f
            Variant.PANEL -> 3f
            Variant.DRAWER -> 0f
        }
        if (flatSurface) {
            elevation = 0f
        } else if (elevation == 0f && defaultElevationDp > 0f) {
            elevation = defaultElevationDp * density
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val shadowColor = ContextCompat.getColor(context, R.color.glass_shadow_color)
            outlineAmbientShadowColor = shadowColor
            outlineSpotShadowColor = shadowColor
        }
        if (variant != Variant.DRAWER) {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    if (view.width > 0 && view.height > 0) {
                        outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                        outline.alpha = if (flatSurface) 1f else 0.55f
                    }
                }
            }
            clipToOutline = true
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!flatSurface) viewTreeObserver.addOnScrollChangedListener(scrollListener)
    }

    override fun onDetachedFromWindow() {
        if (!flatSurface && viewTreeObserver.isAlive) {
            viewTreeObserver.removeOnScrollChangedListener(scrollListener)
        }
        liveCapturer?.release()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildGeometry(w, h)
    }

    private fun rebuildGeometry(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val wf = w.toFloat()
        val hf = h.toFloat()
        boundsRect.set(0f, 0f, wf, hf)
        val halfStroke = rimPaint.strokeWidth / 2f
        strokeRect.set(halfStroke, halfStroke, wf - halfStroke, hf - halfStroke)
        sheenRect.set(0f, 0f, wf, (hf * 0.36f).coerceAtMost(84f * density))

        clipPath.reset()
        strokePath.reset()
        if (variant == Variant.DRAWER) {
            val r = cornerRadiusPx
            val outerRadii = floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
            val innerR = (r - halfStroke).coerceAtLeast(0f)
            val innerRadii = floatArrayOf(0f, 0f, innerR, innerR, innerR, innerR, 0f, 0f)
            clipPath.addRoundRect(boundsRect, outerRadii, Path.Direction.CW)
            strokePath.addRoundRect(strokeRect, innerRadii, Path.Direction.CW)
        } else {
            clipPath.addRoundRect(boundsRect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
            val innerR = (cornerRadiusPx - halfStroke).coerceAtLeast(0f)
            strokePath.addRoundRect(strokeRect, innerR, innerR, Path.Direction.CW)
        }

        if (flatSurface) {
            if (flagSurface) {
                val base = tintPaint.color
                val strength = if (variant == Variant.DRAWER) 0.22f else 0.13f
                val blue = ColorUtils.blendARGB(base, ContextCompat.getColor(context, R.color.app_flag_blue), strength)
                val pink = ColorUtils.blendARGB(base, ContextCompat.getColor(context, R.color.app_flag_pink), strength)
                tintPaint.shader = LinearGradient(0f, 0f, wf * 0.65f, hf,
                    intArrayOf(blue, pink, base, pink, blue), null, Shader.TileMode.CLAMP)
            }
            val edge = LinearGradient(
                0f, 0f, wf, hf,
                intArrayOf(
                    ContextCompat.getColor(context, R.color.surface_edge_cool),
                    ContextCompat.getColor(context, R.color.surface_edge_light),
                    ContextCompat.getColor(context, R.color.surface_edge_warm)
                ), null, Shader.TileMode.CLAMP
            )
            for (paint in edgeStrokes) paint.shader = edge
            return
        }
        tintPaint.shader = LinearGradient(
            0f, 0f, 0f, hf,
            tintTopColor, tintBottomColor,
            Shader.TileMode.CLAMP
        )
        sheenPaint.shader = LinearGradient(
            0f, 0f, 0f, sheenRect.bottom,
            sheenTopColor, 0x00FFFFFF,
            Shader.TileMode.CLAMP
        )
        rimPaint.shader = LinearGradient(
            0f, 0f, wf, hf,
            intArrayOf(rimTopColor, rimMidColor, rimBottomColor),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) {
            super.onDraw(canvas)
            return
        }
        if (flatSurface) {
            canvas.drawPath(clipPath, tintPaint)
            val save = canvas.save()
            canvas.clipPath(clipPath)
            for (paint in edgeStrokes) canvas.drawPath(strokePath, paint)
            canvas.restoreToCount(save)
            canvas.drawPath(strokePath, rimPaint)
            super.onDraw(canvas)
            return
        }
        getLocationInWindow(windowLocation)
        lastWindowX = windowLocation[0]
        lastWindowY = windowLocation[1]

        val save = canvas.save()
        canvas.clipPath(clipPath)

        val source = liveBackdropSource
        val drewLive = if (source != null && liveCapturer != null && !GlassBackdropEngine.isCapturingLiveBackdrop()) {
            liveCapturer!!.drawLiveBackdrop(this, source, canvas, lastWindowX, lastWindowY, blurRadiusPx)
        } else {
            false
        }
        if (!drewLive) {
            GlassBackdropEngine.drawWindowBackdrop(this, canvas, lastWindowX, lastWindowY, blurRadiusPx, backdropResource)
        }

        // 1. 磨砂半透明基底渐变
        canvas.drawRect(boundsRect, tintPaint)
        // 2. 顶部玻璃漫反射微光
        canvas.drawRect(sheenRect, sheenPaint)

        canvas.restoreToCount(save)

        // 3. 方向性菲涅尔高光边框
        canvas.drawPath(strokePath, rimPaint)
        super.onDraw(canvas)
    }
}
