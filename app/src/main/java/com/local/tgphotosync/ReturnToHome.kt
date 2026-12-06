package com.local.tgphotosync

import android.app.Activity
import android.content.Intent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import androidx.annotation.IdRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isInvisible
import androidx.core.view.updateLayoutParams

internal fun AppCompatActivity.bindPageNavigation(@IdRes backButton: Int, @IdRes scrollContent: Int) {
    findViewById<Button>(backButton).apply {
        setText(R.string.nav_return_up)
        setOnClickListener {
            if (isTaskRoot) returnToHome() else onBackPressedDispatcher.onBackPressed()
        }
    }
    val parent = findViewById<FrameLayout>(android.R.id.content)
    val fish = layoutInflater.inflate(R.layout.floating_navigation, parent, false)
    val parameters = fish.layoutParams as FrameLayout.LayoutParams
    val bottom = parameters.bottomMargin
    val end = parameters.marginEnd
    val clearance = parameters.height + bottom + resources.getDimensionPixelSize(R.dimen.ui_space_8)
    GlassWindowHelper.applyScrollInsets(findViewById<View>(scrollContent), floatingClearance = clearance)
    fish.contentDescription = getString(R.string.nav_return_home)
    fish.setOnClickListener {
        GlassWindowHelper.tapFeedback(it)
        returnToHome()
    }
    parent.addView(fish)
    ViewCompat.setOnApplyWindowInsetsListener(fish) { view, insets ->
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        view.updateLayoutParams<FrameLayout.LayoutParams> {
            bottomMargin = bottom + bars.bottom
            marginEnd = end + if (view.layoutDirection == View.LAYOUT_DIRECTION_RTL) bars.left else bars.right
        }
        view.isInvisible = insets.isVisible(WindowInsetsCompat.Type.ime())
        insets
    }
    ViewCompat.requestApplyInsets(fish)
}

internal fun Activity.returnToHome() {
    startActivity(
        Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_OPEN_HOME, true)
    )
    finish()
}
