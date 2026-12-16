package com.local.tgphotosync

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.widget.Button
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import java.io.IOException
import java.util.concurrent.Executors

internal class LargeFileActivity : AppCompatActivity() {
    private data class Attachment(val uri: Uri, val name: String, val size: Long?)

    private val fileReader = Executors.newSingleThreadExecutor()
    private lateinit var fileStatus: TextView
    private lateinit var handoff: Button
    private var attachment: Attachment? = null
    private var checkingUri: Uri? = null
    private var request = 0
    private var manual = false

    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uri = result.data?.data
            if (manual) {
                if (uri == null) showSelection(null, R.string.large_files_read_failed) else readSelection(uri)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AdvancedToolsGate.enabled) {
            finish()
            return
        }
        Appearance.applyThemeOverlay(this)
        setContentView(R.layout.activity_large_file)
        GlassWindowHelper.enableEdgeToEdge(this)
        bindPageNavigation(R.id.btnLargeFileBack, R.id.largeFileScrollContent)
        fileStatus = findViewById(R.id.largeFileSelection)
        handoff = findViewById(R.id.btnLargeFileHandoff)
        findViewById<Button>(R.id.btnLargeFilePick).setOnClickListener {
            try {
                picker.launch(TelegramFileShare.localFilePicker())
            } catch (_: ActivityNotFoundException) {
                showSelection(null, R.string.large_files_picker_missing)
            }
        }
        handoff.setOnClickListener { chooseTelegram() }
        val methods = findViewById<RadioGroup>(R.id.largeFileMethod)
        fun select(account: Boolean) {
            manual = account
            request++
            checkingUri = null
            showSelection(null, R.string.large_files_no_file)
            findViewById<TextView>(R.id.largeFileMethodDetail).setText(
                if (account) R.string.large_files_instructions else R.string.large_files_bot_help)
            findViewById<Button>(R.id.btnLargeFilePick).isVisible = account
            fileStatus.isVisible = account
            handoff.isVisible = account
        }
        manual = savedInstanceState?.getBoolean(MANUAL) == true
        methods.check(if (manual) R.id.largeFileAccount else R.id.largeFileBot)
        select(manual)
        methods.setOnCheckedChangeListener { _, id -> select(id == R.id.largeFileAccount) }
        if (manual) savedInstanceState?.getString(SELECTED_URI)?.let { readSelection(Uri.parse(it)) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(MANUAL, manual)
        if (manual) (attachment?.uri ?: checkingUri)?.let { outState.putString(SELECTED_URI, it.toString()) }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        fileReader.shutdownNow()
        super.onDestroy()
    }

    private fun readSelection(uri: Uri) {
        val current = ++request
        checkingUri = null
        if (!TelegramFileShare.isLocalDocument(uri)) {
            showSelection(null, R.string.large_files_local_required)
            return
        }
        // Telegram directly treats any incoming URI ending in .jpg as an image.
        // A URI picked from Android's Images category contains a media ID instead of the filename.
        if (uri.toString().endsWith(".jpg", ignoreCase = true)) {
            showSelection(null, R.string.large_files_pick_jpeg)
            return
        }
        checkingUri = uri
        showSelection(null, R.string.large_files_checking)
        fileReader.execute {
            val file = readAttachment(uri)
            runOnUiThread {
                if (current == request && !isFinishing && !isDestroyed) {
                    checkingUri = null
                    showSelection(file, R.string.large_files_read_failed)
                }
            }
        }
    }

    private fun readAttachment(uri: Uri): Attachment? {
        return try {
            val mime = contentResolver.getType(uri).orEmpty()
            if (!mime.startsWith("image/") && !mime.startsWith("video/")) return null
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            contentResolver.query(uri, columns, null, null, null)
                ?.use { row ->
                    if (!row.moveToFirst()) return null
                    val name = row.getString(row.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
                        ?.takeIf(String::isNotBlank) ?: return null
                    val size = row.getColumnIndexOrThrow(OpenableColumns.SIZE)
                        .let { if (row.isNull(it)) null else row.getLong(it).takeIf { value -> value >= 0 } }
                    if (size == 0L || contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } != true) {
                        return null
                    }
                    Attachment(uri, name, size)
                }
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun showSelection(file: Attachment?, @StringRes status: Int) {
        attachment = file
        handoff.isEnabled = file != null
        fileStatus.text = when {
            file == null -> getString(status)
            file.size == null -> file.name
            else -> getString(R.string.large_files_selected, file.name, Formatter.formatFileSize(this, file.size))
        }
    }

    private fun chooseTelegram() {
        val file = attachment ?: return
        val clients = TelegramFileShare.installedClients(packageManager)
        when (clients.size) {
            0 -> fileStatus.text = getString(R.string.large_files_telegram_unavailable)
            1 -> openTelegram(clients.single(), file)
            else -> AlertDialog.Builder(this)
                .setTitle(R.string.large_files_choose_telegram)
                .setItems(clients.map { getString(it.label) }.toTypedArray()) { _, selected ->
                    openTelegram(clients[selected], file)
                }
                .setNegativeButton(R.string.cancel_action, null)
                .show()
        }
    }

    private fun openTelegram(client: TelegramFileShare.Client, file: Attachment) {
        if (!manual || !AdvancedToolsGate.enabled || attachment != file) return
        try {
            if (!TelegramFileShare.isOfficial(packageManager, client)) {
                fileStatus.setText(R.string.large_files_telegram_unavailable)
                return
            }
            startActivity(TelegramFileShare.shareIntent(client, file.uri))
            showSelection(null, R.string.large_files_handed_off)
        } catch (_: ActivityNotFoundException) {
            fileStatus.setText(R.string.large_files_telegram_unavailable)
        } catch (_: SecurityException) {
            showSelection(null, R.string.large_files_read_failed)
        }
    }

    companion object {
        private const val MANUAL = "manual_handoff"
        private const val SELECTED_URI = "large_file_uri"
        fun intent(context: Context) = Intent(context, LargeFileActivity::class.java)
    }
}
