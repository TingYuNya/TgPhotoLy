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
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.core.graphics.PathParser
import com.local.tgphotosync.R

/**
 * Pure badge-free plump 9-petal adaptive ceramic Narutomaki (鱼板) primary toggle:
 * - Running: Warm Rose-Pink spiral + rosy 3D glaze rim + upright 0 deg + soft rosy ambient halo.
 * - Paused / Idle: Calm Sky-Blue spiral + cool sky 3D glaze rim + playful -14 deg resting tilt.
 * - Adapts its creamy porcelain face across Flag/Light and Dark Theme B (Plum-Taro Velvet).
 * - GPU-composited Q-bouncy press squish & mochi pop rebound (zero corner pause/play badge!).
 */
class NarutomakiToggleView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val lightMode = resources.getBoolean(R.bool.app_light_bars)
    private val scaledCloudPath = Path()
    private val scaledSpiralPath = Path()
    private val glossArcRect = RectF()
    private val matrix = Matrix()

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val facePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val glossDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val spiralPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private var runningState = false
    private var stateBound = false
    private var tiltDeg = PAUSED_TILT_DEG
    private var tiltAnimator: ValueAnimator? = null
    private var popAnimator: AnimatorSet? = null
    private var lastW = 0
    private var lastH = 0
    private var edgeOffsetY = 0f
    private var glossDotX = 0f
    private var glossDotY = 0f
    private var glossDotR = 0f

    init {
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.narutomaki_toggle_cd)
        applyPaletteShaders(width, height)
    }

    fun setRunning(running: Boolean, animate: Boolean = true) {
        val changed = runningState != running
        if (!changed && stateBound) return
        stateBound = true
        runningState = running
        if (lastW > 0 && lastH > 0) applyPaletteShaders(lastW, lastH)
        val targetTilt = if (running) 0f else PAUSED_TILT_DEG
        if (animate && changed && ValueAnimator.areAnimatorsEnabled()) {
            tiltAnimator?.cancel()
            tiltAnimator = ValueAnimator.ofFloat(tiltDeg, targetTilt).apply {
                duration = 360L
                interpolator = OvershootInterpolator(1.5f)
                addUpdateListener {
                    tiltDeg = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
            playMochiPop()
        } else {
            tiltAnimator?.cancel()
            tiltDeg = targetTilt
            invalidate()
        }
    }

    fun playMochiPop() {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        popAnimator?.cancel()
        val sx = ObjectAnimator.ofFloat(this, SCALE_X, 1f, 1.10f, 0.95f, 1.02f, 1f)
        val sy = ObjectAnimator.ofFloat(this, SCALE_Y, 1f, 0.91f, 1.06f, 0.99f, 1f)
        popAnimator = AnimatorSet().apply {
            duration = 360L
            interpolator = DecelerateInterpolator()
            playTogether(sx, sy)
            start()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (ValueAnimator.areAnimatorsEnabled()) {
                    animate().cancel()
                    animate().scaleX(0.91f).scaleY(0.91f).setDuration(85L)
                        .setInterpolator(DecelerateInterpolator()).start()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (ValueAnimator.areAnimatorsEnabled()) {
                    animate().cancel()
                    animate().scaleX(1f).scaleY(1f).setDuration(280L)
                        .setInterpolator(OvershootInterpolator(1.8f)).start()
                }
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        playMochiPop()
        return super.performClick()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        lastW = w
        lastH = h
        if (w <= 0 || h <= 0) return

        // Reserve subtle outer margin for ambient glow & -14 deg rotation without clipping
        val inset = minOf(w, h) * 0.08f
        val drawSize = (minOf(w, h) - inset * 2f).coerceAtLeast(1f)
        val offsetX = (w - drawSize) * 0.5f
        val offsetY = (h - drawSize) * 0.48f
        val scale = drawSize / 100f

        matrix.reset()
        matrix.postScale(scale, scale)
        matrix.postTranslate(offsetX, offsetY)

        scaledCloudPath.reset()
        BASE_CLOUD_PATH.transform(matrix, scaledCloudPath)
        scaledSpiralPath.reset()
        BASE_SPIRAL_PATH.transform(matrix, scaledSpiralPath)

        edgeOffsetY = 4.6f * scale
        rimStrokePaint.strokeWidth = 1.45f * scale
        glossPaint.strokeWidth = 3.2f * scale
        spiralPaint.strokeWidth = 6.0f * scale

        // Upper-left porcelain gloss arc: centered roughly at (50, 44) radius 28 in 100x100 space
        val cx = offsetX + 50f * scale
        val cy = offsetY + 46f * scale
        val r = 28.5f * scale
        glossArcRect.set(cx - r, cy - r, cx + r, cy + r)
        glossDotX = offsetX + 24f * scale
        glossDotY = offsetY + 26f * scale
        glossDotR = 1.8f * scale

        applyPaletteShaders(w, h)
    }

    private fun applyPaletteShaders(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val wf = w.toFloat()
        val hf = h.toFloat()

        // Running = Warm Rose-Pink / Paused = Calm Sky-Blue
        val faceColors: IntArray
        val edgeColors: IntArray
        val spiralColors: IntArray
        val rimColor: Int
        val haloColor: Int
        val glossColor: Int

        if (lightMode) {
            glossColor = 0xF5FFFFFF.toInt()
            if (runningState) {
                faceColors = intArrayOf(0xFFFFFFFF.toInt(), 0xFFFFF7FA.toInt(), 0xFFFDECF2.toInt())
                edgeColors = intArrayOf(0xFFF6D4DF.toInt(), 0xFFEBB5C8.toInt())
                spiralColors = intArrayOf(0xFFF7A8BE.toInt(), 0xFFE3668B.toInt())
                rimColor = 0x76F48FB1
                haloColor = 0x42D96982
            } else {
                faceColors = intArrayOf(0xFFFFFFFF.toInt(), 0xFFF5FBFF.toInt(), 0xFFE9F6FE.toInt())
                edgeColors = intArrayOf(0xFFCAE9FA.toInt(), 0xFFA8DAF5.toInt())
                spiralColors = intArrayOf(0xFF5BCEFA.toInt(), 0xFF1E9BE0.toInt())
                rimColor = 0x7038BDF8
                haloColor = 0x402499CC
            }
        } else {
            // Dark Theme B: Creamy Taro-Milk Pearl Ceramic 🍥 (no stark white glare!)
            glossColor = 0xD6FFFAFF.toInt()
            if (runningState) {
                faceColors = intArrayOf(0xFFFCF0F6.toInt(), 0xFFF2DCE8.toInt(), 0xFFE3C5D8.toInt())
                edgeColors = intArrayOf(0xFFC58FAC.toInt(), 0xFFA67090.toInt())
                spiralColors = intArrayOf(0xFFFFB2CA.toInt(), 0xFFEE6E98.toInt())
                rimColor = 0x8FFFC0D3.toInt()
                haloColor = 0x52FFC0D3
            } else {
                faceColors = intArrayOf(0xFFF7F0FD.toInt(), 0xFFEADDF6.toInt(), 0xFFDACAE9.toInt())
                edgeColors = intArrayOf(0xFFA28CC2.toInt(), 0xFF846EA6.toInt())
                spiralColors = intArrayOf(0xFF78D6FF.toInt(), 0xFF34AFE8.toInt())
                rimColor = 0x8A89DAFF.toInt()
                haloColor = 0x5089DAFF
            }
        }

        val cx = wf * 0.5f
        val cy = hf * 0.54f
        val haloRadius = (minOf(wf, hf) * 0.49f).coerceAtLeast(1f)
        haloPaint.shader = RadialGradient(
            cx, cy, haloRadius,
            intArrayOf(haloColor, Color.TRANSPARENT),
            floatArrayOf(0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        facePaint.shader = LinearGradient(
            wf * 0.14f, hf * 0.06f, wf * 0.86f, hf * 0.94f,
            faceColors, floatArrayOf(0f, 0.68f, 1f), Shader.TileMode.CLAMP
        )
        edgePaint.shader = LinearGradient(
            cx, hf * 0.08f, cx, hf * 0.96f,
            edgeColors, floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
        )
        spiralPaint.shader = LinearGradient(
            wf * 0.16f, hf * 0.14f, wf * 0.84f, hf * 0.86f,
            spiralColors, floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
        )
        rimStrokePaint.color = rimColor
        glossPaint.color = glossColor
        glossDotPaint.color = glossColor
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val cx = width * 0.5f
        val cy = height * 0.5f

        // Soft ambient pastel glow behind fishcake
        canvas.drawCircle(cx, cy + edgeOffsetY * 0.5f, minOf(width, height) * 0.49f, haloPaint)

        canvas.save()
        canvas.rotate(tiltDeg, cx, cy)

        // 1. Plump 3D ceramic slice thickness rim
        canvas.save()
        canvas.translate(0f, edgeOffsetY)
        canvas.drawPath(scaledCloudPath, edgePaint)
        canvas.restore()

        // 2. Creamy scalloped fishcake face + delicate rim stroke
        canvas.drawPath(scaledCloudPath, facePaint)
        canvas.drawPath(scaledCloudPath, rimStrokePaint)

        // 3. Upper-left ceramic enamel gloss highlight
        canvas.drawArc(glossArcRect, -135f, 64f, false, glossPaint)
        canvas.drawCircle(glossDotX, glossDotY, glossDotR, glossDotPaint)

        // 4. Unobstructed classic center-origin Narutomaki spiral
        canvas.drawPath(scaledSpiralPath, spiralPaint)

        canvas.restore()
    }

    override fun onDetachedFromWindow() {
        tiltAnimator?.cancel()
        popAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val PAUSED_TILT_DEG = -14f

        internal const val CLOUD_9_PATH_DATA =
            "M 50.00 8.80 L 52.40 6.75 L 54.95 5.69 L 57.56 5.10 L 60.20 4.94 L 62.81 5.21 " +
                "L 65.32 5.90 L 67.69 6.99 L 69.86 8.46 L 71.78 10.27 L 73.41 12.41 L 74.67 14.86 " +
                "L 75.20 17.97 L 78.35 17.95 L 80.99 18.77 L 83.37 20.00 L 85.49 21.58 L 87.31 23.46 " +
                "L 88.80 25.60 L 89.91 27.96 L 90.63 30.47 L 90.94 33.10 L 90.81 35.78 L 90.20 38.47 " +
                "L 88.60 41.19 L 91.04 43.20 L 92.53 45.52 L 93.56 48.00 L 94.17 50.57 L 94.36 53.18 " +
                "L 94.12 55.78 L 93.46 58.30 L 92.39 60.69 L 90.94 62.90 L 89.12 64.87 L 86.92 66.54 " +
                "L 83.95 67.60 L 84.52 70.70 L 84.17 73.44 L 83.37 76.00 L 82.19 78.37 L 80.65 80.49 " +
                "L 78.80 82.32 L 76.67 83.82 L 74.32 84.97 L 71.78 85.73 L 69.12 86.07 L 66.36 85.94 " +
                "L 63.41 84.84 L 61.85 87.58 L 59.82 89.45 L 57.56 90.90 L 55.14 91.95 L 52.60 92.59 " +
                "L 50.00 92.80 L 47.40 92.59 L 44.86 91.95 L 42.44 90.90 L 40.18 89.45 L 38.15 87.58 " +
                "L 36.59 84.84 L 33.64 85.94 L 30.88 86.07 L 28.22 85.73 L 25.68 84.97 L 23.33 83.82 " +
                "L 21.20 82.32 L 19.35 80.49 L 17.81 78.37 L 16.63 76.00 L 15.83 73.44 L 15.48 70.70 " +
                "L 16.05 67.60 L 13.08 66.54 L 10.88 64.87 L 9.06 62.90 L 7.61 60.69 L 6.54 58.30 " +
                "L 5.88 55.78 L 5.64 53.18 L 5.83 50.57 L 6.44 48.00 L 7.47 45.52 L 8.96 43.20 " +
                "L 11.40 41.19 L 9.80 38.47 L 9.19 35.78 L 9.06 33.10 L 9.37 30.47 L 10.09 27.96 " +
                "L 11.20 25.60 L 12.69 23.46 L 14.51 21.58 L 16.63 20.00 L 19.01 18.77 L 21.65 17.95 " +
                "L 24.80 17.97 L 25.33 14.86 L 26.59 12.41 L 28.22 10.27 L 30.14 8.46 L 32.31 6.99 " +
                "L 34.68 5.90 L 37.19 5.21 L 39.80 4.94 L 42.44 5.10 L 45.05 5.69 L 47.60 6.75 Z"

        internal const val SPIRAL_CLEAN_PATH_DATA =
            "M 50.00 48.00 L 49.91 47.28 L 50.16 46.74 L 50.68 46.32 L 51.41 46.11 L 52.27 46.19 " +
                "L 53.15 46.61 L 53.94 47.37 L 54.51 48.44 L 54.76 49.76 L 54.60 51.23 L 53.98 52.70 " +
                "L 52.89 54.05 L 51.36 55.12 L 49.47 55.78 L 47.34 55.90 L 45.12 55.42 L 42.99 54.30 " +
                "L 41.14 52.56 L 39.74 50.28 L 38.95 47.57 L 38.90 44.62 L 39.66 41.63 L 41.24 38.82 " +
                "L 43.60 36.42 L 46.62 34.65 L 50.12 33.68 L 53.90 33.66 L 57.69 34.65 L 61.21 36.65 " +
                "L 64.19 39.59 L 66.38 43.32 L 67.58 47.63 L 67.62 52.23 L 66.45 56.83 L 64.07 61.09 " +
                "L 60.57 64.69 L 56.15 67.35 L 51.06 68.82 L 45.63 68.94 L 40.21 67.63 L 35.19 64.91 " +
                "L 30.93 60.89 L 27.77 55.81 L 25.97 49.95 L 25.73 43.69 L 27.13 37.43 L 30.14 31.63 " +
                "L 34.64 26.68 L 40.36 22.97 L 46.98 20.80 L 54.06 20.38 L 61.16 21.82 L 67.77 25.09"

        internal val BASE_CLOUD_PATH: Path = PathParser.createPathFromPathData(CLOUD_9_PATH_DATA)
        private val BASE_SPIRAL_PATH: Path = PathParser.createPathFromPathData(SPIRAL_CLEAN_PATH_DATA)
    }
}
