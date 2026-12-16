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
package com.local.tgphotosync

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 共享的有界守护线程池，用于在取消或超时时非阻塞地断开底层网络连接。
 * 避免每次取消都新建无界非守护线程，并吸收断开过程中的运行时异常。
 */
internal object NetworkCancelExecutor {
    private val threadIndex = AtomicInteger(0)

    private val executor = ThreadPoolExecutor(
        4,
        4,
        15L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(64),
        ThreadFactory { runnable ->
            Thread(runnable, "TgPhotoLy-net-cancel-${threadIndex.incrementAndGet()}").apply {
                isDaemon = true
            }
        },
        ThreadPoolExecutor.DiscardOldestPolicy()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    fun executeDisconnect(task: Runnable) {
        runCatching {
            executor.execute {
                runCatching { task.run() }
            }
        }
    }
}
