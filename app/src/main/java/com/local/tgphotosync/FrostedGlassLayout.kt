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
import android.util.TypedValue
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.LinearLayout
import androidx.annotation.AttrRes
import androidx.core.content.ContextCompat

/**
 * Clean, zero-overhead plump Expressive Bento surface container (L-6):
 * - HERO: 28dp pillowy borderless surface, subtle diffuse ambient shadow in Light/Flag + top pillow sheen in Dark Theme B
 * - CARD: 26dp borderless Bento card surface
 * - PANEL / PILL: tonal surface (?attr/tgSubtileNeutral), 18dp / 16dp radius
 * All dead live-blur capture and continuous redraw branches remain removed.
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
    private val lightMode: Boolean = resources.getBoolean(R.bool.app_light_bars)
    private val boundsRect = RectF()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenHeightPx = 36f * resources.displayMetrics.density

    init {
        val typed = context.obtainStyledAttributes(attrs, R.styleable.FrostedGlassLayout)
        try {
            variant = Variant.fromAttr(typed.getInt(R.styleable.FrostedGlassLayout_glassVariant, Variant.CARD.value))
            val defaultCornerRes = when (variant) {
                Variant.HERO -> R.dimen.ui_radius_hero
                Variant.CARD, Variant.DRAWER -> R.dimen.ui_card_radius
                Variant.PILL -> R.dimen.ui_radius_banner
                Variant.PANEL -> R.dimen.ui_control_radius
            }
            cornerRadiusPx = typed.getDimension(
                R.styleable.FrostedGlassLayout_glassCornerRadius,
                resources.getDimension(defaultCornerRes)
            )
            val defaultFill = when (variant) {
                Variant.PANEL, Variant.PILL -> resolveThemeColor(context, R.attr.tgSubtileNeutral, R.color.app_surface_tonal)
                Variant.HERO, Variant.CARD, Variant.DRAWER -> ContextCompat.getColor(context, R.color.app_surface)
            }
            fillPaint.color = typed.getColor(R.styleable.FrostedGlassLayout_surfaceColor, defaultFill)
        } finally {
            typed.recycle()
        }

        setWillNotDraw(false)
        applyOutlineAndElevation()
    }

    private fun resolveThemeColor(context: Context, @AttrRes attr: Int, fallbackRes: Int): Int {
        val out = TypedValue()
        return if (context.theme.resolveAttribute(attr, out, true)) {
            if (out.resourceId != 0) ContextCompat.getColor(context, out.resourceId) else out.data
        } else {
            ContextCompat.getColor(context, fallbackRes)
        }
    }

    private fun applyOutlineAndElevation() {
        val dp = resources.displayMetrics.density
        elevation = when {
            lightMode && variant == Variant.HERO -> 2.5f * dp
            lightMode && (variant == Variant.CARD || variant == Variant.DRAWER) -> 1.5f * dp
            else -> 0f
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
        boundsRect.set(0f, 0f, w.toFloat(), h.toFloat())
        if (!lightMode && (variant == Variant.HERO || variant == Variant.CARD)) {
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
        }
        super.onDraw(canvas)
    }
}
