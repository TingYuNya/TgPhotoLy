package com.local.tgphotosync

import android.content.Context
import android.database.SQLException
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.text.format.DateUtils
import android.text.format.Formatter
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal class SyncRecordsScreen(
    private val activity: MainActivity,
    root: View,
    private val primaryScope: LogMediaScope = LogMediaScope.REALTIME,
    embedded: Boolean = false,
    private val onPendingReviewChanged: () -> Unit,
    private val onScopeChanged: (LogMediaScope) -> Unit = {}
) : AutoCloseable {
    private val dbExecutor = Executors.newSingleThreadExecutor()
    private val mediaExecutor = Executors.newSingleThreadExecutor()
    private val mediaInspector = RecordMediaInspector(activity.applicationContext)
    private val dateFormat = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    private val list = root.findViewById<ListView>(R.id.syncLogList)
    private val scopeTitle = root.findViewById<TextView>(R.id.recordScopeTitle)
    private val scopeRealtimeButton = root.findViewById<Button?>(R.id.btnScopeRealtime)
    private val scopeHistoryButton = root.findViewById<Button?>(R.id.btnScopeHistory)
    private val switchScopeButton = root.findViewById<Button>(R.id.btnRecordLegacyScope)
    private val legacyHint = root.findViewById<TextView>(R.id.recordLegacyScopeHint)
    private val logButton = root.findViewById<Button>(R.id.btnRecordLog)
    private val failureButton = root.findViewById<Button>(R.id.btnRecordFailures)
    private val pendingButton = root.findViewById<Button>(R.id.btnRecordPending)
    private val refreshButton = root.findViewById<View>(R.id.btnRefreshRecords)
    private val pager = root.findViewById<View>(R.id.recordPager)
    private val pageNumber = root.findViewById<TextView>(R.id.recordPageNumber)
    private val previous = root.findViewById<Button>(R.id.btnPreviousSyncLog)
    private val next = root.findViewById<Button>(R.id.btnNextSyncLog)
    private val header = activity.layoutInflater.inflate(R.layout.record_list_header, list, false)
    private val filterGroup = header.findViewById<View>(R.id.recordFilters)
    private val summary = header.findViewById<TextView>(R.id.syncLogPageStatus)
    private val retryAll = header.findViewById<Button>(R.id.btnRetryAllFailures)
    private val retryReads = header.findViewById<Button>(R.id.btnRetryLocalReads)
    private val uncertain = header.findViewById<Button>(R.id.btnUncertainGallery)
    private val galleryReview = GalleryReviewDialog(activity, ::refresh)
    private val filters = listOf(
        null to header.findViewById<Button>(R.id.btnFilterAll),
        "ok" to header.findViewById<Button>(R.id.btnFilterSuccess),
        "fail" to header.findViewById<Button>(R.id.btnFilterFailure),
        "skip" to header.findViewById<Button>(R.id.btnFilterSkip)
    )

    private enum class Mode { LOG, FAILURES, PENDING }
    private enum class Resolution { SAVED, NOT_FOUND, SYNC_ACTIVE, ERROR }

    private var mode = Mode.LOG
    private var scope = primaryScope
    private var currentFilter: String? = null
    private var offset = 0
    private var generation = 0
    private var loaded = false
    private var closed = false
    private var retrying = false
    private var canRetryAll = false
    private var prompt: AlertDialog? = null

    private data class Row(
        val fileName: String?,
        val detail: String,
        val time: Long,
        val status: String,
        val mediaId: String,
        val retryAvailable: Boolean = false,
        val pending: SyncDbHelper.PendingDelivery? = null
    )

    private data class Page(
        val offset: Int,
        val rows: List<Row>,
        val hasNext: Boolean,
        val failures: SyncDbHelper.FailureCounts? = null
    )

    init {
        if (embedded) {
            root.isSaveFromParentEnabled = false
            root.setPaddingRelative(0, root.paddingTop, 0, root.paddingBottom)
            list.setPaddingRelative(list.paddingStart, list.paddingTop, list.paddingEnd, 0)
            list.isNestedScrollingEnabled = true
        }
        list.addHeaderView(header, null, false)
        list.adapter = RecordsAdapter(emptyList())
        list.setOnItemClickListener { parent, _, position, _ ->
            (parent.getItemAtPosition(position) as? Row)?.let(::openRow)
        }
        logButton.setOnClickListener { if (mode != Mode.LOG) showMode(Mode.LOG) }
        failureButton.setOnClickListener { if (mode != Mode.FAILURES) showMode(Mode.FAILURES) }
        pendingButton.setOnClickListener { if (mode != Mode.PENDING) showMode(Mode.PENDING) }

        scopeRealtimeButton?.setOnClickListener {
            if (scope != LogMediaScope.REALTIME) {
                selectScope(LogMediaScope.REALTIME)
                load(0)
            }
        }
        scopeHistoryButton?.setOnClickListener {
            if (scope != LogMediaScope.HISTORY) {
                selectScope(LogMediaScope.HISTORY)
                load(0)
            }
        }
        switchScopeButton.setOnClickListener {
            val nextScope = if (scopeRealtimeButton != null) {
                LogMediaScope.LEGACY
            } else {
                if (scope == LogMediaScope.LEGACY) primaryScope else LogMediaScope.LEGACY
            }
            if (scope != nextScope) {
                selectScope(nextScope)
                load(0)
            }
        }
        refreshButton.setOnClickListener { refresh() }
        previous.setOnClickListener { load((offset - PAGE_SIZE).coerceAtLeast(0)) }
        next.setOnClickListener { load(offset + PAGE_SIZE) }
        retryAll.setOnClickListener { confirmRetry(null) }
        retryReads.setOnClickListener {
            val selected = scope
            showPrompt(AlertDialog.Builder(activity).setTitle(R.string.gallery_retry_reads)
                .setMessage("将本任务中尚未成功且没有待核对回执的原文件读取失败项加入重试队列。")
                .setNegativeButton(R.string.cancel_action, null)
                .setPositiveButton(R.string.failure_retry_confirm) { _, _ -> retry(selected, null, localReadsOnly = true) })
        }
        uncertain.setOnClickListener { galleryReview.openUncertain() }
        for ((status, button) in filters) {
            button.setOnClickListener {
                if (currentFilter != status) {
                    currentFilter = status
                    load(0)
                }
            }
        }
        updateControls()
    }

    fun show(failures: Boolean = false, pending: Boolean = false, scope: LogMediaScope = primaryScope) {
        selectScope(scope)
        showMode(when {
            pending -> Mode.PENDING
            failures -> Mode.FAILURES
            else -> Mode.LOG
        })
    }

    fun showTransferResult(status: String, scope: LogMediaScope = primaryScope) {
        selectScope(scope)
        currentFilter = status
        mode = Mode.LOG
        load(0)
    }

    private fun selectScope(next: LogMediaScope) {
        if (scope == next) {
            onScopeChanged(scope)
            return
        }
        scope = next
        currentFilter = null
        loaded = false
        onScopeChanged(scope)
    }

    private fun showMode(next: Mode) {
        val modeChanged = mode != next
        mode = next
        if (modeChanged || !loaded) load(0) else refresh()
    }

    fun refresh() {
        load(offset)
    }

    private fun updateControls() {
        scopeTitle.setText(scopeLabel(scope))
        val viewingLegacy = scope == LogMediaScope.LEGACY
        if (scopeRealtimeButton != null && scopeHistoryButton != null) {
            scopeRealtimeButton.isSelected = scope == LogMediaScope.REALTIME
            scopeHistoryButton.isSelected = scope == LogMediaScope.HISTORY
            switchScopeButton.isSelected = viewingLegacy
            switchScopeButton.setText(R.string.records_chip_legacy)
        } else {
            switchScopeButton.setText(if (viewingLegacy) R.string.records_scope_back else R.string.records_scope_legacy)
        }
        legacyHint.isVisible = viewingLegacy
        logButton.isSelected = mode == Mode.LOG
        failureButton.isSelected = mode == Mode.FAILURES
        pendingButton.isSelected = mode == Mode.PENDING
        filterGroup.isVisible = mode == Mode.LOG
        filters.forEach { (status, button) -> button.isSelected = currentFilter == status }
        retryAll.isVisible = mode == Mode.FAILURES && canRetryAll
        retryAll.isEnabled = canRetryAll && !retrying
        retryReads.isVisible = mode == Mode.FAILURES && canRetryAll && scope == LogMediaScope.HISTORY
        retryReads.isEnabled = !retrying
        uncertain.isVisible = scope == LogMediaScope.HISTORY && mode == Mode.LOG
    }

    private fun load(requestedOffset: Int) {
        if (closed) return
        loaded = true
        offset = requestedOffset
        val requestedMode = mode
        val requestedScope = scope
        val requestedFilter = currentFilter
        val request = ++generation
        canRetryAll = false
        updateControls()
        renderSummary(activity.getString(when (requestedMode) {
            Mode.FAILURES -> R.string.failure_records_loading
            Mode.PENDING -> R.string.records_pending_loading
            Mode.LOG -> R.string.sync_log_loading
        }))
        list.adapter = RecordsAdapter(emptyList())
        previous.isEnabled = false
        next.isEnabled = false
        refreshButton.isEnabled = false
        pager.isVisible = false
        val context = activity.applicationContext
        dbExecutor.execute {
            val result = try {
                SyncDbHelper(context).use { db ->
                    getPage(db, requestedScope, requestedMode, requestedFilter, requestedOffset, context)
                }
            } catch (_: SQLException) {
                null
            }
            activity.runOnUiThread {
                if (closed || request != generation) return@runOnUiThread
                refreshButton.isEnabled = true
                if (result == null) {
                    renderSummary(activity.getString(when (requestedMode) {
                        Mode.FAILURES -> R.string.failure_records_error
                        Mode.PENDING -> R.string.records_pending_error
                        Mode.LOG -> R.string.sync_log_error
                    }), R.drawable.ic_record_refresh)
                } else {
                    render(result)
                }
            }
        }
    }

    private fun getPage(
        db: SyncDbHelper, scope: LogMediaScope, requestedMode: Mode, filter: String?, requestedOffset: Int, context: Context
    ): Page {
        if (requestedMode == Mode.PENDING) {
            return getPendingPage(db, scope, requestedOffset, context)
        }
        if (requestedMode == Mode.FAILURES) {
            val counts = db.getFailureCounts(scope)
            val total = counts.failed + counts.queued
            val lastOffset = ((total - 1).coerceAtLeast(0) / PAGE_SIZE) * PAGE_SIZE
            val position = requestedOffset.coerceAtMost(lastOffset)
            val rows = db.getFailureRecords(scope, position, PAGE_SIZE).map {
                Row(it.fileName, it.detail, it.updatedAt, it.status, it.mediaId, it.status == "fail")
            }
            return Page(position, rows, position + PAGE_SIZE < total, counts)
        }
        val records = db.getSyncLog(scope, filter, requestedOffset, PAGE_SIZE + 1)
        val rows = records.take(PAGE_SIZE).map { Row(it.fileName, it.detail, it.updatedAt, it.status, it.mediaId) }
        return Page(requestedOffset, rows, records.size > PAGE_SIZE)
    }

    private fun getPendingPage(db: SyncDbHelper, scope: LogMediaScope, requestedOffset: Int, context: Context): Page {
        val requested = db.getPendingDeliveries(scope, requestedOffset, PAGE_SIZE + 1)
        val position = if (requested.isEmpty() && requestedOffset > 0) 0 else requestedOffset
        val pending = if (position == requestedOffset) requested else db.getPendingDeliveries(scope, 0, PAGE_SIZE + 1)
        if (pending.isEmpty()) return Page(position, emptyList(), false)
        val channels = currentTargets(context, scope).associateByTo(mutableMapOf(), ::telegramChannelKey)
        if (scope != LogMediaScope.LEGACY && pending.any { it.channelKey !in channels }) {
            val otherScope = if (scope == LogMediaScope.HISTORY) LogMediaScope.REALTIME else LogMediaScope.HISTORY
            currentTargets(context, otherScope).filter { it.toLongOrNull() != null }
                .associateByTo(channels, ::telegramChannelKey)
        }
        val recordedTimeFormat = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM)
        val rows = pending.take(PAGE_SIZE).map { record ->
            val title = if (record.divider) context.getString(R.string.records_pending_divider) else record.fileName
            val channel = channels[record.channelKey]?.let(context::savedForwardingTargetLabel)
                ?: context.getString(R.string.records_pending_unknown_channel)
            val diagnostic = record.diagnostic ?: context.getString(R.string.records_pending_unknown_reason)
            val recordedTime = record.updatedAt.takeIf { it > 0 }
                ?.let { recordedTimeFormat.format(Date(it)) } ?: context.getString(R.string.trace_unknown)
            Row(
                title, diagnostic + "\n" + context.getString(
                    R.string.records_pending_destination, record.date, recordedTime, channel
                ),
                record.updatedAt, "pending", record.mediaId, pending = record
            )
        }
        return Page(position, rows, pending.size > PAGE_SIZE)
    }

    private fun currentTargets(context: Context, scope: LogMediaScope): Collection<String> {
        fun history(): List<String> {
            val config = runCatching { ForwardingRoutes.activeConfig(context) }.getOrNull() ?: return emptyList()
            val saved = ForwardingRoutes.load(context)
            return config.channels.values + (saved?.years?.values.orEmpty() + listOfNotNull(saved?.unified))
                .map { it.chatId.toString() }
        }
        fun realtime(): Collection<String> {
            val config = runCatching { RealtimeSyncSettings.activeConfig(context, restoring = true) }.getOrNull()
            val saved = LiveRouteSlot.entries.mapNotNull { slot ->
                RealtimeSyncSettings.load(context, slot).target?.toLongOrNull()?.toString()
            }
            return saved + config?.channels?.values.orEmpty() + LiveForwardRoutes.photoRoutes(context, restoring = true).targets
        }
        return when (scope) {
            LogMediaScope.HISTORY -> history()
            LogMediaScope.REALTIME -> realtime()
            LogMediaScope.LEGACY -> history() + realtime() + ForwardingRoutes.legacyDraft(context).values
        }
    }

    private fun render(page: Page) {
        offset = page.offset
        canRetryAll = (page.failures?.failed ?: 0) > 0
        updateControls()
        val message = when {
            mode == Mode.PENDING && page.rows.isEmpty() -> activity.getString(R.string.records_pending_empty)
            mode == Mode.PENDING -> activity.getString(R.string.records_pending_page,
                page.offset + 1, page.offset + page.rows.size)
            page.failures != null && page.failures.failed + page.failures.queued == 0 ->
                activity.getString(R.string.failure_records_empty)
            page.failures != null ->
                activity.getString(R.string.records_failed_summary, page.failures.failed, page.failures.queued)
            page.rows.isEmpty() -> activity.getString(R.string.sync_log_empty)
            else -> activity.getString(R.string.sync_log_page, page.offset + 1, page.offset + page.rows.size)
        }
        val waiting = SyncService.snapshot.connectionWait?.takeIf { runningTaskHandles(scope) }
        renderSummary(listOfNotNull(waiting, message).joinToString("\n\n"),
            if (page.rows.isEmpty() && waiting == null) R.drawable.ic_records else 0)
        list.adapter = RecordsAdapter(page.rows)
        list.setSelection(0)
        previous.isEnabled = page.offset > 0
        next.isEnabled = page.hasNext
        pager.isVisible = previous.isEnabled || next.isEnabled
        pageNumber.text = activity.getString(R.string.records_page_number, page.offset / PAGE_SIZE + 1)
    }

    private fun renderSummary(message: CharSequence, icon: Int = 0) {
        summary.text = message
        summary.gravity = if (icon != 0) Gravity.CENTER else Gravity.START
        summary.setCompoundDrawablesRelativeWithIntrinsicBounds(0, icon, 0, 0)
    }

    private fun resolveAccentInk(): Int {
        val out = TypedValue()
        return if (activity.theme.resolveAttribute(R.attr.tgAccentInk, out, true)) {
            if (out.resourceId != 0) ContextCompat.getColor(activity, out.resourceId) else out.data
        } else {
            ContextCompat.getColor(activity, R.color.app_accent_ink)
        }
    }

    private inner class RecordsAdapter(rows: List<Row>) : ArrayAdapter<Row>(activity, R.layout.item_sync_record, rows) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: activity.layoutInflater.inflate(R.layout.item_sync_record, parent, false)
            val row = requireNotNull(getItem(position))
            view.findViewById<TextView>(R.id.failureFileName).text = name(row)
            val statusLabel = statusLabel(row)
            val timeLabel = dateFormat.format(Date(row.time))
            val timeView = view.findViewById<TextView?>(R.id.recordRowTime)
            view.findViewById<TextView>(R.id.recordRowMeta).apply {
                text = if (timeView != null) statusLabel else metadata(row)
                val color = when (row.status) {
                    "ok" -> ContextCompat.getColor(activity, R.color.app_muted)
                    "fail" -> ContextCompat.getColor(activity, R.color.app_danger)
                    "skip", "pending" -> ContextCompat.getColor(activity, R.color.app_warning)
                    "retry" -> resolveAccentInk()
                    else -> ContextCompat.getColor(activity, R.color.app_muted)
                }
                setTextColor(color)
            }
            timeView?.text = timeLabel
            view.findViewById<TextView>(R.id.failureDescription).apply {
                isVisible = row.detail.isNotBlank() || row.status == "fail"
                text = reason(row)
            }
            val action = if (row.pending == null) R.string.record_view_details else R.string.records_pending_view
            view.findViewById<TextView>(R.id.recordRowAction).setText(action)
            val content = listOfNotNull(metadata(row), name(row), row.detail.takeIf { it.isNotBlank() },
                activity.getString(action))
            view.contentDescription = content.joinToString("\n")
            return view
        }
    }

    private fun openRow(row: Row) {
        if (row.pending?.let { it.divider || it.mediaId.startsWith("archive:") } == true) {
            showPrompt(configurePendingButtons(
                AlertDialog.Builder(activity).setTitle(name(row)).setMessage(pendingReason(row)), row
            ))
            return
        }
        val detail = activity.layoutInflater.inflate(R.layout.dialog_record_media, null)
        detail.findViewById<TextView>(R.id.recordDetailStatus).text = metadata(row)
        detail.findViewById<TextView>(R.id.recordDetailReason).text =
            if (row.pending == null) reason(row) else pendingReason(row)
        val builder = AlertDialog.Builder(activity).setTitle(name(row)).setView(detail)
        if (row.pending != null) {
            configurePendingButtons(builder, row)
        } else if (row.retryAvailable) {
            builder.setNegativeButton(R.string.close_dialog, null)
                .setPositiveButton(R.string.failure_retry_one) { _, _ -> confirmRetry(row) }
        } else if (row.isOversized) {
            builder.setNegativeButton(R.string.close_dialog, null)
                .setPositiveButton(R.string.transfer_oversized_manual) { _, _ ->
                    AdvancedToolsGate.open(activity) { activity.startActivity(LargeFileActivity.intent(activity)) }
                }
        } else if (row.status == "ok" && row.mediaId.startsWith("img_") && scope != LogMediaScope.LEGACY) {
            val selectedScope = scope
            builder.setNegativeButton(R.string.close_dialog, null)
                .setPositiveButton(R.string.motion_resend) { _, _ ->
                    galleryReview.preview(row.mediaId, selectedScope, row.time)
                }
        } else {
            builder.setPositiveButton(R.string.close_dialog, null)
        }
        val signal = CancellationSignal()
        val traceScope = scope
        var task: Future<*>? = null
        val dialog = showPrompt(builder) {
            task?.cancel(true)
            signal.cancel()
        }
        task = mediaExecutor.submit {
            val timeline = try {
                SyncDbHelper(activity.applicationContext).use { db ->
                    val trace = db.mediaTrace(row.mediaId, traceScope)?.takeIf { it.discoveredMs <= row.time }
                    formatTrace(trace)
                }
            } catch (_: SQLException) {
                activity.getString(R.string.trace_unavailable)
            }
            activity.runOnUiThread {
                if (!closed && prompt === dialog && dialog.isShowing) {
                    detail.findViewById<TextView>(R.id.recordDetailReason).append("\n\n$timeline")
                }
            }
            val result = try {
                mediaInspector.inspect(row.mediaId, row.fileName?.takeIf { it.isNotBlank() }, row.time, signal)
            } catch (_: OperationCanceledException) {
                return@submit
            }
            activity.runOnUiThread {
                if (!closed && prompt === dialog && dialog.isShowing) renderMedia(detail, result)
            }
        }
    }

    private fun formatTrace(trace: MediaTrace?): String {
        if (trace == null) return activity.getString(R.string.trace_no_data)
        val clock = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
        fun whenRecorded(at: Long?) = at?.let { clock.format(Date(it)) } ?: activity.getString(R.string.trace_unknown)
        return listOf(
            activity.getString(R.string.trace_title),
            activity.getString(R.string.trace_added, whenRecorded(trace.publishedEstimateMs)),
            activity.getString(R.string.trace_detected, whenRecorded(trace.discoveredMs)),
            activity.getString(R.string.trace_readable, whenRecorded(trace.readableMs)),
            activity.getString(R.string.trace_request, whenRecorded(trace.requestMs)),
            activity.getString(R.string.trace_receipt, whenRecorded(trace.receiptMs))
        ).joinToString("\n")
    }

    private fun pendingReason(row: Row): String = listOfNotNull(
        row.detail,
        activity.getString(R.string.records_pending_pause_first).takeIf { SyncService.snapshot.running },
        pendingResumeHint().takeUnless { SyncService.snapshot.running || scope == LogMediaScope.HISTORY }
    ).joinToString("\n\n")

    private fun pendingResumeHint(): String = activity.getString(
        R.string.records_pending_resume_realtime, activity.getString(R.string.overview_realtime_start)
    )

    private fun configurePendingButtons(builder: AlertDialog.Builder, row: Row): AlertDialog.Builder {
        if (retrying) return builder.setPositiveButton(R.string.close_dialog, null)
        if (SyncService.snapshot.running) {
            return builder.setNegativeButton(R.string.close_dialog, null)
                .setPositiveButton(R.string.records_pause_album) { _, _ ->
                    SyncService.pause(activity)
                    Toast.makeText(activity, R.string.records_pause_album_next, Toast.LENGTH_LONG).show()
                    refresh()
                }
        }
        return builder.setNeutralButton(R.string.close_dialog, null)
            .setPositiveButton(R.string.records_pending_delivered) { _, _ -> confirmPendingResult(row, true) }
            .setNegativeButton(R.string.records_pending_retry) { _, _ -> confirmPendingResult(row, false) }
    }

    private fun confirmPendingResult(row: Row, delivered: Boolean) {
        val pending = row.pending ?: return
        if (closed || retrying) return
        if (SyncService.snapshot.running) {
            Toast.makeText(activity, R.string.records_pending_pause_first, Toast.LENGTH_LONG).show()
            return
        }
        val action = if (delivered) R.string.records_pending_delivered else R.string.records_pending_retry
        val explanation = if (delivered) R.string.records_pending_delivered_confirm else R.string.records_pending_retry_confirm
        val message = listOf(name(row), row.detail, activity.getString(explanation)).joinToString("\n\n")
        showPrompt(AlertDialog.Builder(activity).setTitle(action).setMessage(message)
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(R.string.records_pending_confirm) { _, _ -> resolvePending(pending, delivered) })
    }

    private fun resolvePending(pending: SyncDbHelper.PendingDelivery, delivered: Boolean) {
        if (closed || retrying) return
        retrying = true
        updateControls()
        renderSummary(activity.getString(R.string.records_pending_resolving))
        val context = activity.applicationContext
        dbExecutor.execute {
            val result = try {
                if (SyncService.snapshot.running || !SyncService.awaitStoppedForRules(10_000L)) {
                    Resolution.SYNC_ACTIVE
                } else {
                    val saved = SyncService.withPausedSync {
                        SyncDbHelper(context).use { it.resolvePendingDelivery(pending.id, delivered, pending.scope) }
                    }
                    when (saved) {
                        true -> Resolution.SAVED
                        false -> Resolution.NOT_FOUND
                        null -> Resolution.SYNC_ACTIVE
                    }
                }
            } catch (_: SQLException) {
                Resolution.ERROR
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                Resolution.ERROR
            }
            activity.runOnUiThread {
                if (closed) return@runOnUiThread
                retrying = false
                val message = when (result) {
                    Resolution.SAVED -> if (delivered) R.string.records_pending_marked_received else R.string.records_pending_marked_retry
                    Resolution.NOT_FOUND -> R.string.records_pending_stale
                    Resolution.SYNC_ACTIVE -> R.string.records_pending_pause_first
                    Resolution.ERROR -> R.string.records_pending_save_error
                }
                if (result == Resolution.SAVED || result == Resolution.NOT_FOUND) onPendingReviewChanged()
                val feedback = activity.getString(message)
                Toast.makeText(activity, if (result == Resolution.SAVED && scope == LogMediaScope.REALTIME) "$feedback\n${pendingResumeHint()}" else feedback,
                    Toast.LENGTH_LONG).show()
                refresh()
            }
        }
    }

    private fun renderMedia(detail: View, result: RecordMediaInspector.Inspection) {
        val status = detail.findViewById<TextView>(R.id.recordDetailMediaStatus)
        val media = result.media
        if (media == null) {
            status.setText(result.unavailable ?: R.string.record_media_unavailable)
            return
        }
        val thumbnail = detail.findViewById<ImageView>(R.id.recordDetailThumbnail)
        thumbnail.isVisible = result.thumbnail != null
        thumbnail.setImageBitmap(result.thumbnail)
        thumbnail.contentDescription = activity.getString(
            if (media.isImage) R.string.record_media_photo_preview else R.string.record_media_video_preview
        )
        status.isVisible = result.thumbnail == null
        status.setText(R.string.record_media_preview_unavailable)
        detail.findViewById<TextView>(R.id.recordDetailMediaInfo).apply {
            text = mediaInfo(media)
            isVisible = true
        }
    }

    private fun mediaInfo(media: RecordMediaInspector.Media): String = buildList {
        val kind = activity.getString(if (media.isImage) R.string.record_media_photo else R.string.record_media_video)
        val type = media.mimeType?.let { activity.getString(R.string.record_media_format, kind, it) } ?: kind
        add(activity.getString(R.string.record_media_type, type))
        if (media.bytes > 0) {
            add(activity.getString(R.string.record_media_size, Formatter.formatShortFileSize(activity, media.bytes)))
        }
        if (media.width > 0 && media.height > 0) {
            add(activity.getString(R.string.record_media_dimensions, media.width, media.height))
        }
        if (media.duration > 0) {
            add(activity.getString(R.string.record_media_duration, DateUtils.formatElapsedTime(media.duration / 1_000)))
        }
        if (media.taken > 0) add(activity.getString(R.string.record_media_taken, dateFormat.format(Date(media.taken))))
        if (media.modified in 1..Long.MAX_VALUE / 1_000) {
            add(activity.getString(R.string.record_media_modified, dateFormat.format(Date(media.modified * 1_000))))
        }
    }.joinToString("\n")

    private fun confirmRetry(row: Row?) {
        if (retrying) return
        val selectedScope = scope
        showPrompt(
            AlertDialog.Builder(activity)
                .setTitle(if (row == null) activity.getString(R.string.failure_retry_all) else name(row))
                .setMessage(if (row == null) activity.getString(
                    R.string.records_scope_retry_all, activity.getString(scopeLabel(selectedScope))
                ) else reason(row))
                .setNegativeButton(R.string.cancel_action, null)
                .setPositiveButton(if (row == null) R.string.failure_retry_confirm else R.string.failure_retry_one) { _, _ ->
                    retry(selectedScope, row?.mediaId)
                }
        )
    }

    private fun showPrompt(builder: AlertDialog.Builder, onDismiss: () -> Unit = {}): AlertDialog {
        prompt?.dismiss()
        val dialog = builder.create()
        prompt = dialog
        dialog.setOnDismissListener {
            if (prompt === dialog) prompt = null
            onDismiss()
        }
        dialog.show()
        return dialog
    }

    private fun retry(scope: LogMediaScope, mediaId: String?, localReadsOnly: Boolean = false) {
        if (closed || retrying) return
        retrying = true
        updateControls()
        renderSummary(activity.getString(R.string.records_retrying))
        val context = activity.applicationContext
        dbExecutor.execute {
            val changed = try {
                SyncDbHelper(context).use { db ->
                    db.requestRetry(scope, mediaId, localReadsOnly)
                }
            } catch (_: SQLException) {
                null
            }
            if (changed != null && changed > 0 && runningTaskHandles(scope)) SyncService.requestRescan()
            activity.runOnUiThread {
                if (closed) return@runOnUiThread
                retrying = false
                val message = when {
                    changed == null -> activity.getString(R.string.failure_retry_error)
                    changed == 0 -> activity.getString(R.string.failure_no_longer_failed)
                    runningTaskHandles(scope) -> activity.getString(R.string.failure_retry_queued_running, changed)
                    else -> activity.getString(R.string.records_scope_retry_queued, changed)
                }
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                refresh()
            }
        }
    }

    private fun runningTaskHandles(scope: LogMediaScope): Boolean {
        val state = SyncService.snapshot
        return state.running && when (state.mode) {
            SyncMode.HISTORY_ONLY -> scope != LogMediaScope.REALTIME
            SyncMode.REALTIME_ONLY -> scope != LogMediaScope.HISTORY
            SyncMode.COMBINED -> true
            null -> false
        }
    }

    private fun name(row: Row): String = row.fileName?.takeIf { it.isNotBlank() }
        ?: activity.getString(R.string.failure_no_name)

    private fun statusLabel(row: Row): String {
        val label = when (row.status) {
            "ok" -> R.string.sync_log_succeeded
            "fail" -> R.string.sync_log_failed
            "skip" -> R.string.sync_log_skipped
            "retry" -> R.string.records_waiting_retry
            "pending" -> R.string.records_pending_status
            else -> R.string.sync_log_unknown
        }
        return activity.getString(label)
    }

    private fun metadata(row: Row): String =
        activity.getString(R.string.records_item_meta, statusLabel(row), dateFormat.format(Date(row.time)))

    private val Row.isOversized get() = status == "skip" && UploadIssue.fromLegacyDetail(detail).code == "MEDIA-SIZE"

    private fun reason(row: Row): String = if (row.isOversized) activity.getString(R.string.transfer_oversized_reason)
    else row.detail.ifBlank {
        activity.getString(if (row.status == "ok") R.string.sync_log_uploaded else R.string.failure_no_reason)
    }

    private fun scopeLabel(scope: LogMediaScope): Int = when (scope) {
        LogMediaScope.HISTORY -> R.string.records_scope_history
        LogMediaScope.REALTIME -> R.string.records_scope_realtime
        LogMediaScope.LEGACY -> R.string.records_scope_legacy
    }

    override fun close() {
        galleryReview.close()
        closed = true
        prompt?.dismiss()
        mediaExecutor.shutdownNow()
        dbExecutor.shutdown()
    }

    private companion object {
        const val PAGE_SIZE = 50
    }
}
