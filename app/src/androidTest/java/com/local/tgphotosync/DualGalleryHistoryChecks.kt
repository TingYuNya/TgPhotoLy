package com.local.tgphotosync

import android.app.Instrumentation
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private const val HISTORY_YEAR = 2004
private const val CHAT_A = "-1000000000411"
private const val CHAT_B = "-1000000000412"
private const val CHAT_C = "-1000000000413"

internal fun checkDualGalleryHistory(test: Instrumentation, output: Bundle, resumeHistory: Boolean) {
    val gallery = GalleryRoutingFixture(test.targetContext)
    try {
        if (resumeHistory) checkHistoryFirst(gallery, output)
        else checkRealtimeFirst(gallery, output)
    } finally {
        gallery.close()
    }
}

internal fun checkHistoryWaitNotice(test: Instrumentation, output: Bundle) {
    val gallery = GalleryRoutingFixture(test.targetContext)
    try {
        checkHistoryWaitNoticeFlow(gallery, output)
    } finally {
        gallery.close()
    }
}

private fun checkHistoryWaitNoticeFlow(gallery: GalleryRoutingFixture, output: Bundle) = with(gallery) {
    val first = publish("wait-history-sent", PhotoOrigin.CAMERA, historical = true)
    val unknown = publish("wait-history-unknown", PhotoOrigin.CAMERA, historical = true)
    val untouched = publish("wait-history-kept", PhotoOrigin.CAMERA, historical = true)
    val firstRequests = listOf(history(first), history(unknown))
    val delayedReply = hold(firstRequests.last(), timeout = true)
    start(realtime = false)
    await("历史同步正在等待第二份回执") { requests == firstRequests }
    start(realtime = true)
    await("历史运行中启动实时监听") { SyncService.snapshot.mode == SyncMode.COMBINED }
    val live = publish("wait-live", PhotoOrigin.CAMERA)
    checkScopes(listOf(first, unknown, untouched), listOf(live))
    // 正在等待网络回执的请求仍属本轮历史任务。通知允许用户结束其余历史补传。
    check(requests == firstRequests)

    val manager = context.getSystemService(NotificationManager::class.java)
    fun syncNotice(): Notification? = manager.activeNotifications.firstOrNull { it.id == 1001 }?.notification
    val endLabel = context.getString(R.string.sync_notice_end_history_action)
    await("通知醒目提示实时照片在等历史") {
        val notice = syncNotice()
        notice != null &&
            notice.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ==
                context.getString(R.string.sync_notice_waiting_history_title) &&
            notice.actions.orEmpty().any { it.title.toString() == endLabel }
    }
    check(SyncService.realtimeWaitingForHistory)
    output.putString("history_wait_notice", "PASS: combined history pass shows the waiting title and a one-tap action")

    checkNotNull(syncNotice()).actions.first { it.title.toString() == endLabel }.actionIntent.send()
    await("通知按钮结束历史优先并转入实时") {
        SyncService.snapshot.mode == SyncMode.REALTIME_ONLY && SyncContinuity.unfinishedHistory(context) == null
    }
    delayedReply.countDown()
    await("被跳过的历史回执不拦截两个实时目标") { receiptsConfirmed(listOf(live)) }
    check(requests.toList().take(2) == firstRequests)
    check(requests.drop(2).let { it.size == 2 && it.toSet() == setOf(realtime(live, CHAT_A), realtime(live, CHAT_B)) })
    val unresolved = pending(LogMediaScope.HISTORY).single()
    check(unresolved.fileName == unknown.name && unresolved.diagnostic.orEmpty().contains("NET-TIMEOUT"))
    check(SyncService.snapshot.running && !SyncService.realtimeWaitingForHistory)
    await("通知恢复为普通同步标题") {
        val notice = syncNotice()
        notice != null && notice.actions.orEmpty().none { it.title.toString() == endLabel } &&
            notice.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() !=
                context.getString(R.string.sync_notice_waiting_history_title)
    }
    output.putString("end_history_priority_from_notice",
        "PASS: the action left unsent history untouched; the live photo reached both targets, while the earlier unknown receipt remains reviewable")
}

