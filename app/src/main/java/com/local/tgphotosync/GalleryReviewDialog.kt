package com.local.tgphotosync

import android.app.DatePickerDialog
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import java.text.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal class GalleryReviewDialog(
    private val activity: MainActivity,
    private val changed: () -> Unit,
    sharedExecutor: ExecutorService? = null
) : AutoCloseable {
    private val ownsWorker = sharedExecutor == null
    private val worker: ExecutorService = sharedExecutor ?: Executors.newSingleThreadExecutor { task ->
        Thread(task, "TgPhotoLy-gallery-review").apply { isDaemon = true }
    }
    private val context = activity.applicationContext
    private var signal: CancellationSignal? = null
    private var activeFuture: Future<*>? = null
    private var prompt: AlertDialog? = null
    private var picker: DatePickerDialog? = null
    private var closed = false

    private fun message(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    private fun <T> read(load: (CancellationSignal) -> T, show: (T) -> Unit) {
        if (closed) return
        signal?.cancel()
        activeFuture?.cancel(false)
        val current = CancellationSignal()
        signal = current
        activeFuture = worker.submit {
            val result = try { load(current) } catch (_: OperationCanceledException) { return@submit }
            catch (e: Exception) {
                val reason = when (e) {
                    is MediaFailure -> e.reason
                    is IllegalArgumentException -> e.message
                    is SecurityException -> "请先在系统设置授予相册读取权限。"
                    else -> null
                } ?: "暂时无法核对原文件，请检查存储卷和相册权限。"
                activity.runOnUiThread { if (!closed && !current.isCanceled) message(reason) }
                return@submit
            }
            activity.runOnUiThread { if (!closed && !current.isCanceled) show(result) }
        }
    }

    private fun dialog(builder: AlertDialog.Builder) {
        prompt?.dismiss()
        prompt = builder.show()
    }

    fun openUncertain() {
        if (SyncService.snapshot.running) { message("请暂停同步，再核对相册清单。"); return }
        read({ cancel ->
            val boundary = RealtimeMediaBoundary.load(context) ?: return@read emptyList()
            val snapshot = boundary.snapshot(context)
            val scan = GalleryScanner(context).scanRealtime(cancel, cancel::throwIfCanceled, null)
            SyncDbHelper.withDb(context) { db ->
                val ambiguous = db.reconcileGalleryKeys(scan, snapshot)
                val done = db.getDoneRecords()
                val queued = db.galleryRequests()
                scan.items.asReversed().filter { it.id !in queued && done[it.id] != "ok" &&
                    (it.id in ambiguous || snapshot.classify(it) == RealtimeMediaScope.UNVERIFIED) }
            }
        }) { showCandidates(it, null) }
    }

    private fun showCandidates(all: List<MediaItem>, day: LocalDate?) {
        val zone = ZoneId.systemDefault()
        val items = if (day == null) all else all.filter { Instant.ofEpochSecond(it.modified).atZone(zone).toLocalDate() == day }
        val builder = AlertDialog.Builder(activity).setTitle(day?.toString() ?: "归属待核对的照片与视频")
            .setNegativeButton("关闭", null)
            .setPositiveButton("按保存日期筛选") { _, _ ->
                val initial = day ?: LocalDate.now()
                picker = DatePickerDialog(activity, { _, year, month, date ->
                    if (!closed) showCandidates(all, LocalDate.of(year, month + 1, date))
                }, initial.year, initial.monthValue - 1, initial.dayOfMonth).also { it.show() }
            }
        if (day != null) builder.setNeutralButton("全部日期") { _, _ -> showCandidates(all, null) }
        if (items.isEmpty()) builder.setMessage("当前范围没有可补选的文件。")
        else builder.setItems(items.map { it.name + "\n" + formatTime(it.modified) }.toTypedArray()) { _, index ->
            preview(items[index].id, LogMediaScope.HISTORY, null)
        }
        dialog(builder)
    }

    private data class Selection(
        val item: MediaItem, val destination: GalleryReviewDestination, val revision: String,
        val inspection: RecordMediaInspector.Inspection
    )

    fun preview(id: String, scope: LogMediaScope, sentAt: Long?) {
        if (SyncService.snapshot.running) { message("请先暂停同步，再确认单个文件与接收目标。"); return }
        read({ cancel ->
            val item = requireNotNull(GalleryScanner(context).findExact(id, cancel)) {
                "原文件已移除或相册索引已重建，此条记录无法重新备份。"
            }
            val destination = requireNotNull(galleryDestination(context, item, scope)) {
                "请先核验对应年份的接收目标，并确认同步规则允许此文件。"
            }
            val revision = readGalleryRevision(context, item, cancel)
            if (sentAt != null) SyncDbHelper.withDb(context) { db ->
                val original = requireNotNull(db.receiptRevision(id, scope, sentAt)) {
                    "这条成功记录没有可比对的原件修订，或已被更新。已保留原回执。"
                }
                require(original == revision) { "相册原件已经变化，请保留原回执并核对文件。" }
            }
            val inspected = RecordMediaInspector(context).inspect(id, item.name, System.currentTimeMillis(), cancel, item)
            require(inspected.media != null) { "目前无法核对本机预览，请刷新相册后重试。" }
            require(readGalleryRevision(context, item, cancel) == revision) { "预览时文件发生变化，请重新打开。" }
            Selection(item, destination, revision, inspected)
        }) { selected ->
            val info = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                val pad = (16 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
                selected.inspection.thumbnail?.let { bitmap ->
                    addView(ImageView(activity).apply { setImageBitmap(bitmap); contentDescription = selected.item.name },
                        ViewGroup.LayoutParams.MATCH_PARENT, 10 * pad)
                }
                addView(TextView(activity).apply {
                    text = "保存时间 " + formatTime(selected.item.modified) + "\n接收会话 " + selected.destination.target +
                        "\n仅将此文件加入" + (if (scope == LogMediaScope.HISTORY) "历史" else "实时") + "任务，手动开始后发送。"
                })
            }
            dialog(AlertDialog.Builder(activity).setTitle(selected.item.name).setView(info)
                .setNegativeButton("取消", null).setPositiveButton("确认补选这一个文件") { _, _ ->
                    enqueue(selected, scope, sentAt)
                })
        }
    }

    private fun enqueue(selected: Selection, scope: LogMediaScope, sentAt: Long?) {
        read({ cancel ->
            val current = GalleryScanner(context).findExact(selected.item.id, cancel)
            require(current == selected.item && readGalleryRevision(context, selected.item, cancel) == selected.revision) {
                "原件已移除或发生变化，请重新预览。"
            }
            require(SyncService.withPausedSync {
                if (galleryDestination(context, selected.item, scope) != selected.destination) false
                else SyncDbHelper.withDb(context) { db -> db.queueGalleryReview(GalleryReviewRequest(
                    selected.item.id, selected.item.name, selected.revision, selected.destination.binding, scope), sentAt) }
            } == true) { "未加入队列。请检查任务已暂停、没有待核对回执，且此文件尚未加入队列，目标仍然有效。" }
        }) {
            message("已保存本次单文件补选，手动开始对应同步即可发送。")
            changed()
        }
    }

    private fun formatTime(seconds: Long): String =
        DateFormat.getDateTimeInstance().format(Date(seconds * 1000L))

    override fun close() {
        closed = true
        signal?.cancel()
        activeFuture?.cancel(false)
        activeFuture = null
        if (ownsWorker) worker.shutdownNow()
        prompt?.dismiss()
        picker?.dismiss()
    }
}
