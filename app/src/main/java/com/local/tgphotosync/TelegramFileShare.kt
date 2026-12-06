package com.local.tgphotosync

import android.content.ClipData
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.annotation.StringRes
import java.security.MessageDigest

internal object TelegramFileShare {
    enum class Client(val packageName: String, @StringRes val label: Int) {
        PLAY("org.telegram.messenger", R.string.large_files_telegram_play),
        DIRECT("org.telegram.messenger.web", R.string.large_files_telegram_direct)
    }

    // Telegram publishes the Play and direct APK certificates at telegram.org/.well-known/assetlinks.json.
    private val certificate = "49c1522548ebacd46ce322b6fd47f6092bb745d0f88082145caf35e14dcc38e1"
        .chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    fun localFilePicker() = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "*/*"
        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
        putExtra(Intent.EXTRA_LOCAL_ONLY, true)
    }

    fun isLocalDocument(uri: Uri): Boolean = uri.scheme == ContentResolver.SCHEME_CONTENT &&
        uri.authority in setOf("com.android.externalstorage.documents",
            "com.android.providers.media.documents", "com.android.providers.downloads.documents")

    fun installedClients(pm: PackageManager): List<Client> = Client.entries.filter { isOfficial(pm, it) }

    @Suppress("DEPRECATION")
    fun isOfficial(pm: PackageManager, client: Client): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.hasSigningCertificate(client.packageName, certificate, PackageManager.CERT_INPUT_SHA256)
        } else {
            pm.getPackageInfo(client.packageName, PackageManager.GET_SIGNATURES).signatures
                ?.singleOrNull()?.let { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()) }
                ?.contentEquals(certificate) == true
        }
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    fun shareIntent(client: Client, uri: Uri): Intent = Intent(Intent.ACTION_SEND).apply {
        setPackage(client.packageName)
        // Telegram uses the intent MIME type to select its document sending path.
        type = "application/octet-stream"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(null, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
