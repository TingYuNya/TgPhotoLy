package com.local.tgphotosync

import android.content.Context
import android.os.OperationCanceledException
import android.os.SystemClock
import android.util.JsonReader
import android.util.JsonToken
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.RandomAccessFile
import java.io.StringReader
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import javax.net.ssl.HttpsURLConnection

internal val dayLabel = DateTimeFormatter.ofPattern("uuuu年MM月dd日", Locale.ROOT)

internal fun dividerFor(date: LocalDate, previous: String?): String? {
    val iso = date.toString()
    if (iso == previous) return null
    val day = "<u>${date.format(dayLabel)}</u>"
    if (previous?.take(7) == iso.take(7)) return "$day\n────────────────────"
    val month = date.format(DateTimeFormatter.ofPattern("uuuu年 MM月", Locale.ROOT))
    return "<blockquote>🗓 <b>【 $month 】</b>\n$day\n▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓▓</blockquote>"
}

internal const val MAX_MEDIA_BYTES = 51_904_512L
internal const val MAX_CAPTION_LENGTH = 1024
internal const val SEND_LIVE_PHOTO = "sendLivePhoto"
private const val DEFAULT_MAX_INCOMPLETE_BODIES = 10
// 建连后若因限流等待过久，服务器、节点或运营商可能已关闭这条空闲连接。
// 此时写出的短请求会“看似写完”再读不到回执，被误记为回执不明，因此改为重新建连。
internal const val IDLE_CONNECTION_LIMIT_MS = 10_000L

internal enum class FailureScope { ITEM, CHANNEL, BOT_AUTH }

internal class MediaFailure(
    val reason: String, val status: String = "fail", val scope: FailureScope = FailureScope.ITEM,
    val code: String = "MEDIA-READ", val captionRejected: Boolean = false
) : Exception(reason) {
    val diagnostic: String get() = "[$code] $reason"
}

internal class DeliveryUnconfirmed(val reason: String, val code: String = "SEND-UNKNOWN") : Exception(reason) {
    val diagnostic: String get() = "[$code] $reason"
}

internal class LivePhotoRejected(val issue: UploadIssue) : Exception()
internal class OptionalDividerRejected(val failure: MediaFailure) : Exception()
private class DividerFormatRejected(val failure: MediaFailure) : Exception()

private val captionTimestamp = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT)

internal fun formatMediaCaption(
    time: LocalDateTime, city: String? = null, source: String? = null, resend: Boolean = false,
    compressed: Boolean = false
): String = truncateTelegramHtmlCaption(buildString {
    append(time.format(captionTimestamp))
    if (resend) append("（补）")
    // 超限视频发送的是 720p 压缩版，注明以免误当原件。
    if (compressed) append("（压缩版）")
    if (!city.isNullOrBlank()) {
        append(' ')
        append(escapeCaptionText(city))
    }
    if (!source.isNullOrBlank()) {
        append(" <u>")
        append(escapeCaptionText(source))
        append("</u>")
    }
}, MAX_CAPTION_LENGTH)

/**
 * 按 Telegram 配文上限安全截断 HTML 配文：
 * - 不在标签、HTML 实体或 UTF-16 代理对中间切断；
 * - 截断后按逆序闭合所有已打开的标签，避免触发 Telegram 400 can't parse entities。
 */
internal fun truncateTelegramHtmlCaption(caption: String, maxChars: Int = MAX_CAPTION_LENGTH): String {
    if (maxChars <= 0) return ""
    if (caption.length <= maxChars) return caption
    val out = StringBuilder(minOf(caption.length, maxChars + 32))
    val openTags = ArrayDeque<Triple<String, Int, Int>>()
    var visibleUnits = 0
    var i = 0
    val len = caption.length
    while (i < len) {
        val c = caption[i]
        if (c == '<') {
            val closeIdx = caption.indexOf('>', i + 1)
            if (closeIdx > i + 1) {
                val inner = caption.substring(i + 1, closeIdx).trim()
                if (inner.startsWith('/')) {
                    val tagName = inner.drop(1).trim().lowercase(Locale.ROOT)
                    if (openTags.isNotEmpty() && openTags.last().first == tagName) {
                        val (_, startPos, contentPos) = openTags.removeLast()
                        if (out.length == contentPos) out.setLength(startPos)
                        else out.append(caption, i, closeIdx + 1)
                    }
                    i = closeIdx + 1
                    continue
                }
                if (visibleUnits >= maxChars) break
                val tagName = inner.takeWhile { it.isLetterOrDigit() || it == '-' }.lowercase(Locale.ROOT)
                if (tagName.isNotEmpty()) {
                    val startPos = out.length
                    out.append(caption, i, closeIdx + 1)
                    if (!inner.endsWith('/')) openTags.addLast(Triple(tagName, startPos, out.length))
                    i = closeIdx + 1
                    continue
                }
            }
        }
        if (c == '&') {
            val semiIdx = caption.indexOf(';', i + 1)
            if (semiIdx in (i + 2)..minOf(len - 1, i + 12)) {
                val entityBody = caption.substring(i + 1, semiIdx)
                if (isHtmlEntityBody(entityBody)) {
                    val units = htmlEntityUtf16Units(entityBody)
                    if (visibleUnits + units > maxChars) break
                    out.append(caption, i, semiIdx + 1)
                    visibleUnits += units
                    i = semiIdx + 1
                    continue
                }
            }
        }
        val isPair = Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(caption[i + 1])
        val units = if (isPair) 2 else 1
        if (visibleUnits + units > maxChars) break
        out.append(c)
        if (isPair) out.append(caption[i + 1])
        visibleUnits += units
        i += units
    }
    while (openTags.isNotEmpty()) {
        val (tagName, startPos, contentPos) = openTags.removeLast()
        if (out.length == contentPos) out.setLength(startPos)
        else out.append("</").append(tagName).append('>')
    }
    return out.toString()
}

