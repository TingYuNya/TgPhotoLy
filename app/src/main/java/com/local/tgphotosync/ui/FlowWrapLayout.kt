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
import android.util.AttributeSet
import android.view.ViewGroup
import kotlin.math.max

/**
 * Lightweight horizontal flow-wrap layout for source chips.
 * Replaces awkward HorizontalScrollView rows with clean multi-line wrapping and zero external dependencies.
 */
class FlowWrapLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ViewGroup(context, attrs, defStyleAttr) {

    private val hSpacingPx = (6f * resources.displayMetrics.density).toInt()
    private val vSpacingPx = (6f * resources.displayMetrics.density).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val maxWidth = if (widthMode == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE else MeasureSpec.getSize(widthMeasureSpec)
        val availWidth = (maxWidth - paddingLeft - paddingRight).coerceAtLeast(0)

        var lineWidth = 0
        var lineHeight = 0
        var totalHeight = paddingTop + paddingBottom
        var measuredWidth = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            measureChild(child, widthMeasureSpec, heightMeasureSpec)
            val cw = child.measuredWidth
            val ch = child.measuredHeight

            if (lineWidth > 0 && lineWidth + hSpacingPx + cw > availWidth) {
                measuredWidth = max(measuredWidth, lineWidth)
                totalHeight += lineHeight + vSpacingPx
                lineWidth = cw
                lineHeight = ch
            } else {
                if (lineWidth > 0) lineWidth += hSpacingPx
                lineWidth += cw
                lineHeight = max(lineHeight, ch)
            }
        }
        if (lineHeight > 0) {
            measuredWidth = max(measuredWidth, lineWidth)
            totalHeight += lineHeight
        }

        val finalWidth = resolveSize(measuredWidth + paddingLeft + paddingRight, widthMeasureSpec)
        val finalHeight = resolveSize(totalHeight, heightMeasureSpec)
        setMeasuredDimension(finalWidth, finalHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val contentRight = (r - l) - paddingRight
        var x = paddingLeft
        var y = paddingTop
        var lineHeight = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            val cw = child.measuredWidth
            val ch = child.measuredHeight

            if (x > paddingLeft && x + cw > contentRight) {
                x = paddingLeft
                y += lineHeight + vSpacingPx
                lineHeight = 0
            }
            child.layout(x, y, x + cw, y + ch)
            x += cw + hSpacingPx
            lineHeight = max(lineHeight, ch)
        }
    }
}
