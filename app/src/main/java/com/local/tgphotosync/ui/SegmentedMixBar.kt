/*
 * Copyright 2026 TingYuNya
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.local.tgphotosync.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.annotation.AttrRes
import androidx.core.content.ContextCompat
import com.local.tgphotosync.R

/**
 * Precision 3-segment proportional mix bar (photos / videos / recordings) for the Live Telemetry Hero Card.
 */
class SegmentedMixBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = resolveColor(context, R.attr.tgSurfaceTonal, R.color.app_surface_tonal)
    }
    private val photoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = resolveColor(context, R.attr.tgMixPhoto, R.color.mix_bar_photo)
    }
    private val videoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = resolveColor(context, R.attr.tgMixVideo, R.color.mix_bar_video)
    }
    private val audioPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = resolveColor(context, R.attr.tgMixAudio, R.color.mix_bar_audio)
    }

    private val gapPx = 2f * resources.displayMetrics.density
    private val minSegPx = 4f * resources.displayMetrics.density
    private val rect = RectF()

    private var photos = 0L
    private var videos = 0L
    private var recordings = 0L
    private var active = false

    fun setData(photos: Long, videos: Long, recordings: Long, running: Boolean) {
        if (this.photos == photos && this.videos == videos && this.recordings == recordings && this.active == running) {
            return
        }
        this.photos = photos.coerceAtLeast(0L)
        this.videos = videos.coerceAtLeast(0L)
        this.recordings = recordings.coerceAtLeast(0L)
        this.active = running
        alpha = if (running) 1f else 0.45f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val radius = h / 2f
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, radius, radius, trackPaint)

        val total = photos + videos + recordings
        if (total <= 0L) return

        val segments = buildList {
            if (photos > 0L) add(photos to photoPaint)
            if (videos > 0L) add(videos to videoPaint)
            if (recordings > 0L) add(recordings to audioPaint)
        }
        val gapTotal = gapPx * (segments.size - 1).coerceAtLeast(0)
        val usable = (w - gapTotal).coerceAtLeast(0f)
        var cursor = 0f
        segments.forEachIndexed { index, (count, paint) ->
            val rawWidth = usable * (count.toFloat() / total.toFloat())
            val segW = if (index == segments.lastIndex) {
                (w - cursor).coerceAtLeast(0f)
            } else {
                rawWidth.coerceAtLeast(minSegPx).coerceAtMost((w - cursor).coerceAtLeast(0f))
            }
            if (segW > 0f) {
                rect.set(cursor, 0f, (cursor + segW).coerceAtMost(w), h)
                canvas.drawRoundRect(rect, radius, radius, paint)
                cursor += segW + gapPx
            }
        }
    }

    private fun resolveColor(context: Context, @AttrRes attr: Int, fallback: Int): Int {
        val typed = TypedValue()
        return if (context.theme.resolveAttribute(attr, typed, true)) {
            if (typed.resourceId != 0) ContextCompat.getColor(context, typed.resourceId) else typed.data
        } else {
            ContextCompat.getColor(context, fallback)
        }
    }
}
