/*
 * Copyright 2026 TingYuNya
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.local.tgphotosync.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.local.tgphotosync.HomeRecordingSync
import com.local.tgphotosync.SyncService
import com.local.tgphotosync.SyncSnapshot

/**
 * L-3: Event-driven sync state observer replacing MainActivity's unconditional 500ms polling loop.
 * - Subscribes to SyncService.addSnapshotListener for immediate push updates on MainLooper.
 * - Runs a lightweight 1,000ms timer tick ONLY while album sync or live recording sync is active
 *   (to advance the elapsed HH:MM:SS timer and live session counts), stopping immediately when idle.
 */
internal class SyncStateObserver(
    private val context: Context,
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
        val current = SyncService.snapshot
        onStateChanged(current)
        syncTicker(current)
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
        snapshot.running || HomeRecordingSync.isActive(context)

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