private fun isHtmlEntityBody(body: String): Boolean = when {
    body.startsWith("#x", ignoreCase = true) -> body.length > 2 && body.drop(2).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    body.startsWith('#') -> body.length > 1 && body.drop(1).all { it in '0'..'9' }
    else -> body.all { it in 'a'..'z' || it in 'A'..'Z' }
}

private fun htmlEntityUtf16Units(body: String): Int {
    val codePoint = when {
        body.startsWith("#x", ignoreCase = true) -> body.drop(2).toIntOrNull(16)
        body.startsWith('#') -> body.drop(1).toIntOrNull(10)
        else -> null
    } ?: return 1
    return if (codePoint > 0xFFFF && Character.isValidCodePoint(codePoint)) 2 else 1
}

private fun truncatePlainCaption(caption: String, maxChars: Int = MAX_CAPTION_LENGTH): String {
    if (maxChars <= 0) return ""
    if (caption.length <= maxChars) return caption
    val end = if (Character.isHighSurrogate(caption[maxChars - 1])) maxChars - 1 else maxChars
    return caption.substring(0, end)
}

private fun escapeCaptionText(value: String): String =
    value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

// 每条发送通道单独持有连接，同一频道在一条通道内串行。
internal class TelegramSender(
    context: Context,
    private val token: String,
    private val checkActive: () -> Unit,
    private val report: (String) -> Unit,
    private val rate: TelegramRateGate = TelegramRateGate(context),
    private val connectionRetry: TelegramConnectionRetry = TelegramConnectionRetry({ it?.let(report) }),
    private val idleConnectionLimitMs: Long = IDLE_CONNECTION_LIMIT_MS,
    private val galleryInactivityMs: Long = 45_000L,
    private val beforeBodyWrite: () -> Unit = {},
    private val checkReceiptActive: () -> Unit = checkActive,
    private val galleryTotalMs: Long = 5 * 60_000L,
    private val onGalleryAwaitingReceipt: () -> Unit = {}
) {
    @Volatile private var connection: HttpsURLConnection? = null
    private val transport = TelegramRouteTransport(context)
    private val routes = TelegramRouteSettings(context)

    fun cancel() {
        val active = connection ?: return
        NetworkCancelExecutor.executeDisconnect { active.disconnect() }
    }

    fun sendDivider(
        channel: String,
        html: String,
        beforeTransmit: () -> Unit = {},
        definitelyNotDelivered: () -> Unit = {},
        onRetry: (UploadLogStage, UploadIssue) -> Unit = { _, _ -> }
    ) {
        fun encode(s: String) = URLEncoder.encode(s, "UTF-8")
        fun transmit(text: String, withHtml: Boolean) {
            val format = if (withHtml) "&parse_mode=HTML" else ""
            val body = "chat_id=${encode(channel)}&disable_notification=true$format&text=${encode(text)}".toByteArray()
            send(channel, "sendMessage", "application/x-www-form-urlencoded", body.size.toLong(),
                beforeTransmit, definitelyNotDelivered, onRetry = onRetry, galleryRequest = true) { it.write(body) }
        }
        try {
            transmit(html, true)
        } catch (rejected: DividerFormatRejected) {
            onRetry(UploadLogStage.DIVIDER, UploadIssue.fromLegacyDetail(rejected.failure.diagnostic))
            // dividerFor 只生成日期、月份和这些固定标签。保留全部文字、换行与分隔线。
            val plain = html.replace("<blockquote>", "").replace("</blockquote>", "")
                .replace("<b>", "").replace("</b>", "").replace("<u>", "").replace("</u>", "")
            try { transmit(plain, false) }
            catch (again: DividerFormatRejected) { throw OptionalDividerRejected(again.failure) }
        }
    }

    fun sendDocument(
        channel: String,
        name: String,
        caption: String,
        size: Long,
        beforeTransmit: () -> Unit = {},
        definitelyNotDelivered: () -> Unit = {},
        onRequestStart: () -> Unit = {},
        onRetry: (UploadLogStage, UploadIssue) -> Unit = { _, _ -> },
        galleryOriginal: Boolean = false,
        videoMime: String? = null,
        htmlCaption: Boolean = true,
        maxIncompleteBodies: Int = DEFAULT_MAX_INCOMPLETE_BODIES,
        beforeGalleryAttempt: () -> Unit = {},
        open: () -> InputStream
    ) {
        val boundary = UUID.randomUUID().toString()
        val safeName = name.replace("\\", "%5C").replace("\"", "%22").replace("\r", "%0D").replace("\n", "%0A")
        // 相册原件按文档发送，避免 Telegram 根据内容把 MP4 等识别成另一类消息。
        val documentOption = if (galleryOriginal)
            "--$boundary\r\nContent-Disposition: form-data; name=\"disable_content_type_detection\"\r\n\r\ntrue\r\n" else ""
        val start = (multipartFields(boundary, channel, caption, htmlCaption) + documentOption +
            multipartFileHeader(boundary, "document", safeName, "application/octet-stream")).toByteArray()
        val end = "\r\n--$boundary--\r\n".toByteArray()
        send(channel, "sendDocument", "multipart/form-data; boundary=$boundary", start.size + size + end.size,
            beforeTransmit, definitelyNotDelivered, onRequestStart, onRetry, documentBytes = size.takeIf { galleryOriginal },
            galleryRequest = galleryOriginal, expectedVideo = videoMime?.takeIf {
                galleryOriginal && it.startsWith("video/") && it.length > 6
            }?.let { VideoIdentity(name, it, size) }, maxIncompleteBodies = maxIncompleteBodies,
            beforeGalleryAttempt = beforeGalleryAttempt) { out ->
            open().use { input ->
                out.write(start)
                val buffer = ByteArray(64 * 1024)
                var count = 0L
                while (true) {
                    checkActive()
                    val n = try { input.read(buffer) } catch (_: IOException) { throw MediaFailure("无法读取媒体内容") }
                    if (n < 0) break
                    count += n
                    if (count > MAX_MEDIA_BYTES) throw MediaFailure("超过 49.5 MiB", "skip", code = "MEDIA-SIZE")
                    if (count > size) throw MediaFailure("读取期间文件大小发生变化，请等保存完成后重试。", code = "MEDIA-CHANGED")
                    out.write(buffer, 0, n)
                }
                if (count != size) throw MediaFailure("读取期间文件大小发生变化，请等保存完成后重试。", code = "MEDIA-CHANGED")
            }
            out.write(end)
        }
    }

    fun sendLivePhoto(
        channel: String,
        caption: String,
        file: File,
        parts: MotionParts,
        beforeTransmit: () -> Unit,
        definitelyNotDelivered: () -> Unit,
        onRequestStart: () -> Unit,
        onRetry: (UploadLogStage, UploadIssue) -> Unit,
        htmlCaption: Boolean = true,
        beforeGalleryAttempt: () -> Unit = {}
    ) {
        val photoName = when (parts.photoMime) {
            "image/jpeg" -> "photo.jpg"
            "image/heic" -> "photo.heic"
            else -> throw MediaFailure("无法识别实况照片的静态图片格式。")
        }
        if (parts.photoLength <= 0 || parts.videoLength <= 0 || parts.videoOffset < parts.photoLength) {
            throw MediaFailure("无法读取完整的实况照片。")
        }
        val boundary = UUID.randomUUID().toString()
        val start = (multipartFields(boundary, channel, caption, htmlCaption) +
            multipartFileHeader(boundary, "photo", photoName, parts.photoMime)).toByteArray()
        val between = ("\r\n" + multipartFileHeader(boundary, "live_photo", "live_photo.mp4", "video/mp4")).toByteArray()
        val end = "\r\n--$boundary--\r\n".toByteArray()
        val sourceLength = file.length()
        if (parts.videoOffset > sourceLength || parts.videoLength > sourceLength - parts.videoOffset) {
            throw changedMotionPhoto()
        }
        val length = start.size + parts.photoLength + between.size + parts.videoLength + end.size
        send(channel, SEND_LIVE_PHOTO, "multipart/form-data; boundary=$boundary", length,
            beforeTransmit, definitelyNotDelivered, onRequestStart, onRetry, galleryRequest = true,
            beforeGalleryAttempt = beforeGalleryAttempt) { out ->
            val source = try { RandomAccessFile(file, "r") } catch (_: IOException) {
                throw MediaFailure("无法打开实况照片。")
            }
            source.use { input ->
                if (file.length() != sourceLength) throw changedMotionPhoto()
                val buffer = ByteArray(64 * 1024)
                out.write(start)
                writeMotionPart(input, 0, parts.photoLength, buffer, out)
                out.write(between)
                writeMotionPart(input, parts.videoOffset, parts.videoLength, buffer, out)
            }
            checkActive()
            if (file.length() != sourceLength) throw changedMotionPhoto()
            out.write(end)
        }
    }

    private fun writeMotionPart(input: RandomAccessFile, offset: Long, size: Long, buffer: ByteArray, out: OutputStream) {
        try { input.seek(offset) } catch (_: IOException) { throw MediaFailure("无法读取实况照片内容。") }
        var remaining = size
        while (remaining > 0) {
            checkActive()
            val count = try {
                input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            } catch (_: IOException) {
                throw MediaFailure("无法读取实况照片内容。")
            }
            if (count < 0) throw changedMotionPhoto()
            out.write(buffer, 0, count)
            remaining -= count
        }
    }

    private fun changedMotionPhoto() =
        MediaFailure("读取期间实况照片大小发生变化，请等保存完成后重试。", code = "MEDIA-CHANGED")

    private fun multipartFields(boundary: String, channel: String, caption: String, htmlCaption: Boolean) = buildString {
        val boundedCaption = if (htmlCaption) truncateTelegramHtmlCaption(caption, MAX_CAPTION_LENGTH)
        else truncatePlainCaption(caption, MAX_CAPTION_LENGTH)
        append("--$boundary\r\nContent-Disposition: form-data; name=\"chat_id\"\r\n\r\n$channel\r\n")
        append("--$boundary\r\nContent-Disposition: form-data; name=\"disable_notification\"\r\n\r\ntrue\r\n")
        if (htmlCaption) append("--$boundary\r\nContent-Disposition: form-data; name=\"parse_mode\"\r\n\r\nHTML\r\n")
        append("--$boundary\r\nContent-Disposition: form-data; name=\"caption\"\r\n\r\n$boundedCaption\r\n")
    }

    private fun multipartFileHeader(boundary: String, field: String, name: String, mime: String) =
        "--$boundary\r\nContent-Disposition: form-data; name=\"$field\"; filename=\"$name\"\r\nContent-Type: $mime\r\n\r\n"

    private fun send(
        channel: String,
        method: String,
        type: String,
        length: Long,
        beforeTransmit: () -> Unit,
        definitelyNotDelivered: () -> Unit,
        onRequestStart: () -> Unit = {},
        onRetry: (UploadLogStage, UploadIssue) -> Unit,
        documentBytes: Long? = null,
        galleryRequest: Boolean = false,
        expectedVideo: VideoIdentity? = null,
        maxIncompleteBodies: Int = DEFAULT_MAX_INCOMPLETE_BODIES,
        beforeGalleryAttempt: () -> Unit = {},
        write: (OutputStream) -> Unit
    ) {
        val chatId = channel.toLongOrNull()?.takeIf { it != 0L }
            ?: throw MediaFailure("请重新核验接收目标的数字 ID。", scope = FailureScope.CHANNEL, code = "TARGET-MISSING")
        var incompleteBodies = 0
        while (true) {
            checkActive()
            lateinit var routed: TelegramRoutedConnection
            var connectedAt = 0L
            try {
                if (!connectionRetry.connect(checkActive, onFailure = { issue ->
                    onRetry(UploadLogStage.CONNECT, UploadIssue.fromLegacyDetail(issue))
                }) {
                    rate.awaitAvailability(channel, checkActive)
                    routed = transport.connect(token, method) { conn ->
                        connection = conn
                        checkActive()
                        conn.requestMethod = "POST"
                        conn.doOutput = true
                        conn.readTimeout = 120_000
                        conn.setRequestProperty("Content-Type", type)
                        conn.setFixedLengthStreamingMode(length)
                    }
                    connectedAt = SystemClock.elapsedRealtime()
                }) continue
                rate.awaitTurn(channel, beforeTransmit, definitelyNotDelivered, checkActive)
                fun routeChanged(): Boolean = routes.read() != routed.config || routes.nodeKind() != routed.kind
                // 请求体尚未写出：线路已改，或连接在限流等待中闲置过久，都可以安全地清除检查点后重新建连。
                if (routeChanged() ||
                    SystemClock.elapsedRealtime() - connectedAt > idleConnectionLimitMs) {
                    definitelyNotDelivered()
                    continue
                }
                try {
                    checkActive()
                    if (!galleryRequest) onRequestStart()
                } catch (stopped: Exception) {
                    // 授权、文件或线路可能在限流等待期间改变，此时尚未交出请求体。
                    definitelyNotDelivered()
                    throw stopped
                }
                // 临发授权与日志回调也会访问存储，完成后再核对一次线路。
                if (routeChanged()) {
                    definitelyNotDelivered()
                    continue
                }
                val watchdog = if (galleryRequest)
                    GalleryTransferTimeout(routed.connection, galleryInactivityMs, galleryTotalMs) else null
                val result = watchdog.use { timeout ->
                    val startGalleryBody = if (galleryRequest) fun(): Boolean {
                        if (routeChanged()) return false
                        if (method != "sendMessage") {
                            // 复读原件可能耗时。先检查授权、线路和时限，确认仍能写首块才登记次数。
                            beforeGalleryAttempt()
                            checkActive()
                            beforeBodyWrite()
                            if (routeChanged()) return false
                            try {
                                timeout?.checkDeadline()
                            } catch (_: SocketTimeoutException) {
                                throw MediaFailure("发送前核对相册原件超时，稍后重新读取。", code = "MEDIA-READ")
                            }
                        }
                        onRequestStart()
                        return true
                    } else null
                    deliver(routed.connection, chatId, method, length, documentBytes, expectedVideo, timeout,
                        startGalleryBody, definitelyNotDelivered, onRetry, write)
                }
                when (result) {
                    Delivery.SENT -> {
                        if (method == "sendDocument" || method == SEND_LIVE_PHOTO) routes.recordUpload(routed.route)
                        return
                    }
                    Delivery.RATE_LIMITED -> Unit
                    Delivery.BODY_INCOMPLETE -> {
                        // 相册调度器按文件和接收方安排下一次补试，别占用其他相册文件和频道的网络冷却。
                        if (galleryRequest) throw MediaFailure(
                            "请求体未完整写出，将在原接收方按序补发。", code = "NET-BODY")
                        // 请求体未写完时连接中断，Telegram 不会处理残缺的固定长度请求。按网络故障退避后重发。
                        incompleteBodies++
                        // 连续多次在同一文件上断开，多半是线路或节点限制了请求体，不再无限重试。
                        if (incompleteBodies >= maxIncompleteBodies) throw MediaFailure(
                            "连续 $maxIncompleteBodies 次在上传途中断开，Telegram 未收到此文件。请检查网络或节点后重试。",
                            code = "NET-BODY")
                        onRetry(UploadLogStage.BODY, UploadIssue.of("NET-IO"))
                        val delay = (5_000L shl (incompleteBodies - 1).coerceAtMost(4)).coerceAtMost(60_000L)
                        connectionRetry.reportFailure(
                            "[NET-IO] 上传途中网络中断，Telegram 未收到完整文件", delay)
                    }
                }
            } catch (stopped: FirstGalleryWriteAborted) {
                definitelyNotDelivered()
                stopped.failure?.let { throw it }
                // 读取本地原件或打开输出流时线路发生变化，本次没有写入任何请求体。
                continue
            } finally {
                connection?.disconnect()
                connection = null
            }
        }
    }

    private enum class Delivery { SENT, RATE_LIMITED, BODY_INCOMPLETE }

    // RATE_LIMITED 与 BODY_INCOMPLETE 都表示 Telegram 必定没有处理本次请求，可以安全地重发。
    private fun deliver(
        conn: HttpsURLConnection,
        chatId: Long,
        method: String,
        length: Long,
        documentBytes: Long?,
        expectedVideo: VideoIdentity?,
        timeout: GalleryTransferTimeout?,
        startGalleryBody: (() -> Boolean)?,
        definitelyNotDelivered: () -> Unit,
        onRetry: (UploadLogStage, UploadIssue) -> Unit,
        write: (OutputStream) -> Unit
    ): Delivery {
        var receivedStatus: Int? = null
        var body: AttemptCountingOutput? = null
        // 交给连接的字节数（含失败的那一次写入）少于固定长度时，服务器收不到完整请求体。
        fun bodyIncomplete() = (body?.attempted ?: 0L) < length
        val (code, receipt) = try {
            conn.outputStream.use {
                timeout?.progressed()
                val counted = AttemptCountingOutput(it, timeout, beforeBodyWrite, startGalleryBody)
                body = counted
                write(counted)
            }
            timeout?.progressed()
            if (timeout != null && method != "sendMessage") {
                // 提示状态只供展示。即使界面无法更新，仍需读取这个已写完请求的真实回执。
                try { onGalleryAwaitingReceipt() } catch (_: Exception) { }
            }
            val status = conn.responseCode
            receivedStatus = status.takeIf { it in 100..599 }
            timeout?.progressed()
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            status to stream?.use { readDeliveryReceipt(it, timeout) }
        } catch (failure: MediaFailure) {
            // 本地文件异常发生在固定大小的 multipart 请求体完整写出之前。
            definitelyNotDelivered()
            throw failure
        } catch (error: IOException) {
            if (receivedStatus == null && bodyIncomplete()) {
                definitelyNotDelivered()
                checkActive()
                timeout?.expirationReason?.let { reason ->
                    throw MediaFailure("${reason}，请求体未写完，将按序补发。", code = "NET-BODY")
                }
                return Delivery.BODY_INCOMPLETE
            }
            val http = receivedStatus?.let { "（HTTP $it）" }.orEmpty()
            timeout?.expirationReason?.let { reason ->
                throw DeliveryUnconfirmed("[NET-TIMEOUT] ${reason}，请求可能已写完，尚未核实回执$http。")
            }
            throw DeliveryUnconfirmed("${TelegramNetworkIssue.from(error).detail}$http，未能确认 Telegram 是否收到。")
        } catch (stopped: InterruptedException) {
            throw stoppedDuringSend(stopped, receivedStatus == null && bodyIncomplete(), definitelyNotDelivered)
        } catch (stopped: OperationCanceledException) {
            throw stoppedDuringSend(stopped, receivedStatus == null && bodyIncomplete(), definitelyNotDelivered)
        } catch (stopped: CancellationException) {
            throw stoppedDuringSend(stopped, receivedStatus == null && bodyIncomplete(), definitelyNotDelivered)
        }
        if (code in 200..299 && receipt?.ok == true && receipt.messageId != null && receipt.errorCode == null) {
            // Telegram 用 0 表示已经安排发送但还没有可用的消息编号。
            if (receipt.messageId == 0L) throw DeliveryUnconfirmed(
                "Telegram 暂未提供可核验的消息编号（HTTP $code），可能已安排稍后发送。请到目标会话核对。",
                code = "SEND-SCHEDULED"
            )
            val mismatch = when {
                receipt.chatId != chatId -> "回执未确认本次选定的会话"
                receipt.method != method && !(method == "sendDocument" && receipt.method == "video" &&
                    expectedVideo != null && expectedVideo == receipt.video) -> "回执未确认本次发送的消息类型或原文件信息"
                documentBytes != null && receipt.documentBytes != null && documentBytes != receipt.documentBytes ->
                    "回执中的文档大小与实际上传的字节数不同"
                else -> null
            }
            if (mismatch != null) throw DeliveryUnconfirmed("Telegram $mismatch（HTTP $code）。请到目标会话核对。")
            return Delivery.SENT
        }
        val apiCode = receipt?.confirmedRejection(code)
            ?: throw DeliveryUnconfirmed(when (code) {
                in 500..599 -> "Telegram 服务或网关异常（HTTP $code），未能确认是否收到。"
                in 100..499 -> "Telegram 未返回可确认的发送回执（HTTP $code）。"
                else -> "未收到有效的 HTTP 状态码或发送回执。"
            })
        if (apiCode == 429) {
            val retry = (receipt.retryAfter ?: 15L).coerceIn(1L, MAX_RATE_WAIT_SECONDS.toLong()).toInt()
            rate.deferAll(retry)
            definitelyNotDelivered()
            report("[TG-429] Telegram 限流（HTTP $code）。所有频道等待 $retry 秒后自动重试。")
            onRetry(UploadLogStage.RESPONSE, UploadIssue.of("TG-429", code))
            return Delivery.RATE_LIMITED
        }
        definitelyNotDelivered()
        val action = if (method == "sendMessage") "分割线发送失败" else "媒体上传失败"
        val description = receipt.description.lowercase(Locale.ROOT)
        if (method == SEND_LIVE_PHOTO && isLivePhotoRejection(apiCode, description)) {
            throw LivePhotoRejected(UploadIssue.of("TG-$apiCode", code))
        }
        val scope = when {
            apiCode == 401 -> FailureScope.BOT_AUTH
            apiCode == 403 || (apiCode == 400 && isChannelError(description)) -> FailureScope.CHANNEL
            else -> FailureScope.ITEM
        }
        val hint = failureHint(apiCode, description)
        val reason = description.removePrefix("bad request: ").removePrefix("forbidden: ").trim()
        val entities = reason == "can't parse entities" || reason.startsWith("can't parse entities:")
        val failure = MediaFailure("$action（HTTP $code，Telegram $apiCode）：$hint", scope = scope, code = "TG-$apiCode",
            captionRejected = apiCode == 400 && scope == FailureScope.ITEM && entities)
        if (method == "sendMessage") {
            // 文本种类的禁止不等同禁止发帖。绝不在这里放行未知 403 或全会话写入限制。
            if (apiCode in setOf(400, 403) && reason in setOf("chat_send_plain_forbidden",
                    "not enough rights to send text messages to the chat"))
                throw OptionalDividerRejected(MediaFailure("日期分割线文字被拒绝（HTTP $code，Telegram $apiCode）。",
                    code = "TG-$apiCode"))
            if (apiCode == 400 && scope == FailureScope.ITEM &&
                (entities || reason == "message text is empty" || reason == "message is too long"))
                throw DividerFormatRejected(failure)
        }
        throw failure
    }

    private fun stoppedDuringSend(
        stopped: Exception, bodyIncomplete: Boolean, definitelyNotDelivered: () -> Unit
    ): Exception {
        if (!bodyIncomplete) return DeliveryUnconfirmed("发送过程中同步停止，无法确认是否已发送")
        // 暂停时请求体尚未写完，Telegram 不会收到这条消息，不必留下待核对记录。
        definitelyNotDelivered()
        return stopped
    }

    private fun readDeliveryReceipt(input: InputStream, timeout: GalleryTransferTimeout?): DeliveryReceipt? {
        // 字符解码器可能先积攒多批网络字节再返回。以底层实际读到的字节判断回执是否有进展。
        val source = if (timeout == null) input else object : FilterInputStream(input) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val count = super.read(b, off, len)
                if (count > 0) timeout.progressed() else timeout.checkDeadline()
                return count
            }
        }
        val reader = InputStreamReader(source, Charsets.UTF_8.newDecoder())
        val chars = CharArray(4096)
        val raw = StringBuilder()
        while (true) {
            // 请求体已完整交出，仍为该请求接收回执，以便准确保存结果。
            checkReceiptActive()
            val size = reader.read(chars)
            if (size < 0) break
            if (raw.length + size > 256 * 1024) return null
            raw.append(chars, 0, size)
        }
        return parseReceipt(raw.toString())
    }

    // Telegram 描述只用于匹配已知错误。只展示固定的中文文案，避免泄露请求或令牌。
    private fun isChannelError(text: String): Boolean =
        "chat not found" in text || "not enough rights" in text || "bot is not a member" in text ||
            "chat_write_forbidden" in text || "channel_private" in text || "group chat was upgraded" in text

    private fun failureHint(code: Int, text: String): String {
        return when {
            code == 401 -> "机器人令牌无效或已被撤销，请检查 BotFather 中的令牌"
            code == 403 && "bot was blocked" in text -> "对方屏蔽了机器人，请让对方解除屏蔽并给机器人发条消息"
            code == 403 && "initiate conversation" in text -> "请先让对方给机器人发一条私聊消息"
            code == 403 -> "机器人没有向目标发送消息的权限，请核对入群状态或频道发帖权限"
            code == 413 -> "Telegram 拒绝了此文件大小"
            code == 400 && "chat not found" in text -> "找不到频道，请检查频道 ID 或用户名及机器人权限"
            code == 400 && "group chat was upgraded" in text -> "群已升级为超级群，请重新核验并保存转发方向"
            code == 400 && isChannelError(text) -> "机器人权限不足，请开启频道发布消息权限"
            code == 400 && "parse entities" in text -> "Telegram 无法解析消息的文字格式，请检查同步说明后重试"
            code == 400 && ("file must be non-empty" in text || "file is empty" in text) -> "Telegram 拒绝了空文件，请检查相册原文件是否可打开"
            code == 400 -> "Telegram 不接受此请求，请检查频道配置或文件，修正后再重试"
            code == 404 -> "Telegram 未找到该请求，请检查接口可用性后重试"
            else -> "Telegram 未确认发送成功"
        }
    }

}

