package com.local.tgphotosync

import android.os.Bundle
import android.view.MotionEvent
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import java.util.concurrent.Executors

internal class CustomizeActivity : AppCompatActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var nickname: EditText
    private lateinit var options: List<RadioButton>
    private lateinit var previewName: TextView
    private lateinit var previewIcon: ImageView
    private lateinit var nameError: TextView
    private lateinit var status: TextView
    private lateinit var applyButton: Button
    private lateinit var pinHere: Button
    private lateinit var resetButton: Button
    private var iconIndex = 0
    private var applying = false
    private var ready = false
    private var pinned: Pair<String, Int>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Appearance.applyThemeOverlay(this)
        setContentView(R.layout.activity_customize)
        GlassWindowHelper.enableEdgeToEdge(this)
        bindPageNavigation(R.id.customizeHome, R.id.customizeContent)
        nickname = findViewById(R.id.customizeNickname)
        previewName = findViewById(R.id.customizePreviewName)
        previewIcon = findViewById(R.id.customizePreviewIcon)
        nameError = findViewById(R.id.customizeNameError)
        status = findViewById(R.id.customizeStatus)
        applyButton = findViewById(R.id.customizeApply)
        pinHere = findViewById(R.id.customizePinHere)
        resetButton = findViewById(R.id.customizeReset)
        val group = findViewById<RadioGroup>(R.id.customizeIcons)
        options = listOf(R.id.customizeIconDefault, R.id.customizeIconBlue, R.id.customizeIconPink)
            .map { findViewById<RadioButton>(it) }
        val size = resources.getDimensionPixelSize(R.dimen.ui_touch_target)
        options.forEachIndexed { index, option ->
            val icon = AppCompatResources.getDrawable(this, HomeAppearance.icons[index])
            icon?.setBounds(0, 0, size, size)
            option.setCompoundDrawablesRelative(null, icon, null, null)
        }
        group.setOnCheckedChangeListener { _, selected ->
            val index = options.indexOfFirst { it.id == selected }
            if (index >= 0) {
                iconIndex = index
                refreshPreview()
            }
        }
        nickname.doAfterTextChanged { refreshPreview() }
        resetButton.setOnClickListener {
            nickname.setText("")
            group.check(options.first().id)
        }
        applyButton.setOnClickListener { applyShortcut() }
        pinHere.setOnClickListener { applyShortcut(pinOnCurrentLauncher = true) }
        if (savedInstanceState?.containsKey("nickname") == true) {
            pinned = savedInstanceState.getString("pinnedName")?.let { it to savedInstanceState.getInt("pinnedIcon") }
            showDraft(savedInstanceState.getString("nickname").orEmpty(), savedInstanceState.getInt("icon"))
        } else {
            setEditingEnabled(false)
            status.renderFieldFeedback(getString(R.string.customize_loading))
            val context = applicationContext
            worker.execute {
                val saved = HomeAppearance.load(context)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    pinned = saved
                    showDraft(saved?.first.orEmpty(), saved?.second ?: 0)
                }
            }
        }
    }

    private fun showDraft(name: String, icon: Int) {
        ready = true
        setEditingEnabled(true)
        nickname.setText(name)
        findViewById<RadioGroup>(R.id.customizeIcons).check(options[icon.coerceIn(options.indices)].id)
        refreshPreview()
    }

    private fun refreshPreview() {
        val value = nickname.text.toString()
        val error = HomeAppearance.nameError(this, value)
        previewName.text = HomeAppearance.label(if (error == null) value else "")
        previewIcon.setImageResource(HomeAppearance.icons[iconIndex])
        options.forEachIndexed { index, option -> option.isSelected = index == iconIndex }
        nickname.showFieldCheck(value.isNotBlank() && error == null)
        nameError.renderFieldFeedback(error, FieldFeedback.ERROR)
        status.renderFieldFeedback(null)
        applyButton.isEnabled = ready && !applying && error == null
        pinHere.isVisible = pinned == (value.trim(' ') to iconIndex)
    }

    private fun applyShortcut(pinOnCurrentLauncher: Boolean = false) {
        if (!ready || applying) return
        val value = nickname.text.toString()
        val icon = iconIndex
        if (HomeAppearance.nameError(this, value) != null) return
        applying = true
        setEditingEnabled(false)
        val context = applicationContext
        worker.execute {
            val result = HomeAppearance.apply(context, value, icon, pinOnCurrentLauncher)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                applying = false
                setEditingEnabled(true)
                if (result == HomeAppearance.Result.UPDATED) pinned = value.trim(' ') to icon
                refreshPreview()
                val (message, tone) = when (result) {
                    HomeAppearance.Result.REQUESTED -> R.string.customize_requested to FieldFeedback.INFO
                    HomeAppearance.Result.UPDATED -> R.string.customize_updated to FieldFeedback.SUCCESS
                    HomeAppearance.Result.UNSUPPORTED -> R.string.customize_unsupported to FieldFeedback.ERROR
                    HomeAppearance.Result.FAILED -> R.string.customize_failed to FieldFeedback.ERROR
                }
                status.renderFieldFeedback(getString(message), tone)
            }
        }
    }

    private fun setEditingEnabled(enabled: Boolean) {
        nickname.isEnabled = enabled
        options.forEach { it.isEnabled = enabled }
        applyButton.isEnabled = enabled
        pinHere.isEnabled = enabled
        resetButton.isEnabled = enabled
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (ready) {
            outState.putString("nickname", nickname.text.toString())
            outState.putInt("icon", iconIndex)
            pinned?.let {
                outState.putString("pinnedName", it.first)
                outState.putInt("pinnedIcon", it.second)
            }
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        GlassWindowHelper.dismissKeyboardOnOutsideTap(this, event)
        return super.dispatchTouchEvent(event)
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }
}
