package com.local.tgphotosync

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.view.View
import androidx.annotation.DrawableRes
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

/**
 * 轻量级实时磨砂玻璃背景模糊引擎（零外部依赖，支持离线构建）。
 *
 * 架构参考开源项目 Dimezis/BlurView (Apache License 2.0) 的降采样 + 硬件加速 RenderNode/RenderEffect 方案：
 * - Android 12+ (API 31+)：先按 1/8 尺寸降采样录制到 GPU RenderNode，再施加等比缩放的
 *   RenderEffect.createBlurEffect 并开启离屏合成层缓存（setUseCompositingLayer），
 *   相较全分辨率模糊减少约 64 倍像素与数百倍采样开销，全窗口共享单份模糊结果，滚动与侧栏滑动顺滑且低功耗。
 * - Android 8–11 (API 26–30) 或软件画布回退：降采样并执行快速分离式盒式模糊缓存，
 *   保证低版本设备同样具备真实磨砂折射效果。
 */
internal object GlassBackdropEngine {
    private const val HARDWARE_DOWNSCALE = 8
    private const val FALLBACK_DOWNSCALE = 8

    private var capturingLiveBackdrop = false

    private data class BackdropKey(@DrawableRes val resource: Int, val radius: Int)

    private class BackdropCache(
        val width: Int,
        val height: Int,
        val nightMask: Int
    ) {
        val renderNodes = HashMap<BackdropKey, Any>()
        val fallbackBitmaps = HashMap<BackdropKey, Bitmap>()
    }

    fun isCapturingLiveBackdrop(): Boolean = capturingLiveBackdrop