private fun isLivePhotoRejection(code: Int, description: String): Boolean {
    if (code != 400 && code != 403) return false
    val reason = description.removePrefix("bad request: ").removePrefix("forbidden: ").trim()
    return reason in setOf(
        "live_photo_invalid", "there is no live photo in the request", "chat_send_live_photos_forbidden",
        "chat_send_photos_forbidden", "chat_send_videos_forbidden",
        "not enough rights to send photos to the chat", "not enough rights to send videos to the chat",
        "not enough rights to send live photos to the chat"
    )
}

/** 首块写入前线路已变（failure 为空），或发送登记失败，原异常由发送循环在清理检查点后抛出。 */
private class FirstGalleryWriteAborted(val failure: Exception? = null) : Exception(failure)

/** 统计已交给连接的请求体字节。先累加再写入，写入失败的那一段也计入，判定偏保守。 */
private class AttemptCountingOutput(
    private val out: OutputStream, private val timeout: GalleryTransferTimeout?, private val beforeWrite: () -> Unit,
    private val startGalleryBody: (() -> Boolean)?
) : OutputStream() {
    var attempted = 0L
        private set

    private fun recordAttempt(length: Int) {
        beforeWrite()
        timeout?.checkDeadline()
        if (attempted == 0L && length > 0 && startGalleryBody != null) {
            val ready = try { startGalleryBody.invoke() } catch (error: Exception) { throw FirstGalleryWriteAborted(error) }
            if (!ready) throw FirstGalleryWriteAborted()
        }
        attempted += length
    }

    override fun write(b: Int) {
        recordAttempt(1)
        out.write(b)
        timeout?.progressed()
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        recordAttempt(len)
        out.write(b, off, len)
        if (len > 0) timeout?.progressed()
    }

    override fun flush() = out.flush()

    override fun close() = out.close()
}

