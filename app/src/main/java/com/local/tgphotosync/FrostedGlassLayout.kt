package com.local.tgphotosync

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.LinearLayout
import androidx.core.content.ContextCompat

/**
 * 轻量圆润 Expressive Bento 卡片容器：
 * - 单次圆角填充 + 细微描边（深色主题 B 附带极淡顶部柔光），零 clipPath、零多层叠描、零实时背景模糊。
 * - HERO：28dp 圆角主卡；CARD：26dp 通用卡片。
 */
class FrostedGlassLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    enum class Variant(val value: Int) {
        CARD(0),
        HERO(1);

        companion object {
            fun fromAttr(v: Int): Variant = if (v == HERO.value) HERO else CARD
        }
    }

    private val variant: Variant
    private val cornerRadiusPx: Float
    private val lightMode: Boolean = resources.getBoolean(R.bool.app_light_bars)
    private val boundsRect = RectF()
    private val strokeRect = RectF()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val hairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.getDimension(R.dimen.ui_hairline)
        color = ContextCompat.getColor(context, R.color.app_hairline)
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenHeightPx = 36f * resources.displayMetrics.density

    init {
        val typed = context.obtainStyledAttributes(attrs, R.styleable.FrostedGlassLayout)
        try {
            variant = Variant.fromAttr(typed.getInt(R.styleable.FrostedGlassLayout_glassVariant, Variant.CARD.value))
            val defaultCornerRes = if (variant == Variant.HERO) R.dimen.ui_radius_hero else R.dimen.ui_card_radius
            cornerRadiusPx = typed.getDimension(
                R.styleable.FrostedGlassLayout_glassCornerRadius,
                resources.getDimension(defaultCornerRes)
            )
            val defaultFill = ContextCompat.getColor(context, R.color.app_surface)
            fillPaint.color = typed.getColor(R.styleable.FrostedGlassLayout_surfaceColor, defaultFill)
        } finally {
            typed.recycle()
        }

        setWillNotDraw(false)
        applyOutlineAndElevation()
    }

    private fun applyOutlineAndElevation() {
        val dp = resources.displayMetrics.density
        elevation = when {
            !lightMode -> 0f
            variant == Variant.HERO -> 2.5f * dp
            else -> 1.5f * dp
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val shadowColor = ContextCompat.getColor(context, R.color.app_hero_shadow)
            outlineAmbientShadowColor = shadowColor
            outlineSpotShadowColor = shadowColor
        }
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                if (view.width > 0 && view.height > 0) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
        }
        clipToOutline = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val wf = w.toFloat()
        val hf = h.toFloat()
        boundsRect.set(0f, 0f, wf, hf)
        val half = hairlinePaint.strokeWidth * 0.5f
        strokeRect.set(half, half, wf - half, hf - half)
        if (!lightMode) {
            sheenPaint.shader = LinearGradient(
                0f, 0f, 0f, sheenHeightPx,
                intArrayOf(0x0EFFF0FC, Color.TRANSPARENT),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
        } else {
            sheenPaint.shader = null
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (width > 0 && height > 0) {
            canvas.drawRoundRect(boundsRect, cornerRadiusPx, cornerRadiusPx, fillPaint)
            if (sheenPaint.shader != null) {
                canvas.drawRoundRect(boundsRect, cornerRadiusPx, cornerRadiusPx, sheenPaint)
            }
            val r = (cornerRadiusPx - hairlinePaint.strokeWidth * 0.5f).coerceAtLeast(0f)
            canvas.drawRoundRect(strokeRect, r, r, hairlinePaint)
        }
        super.onDraw(canvas)
    }
}
