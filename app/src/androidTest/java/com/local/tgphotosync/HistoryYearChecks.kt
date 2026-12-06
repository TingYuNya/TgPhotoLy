package com.local.tgphotosync

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

private fun testChannel(id: Long) = RealtimeTarget(id, RealtimeTargetKind.CHANNEL, "离线测试", null)

internal fun checkHistoryRoutes(context: Context) {
    val token = "1:" + UUID.randomUUID()
    val prefs = context.getSharedPreferences(SyncConfig.PREFS_NAME, Context.MODE_PRIVATE)
    check(prefs.edit().putString(SyncConfig.KEY_TOKEN, token)
        .putString(SyncConfig.KEY_CHANNEL_MAP, "default=-10010101").commit())
    fun history() = SyncMode.HISTORY_ONLY.startupConfig(context, restoring = true)
    check(runCatching { history() }.exceptionOrNull() is IllegalArgumentException)
    check(prefs.edit().putString(SyncConfig.KEY_CHANNEL_MAP, "2025=-10010102\ndefault=-10010101").commit())
    check(history().historyTarget(2024) == null && history().historyTarget(2025) == "-10010102")
    val fallback = testChannel(-10010101)
    val options = ForwardingOptions(ForwardingMode.BY_YEAR, mapOf("default" to fallback), fallback)
    check(ForwardingRoutes.save(context, options, token))
    check(runCatching { history() }.exceptionOrNull() is IllegalArgumentException)
    check(RealtimeSyncSettings.verifiedHistoryForRealtime(context).channels["default"] == fallback.chatId.toString())
    check(ForwardingRoutes.save(context, options.copy(years = emptyMap()), token))
    check(runCatching { history() }.exceptionOrNull() is IllegalArgumentException)
    check(ForwardingRoutes.load(context)?.years?.isEmpty() == true)
    check(ForwardingRoutes.save(context, options.copy(mode = ForwardingMode.UNIFIED), token))
    check(history().historyTarget(2024) == fallback.chatId.toString())
}

/** 宿主在断网的预览模拟器中隔离偏好和数据库，预置四个带指定保存年份的合成媒体。 */
internal fun checkHistoryTransfers(test: Instrumentation, prefix: String, output: Bundle) {
    val ctx = test.targetContext
    check(Build.HARDWARE == "ranchu" && ctx.packageName == "com.local.tgphotosync.preview")
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    val token = ForwardingRoutes.historyBotToken(ctx)
    check(token.contains("OnlyForOfflineFixture") && prefix.matches(Regex("tg-year-qa-[a-f0-9]{12}")))
    val years = 2001..2004
    val names = years.associateWith { "$prefix-$it." + if (it == 2002) "mp4" else "jpg" }
    val rules = SyncRules(includePhotos = false, includeVideos = false, includeLocation = false,
        includeSource = false, yearMedia = years.associateWith { "all" })
    check(SyncRulesStore.saveIfUnchanged(ctx, SyncRulesStore.load(ctx), rules))
    val uploads = CopyOnWriteArrayList<Pair<String, String>>()
    val dividers = CopyOnWriteArrayList<String>()
    interceptOfflineTelegram { url, _, body ->
        val wire = body.toString("ISO-8859-1")
        when (url.path.substringAfterLast('/')) {
            "sendMessage" -> dividers.add(wire.substringAfter("chat_id=").substringBefore('&'))
            "sendDocument" -> uploads.add(wire.substringAfter("filename=\"").substringBefore('"') to
                wire.substringAfter("name=\"chat_id\"\r\n\r\n").substringBefore("\r\n"))
            else -> error("历史同步使用了意外的请求类型")
        }
    }
    val a = testChannel(-10010101)
    val b = testChannel(-10010102)
    val other = testChannel(-10010103)
    val listed = ForwardingOptions(ForwardingMode.BY_YEAR,
        mapOf("2001" to a, "2003" to b, "default" to other), other)

    fun runPass(options: ForwardingOptions, expected: Map<Int, RealtimeTarget>, total: Int?) {
        check(ForwardingRoutes.save(ctx, options, token))
        uploads.clear()
        dividers.clear()
        val serviceClass = SyncService::class.java
        val queue = serviceClass.getDeclaredField("queue").apply { isAccessible = true }.get(null) as ExecutorService
        val release = CountDownLatch(1)
        queue.submit { check(release.await(20, TimeUnit.SECONDS)) }
        try {
            ctx.startForegroundService(Intent(ctx, SyncService::class.java))
            val field = serviceClass.getDeclaredField("activeService").apply { isAccessible = true }
            val deadline = SystemClock.elapsedRealtime() + 15_000
            while (field.get(null) == null) {
                check(SystemClock.elapsedRealtime() < deadline) { "历史服务未启动" }
                Thread.sleep(20)
            }
            // 模拟成功的发送回执，整个过程中设备仍处于飞行模式。
            serviceClass.getDeclaredField("connectionRetry\$delegate").apply { isAccessible = true }
                .set(field.get(null), lazyOf(TelegramConnectionRetry({})))
        } finally { release.countDown() }
        check(SyncService.awaitStoppedForRules(120_000)) { "历史备份未完成" }
        val expectedUploads = expected.map { (year, target) -> names.getValue(year) to target.chatId.toString() }
        check(uploads.size == expectedUploads.size && uploads.toSet() == expectedUploads.toSet()) {
            val extraYears = names.filter { (year, file) -> year !in expected && uploads.any { it.first == file } }.keys
            "收到 ${uploads.size} 份原文件，预期 ${expected.size} 份，额外发送的合成年份 $extraYears"
        }
        if (total != null) check(SyncService.snapshot.total == total) { "历史总数 ${SyncService.snapshot.total}，预期 $total" }
        check(dividers.sorted() == expectedUploads.map { it.second }.sorted()) { "分割线目标不匹配" }
    }
    runPass(listed, mapOf(2001 to a, 2003 to b), 2)
    SyncDbHelper(ctx).use { db ->
        check(db.getDoneRecords(includeRetryableSkips = true).size == 2)
        check(db.getPendingDeliveryKeys().isEmpty())
    }
    runPass(listed.copy(years = listed.years + ("2002" to b)), mapOf(2002 to b), 3)
    runPass(listed.copy(mode = ForwardingMode.UNIFIED), mapOf(2004 to other), null)
    output.putString("history_transfers", "PASS: explicit years, divider targets, later-added year, unified and deduplication")
}