private data class VideoIdentity(val name: String, val mime: String, val bytes: Long)

private data class DeliveryReceipt(
    val ok: Boolean?,
    val messageId: Long?,
    val errorCode: Int?,
    val retryAfter: Long?,
    val description: String,
    val chatId: Long?,
    val method: String?,
    val documentBytes: Long?,
    val video: VideoIdentity?
) {
    fun confirmedRejection(http: Int): Int? {
        if (ok != false || messageId != null) return null
        val botCode = errorCode ?: return null
        if (botCode !in 400..499 || botCode == 408) return null
        return botCode.takeIf { http in 200..299 || http == botCode }
    }
}

internal fun confirmedTelegramRejection(raw: String, status: Int): Int? = parseReceipt(raw)?.confirmedRejection(status)

private fun parseReceipt(raw: String): DeliveryReceipt? = try {
    requireStrictJsonTokens(raw)
    JsonReader(StringReader(raw)).use { reader ->
        reader.isLenient = false
        var ok: Boolean? = null
        var messageId: Long? = null
        var errorCode: Int? = null
        var retryAfter: Long? = null
        var description = ""
        var chatId: Long? = null
        var method: String? = null
        var documentBytes: Long? = null
        var video: VideoIdentity? = null
        reader.readUniqueFields { name ->
            when (name) {
                "ok" -> {
                    require(reader.peek() == JsonToken.BOOLEAN)
                    ok = reader.nextBoolean()
                }
                "result" -> {
                    reader.readUniqueFields { field ->
                        when (field) {
                            "message_id" -> messageId = reader.readWholeNumber().also { value -> require(value >= 0) }
                            "chat" -> reader.readUniqueFields { key ->
                                if (key == "id") chatId = reader.readWholeNumber() else reader.skipValue()
                            }
                            "document", "live_photo" -> {
                                require(method == null)
                                var hasFileId = false
                                reader.readUniqueFields { key ->
                                    if (key == "file_id") {
                                        require(reader.peek() == JsonToken.STRING)
                                        hasFileId = reader.nextString().isNotBlank()
                                    } else if (field == "document" && key == "file_size") {
                                        documentBytes = reader.readWholeNumber().also { require(it >= 0) }
                                    } else reader.skipValue()
                                }
                                require(hasFileId)
                                method = if (field == "document") "sendDocument" else SEND_LIVE_PHOTO
                            }
                            "text" -> {
                                require(method == null && reader.peek() == JsonToken.STRING && reader.nextString().isNotBlank())
                                method = "sendMessage"
                            }
                            "video" -> {
                                require(method == null)
                                var fileId = ""
                                var fileName: String? = null
                                var mime: String? = null
                                var size: Long? = null
                                reader.readUniqueFields { key ->
                                    when (key) {
                                        "file_id", "file_name", "mime_type" -> {
                                            require(reader.peek() == JsonToken.STRING)
                                            val value = reader.nextString()
                                            when (key) {
                                                "file_id" -> fileId = value
                                                "file_name" -> fileName = value
                                                else -> mime = value
                                            }
                                        }
                                        "file_size" -> size = reader.readWholeNumber().also { require(it >= 0) }
                                        else -> reader.skipValue()
                                    }
                                }
                                require(fileId.isNotBlank())
                                method = "video"
                                if (fileName != null && mime != null && size != null)
                                    video = VideoIdentity(checkNotNull(fileName), checkNotNull(mime), checkNotNull(size))
                            }
                            else -> reader.skipValue()
                        }
                    }
                    require(messageId != null)
                }
                "error_code" -> errorCode = reader.readWholeNumber().toIntExact()
                "parameters" -> reader.readUniqueFields {
                    if (it == "retry_after") retryAfter = reader.readWholeNumber()
                    else reader.skipValue()
                }
                "description" -> {
                    require(reader.peek() == JsonToken.STRING)
                    description = reader.nextString()
                }
                else -> reader.skipValue()
            }
        }
        require(reader.peek() == JsonToken.END_DOCUMENT)
        DeliveryReceipt(ok, messageId, errorCode, retryAfter, description, chatId, method, documentBytes, video)
    }
} catch (_: IOException) {
    null
} catch (_: IllegalArgumentException) {
    null
} catch (_: IllegalStateException) {
    null
}

private inline fun JsonReader.readUniqueFields(visit: (String) -> Unit) {
    beginObject()
    val names = HashSet<String>()
    while (hasNext()) {
        val name = nextName()
        require(names.add(name))
        visit(name)
    }
    endObject()
}

private fun JsonReader.readWholeNumber(): Long {
    require(peek() == JsonToken.NUMBER)
    val raw = nextString()
    val number = requireNotNull(raw.toLongOrNull())
    require(number.toString() == raw)
    return number
}

private fun Long.toIntExact(): Int {
    require(this in Int.MIN_VALUE..Int.MAX_VALUE)
    return toInt()
}
