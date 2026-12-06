package com.local.tgphotosync

import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible

internal enum class FieldFeedback { INFO, ERROR, SUCCESS }

internal fun TextView.renderFieldFeedback(message: CharSequence?, tone: FieldFeedback = FieldFeedback.INFO) {
    val content = message ?: ""
    if (text != content) text = content
    val visible = !message.isNullOrEmpty()
    isVisible = visible
    setTextColor(ContextCompat.getColor(context, when (tone) {
        FieldFeedback.INFO -> R.color.app_muted
        FieldFeedback.ERROR -> R.color.app_danger
        FieldFeedback.SUCCESS -> R.color.field_success
    }))
    showFieldCheck(visible && tone == FieldFeedback.SUCCESS)
}

internal fun TextView.showFieldCheck(verified: Boolean) {
    if ((getTag(R.id.tag_field_check) == true) == verified) return
    setTag(R.id.tag_field_check, verified)
    val (_, top, end, bottom) = compoundDrawablesRelative
    val check = if (verified) ContextCompat.getDrawable(context, R.drawable.ic_field_check) else null
    compoundDrawablePadding = (6f * resources.displayMetrics.density).toInt()
    setCompoundDrawablesRelativeWithIntrinsicBounds(check, top, end, bottom)
    ViewCompat.setStateDescription(this, if (verified) context.getString(R.string.field_check_passed) else null)
}
