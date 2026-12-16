package com.local.tgphotosync

import android.content.Context
import android.os.CancellationSignal

internal object ReceiptDiagnostics {
    private val scopeOrder = listOf(LogMediaScope.REALTIME, LogMediaScope.HISTORY, LogMediaScope.LEGACY)

    fun pendingScopes(context: Context, signal: CancellationSignal? = null): List<LogMediaScope> =
        SyncDbHelper.withDb(context) { helper ->
            val scopes = buildSet {
                helper.readableDatabase.rawQuery(
                    "SELECT DISTINCT log_scope FROM pending_delivery", null, signal
                ).use { cursor ->
                    while (cursor.moveToNext()) add(LogMediaScope.fromStored(cursor.getString(0)))
                }
            }
            scopeOrder.filter { it in scopes }
        }
}
