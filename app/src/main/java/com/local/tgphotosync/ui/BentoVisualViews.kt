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

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.annotation.AttrRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.PathParser
import com.local.tgphotosync.R

/**
 * Soft static organic scalloped blue-pink wash behind the right half of Expressive Bento Hero cards.
 * Gently rotates & scales on Running <-> Paused transition without continuous frame redraws.
 */
class HeroWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val drawPath = Path()
    private val matrix = Matrix()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val startColor = resolveThemeColor(context, R.attr.tgWaveStart, R.color.app_wave_start)
    private val endColor = resolveThemeColor(context, R.attr.tgWaveEnd, R.color.app_wave_end)
    private var pausedState: Boolean? = null

    fun setPaused(paused: Boolean, animate: Boolean = true) {
        if (pausedState == paused) return
        pausedState = paused
        val targetRot = if (paused) 18f else 0f
        val targetScale = if (paused) 0.96f else 1f
        if (animate && isLaidOut) {
            animate().rotation(targetRot).scaleX(targetScale).scaleY(targetScale)
                .setDuration(380L).setInterpolator(DecelerateInterpolator()).start()
        } else {
            rotation = targetRot
            scaleX = targetScale
            scaleY = targetScale
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val size = minOf(w, h).toFloat()
        matrix.reset()
        matrix.postScale(size / 100f, size / 100f)
        drawPath.reset()
        NarutomakiToggleView.BASE_CLOUD_PATH.transform(matrix, drawPath)
        fillPaint.shader = LinearGradient(
            0f, 0f, size, size,
            intArrayOf(startColor, endColor),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        if (width > 0 && height > 0) canvas.drawPath(drawPath, fillPaint)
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

/**
 * Delicate bottom-right corner sparkline curve for Sky (Photos) and Pink (Audio) nested Bento sub-tiles.
 */
class BentoSparklineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val isPink: Boolean
    private val accentColor: Int
    private val fillPath = Path()
    private val linePath = Path()
    private val baseFill: Path
    private val baseLine: Path
    private val matrix = Matrix()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    init {
        val typed = context.obtainStyledAttributes(attrs, R.styleable.BentoSparklineView)
        try {
            isPink = typed.getInt(R.styleable.BentoSparklineView_sparkTone, 0) == 1
        } finally {
            typed.recycle()
        }
        accentColor = if (isPink) {
            resolveThemeColor(context, R.attr.tgPinkAccent, R.color.app_pink_accent)
        } else {
            resolveThemeColor(context, R.attr.tgAccent, R.color.app_accent)
        }
        linePaint.color = accentColor
        linePaint.alpha = 145
        baseFill = PathParser.createPathFromPathData(if (isPink) SPARK_PINK_FILL else SPARK_SKY_FILL)
        baseLine = PathParser.createPathFromPathData(if (isPink) SPARK_PINK_LINE else SPARK_SKY_LINE)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        matrix.reset()
        matrix.postScale(w / 82f, h / 46f)
        fillPath.reset()
        baseFill.transform(matrix, fillPath)
        linePath.reset()
        baseLine.transform(matrix, linePath)
        linePaint.strokeWidth = 2.0f * resources.displayMetrics.density
        val topAlpha = Color.argb(66, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(topAlpha, Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, linePaint)
    }

    private fun resolveThemeColor(context: Context, @AttrRes attr: Int, fallbackRes: Int): Int {
        val out = TypedValue()
        return if (context.theme.resolveAttribute(attr, out, true)) {
            if (out.resourceId != 0) ContextCompat.getColor(context, out.resourceId) else out.data
        } else {
            ContextCompat.getColor(context, fallbackRes)
        }
    }

    companion object {
        private const val SPARK_SKY_LINE = "M 12,46 C 26,44 34,34 46,28 C 56,23 64,14 74,17 L 82,24"
        private const val SPARK_SKY_FILL = "$SPARK_SKY_LINE L 82,46 Z"
        private const val SPARK_PINK_LINE = "M 14,46 C 28,43 38,38 48,25 C 56,15 64,13 72,25 L 82,36"
        private const val SPARK_PINK_FILL = "$SPARK_PINK_LINE L 82,46 Z"
    }
}

/**
 * 5-bar rounded miniature Bento histogram used in History tab's sky-blue remaining-items tile.
 */
class BentoMiniBarsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val accentColor = resolveThemeColor(context, R.attr.tgAccent, R.color.app_accent)
    private val softBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(68, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
    }
    private val topBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = accentColor
    }
    private val rect = RectF()
    private val ratios = floatArrayOf(0.36f, 0.52f, 0.64f, 0.76f, 1.0f)

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val dp = resources.displayMetrics.density
        val gap = 5f * dp
        val radius = 6f * dp
        val barWidth = (width - gap * (ratios.size - 1)) / ratios.size
        if (barWidth <= 0f) return
        val h = height.toFloat()
        for (i in ratios.indices) {
            val left = i * (barWidth + gap)
            val barH = (h * ratios[i]).coerceAtLeast(radius * 2f)
            rect.set(left, h - barH, left + barWidth, h)
            canvas.drawRoundRect(rect, radius, radius, if (i == ratios.lastIndex) topBarPaint else softBarPaint)
        }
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