private fun checkRealtimeFirst(gallery: GalleryRoutingFixture, output: Bundle) = with(gallery) {
    val oldest = publish("history-first", PhotoOrigin.CAMERA, historical = true)
    val next = publish("history-second", PhotoOrigin.CAMERA, historical = true)
    val historyRequests = listOf(history(oldest), history(next))
    val firstReply = hold(historyRequests.first())
    start(realtime = true)
    await("首次实时扫描") { SyncService.snapshot.scanComplete }
    check(SyncService.snapshot.mode == SyncMode.REALTIME_ONLY)
    check(SyncContinuity.unfinishedHistory(context) == null && requests.isEmpty())
    start(realtime = false)
    await("首份历史照片进入模拟接收端") { requests == historyRequests.take(1) }
    check(SyncService.snapshot.mode == SyncMode.COMBINED && SyncContinuity.unfinishedHistory(context) != null)

    val camera = publish("both-camera", PhotoOrigin.CAMERA)
    val screenshot = publish("b-screenshot", PhotoOrigin.SCREENSHOT)
    val download = publish("a-download", PhotoOrigin.DOWNLOAD)
    val live = listOf(camera, screenshot, download)
    checkScopes(listOf(oldest, next), live)
    check(requests == historyRequests.take(1))
    check(pending(LogMediaScope.HISTORY).single().fileName == oldest.name)
    check(pending(LogMediaScope.REALTIME).isEmpty())
    firstReply.countDown()

    // 独立目标可以并行。共享 A 必须严格先收历史，再收排队的实时原文件。
    val expectedLive = listOf(realtime(camera, CHAT_A), realtime(camera, CHAT_B),
        realtime(screenshot, CHAT_B), realtime(download, CHAT_A))
    val initialRequests = historyRequests + expectedLive
    await("历史和实时使用各自令牌完成回执") {
        requests.size == initialRequests.size && SyncContinuity.unfinishedHistory(context) == null &&
            receiptsConfirmed(live)
    }
    check(requests.toList().take(2) == historyRequests)
    check(requests.toList().groupBy { it.chat } == initialRequests.groupBy { it.chat })
    check(recipients(camera) == mapOf(CHAT_A to true, CHAT_B to true))
    check(recipients(screenshot) == mapOf(CHAT_B to true))
    check(recipients(download) == mapOf(CHAT_A to true))
    checkLogs(LogMediaScope.HISTORY, listOf(oldest, next))
    checkLogs(LogMediaScope.REALTIME, live)
    output.putString("gallery_history_before_live", "PASS")
    output.putString("gallery_live_sources_and_overlap", "PASS")

    setSecondTarget(CHAT_A, "t.me/FixtureGalleryAlias")
    val sameTarget = publish("same-chat", PhotoOrigin.CAMERA)
    val duplicateCheck = realtime(sameTarget, CHAT_A)
    await("两个展示地址只有一个数字目标回执") { receiptsConfirmed(listOf(sameTarget)) }
    check(recipients(sameTarget) == mapOf(CHAT_A to true))
    check(requests.toList().drop(initialRequests.size) == listOf(duplicateCheck))
    output.putString("gallery_same_numeric_target_once", "PASS")

    setSecondTarget(CHAT_C)
    val afterSwitch = publish("new-destination", PhotoOrigin.SCREENSHOT)
    await("改目标后只发送新照片") { receiptsConfirmed(listOf(afterSwitch)) }
    check(requests.toList().drop(initialRequests.size) == listOf(duplicateCheck, realtime(afterSwitch, CHAT_C)))
    check(recipients(camera) == mapOf(CHAT_A to true, CHAT_B to true))
    check(recipients(sameTarget) == mapOf(CHAT_A to true))
    checkLogs(LogMediaScope.HISTORY, listOf(oldest, next))
    check(pending(LogMediaScope.HISTORY).isEmpty() && pending(LogMediaScope.REALTIME).isEmpty())
    output.putString("gallery_route_switch_no_backfill", "PASS")
}

