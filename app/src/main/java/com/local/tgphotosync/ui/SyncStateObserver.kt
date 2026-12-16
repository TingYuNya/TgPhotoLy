/*
 * Copyright (C) 2026 TingYuNya
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.local.tgphotosync.ui

import android.os.Handler
import android.os.Looper
import com.local.tgphotosync.SyncService
import com.local.tgphotosync.SyncSnapshot

/**
 * Event-driven sync state observer replacing MainActivity's unconditional 500ms polling loop.
 * - Subscribes to SyncService.addSnapshotListener for immediate push updates on MainLooper.
 * - Runs a lightweight 1,000ms timer tick ONLY while sync is active and Home is visible
 *   (to advance the elapsed HH:MM:SS timer and live session counts), stopping immediately when idle
 *   or when the user navigates away from Home.
 */
internal class SyncStateObserver(
    private val isHomeVisible: () -> Boolean,
    private val onStateChanged: (SyncSnapshot) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var started = false
    private var ticking = false

    private val listener = SyncService.Companion.SnapshotListener { snapshot ->
        if (!started) return@SnapshotListener
        onStateChanged(snapshot)
        syncTicker(snapshot)
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (!started) {
                ticking = false
                return
            }
            val current = SyncService.snapshot
            onStateChanged(current)
            if (shouldTick(current)) {
                handler.postDelayed(this, ACTIVE_TICK_MS)
            } else {
                ticking = false
            }
        }
    }

    fun start() {
        if (started) return
        started = true
        SyncService.addSnapshotListener(listener)
    }

    fun notifyLocalChange() {
        if (!started) return
        val current = SyncService.snapshot
        onStateChanged(current)
        syncTicker(current)
    }

    fun stop() {
        if (!started) return
        started = false
        ticking = false
        SyncService.removeSnapshotListener(listener)
        handler.removeCallbacks(ticker)
    }

    private fun shouldTick(snapshot: SyncSnapshot): Boolean =
        snapshot.running && isHomeVisible()

    private fun syncTicker(snapshot: SyncSnapshot) {
        val wantTick = shouldTick(snapshot)
        if (wantTick && !ticking) {
            ticking = true
            handler.postDelayed(ticker, ACTIVE_TICK_MS)
        } else if (!wantTick && ticking) {
            ticking = false
            handler.removeCallbacks(ticker)
        }
    }

    private companion object {
        const val ACTIVE_TICK_MS = 1_000L
    }
}
