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

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.annotation.AttrRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.PathParser
import com.local.tgphotosync.R

/**
 * Redrawn Q-version duotone bottom-nav & rail icon with individual GPU-friendly spring
 * micro-animations per tab matching Demo v2.2:
 * - LIVE: Plump Sky-Blue cloud marshmallow squish + Soft-Pink upward sync arrow spring pop (NOT eyeball!).
 * - HISTORY: Plump pocket-clock counter-clockwise rewind wiggle (-26 -> +8 -> 0 deg) + hand tick + pink pivot.
 * - RECORDS: Rounded archive card mochi squish + 3 staggered pill bars extending left-to-right.
 * - SETTINGS: 6-petal mochi flower-gear spring spin (0 -> +74 -> +54 -> +60 deg) + pink center core pop.
 */
class QNavIconView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class Kind(val attrVal: Int) {
        LIVE(0),
        HISTORY(1),
        RECORDS(2),
        SETTINGS(3);

        companion object {
            fun fromAttr(v: Int): Kind = entries.firstOrNull { it.attrVal == v } ?: LIVE
        }
    }

    private val kind: Kind
    private val activeInk: Int
    private val mutedInk: Int
    private val skyBright: Int
    private val pinkAccent: Int
    private val pinkBright: Int

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val accentStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val skyFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pinkFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private var active = false
    private var animProgress = 1f
    private var bounceAnimator: ValueAnimator? = null

    init {
        val typed = context.obtainStyledAttributes(attrs, R.styleable.QNavIconView)
        try {
            kind = Kind.fromAttr(typed.getInt(R.styleable.QNavIconView_qNavKind, 0))
        } finally {
            typed.recycle()
        }

        activeInk = resolveThemeColor(context, R.attr.tgSkyInk, R.color.app_sky_ink)
        mutedInk = ContextCompat.getColor(context, R.color.app_muted)
        skyBright = ContextCompat.getColor(context, R.color.app_flag_blue)
        pinkAccent = resolveThemeColor(context, R.attr.tgPinkAccent, R.color.app_pink_accent)
        pinkBright = ContextCompat.getColor(context, R.color.app_flag_pink)

        skyFillPaint.color = withAlpha(skyBright, 72)
        pinkFillPaint.color = withAlpha(pinkBright, 235)
    }

    fun setActive(isActive: Boolean, animateBounce: Boolean) {
        val changed = active != isActive
        active = isActive
        if (isActive && animateBounce && ValueAnimator.areAnimatorsEnabled()) {
            triggerBounce()
        } else if (changed) {
            bounceAnimator?.cancel()
            animProgress = 1f
            invalidate()
        }
    }

    fun triggerBounce() {
        if (!ValueAnimator.areAnimatorsEnabled()) {
            animProgress = 1f
            invalidate()
            return
        }
        bounceAnimator?.cancel()
        bounceAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = when (kind) {
                Kind.LIVE -> 440L
                Kind.HISTORY -> 460L
                Kind.RECORDS -> 420L
                Kind.SETTINGS -> 480L
            }
            interpolator = LinearInterpolator()
            addUpdateListener {
                animProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val s = minOf(width, height) / 24f
        val dx = (width - 24f * s) * 0.5f
        val dy = (height - 24f * s) * 0.5f + if (active) -0.8f * s else 0f

        val ink = if (active) activeInk else mutedInk
        strokePaint.color = ink
        accentStrokePaint.color = if (active) pinkAccent else mutedInk

        canvas.save()
        canvas.translate(dx, dy)
        canvas.scale(s, s)

        val t = animProgress.coerceIn(0f, 1f)
        when (kind) {
            Kind.LIVE -> drawLiveCloud(canvas, t)
            Kind.HISTORY -> drawHistoryClock(canvas, t)
            Kind.RECORDS -> drawRecordsCard(canvas, t)
            Kind.SETTINGS -> drawSettingsFlower(canvas, t)
        }

        canvas.restore()
    }

    private fun drawLiveCloud(canvas: Canvas, t: Float) {
        val sx = keyframe(t, LIVE_CLOUD_STOPS, LIVE_CLOUD_SX)
        val sy = keyframe(t, LIVE_CLOUD_STOPS, LIVE_CLOUD_SY)
        canvas.save()
        canvas.scale(sx, sy, 12f, 14f)
        if (active) canvas.drawPath(CLOUD_FILL, skyFillPaint)
        strokePaint.strokeWidth = 2.1f
        canvas.drawPath(CLOUD_STROKE, strokePaint)
        canvas.restore()

        val at = ((t - 0.10f) / 0.90f).coerceIn(0f, 1f)
        val arrowTy = keyframe(at, LIVE_ARROW_STOPS, LIVE_ARROW_TY)
        val arrowScale = keyframe(at, LIVE_ARROW_STOPS, LIVE_ARROW_SCALE)
        canvas.save()
        canvas.translate(0f, arrowTy)
        canvas.scale(arrowScale, arrowScale, 12f, 16f)
        accentStrokePaint.strokeWidth = 2.2f
        canvas.drawPath(CLOUD_ARROW, accentStrokePaint)
        canvas.restore()
    }

    private fun drawHistoryClock(canvas: Canvas, t: Float) {
        val rot = keyframe(t, HIST_STOPS, HIST_ROT)
        val sx = keyframe(t, HIST_STOPS, HIST_SX)
        val sy = keyframe(t, HIST_STOPS, HIST_SY)
        canvas.save()
        canvas.rotate(rot, 12f, 12f)
        canvas.scale(sx, sy, 12f, 12f)
        if (active) canvas.drawCircle(12f, 12.2f, 8.2f, skyFillPaint)
        strokePaint.strokeWidth = 2.15f
        canvas.drawPath(HIST_ARC, strokePaint)
        canvas.restore()

        val ht = ((t - 0.12f) / 0.88f).coerceIn(0f, 1f)
        val handRot = keyframe(ht, HIST_HAND_STOPS, HIST_HAND_ROT)
        canvas.save()
        canvas.rotate(handRot, 12f, 12f)
        strokePaint.strokeWidth = 2.15f
        canvas.drawPath(HIST_HANDS, strokePaint)
        if (active) canvas.drawCircle(12f, 12.3f, 1.9f, pinkFillPaint)
        canvas.restore()
    }

    private fun drawRecordsCard(canvas: Canvas, t: Float) {
        val sx = keyframe(t, REC_STOPS, REC_SX)
        val sy = keyframe(t, REC_STOPS, REC_SY)
        canvas.save()
        canvas.scale(sx, sy, 12f, 12f)
        if (active) canvas.drawRoundRect(CARD_RECT, 4.8f, 4.8f, skyFillPaint)
        strokePaint.strokeWidth = 2.15f
        canvas.drawRoundRect(CARD_RECT, 4.8f, 4.8f, strokePaint)

        // 3 staggered pill bars extending left-to-right
        drawBar(canvas, t, 0.08f, 8.2f, 8.5f, 15.8f, accentStrokePaint, 2.3f)
        drawBar(canvas, t, 0.22f, 8.2f, 12.5f, 15.8f, strokePaint, 2.2f)
        drawBar(canvas, t, 0.36f, 8.2f, 16.3f, 12.6f, strokePaint, 2.2f)
        canvas.restore()
    }

    private fun drawBar(
        canvas: Canvas,
        t: Float,
        delay: Float,
        x1: Float,
        y: Float,
        x2: Float,
        paint: Paint,
        strokeWidth: Float
    ) {
        val bt = ((t - delay) / (1f - delay)).coerceIn(0f, 1f)
        val scaleX = keyframe(bt, REC_BAR_STOPS, REC_BAR_SCALE)
        paint.strokeWidth = strokeWidth
        val endX = x1 + (x2 - x1) * scaleX
        canvas.drawLine(x1, y, endX, y, paint)
    }

    private fun drawSettingsFlower(canvas: Canvas, t: Float) {
        val rot = keyframe(t, SET_STOPS, SET_ROT)
        val scale = keyframe(t, SET_STOPS, SET_SCALE)
        canvas.save()
        canvas.rotate(rot, 12f, 12f)
        canvas.scale(scale, scale, 12f, 12f)
        if (active) canvas.drawPath(FLOWER_GEAR, skyFillPaint)
        strokePaint.strokeWidth = 2.05f
        canvas.drawPath(FLOWER_GEAR, strokePaint)
        canvas.restore()

        val ct = ((t - 0.10f) / 0.90f).coerceIn(0f, 1f)
        val cScale = keyframe(ct, SET_CORE_STOPS, SET_CORE_SCALE)
        canvas.save()
        canvas.scale(cScale, cScale, 12f, 12f)
        if (active) canvas.drawCircle(12f, 12f, 3.1f, pinkFillPaint)
        strokePaint.strokeWidth = 2.05f
        canvas.drawCircle(12f, 12f, 3.1f, strokePaint)
        canvas.restore()
    }

    private fun keyframe(t: Float, stops: FloatArray, values: FloatArray): Float {
        if (t <= stops.first()) return values.first()
        if (t >= stops.last()) return values.last()
        for (i in 0 until stops.lastIndex) {
            val s0 = stops[i]
            val s1 = stops[i + 1]
            if (t <= s1) {
                val frac = ((t - s0) / (s1 - s0)).coerceIn(0f, 1f)
                // Smooth ease-out curve between keyframes
                val eased = 1f - (1f - frac) * (1f - frac)
                return values[i] + (values[i + 1] - values[i]) * eased
            }
        }
        return values.last()
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private fun resolveThemeColor(context: Context, @AttrRes attr: Int, fallbackRes: Int): Int {
        val out = TypedValue()
        return if (context.theme.resolveAttribute(attr, out, true)) {
            if (out.resourceId != 0) ContextCompat.getColor(context, out.resourceId) else out.data
        } else {
            ContextCompat.getColor(context, fallbackRes)
        }
    }

    override fun onDetachedFromWindow() {
        bounceAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val CLOUD_FILL_PATH =
            "M7.2,17.6 H17.2 C19.6,17.6 21.3,15.9 21.3,13.7 C21.3,11.7 19.9,10.1 18,9.8 " +
                "C17.5,6.8 15,4.6 12,4.6 C9.2,4.6 6.8,6.5 6.2,9.2 C4.2,9.6 2.7,11.3 2.7,13.5 " +
                "C2.7,15.8 4.6,17.6 7.2,17.6 Z"
        private const val CLOUD_STROKE_PATH =
            "M8.1,17.6 H7.2 C4.6,17.6 2.7,15.8 2.7,13.5 C2.7,11.3 4.2,9.6 6.2,9.2 " +
                "C6.8,6.5 9.2,4.6 12,4.6 C15,4.6 17.5,6.8 18,9.8 C19.9,10.1 21.3,11.7 21.3,13.7 " +
                "C21.3,15.9 19.6,17.6 17.2,17.6 H15.9"
        private const val CLOUD_ARROW_PATH = "M12,20.2 V11.2 M8.9,14.1 L12,10.9 L15.1,14.1"
        private const val HIST_ARC_PATH = "M4.2,10.6 A8,8 0,1 1,5.8 17.2 M4,6.2 V10.8 H8.6"
        private const val HIST_HANDS_PATH = "M12,8.2 V12.3 L14.8,14.2"
        private const val FLOWER_GEAR_PATH =
            "M 21.80 12.00 L 21.24 13.22 L 19.87 14.11 L 18.45 14.67 L 17.63 15.25 L 17.54 16.25 " +
                "L 17.76 17.76 L 17.67 19.39 L 16.90 20.49 L 15.57 20.61 L 14.11 19.87 L 12.91 18.92 " +
                "L 12.00 18.50 L 11.09 18.92 L 9.89 19.87 L 8.43 20.61 L 7.10 20.49 L 6.33 19.39 " +
                "L 6.24 17.76 L 6.46 16.25 L 6.37 15.25 L 5.55 14.67 L 4.13 14.11 L 2.76 13.22 " +
                "L 2.20 12.00 L 2.76 10.78 L 4.13 9.89 L 5.55 9.33 L 6.37 8.75 L 6.46 7.75 " +
                "L 6.24 6.24 L 6.33 4.61 L 7.10 3.51 L 8.43 3.39 L 9.89 4.13 L 11.09 5.08 " +
                "L 12.00 5.50 L 12.91 5.08 L 14.11 4.13 L 15.57 3.39 L 16.90 3.51 L 17.67 4.61 " +
                "L 17.76 6.24 L 17.54 7.75 L 17.63 8.75 L 18.45 9.33 L 19.87 9.89 L 21.24 10.78 Z"

        private val CLOUD_FILL: Path = PathParser.createPathFromPathData(CLOUD_FILL_PATH)
        private val CLOUD_STROKE: Path = PathParser.createPathFromPathData(CLOUD_STROKE_PATH)
        private val CLOUD_ARROW: Path = PathParser.createPathFromPathData(CLOUD_ARROW_PATH)
        private val HIST_ARC: Path = PathParser.createPathFromPathData(HIST_ARC_PATH)
        private val HIST_HANDS: Path = PathParser.createPathFromPathData(HIST_HANDS_PATH)
        private val FLOWER_GEAR: Path = PathParser.createPathFromPathData(FLOWER_GEAR_PATH)
        private val CARD_RECT = RectF(4.2f, 3.6f, 19.8f, 20.4f)

        private val LIVE_CLOUD_STOPS = floatArrayOf(0f, 0.28f, 0.60f, 0.82f, 1f)
        private val LIVE_CLOUD_SX = floatArrayOf(1f, 1.12f, 0.96f, 1.02f, 1f)
        private val LIVE_CLOUD_SY = floatArrayOf(1f, 0.88f, 1.06f, 0.99f, 1f)
        private val LIVE_ARROW_STOPS = floatArrayOf(0f, 0.48f, 0.78f, 1f)
        private val LIVE_ARROW_TY = floatArrayOf(3f, -2.5f, 0.5f, 0f)
        private val LIVE_ARROW_SCALE = floatArrayOf(0.92f, 1.06f, 0.98f, 1f)

        private val HIST_STOPS = floatArrayOf(0f, 0.30f, 0.64f, 0.85f, 1f)
        private val HIST_ROT = floatArrayOf(0f, -26f, 8f, -3f, 0f)
        private val HIST_SX = floatArrayOf(1f, 1.08f, 0.96f, 1.01f, 1f)
        private val HIST_SY = floatArrayOf(1f, 0.94f, 1.05f, 1.01f, 1f)
        private val HIST_HAND_STOPS = floatArrayOf(0f, 0.60f, 1f)
        private val HIST_HAND_ROT = floatArrayOf(-30f, 9f, 0f)

        private val REC_STOPS = floatArrayOf(0f, 0.30f, 0.65f, 1f)
        private val REC_SX = floatArrayOf(1f, 1.13f, 0.95f, 1f)
        private val REC_SY = floatArrayOf(1f, 0.88f, 1.07f, 1f)
        private val REC_BAR_STOPS = floatArrayOf(0f, 0.62f, 1f)
        private val REC_BAR_SCALE = floatArrayOf(0.35f, 1.12f, 1f)

        private val SET_STOPS = floatArrayOf(0f, 0.42f, 0.74f, 1f)
        private val SET_ROT = floatArrayOf(0f, 74f, 54f, 60f)
        private val SET_SCALE = floatArrayOf(1f, 1.10f, 0.96f, 1f)
        private val SET_CORE_STOPS = floatArrayOf(0f, 0.52f, 1f)
        private val SET_CORE_SCALE = floatArrayOf(0.82f, 1.18f, 1f)
    }
}