private fun checkHistoryFirst(gallery: GalleryRoutingFixture, output: Bundle) = with(gallery) {
    val first = publish("history-confirmed", PhotoOrigin.CAMERA, historical = true)
    val unknown = publish("history-pending", PhotoOrigin.CAMERA, historical = true)
    val last = publish("history-resume", PhotoOrigin.CAMERA, historical = true)
    val firstRequests = listOf(history(first), history(unknown))
    val delayedReply = hold(firstRequests.last(), timeout = true)
    start(realtime = false)
    await("先启动的历史同步正在等待第二份回执") { requests == firstRequests }
    check(SyncService.snapshot.mode == SyncMode.HISTORY_ONLY)
    check(SyncContinuity.unfinishedHistory(context) != null)
    start(realtime = true)
    await("历史运行中启动实时监听") { SyncService.snapshot.mode == SyncMode.COMBINED }
    val live = publish("live-waiting", PhotoOrigin.CAMERA)
    checkScopes(listOf(first, unknown, last), listOf(live))
    delayedReply.countDown()
    await("越过一份待核对的历史照片，剩余历史先于实时送达") {
        SyncContinuity.unfinishedHistory(context) == null && receiptsConfirmed(listOf(live))
    }
    val unresolved = pending(LogMediaScope.HISTORY).single()
    check(unresolved.fileName == unknown.name && unresolved.channelKey == telegramChannelKey(CHAT_A))
    check(unresolved.diagnostic.orEmpty().startsWith("[SEND-UNKNOWN] [NET-TIMEOUT]"))
    val sent = requests.toList()
    check(sent.take(3) == firstRequests + history(last))
    val expectedLive = setOf(realtime(live, CHAT_A), realtime(live, CHAT_B))
    check(sent.drop(3).let { it.size == 2 && it.toSet() == expectedLive })
    checkLogs(LogMediaScope.HISTORY, listOf(first, last))
    stop()
    check(SyncContinuity.unfinishedHistory(context) == null)
    check(pending(LogMediaScope.HISTORY).single() == unresolved)

    start(realtime = true)
    val another = publish("after-history-pending", PhotoOrigin.DOWNLOAD)
    await("重建服务后，存在旧历史回执的目标仍接收新照片") { receiptsConfirmed(listOf(another)) }
    check(SyncService.snapshot.mode == SyncMode.REALTIME_ONLY)
    check(requests.toList() == sent + realtime(another, CHAT_A))
    check(pending(LogMediaScope.HISTORY).single() == unresolved)
    stop()
    check(SyncService.withPausedSync {
        SyncDbHelper(context).use { it.resolvePendingDelivery(unresolved.id, true, LogMediaScope.HISTORY) }
    } == true)

    start(realtime = true)
    await("人工确认后系统保留全部回执，无额外上传") {
        SyncService.snapshot.scanComplete && receiptsConfirmed(listOf(live, another))
    }
    check(requests.toList() == sent + realtime(another, CHAT_A))
    checkLogs(LogMediaScope.HISTORY, listOf(first, unknown, last))
    checkLogs(LogMediaScope.REALTIME, listOf(live, another))
    check(pending(LogMediaScope.HISTORY).isEmpty() && pending(LogMediaScope.REALTIME).isEmpty())
    output.putString("gallery_history_first_pause_and_resume", "PASS")
    output.putString("gallery_history_receipt_checkpoint", "PASS")
}

