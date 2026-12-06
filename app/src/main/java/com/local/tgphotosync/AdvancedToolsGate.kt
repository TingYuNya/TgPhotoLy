package com.local.tgphotosync

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/** An explicit local opt-in, deliberately forgotten on process exit. */
internal object AdvancedToolsGate {
    var enabled = false
        private set

    fun open(activity: AppCompatActivity, action: () -> Unit) {
        if (enabled) {
            action()
            return
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.dev_gate_title)
            .setMessage(R.string.dev_gate_body)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.dev_gate_confirm) { _, _ ->
                enabled = true
                action()
            }.show()
    }

    fun lock() { enabled = false }
}
