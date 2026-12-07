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

package com.local.tgphotosync

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection

/** 共享有界后台线程池，用于异步断开阻塞中的 HTTPS 连接，避免取消操作无界创建裸线程。 */
internal object NetworkCancelExecutor {
    private const val MAX_THREADS = 4
    private const val MAX_QUEUED = 64
    private val nextThreadId = AtomicInteger(1)

    private val executor = ThreadPoolExecutor(
        MAX_THREADS,
        MAX_THREADS,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(MAX_QUEUED),
        ThreadFactory { runnable ->
            Thread(runnable, "tg-net-cancel-${nextThreadId.getAndIncrement()}").apply {
                isDaemon = true
            }
        },
        ThreadPoolExecutor.DiscardOldestPolicy()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    fun disconnect(connection: HttpsURLConnection?) {
        if (connection == null) return
        executor.execute {
            try {
                connection.disconnect()
            } catch (_: RuntimeException) {
                // 异步关闭连接时忽略底层异常，防止中断清理线程。
            }
        }
    }
}