/** 用固定长度请求体首段的写入异常模拟确定未送达；错误发生在文件字节交出前。 */
internal fun checkGalleryItemRetry(test: Instrumentation, output: Bundle) {
    val attempts = CopyOnWriteArrayList<Pair<String, String>>()
    val allowRetry = java.util.concurrent.atomic.AtomicBoolean(false)
    GalleryRoutingFixture(test.targetContext) { header ->
        val target = header.substringAfter("name=\"chat_id\"\r\n\r\n").substringBefore("\r\n")
        val name = header.substringAfter("filename=\"").substringBefore('"')
        val key = target to name
        attempts.add(key)
        if (target == CHAT_A && !allowRetry.get() && (
                (name.endsWith("-once.jpg") && attempts.count { it == key } == 1) || name.endsWith("-capped.jpg")
            )) throw IOException("合成文件在请求体首段写入时断开")
    }.use { fixture -> with(fixture) {
        start(realtime = true)
        await("建立实时边界") { SyncService.snapshot.scanComplete }
        val once = publish("once", PhotoOrigin.DOWNLOAD)
        await("发生一次确定未送达的错误") { attempts.isNotEmpty() }
        val capped = publish("capped", PhotoOrigin.CAMERA)
        val later = publish("later", PhotoOrigin.DOWNLOAD)
        await("可恢复项先送，耗尽重试的窗口让出队列", timeoutMs = 100_000L) {
            receiptsConfirmed(listOf(once, later)) && recipients(capped) == mapOf(CHAT_A to false, CHAT_B to true)
        }
        val beforeManual = requests.toList()
        check(beforeManual.filter { it.chat == CHAT_A }.map { it.name } == listOf(once.name, later.name))
        check(beforeManual.filter { it.chat == CHAT_B }.map { it.name } == listOf(capped.name))
        check(attempts.filter { it.first == CHAT_A }.map { it.second } ==
            listOf(once.name, once.name, capped.name, capped.name, capped.name, later.name))
        stop()
        allowRetry.set(true)
        SyncDbHelper(context).use { db ->
            val failed = db.getFailureRecords(LogMediaScope.REALTIME).single { it.fileName == capped.name }
            check(failed.detail.contains("NET-BODY") && pending(LogMediaScope.REALTIME).isEmpty())
            check(db.requestRetry(LogMediaScope.REALTIME, failed.mediaId) == 1)
        }
        start(realtime = true)
        await("人工重试只补未送达的 A，收到过的 B 不重发") { receiptsConfirmed(listOf(capped)) }
        check(requests.toList() == beforeManual + realtime(capped, CHAT_A))
        output.putString("gallery_item_retry", "PASS: incomplete body retried in order, then capped A yielded to later items; B succeeded independently; manual recovery only sent to A")
    } }
}

private class GalleryRoutingFixture(val context: Context, beforeDocumentHeader: ((String) -> Unit)? = null) : AutoCloseable {
    data class Photo(val name: String, val origin: PhotoOrigin, val bytes: ByteArray)
    data class Request(val name: String, val chat: String, val bot: String)
    private data class ReplyGate(val release: CountDownLatch, val timeout: Boolean)

    private val id = UUID.randomUUID().toString()
    private val historyToken = "130000411:OnlyForOfflineHistory${id.replace("-", "")}"
    private val realtimeToken = "130000412:OnlyForOfflineRealtime${id.replace("-", "")}"
    private val photos = ConcurrentHashMap<String, Photo>()
    private val replyGates = ConcurrentHashMap<Request, ReplyGate>()
    private val failure = AtomicReference<Exception?>()
    private val rows = mutableListOf<Uri>()
    val requests = CopyOnWriteArrayList<Request>()

