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
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import com.local.tgphotosync.R

/**
 * Static, zero-redraw atmospheric canvas for Signature Blue-Pink-White (FLAG) and Dark Theme B
 * (Plum-Taro Velvet): soft base background plus whisper-soft top-left sky and top-right pink
 * radial mist washes. Zero animation timers, zero continuous invalidations (L-6).
 */
internal class FlagWindowBackdrop(private val context: Context) : Drawable() {
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val skyWashPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val pinkWashPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private var lastW = -1
    private var lastH = -1

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        rebuildShaders(bounds.width(), bounds.height())
    }

    private fun rebuildShaders(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || (w == lastW && h == lastH)) return
        lastW = w
        lastH = h
        val wf = w.toFloat()
        val hf = h.toFloat()
        basePaint.color = ContextCompat.getColor(context, R.color.flag_background)
        val skyWash = ContextCompat.getColor(context, R.color.flag_top_wash_sky)
        val pinkWash = ContextCompat.getColor(context, R.color.flag_top_wash_pink)
        val radius = maxOf(wf * 0.78f, hf * 0.30f).coerceAtLeast(1f)
        skyWashPaint.shader = RadialGradient(
            wf * 0.14f, -radius * 0.08f, radius,
            intArrayOf(skyWash, Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        pinkWashPaint.shader = RadialGradient(
            wf * 0.88f, -radius * 0.05f, radius,
            intArrayOf(pinkWash, Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        rebuildShaders(b.width(), b.height())
        val left = b.left.toFloat()
        val top = b.top.toFloat()
        val right = b.right.toFloat()
        val bottom = b.bottom.toFloat()
        canvas.drawRect(left, top, right, bottom, basePaint)
        val washBottom = (top + b.height() * 0.40f).coerceAtMost(bottom)
        canvas.drawRect(left, top, right, washBottom, skyWashPaint)
        canvas.drawRect(left, top, right, washBottom, pinkWashPaint)
    }

    override fun setAlpha(alpha: Int) {
        basePaint.alpha = alpha
        skyWashPaint.alpha = alpha
        pinkWashPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        basePaint.colorFilter = colorFilter
        skyWashPaint.colorFilter = colorFilter
        pinkWashPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}
