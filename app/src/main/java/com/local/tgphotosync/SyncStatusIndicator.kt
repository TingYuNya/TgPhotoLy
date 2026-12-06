package com.local.tgphotosync

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.util.AttributeSet
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import androidx.appcompat.widget.AppCompatImageView

internal class SyncStatusIndicator @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {
    private var running = false
    private var spin: ObjectAnimator? = null

    init {
        setImageResource(R.drawable.ic_sync_pause)
    }

    fun setRunning(running: Boolean) {
        if (this.running == running) return
        this.running = running
        stopMotion()
        setImageResource(if (running) R.drawable.ic_record_refresh else R.drawable.ic_sync_pause)
        if (!canAnimate()) return
        if (running) {
            startSpin()
        } else {
            scaleX = 0.75f
            scaleY = 0.75f
            animate().scaleX(1f).scaleY(1f)
                .setDuration(220L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible && running && canAnimate()) startSpin()
        if (!isVisible) stopMotion()
    }

    override fun onDetachedFromWindow() {
        stopMotion()
        super.onDetachedFromWindow()
    }

    private fun canAnimate(): Boolean =
        isAttachedToWindow && isShown && windowVisibility == VISIBLE && ValueAnimator.areAnimatorsEnabled()

    private fun startSpin() {
        if (spin != null) return
        spin = ObjectAnimator.ofFloat(this, ROTATION, 0f, 360f).apply {
            duration = 1_150L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            start()
        }
    }

    private fun stopMotion() {
        spin?.cancel()
        spin = null
        animate().cancel()
        rotation = 0f
        scaleX = 1f
        scaleY = 1f
    }
}