    init {
        check(Build.HARDWARE == "ranchu" && context.packageName == "com.local.tgphotosync.preview")
        check(Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(context.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
        check(TelegramRouteSettings(context).read().mode == TelegramRouteMode.DIRECT_ONLY)
        check(SyncContinuity.unfinishedHistory(context) == null)
        check(ForwardingRoutes.saveBotToken(context, historyToken, history = true))
        check(ForwardingRoutes.saveBotToken(context, realtimeToken, history = false))
        val target = RealtimeTarget(CHAT_A.toLong(), RealtimeTargetKind.CHANNEL, "合成相册", null)
        val historyRoute = ForwardingOptions(ForwardingMode.BY_YEAR, mapOf(HISTORY_YEAR.toString() to target), null)
        check(ForwardingRoutes.save(context, historyRoute, historyToken))
        check(RealtimeSyncSettings.setEnabled(context, true))
        check(RealtimeSyncSettings.setTarget(context, CHAT_A, realtimeToken))
        setSecondTarget(CHAT_B)
        check(LiveForwardRoutes.setPhotoSources(context, LiveRouteSlot.FIRST,
            setOf(PhotoOrigin.CAMERA, PhotoOrigin.DOWNLOAD)))
        check(LiveForwardRoutes.setPhotoSources(context, LiveRouteSlot.SECOND,
            setOf(PhotoOrigin.CAMERA, PhotoOrigin.SCREENSHOT)))
        val rules = SyncRules(includeVideos = false, includeLocation = false, includeSource = false)
        check(SyncRulesStore.saveIfUnchanged(context, SyncRulesStore.load(context), rules))
        interceptOfflineTelegram(beforeDocumentHeader = beforeDocumentHeader) { url, _, body ->
            val wire = body.toString(Charsets.ISO_8859_1.name())
            val bot = url.path.substringBeforeLast('/').removePrefix("/bot")
            try {
                val destinations = when (bot) {
                    historyToken -> setOf(CHAT_A)
                    realtimeToken -> setOf(CHAT_A, CHAT_B, CHAT_C)
                    else -> error("收到没有配置的机器人请求")
                }
                when (url.path.substringAfterLast('/')) {
                    "sendMessage" -> check(wire.substringAfter("chat_id=").substringBefore('&') in destinations)
                    "sendDocument" -> {
                        val chat = wire.substringAfter("name=\"chat_id\"\r\n\r\n").substringBefore("\r\n")
                        check(chat in destinations)
                        val name = wire.substringAfter("filename=\"").substringBefore('"')
                        val photo = photos.getValue(name)
                        val boundary = wire.substringBefore("\r\n").removePrefix("--")
                        val actual = wire.substringAfter("filename=\"$name\"").substringAfter("\r\n\r\n")
                            .removeSuffix("\r\n--$boundary--\r\n")
                        check(actual.toByteArray(Charsets.ISO_8859_1).contentEquals(photo.bytes)) { "$name 原文件字节不一致" }
                        val request = Request(name, chat, if (bot == historyToken) "history" else "realtime")
                        requests.add(request)
                        replyGates[request]?.let {
                            check(it.release.await(45, TimeUnit.SECONDS))
                            if (it.timeout) throw SocketTimeoutException("synthetic history response timeout")
                        }
                    }
                    else -> error("意外的离线相册请求")
                }
            } catch (error: SocketTimeoutException) {
                throw error
            } catch (error: Exception) {
                failure.compareAndSet(null, error)
                throw error
            }
        }
    }

    fun history(photo: Photo) = Request(photo.name, CHAT_A, "history")

    fun realtime(photo: Photo, chat: String) = Request(photo.name, chat, "realtime")

    fun setSecondTarget(chat: String, address: String? = null) {
        check(RealtimeSyncSettings.setTarget(context, chat, realtimeToken, address, slot = LiveRouteSlot.SECOND))
    }

    fun hold(request: Request, timeout: Boolean = false): CountDownLatch =
        CountDownLatch(1).also { replyGates[request] = ReplyGate(it, timeout) }

    fun start(realtime: Boolean) {
        val serviceClass = SyncService::class.java
        val activeField = serviceClass.getDeclaredField("activeService").apply { isAccessible = true }
        val intent = Intent(context, serviceClass).apply {
            if (realtime) action = SyncService.ACTION_START_REALTIME
        }
        if (activeField.get(null) != null) {
            context.startForegroundService(intent)
            return
        }
        val queue = serviceClass.getDeclaredField("queue").apply { isAccessible = true }.get(null) as ExecutorService
        val release = CountDownLatch(1)
        queue.submit { check(release.await(35, TimeUnit.SECONDS)) }
        try {
            context.startForegroundService(intent)
            await("真实服务启动") { activeField.get(null) != null && SyncService.snapshot.running }
            // 设备全程断网，只让本进程的假 HTTPS 传输通过联网预检。
            serviceClass.getDeclaredField("connectionRetry\$delegate").apply { isAccessible = true }
                .set(activeField.get(null), lazyOf(TelegramConnectionRetry({})))
        } finally {
            release.countDown()
        }
    }

    fun publish(label: String, origin: PhotoOrigin, historical: Boolean = false): Photo {
        val folder = when (origin) {
            PhotoOrigin.CAMERA -> "DCIM/Camera/"
            PhotoOrigin.SCREENSHOT -> "Pictures/Screenshots/"
            PhotoOrigin.DOWNLOAD -> "Download/"
            else -> error("未配置的合成相册目录")
        }
        val name = "tg-gallery-${id.take(8)}-$label.jpg"
        val width = 16 + photos.size
        val bitmap = Bitmap.createBitmap(width, 16, Bitmap.Config.ARGB_8888)
        val bytes = try {
            bitmap.eraseColor(0xff226698.toInt() + width * 0x010300)
            ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it))
                it.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
        val photo = Photo(name, origin, bytes)
        photos[name] = photo
        val resolver = context.contentResolver
        val collection = if (origin == PhotoOrigin.DOWNLOAD)
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val row = checkNotNull(resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        rows.add(row)
        checkNotNull(resolver.openOutputStream(row)).use { it.write(bytes) }
        if (historical) {
            // 使用本应用创建的合成照片，避免把 AVD 中其他年份的媒体纳入历史任务。
            @Suppress("DEPRECATION")
            val path = resolver.query(row, arrayOf(MediaStore.MediaColumns.DATA), null, null, null).use {
                check(it != null && it.moveToFirst())
                it.getString(0)
            }
            val date = Instant.parse("$HISTORY_YEAR-07-10T12:00:00Z").plusSeconds(width.toLong())
            check(File(path).setLastModified(date.toEpochMilli())) { "无法设置合成历史照片的保存年份" }
        }
        check(resolver.update(row, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
        await("系统相册登记 $label") { findPhotos()[name]?.origin == origin }
        return photo
    }

    private fun findPhotos(): Map<String, MediaItem> =
        GalleryScanner(context).scan(CancellationSignal(), {}).items.filter { it.name in photos.keys }.associateBy { it.name }

    fun checkScopes(older: List<Photo>, newer: List<Photo>) {
        val items = findPhotos()
        val boundary = checkNotNull(RealtimeMediaBoundary.loadOrCapture(context)).snapshot(context)
        check(older.all { boundary.classify(items.getValue(it.name)) == RealtimeMediaScope.HISTORY })
        check(newer.all { boundary.classify(items.getValue(it.name)) == RealtimeMediaScope.LIVE })
    }

    fun recipients(photo: Photo): Map<String, Boolean> {
        val item = findPhotos()[photo.name] ?: return emptyMap()
        val keys = listOf(CHAT_A, CHAT_B, CHAT_C).associateBy(::telegramChannelKey)
        return SyncDbHelper(context).use {
            it.galleryDeliveryPlans(listOf(item))[item.id].orEmpty().mapKeys { entry -> keys.getValue(entry.key) }
        }
    }

    fun receiptsConfirmed(photos: List<Photo>): Boolean {
        val items = findPhotos()
        return SyncDbHelper(context).use { db ->
            val records = db.getSyncLog(LogMediaScope.REALTIME).asReversed().associateBy { it.fileName }
            photos.all { photo ->
                val item = items.getValue(photo.name)
                val plans = db.galleryDeliveryPlans(listOf(item))[item.id].orEmpty()
                plans.isNotEmpty() && plans.values.all { it } && records[photo.name]?.status == "ok"
            }
        }
    }

    fun pending(scope: LogMediaScope): List<SyncDbHelper.PendingDelivery> =
        SyncDbHelper(context).use { it.getPendingDeliveries(scope) }

    fun checkLogs(scope: LogMediaScope, expected: List<Photo>) {
        val done = SyncDbHelper(context).use { it.getSyncLog(scope) }
        check(done.isNotEmpty() && done.all { it.status == "ok" })
        check(done.map { it.fileName }.toSet() == expected.map { it.name }.toSet())
    }

    fun await(label: String, timeoutMs: Long = 35_000L, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            failure.get()?.let { throw it }
            if (condition()) return
            check(SystemClock.elapsedRealtime() < deadline) {
                "$label 超时 / ${SyncService.snapshot.displayStatus} / ${SyncService.snapshot.displayDetail} / $requests"
            }
            Thread.sleep(45)
        }
    }

    fun stop() {
        SyncService.pause(context)
        check(SyncService.awaitStoppedForRules(30_000))
    }

    override fun close() {
        replyGates.values.forEach { it.release.countDown() }
        try {
            stop()
        } finally {
            rows.forEach { context.contentResolver.delete(it, null, null) }
        }
    }
}
