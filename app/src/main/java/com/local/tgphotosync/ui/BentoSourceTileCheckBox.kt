/*
 * Copyright (C) 2026 TingYuNya
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.local.tgphotosync.ui

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.annotation.AttrRes
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import com.local.tgphotosync.R

/**
 * Chubby squircle source icon-tile CheckBox matching Demo v2.2:
 * - Inherits AppCompatCheckBox so every androidTest CheckBox ID, isChecked, and performClick works natively.
 * - Renders soft tonal off-state, Sky-Blue (photo) / Soft-Pink (audio) on-state, centered vector icon,
 *   concise label, and animated top-right solid checkmark dot with Q-bouncy jelly tap feedback.
 */
class BentoSourceTileCheckBox @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatCheckBox(context, attrs, defStyleAttr) {

    private val isPinkTone: Boolean
    private val cornerRadiusPx: Float
    private val iconDrawable: Drawable?

    private val bgOffColor: Int
    private val bgOnColor: Int
    private val inkOffColor: Int
    private val inkOnColor: Int
    private val badgeDotColor: Int
    private val tickColor: Int

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }
    private val regularTypeface = Typeface.create("sans-serif", Typeface.NORMAL)
    private val mediumTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val boundsRect = RectF()
    private val tickPath = Path()
    private val fontMetrics = Paint.FontMetrics()

    private val dp = resources.displayMetrics.density
    private var badgeScale = 0f
    private var badgeAnimator: ValueAnimator? = null
    private var popAnimator: AnimatorSet? = null
    private var initialized = false

    init {
        val typed = context.obtainStyledAttributes(attrs, R.styleable.BentoSourceTileCheckBox)
        try {
            isPinkTone = typed.getInt(R.styleable.BentoSourceTileCheckBox_bentoTileTone, 0) == 1
            cornerRadiusPx = typed.getDimension(
                R.styleable.BentoSourceTileCheckBox_bentoTileRadius,
                resources.getDimension(if (isPinkTone) R.dimen.ui_radius_tile_5 else R.dimen.ui_radius_tile_4)
            )
            val iconRes = typed.getResourceId(R.styleable.BentoSourceTileCheckBox_bentoTileIcon, 0)
            iconDrawable = if (iconRes != 0) AppCompatResources.getDrawable(context, iconRes)?.mutate() else null
        } finally {
            typed.recycle()
        }

        bgOffColor = resolveThemeColor(context, R.attr.tgSubtileNeutral, R.color.app_surface_tonal)
        bgOnColor = if (isPinkTone) {
            resolveThemeColor(context, R.attr.tgPinkSoft, R.color.app_pink_soft)
        } else {
            resolveThemeColor(context, R.attr.tgSkySoft, R.color.app_sky_soft)
        }
        inkOffColor = ContextCompat.getColor(context, R.color.app_muted)
        inkOnColor = if (isPinkTone) {
            resolveThemeColor(context, R.attr.tgPinkInk, R.color.app_pink_ink)
        } else {
            resolveThemeColor(context, R.attr.tgSkyInk, R.color.app_sky_ink)
        }
        badgeDotColor = if (isPinkTone) {
            resolveThemeColor(context, R.attr.tgPinkAccent, R.color.app_pink_accent)
        } else {
            resolveThemeColor(context, R.attr.tgAccent, R.color.app_accent)
        }
        tickColor = resolveThemeColor(context, R.attr.tgCheckTick, R.color.app_check_tick)

        buttonDrawable = null
        background = null
        gravity = Gravity.CENTER
        minHeight = (if (isPinkTone) 56f else 58f).let { (it * dp).toInt() }
        labelPaint.textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            if (isPinkTone) 11.5f else 12f,
            resources.displayMetrics
        )
        tickPaint.color = tickColor
        tickPaint.strokeWidth = 1.85f * dp
        dotPaint.color = badgeDotColor

        badgeScale = if (isChecked) 1f else 0f
        initialized = true
    }

    override fun setChecked(checked: Boolean) {
        val changed = initialized && isChecked != checked
        super.setChecked(checked)
        if (!initialized || !changed) return
        val target = if (checked) 1f else 0f
        if (isAttachedToWindow && ValueAnimator.areAnimatorsEnabled()) {
            badgeAnimator?.cancel()
            badgeAnimator = ValueAnimator.ofFloat(badgeScale, target).apply {
                duration = if (checked) 280L else 140L
                interpolator = if (checked) OvershootInterpolator(2.0f) else DecelerateInterpolator()
                addUpdateListener {
                    badgeScale = (it.animatedValue as Float).coerceAtLeast(0f)
                    invalidate()
                }
                start()
            }
        } else {
            badgeAnimator?.cancel()
            badgeScale = target
            invalidate()
        }
    }

    override fun performClick(): Boolean {
        if (ValueAnimator.areAnimatorsEnabled()) {
            popAnimator?.cancel()
            val sx = ObjectAnimator.ofFloat(this, SCALE_X, 1f, 1.08f, 0.96f, 1f)
            val sy = ObjectAnimator.ofFloat(this, SCALE_Y, 1f, 0.92f, 1.05f, 1f)
            popAnimator = AnimatorSet().apply {
                duration = 300L
                interpolator = DecelerateInterpolator()
                playTogether(sx, sy)
                start()
            }
        }
        return super.performClick()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> if (ValueAnimator.areAnimatorsEnabled()) {
                animate().cancel()
                animate().scaleX(0.92f).scaleY(0.92f).setDuration(80L)
                    .setInterpolator(DecelerateInterpolator()).start()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (ValueAnimator.areAnimatorsEnabled()) {
                animate().cancel()
                animate().scaleX(1f).scaleY(1f).setDuration(260L)
                    .setInterpolator(OvershootInterpolator(1.6f)).start()
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultH = ((if (isPinkTone) 58f else 62f) * dp).toInt()
        val resolvedH = resolveSize(defaultH, heightMeasureSpec)
        val defaultW = (54f * dp).toInt()
        val resolvedW = resolveSize(defaultW, widthMeasureSpec)
        setMeasuredDimension(resolvedW, resolvedH)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        boundsRect.set(0f, 0f, w.toFloat(), h.toFloat())
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val on = isChecked
        val ink = if (on) inkOnColor else inkOffColor

        // 1. Plump squircle fill
        bgPaint.color = if (on) bgOnColor else bgOffColor
        canvas.drawRoundRect(boundsRect, cornerRadiusPx, cornerRadiusPx, bgPaint)

        // 2. Centered vector icon (nudges -1dp up when selected; compact scale for narrow foldable tiles)
        val compact = width < 56f * dp
        val iconSize = when {
            compact -> (18f * dp).toInt()
            isPinkTone -> (19f * dp).toInt()
            else -> (20f * dp).toInt()
        }
        val iconLeft = (width - iconSize) / 2
        val iconTopFraction = if (compact) 0.23f else 0.20f
        val iconTop = (height * iconTopFraction - if (on) dp else 0f).toInt().coerceAtLeast((6f * dp).toInt())
        iconDrawable?.let { icon ->
            DrawableCompat.setTint(icon, ink)
            icon.setBounds(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
            icon.draw(canvas)
        }

        // 3. Concise centered label below icon
        labelPaint.color = ink
        labelPaint.typeface = if (on) mediumTypeface else regularTypeface
        labelPaint.getFontMetrics(fontMetrics)
        val labelCenterY = iconTop + iconSize + 11.5f * dp
        val baseline = labelCenterY - (fontMetrics.ascent + fontMetrics.descent) * 0.5f
        val textStr = text?.toString().orEmpty()
        if (textStr.isNotEmpty()) {
            canvas.drawText(textStr, width * 0.5f, baseline, labelPaint)
        }

        // 4. Adorable top-right checkmark dot when selected
        if (badgeScale > 0.01f) {
            val dotRadius = (if (compact) 5.5f else 7f) * dp
            val inset = (if (compact) 3f else 5f) * dp
            val tickScale = if (compact) 5.5f / 7f else 1f
            val dotCx = width - inset - dotRadius
            val dotCy = inset + dotRadius
            tickPaint.strokeWidth = 1.85f * dp * tickScale
            canvas.save()
            canvas.scale(badgeScale, badgeScale, dotCx, dotCy)
            canvas.drawCircle(dotCx, dotCy, dotRadius, dotPaint)
            tickPath.reset()
            tickPath.moveTo(dotCx - 2.8f * dp * tickScale, dotCy + 0.2f * dp * tickScale)
            tickPath.lineTo(dotCx - 0.8f * dp * tickScale, dotCy + 2.2f * dp * tickScale)
            tickPath.lineTo(dotCx + 3.0f * dp * tickScale, dotCy - 2.0f * dp * tickScale)
            canvas.drawPath(tickPath, tickPaint)
            canvas.restore()
        }
    }

    override fun onDetachedFromWindow() {
        badgeAnimator?.cancel()
        popAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    private fun resolveThemeColor(context: Context, @AttrRes attr: Int, fallbackRes: Int): Int {
        val out = TypedValue()
        return if (context.theme.resolveAttribute(attr, out, true)) {
            if (out.resourceId != 0) ContextCompat.getColor(context, out.resourceId) else out.data
        } else {
            ContextCompat.getColor(context, fallbackRes)
        }
    }
}
