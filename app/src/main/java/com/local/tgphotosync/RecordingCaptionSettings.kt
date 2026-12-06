package com.local.tgphotosync

import android.content.Context
import android.widget.Toast
import androidx.appcompat.app.AlertDialog

internal object RecordingCaptionSettings {
    private const val INCLUDE_CALL_PARTICIPANT = "caption_include_call_participant"

    fun includesCallParticipant(context: Context): Boolean =
        RecordingSettings.prefs(context).getBoolean(INCLUDE_CALL_PARTICIPANT, false)

    fun save(context: Context, enabled: Boolean): Boolean =
        RecordingSettings.prefs(context).edit().putBoolean(INCLUDE_CALL_PARTICIPANT, enabled).commit()

    fun show(context: Context) {
        val enabled = includesCallParticipant(context)
        val message = context.getString(if (enabled) R.string.recording_caption_enabled else R.string.recording_caption_disabled) +
            "\n\n" + context.getString(R.string.recording_caption_privacy)
        AlertDialog.Builder(context).setTitle(R.string.recording_caption_settings_title)
            .setMessage(message).setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(if (enabled) R.string.recording_caption_disable else R.string.recording_caption_enable) { _, _ ->
                if (!save(context, !enabled)) {
                    Toast.makeText(context, R.string.recording_caption_save_failed, Toast.LENGTH_LONG).show()
                }
            }.show()
    }
}
