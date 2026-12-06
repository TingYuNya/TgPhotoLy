package com.local.tgphotosync

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.Button
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** 壁纸上方的独立光层。静态底图、按钮与文字可复用各自的显示列表。 */
internal class AuroraGlowView(context: Context) : View(context) {
    private val power = context.getSystemService(PowerManager::class.java)
    private val strength = if (Appearance.current(context) == Appearance.FLAG) 225 else 84
    private val cyan = light(R.color.aurora_cyan)
    private val rose = light(R.color.aurora_rose)
    private val pearl = light(R.color.aurora_pearl)
    private var phase = 0.0
    private var lastFrame = 0L
    private var durationScale = 1f
    private var playing = false
    private val litButtons = ArrayList<Button>()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun lightButton(button: Button?) {
        if (button == null) return
        button.foreground = ButtonGlint()
        litButtons.add(button)
    }

    private fun light(resource: Int): Paint {
        val color = ContextCompat.getColor(context, resource)
        return Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
            shader = RadialGradient(0f, 0f, 1f,
                intArrayOf(color, ColorUtils.setAlphaComponent(color, 59), ColorUtils.setAlphaComponent(color, 0)),
                floatArrayOf(0f, 0.51f, 1f), Shader.TileMode.CLAMP)
            alpha = strength
        }
    }

    private val frame = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            phase = (phase + (now - lastFrame) / (16_000.0 * durationScale)) % 1.0
            lastFrame = now
            val level = (phase * 10_000).toInt()
            for (button in litButtons) {
                if (button.isShown && button.isEnabled) button.foreground.level = level
            }
            invalidate()
            postOnAnimationDelayed(this, 60L)
        }
    }
    private val motionSetting = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = updateMotion()
    }
    private val powerState = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = updateMotion()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        context.contentResolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, motionSetting)
        val filter = IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED).apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(context, powerState, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        updateMotion()
    }

    override fun onDetachedFromWindow() {
        context.contentResolver.unregisterContentObserver(motionSetting)
        context.unregisterReceiver(powerState)
        playing = false
        removeCallbacks(frame)
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        updateMotion()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        updateMotion()
    }

    private fun updateMotion() {
        if (!isAttachedToWindow) return
        durationScale = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        val play = durationScale > 0 && ValueAnimator.areAnimatorsEnabled() && isShown &&
            windowVisibility == VISIBLE && hasWindowFocus() && power.isInteractive && !power.isPowerSaveMode
        if (play == playing) return
        playing = play
        if (play) {
            lastFrame = SystemClock.uptimeMillis()
            postOnAnimation(frame)
        } else {
            removeCallbacks(frame)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val angle = phase * 2 * PI
        val x = sin(angle).toFloat()
        val y = cos(angle).toFloat()
        val w = width.toFloat()
        val h = height.toFloat()
        fun pool(paint: Paint, cx: Float, cy: Float, rx: Float, ry: Float) {
            val saved = canvas.save()
            canvas.translate(w * cx, h * cy)
            canvas.scale(w * rx, h * ry)
            canvas.drawCircle(0f, 0f, 1f, paint)
            canvas.restoreToCount(saved)
        }
        pool(cyan, 0.10f + 0.24f * x, 0.20f + 0.13f * y, 0.73f, 0.37f)
        pool(rose, 0.80f - 0.24f * x, 0.63f - 0.18f * y, 0.69f, 0.35f)
        pool(pearl, 0.44f - 0.22f * y, 0.43f + 0.16f * x, 0.43f, 0.22f)
    }

    /** 窄光斑沿按钮上缘移动，始终给中央文字留出空间。 */
    private class ButtonGlint : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(0f, 0f, 1f, 0xE8FFFFFF.toInt(), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        }
        private var lit = true

        override fun draw(canvas: Canvas) {
            if (!lit || bounds.isEmpty) return
            val w = bounds.width()
            val h = bounds.height()
            val x = (0.5f + 0.25f * sin(level * 2.0 * PI / 10_000).toFloat()) * w
            val save = canvas.save()
            canvas.translate(bounds.left + x, bounds.top + h * 0.14f)
            canvas.scale(w * 0.235f, h * 0.14f)
            canvas.drawCircle(0f, 0f, 1f, paint)
            canvas.restoreToCount(save)
        }

        override fun isStateful() = true
        override fun onStateChange(state: IntArray): Boolean {
            val show = android.R.attr.state_enabled in state && android.R.attr.state_pressed !in state
            if (lit == show) return false
            lit = show
            invalidateSelf()
            return true
        }

        override fun onLevelChange(level: Int): Boolean {
            invalidateSelf()
            return true
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
        @Deprecated("Android 使用画布透明合成")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
