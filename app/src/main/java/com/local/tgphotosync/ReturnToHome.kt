package com.local.tgphotosync

import android.app.Activity
import android.content.Intent
import android.view.View
import android.widget.Button
import androidx.annotation.IdRes
import androidx.appcompat.app.AppCompatActivity

internal fun AppCompatActivity.bindPageNavigation(@IdRes backButton: Int, @IdRes scrollContent: Int) {
    findViewById<Button>(backButton).apply {
        setText(R.string.nav_return_up)
        setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_nav_back, 0, 0, 0)
        compoundDrawablePadding = (4f * resources.displayMetrics.density).toInt()
        setOnClickListener {
            if (isTaskRoot) returnToHome() else onBackPressedDispatcher.onBackPressed()
        }
    }
    findViewById<View>(R.id.btnReturnHome)?.setOnClickListener {
        GlassWindowHelper.tapFeedback(it)
        returnToHome()
    }
    GlassWindowHelper.applyScrollInsets(findViewById(scrollContent))
}

internal fun Activity.returnToHome() {
    startActivity(
        Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_OPEN_HOME, true)
    )
    finish()
}