    fun drawWindowBackdrop(
        view: View,
        canvas: Canvas,
        windowX: Int,
        windowY: Int,
        blurRadiusPx: Float,
        @DrawableRes backdropResource: Int
    ) {
        val root = view.rootView ?: return
        val rootW = root.width
        val rootH = root.height
        if (rootW <= 0 || rootH <= 0) return

        val nightMask = view.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val cache = obtainCache(root, rootW, rootH, nightMask)
        val key = BackdropKey(backdropResource, blurRadiusPx.roundToInt().coerceIn(4, 96))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && canvas.isHardwareAccelerated) {
            Api31.drawSharedBackdrop(view.context, canvas, cache, rootW, rootH, windowX, windowY, key)
        } else {
            drawFallbackBackdrop(view.context, canvas, cache, rootW, rootH, windowX, windowY, key)
        }
    }

    private fun obtainCache(root: View, width: Int, height: Int, nightMask: Int): BackdropCache {
        val existing = root.getTag(R.id.tag_glass_backdrop_cache) as? BackdropCache
        if (existing != null && existing.width == width && existing.height == height && existing.nightMask == nightMask) {
            return existing
        }
        if (existing != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Api31.discardAll(existing.renderNodes.values)
        }
        val created = BackdropCache(width, height, nightMask)
        root.setTag(R.id.tag_glass_backdrop_cache, created)
        return created
    }

    private fun drawFallbackBackdrop(
        context: Context,
        canvas: Canvas,
        cache: BackdropCache,
        rootW: Int,
        rootH: Int,
        windowX: Int,
        windowY: Int,
        key: BackdropKey
    ) {
        val bitmap = cache.fallbackBitmaps.getOrPut(key) {
            buildBlurredBitmap(context, rootW, rootH, key)
        }
        val dst = RectF(
            -windowX.toFloat(),
            -windowY.toFloat(),
            (rootW - windowX).toFloat(),
            (rootH - windowY).toFloat()
        )
        val src = Rect(0, 0, bitmap.width, bitmap.height)
        canvas.drawBitmap(bitmap, src, dst, FALLBACK_PAINT)
    }

    private fun buildBlurredBitmap(context: Context, rootW: Int, rootH: Int, key: BackdropKey): Bitmap {
        val scaledW = (rootW / FALLBACK_DOWNSCALE).coerceAtLeast(16)
        val scaledH = (rootH / FALLBACK_DOWNSCALE).coerceAtLeast(16)
        val bitmap = Bitmap.createBitmap(scaledW, scaledH, Bitmap.Config.ARGB_8888)
        val bmpCanvas = Canvas(bitmap)
        val drawable = ContextCompat.getDrawable(context, key.resource)
        drawable?.setBounds(0, 0, scaledW, scaledH)
        drawable?.draw(bmpCanvas)

        val blurRadius = (key.radius / FALLBACK_DOWNSCALE).coerceIn(2, 14)
        fastBoxBlur(bitmap, blurRadius)
        fastBoxBlur(bitmap, blurRadius)
        return bitmap
    }

    private fun fastBoxBlur(bitmap: Bitmap, radius: Int) {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 1 || h <= 1 || radius < 1) return
        val pixels = IntArray(w * h)
        val temp = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val div = radius * 2 + 1
        for (y in 0 until h) {
            val rowOffset = y * w
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (i in -radius..radius) {
                val p = pixels[rowOffset + i.coerceIn(0, w - 1)]
                rSum += (p ushr 16) and 0xFF
                gSum += (p ushr 8) and 0xFF
                bSum += p and 0xFF
            }
            for (x in 0 until w) {
                temp[rowOffset + x] = (0xFF shl 24) or ((rSum / div) shl 16) or ((gSum / div) shl 8) or (bSum / div)
                val outIdx = (x - radius).coerceIn(0, w - 1)
                val inIdx = (x + radius + 1).coerceIn(0, w - 1)
                val pOut = pixels[rowOffset + outIdx]
                val pIn = pixels[rowOffset + inIdx]
                rSum += ((pIn ushr 16) and 0xFF) - ((pOut ushr 16) and 0xFF)
                gSum += ((pIn ushr 8) and 0xFF) - ((pOut ushr 8) and 0xFF)
                bSum += (pIn and 0xFF) - (pOut and 0xFF)
            }
        }
        for (x in 0 until w) {
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (i in -radius..radius) {
                val p = temp[i.coerceIn(0, h - 1) * w + x]
                rSum += (p ushr 16) and 0xFF
                gSum += (p ushr 8) and 0xFF
                bSum += p and 0xFF
            }
            for (y in 0 until h) {
                pixels[y * w + x] = (0xFF shl 24) or ((rSum / div) shl 16) or ((gSum / div) shl 8) or (bSum / div)
                val outIdx = (y - radius).coerceIn(0, h - 1)
                val inIdx = (y + radius + 1).coerceIn(0, h - 1)
                val pOut = temp[outIdx * w + x]
                val pIn = temp[inIdx * w + x]
                rSum += ((pIn ushr 16) and 0xFF) - ((pOut ushr 16) and 0xFF)
                gSum += ((pIn ushr 8) and 0xFF) - ((pOut ushr 8) and 0xFF)
                bSum += (pIn and 0xFF) - (pOut and 0xFF)
            }
        }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
    }

    /**
     * 用于侧边栏等覆盖主内容层的降采样实时模糊捕获器（仅对同级主内容视图进行离屏 RenderNode 模糊）。
     */
    internal class LiveBackdropCapturer {
        private var nodeHolder: Any? = null
        private var lastW = 0
        private var lastH = 0
        private var lastRadius = 0
        private var dirty = true

        fun markDirty() {
            dirty = true
        }

        fun release() {
            val existing = nodeHolder
            nodeHolder = null
            dirty = true
            if (existing != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Api31.discardSingle(existing)
            }
        }

        fun drawLiveBackdrop(
            target: View,
            source: View,
            canvas: Canvas,
            targetWindowX: Int,
            targetWindowY: Int,
            blurRadiusPx: Float
        ): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !canvas.isHardwareAccelerated || capturingLiveBackdrop) {
                return false
            }
            val srcW = source.width
            val srcH = source.height
            if (srcW <= 0 || srcH <= 0) return false

            val scaledW = (srcW / HARDWARE_DOWNSCALE).coerceAtLeast(16)
            val scaledH = (srcH / HARDWARE_DOWNSCALE).coerceAtLeast(16)
            val scaledRadius = (blurRadiusPx / HARDWARE_DOWNSCALE).coerceIn(2f, 24f)
            val radiusKey = (scaledRadius * 10f).roundToInt()

            val node = Api31.ensureLiveNode(nodeHolder, scaledW, scaledH, scaledRadius)
            val sizeChanged = scaledW != lastW || scaledH != lastH || radiusKey != lastRadius
            nodeHolder = node

            if (dirty || sizeChanged || !Api31.hasDisplayList(node)) {
                capturingLiveBackdrop = true
                try {
                    Api31.recordLiveBackdrop(target.context, source, node, srcW, srcH, scaledW, scaledH)
                    lastW = scaledW
                    lastH = scaledH
                    lastRadius = radiusKey
                    dirty = false
                } finally {
                    capturingLiveBackdrop = false
                }
            }

            val srcLoc = IntArray(2)
            source.getLocationInWindow(srcLoc)
            canvas.save()
            canvas.translate((srcLoc[0] - targetWindowX).toFloat(), (srcLoc[1] - targetWindowY).toFloat())
            canvas.scale(srcW.toFloat() / scaledW.toFloat(), srcH.toFloat() / scaledH.toFloat())
            Api31.drawNode(canvas, node)
            canvas.restore()
            return true
        }
    }

    private val FALLBACK_PAINT = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    @RequiresApi(Build.VERSION_CODES.S)
    private object Api31 {
        fun drawSharedBackdrop(
            context: Context,
            canvas: Canvas,
            cache: BackdropCache,
            rootW: Int,
            rootH: Int,
            windowX: Int,
            windowY: Int,
            key: BackdropKey
        ) {
            val scaledW = (rootW / HARDWARE_DOWNSCALE).coerceAtLeast(16)
            val scaledH = (rootH / HARDWARE_DOWNSCALE).coerceAtLeast(16)
            val scaledRadius = (key.radius.toFloat() / HARDWARE_DOWNSCALE).coerceIn(2f, 24f)

            val node = cache.renderNodes.getOrPut(key) {
                createBackdropNode(scaledW, scaledH, scaledRadius)
            } as RenderNode
            if (!node.hasDisplayList()) {
                recordWindowDrawable(context, node, scaledW, scaledH, key.resource)
            }
            canvas.save()
            canvas.translate(-windowX.toFloat(), -windowY.toFloat())
            canvas.scale(rootW.toFloat() / scaledW.toFloat(), rootH.toFloat() / scaledH.toFloat())
            canvas.drawRenderNode(node)
            canvas.restore()
        }

        private fun createBackdropNode(
            scaledW: Int,
            scaledH: Int,
            scaledRadiusPx: Float
        ): RenderNode {
            val node = RenderNode("GlassWindowBackdrop")
            node.setPosition(0, 0, scaledW, scaledH)
            node.setUseCompositingLayer(true, null)
            node.setRenderEffect(
                RenderEffect.createBlurEffect(scaledRadiusPx, scaledRadiusPx, Shader.TileMode.CLAMP)
            )
            return node
        }

        private fun recordWindowDrawable(
            context: Context, node: RenderNode, scaledW: Int, scaledH: Int, @DrawableRes resource: Int
        ) {
            val rec = node.beginRecording(scaledW, scaledH)
            try {
                val drawable = ContextCompat.getDrawable(context, resource)
                drawable?.setBounds(0, 0, scaledW, scaledH)
                drawable?.draw(rec)
            } finally {
                node.endRecording()
            }
        }

        fun ensureLiveNode(existing: Any?, scaledW: Int, scaledH: Int, scaledRadiusPx: Float): RenderNode {
            val node = (existing as? RenderNode) ?: RenderNode("GlassLiveBackdrop")
            node.setPosition(0, 0, scaledW, scaledH)
            node.setUseCompositingLayer(true, null)
            node.setRenderEffect(
                RenderEffect.createBlurEffect(scaledRadiusPx, scaledRadiusPx, Shader.TileMode.CLAMP)
            )
            return node
        }

        fun hasDisplayList(node: RenderNode): Boolean = node.hasDisplayList()

        fun recordLiveBackdrop(
            context: Context,
            source: View,
            node: RenderNode,
            srcW: Int,
            srcH: Int,
            scaledW: Int,
            scaledH: Int
        ) {
            val rec = node.beginRecording(scaledW, scaledH)
            try {
                val drawable = ContextCompat.getDrawable(context, R.drawable.main_flag_background)
                drawable?.setBounds(0, 0, scaledW, scaledH)
                drawable?.draw(rec)
                rec.scale(scaledW.toFloat() / srcW.toFloat(), scaledH.toFloat() / srcH.toFloat())
                source.draw(rec)
            } finally {
                node.endRecording()
            }
        }

        fun drawNode(canvas: Canvas, node: RenderNode) {
            canvas.drawRenderNode(node)
        }

        fun discardAll(nodes: Collection<Any>) {
            for (item in nodes) {
                (item as? RenderNode)?.discardDisplayList()
            }
        }

        fun discardSingle(node: Any) {
            (node as? RenderNode)?.discardDisplayList()
        }
    }
}
