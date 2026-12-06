package com.local.tgphotosync

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest

internal open class RecordingProblem(message: String) : Exception(message)
internal class RecordingTargetBlocked(message: String) : RecordingProblem(message)

internal object RecordingSettings {
    fun prefs(context: Context) = context.getSharedPreferences("recorder_sync", Context.MODE_PRIVATE)

}

internal class RecordingPump(
    private val cache: File,
    private val journal: RecordingJournal,
    private val target: String,
    private val active: () -> Unit,
    private val status: (String) -> Unit,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val describe: (RecordingFile) -> RecordingFile = { it },
    private val live: Boolean = false,
    private val onRejectedCredential: (Int) -> Boolean = { false },
    private val includeCallParticipant: () -> Boolean = { false }
) {
    private data class Observation(val revision: RecordingRevision, val since: Long)
    private class SourceChanged : Exception()
    private class UnconfirmedContent : Exception()
    private class SelectionChanged : java.util.concurrent.CancellationException()
    private class CaptionConsentRevoked : Exception()
    private val observed = HashMap<String, Observation>()
    private val readAttempts = HashMap<String, Int>()

    private fun tryReadingLater(file: RecordingFile, reason: String) {
        val attempt = (readAttempts[file.id] ?: 0) + 1
        readAttempts[file.id] = attempt
        observed[file.id] = Observation(file.revision, now())
        if (live && attempt >= 3) observed[file.id] = Observation(file.revision, now() + 60_000L)
        if (live || attempt < 3) journal.put(file, target, "retry", "$reason 将自动重试。",
            logStage = UploadLogStage.READ_RETRY)
        else journal.put(file, target, "fail", "$reason 请确认录音可以播放后点「重试失败录音」。",
            logStage = UploadLogStage.READ_RETRY)
    }

    // Wake when the first unfinished file has had six seconds to settle, even if MediaStore stays silent.
    fun nextCheckDelay(): Long {
        val time = now()
        return observed.values.map { it.since + 6_000L - time }.filter { it > 0 }
            .minOrNull()?.coerceAtMost(60_000L) ?: if (live && observed.isEmpty()) 60_000L else 10_000L
    }

    fun requireNoPending() {
        if (journal.pending(target.takeIf { live }) != null)
            throw RecordingTargetBlocked("有一条录音待核对。请到 Telegram 查看是否已收到，再回到这次同步的页面确认。")
    }

    fun pass(files: List<RecordingFile>, metadata: (RecordingFile) -> RecordingFile?,
             open: (RecordingFile) -> InputStream, sender: TelegramSender,
             selected: ((RecordingFile) -> Boolean)? = null, guard: (((() -> Unit)?) -> Unit)? = null,
             finishEmpty: Boolean = false, onParentSent: () -> Unit = {}) {
        requireNoPending()
        val terminal = journal.terminalStates(target, files)
        observed.keys.retainAll(files.mapTo(HashSet()) { it.id })
        readAttempts.keys.retainAll(observed.keys)
        val candidates = files.filter { it.id !in terminal }
        val time = now()
        // 先一次性观察全部候选，积压一百份旧录音也只需等一次稳定窗口。
        for (file in candidates) {
            val previous = observed[file.id]
            if (previous?.revision != file.revision) {
                readAttempts.remove(file.id)
                observed[file.id] = Observation(file.revision, time)
                journal.noteUploadEvent(file.id, "observed", UploadLogStage.DISCOVERED)
            }
        }
        for (file in candidates) {
            active()
            if (selected?.invoke(file) == false) continue
            if (time - observed.getValue(file.id).since < 6_000L) continue
            if (file.size == 0L) {
                if (finishEmpty) tryReadingLater(file, "[MEDIA-EMPTY] 录音文件为空。")
                continue
            }
            fun checkSelected() {
                if (selected?.invoke(file) == false) throw SelectionChanged()
            }
            fun checkRevision() {
                active()
                checkSelected()
                if (!file.sameVersion(metadata(file))) throw SourceChanged()
            }
            fun checkDigest(digest: String) {
                if (file.expectedDigest != null && file.expectedDigest != digest) throw UnconfirmedContent()
            }
            fun transmitOnce(row: RecordingFile, staged: File, size: Long, details: RecordingFile,
                             participant: String?, part: String?, hash: String?) {
                guard?.invoke(::checkSelected)
                try {
                    sender.sendDocument(target, row.name, recordingCaption(details, participant, part), size,
                        beforeTransmit = {
                            checkRevision()
                            journal.put(row, target, "pending", "请在接收会话核对是否收到", hash)
                            try { checkSelected() } catch (changed: SelectionChanged) {
                                journal.clearUnsent(row.id, target)
                                throw changed
                            }
                        },
                        definitelyNotDelivered = {
                            journal.clearUnsent(row.id, target)
                            guard?.invoke(::checkSelected)
                        },
                        onRequestStart = {
                            checkRevision()
                            if (participant != null && !includeCallParticipant()) throw CaptionConsentRevoked()
                            journal.noteUploadEvent(row.id, "observed", UploadLogStage.REQUEST)
                        },
                        onRetry = { phase, issue -> journal.noteUploadEvent(row.id, "retry", phase, issue) },
                        open = staged::inputStream)
                    journal.put(row, target, "sent", digest = hash, logStage = UploadLogStage.RECEIPT)
                } catch (unknown: DeliveryUnconfirmed) {
                    journal.noteUnconfirmed(row.id, target, UploadIssue.fromLegacyDetail(unknown.diagnostic))
                    throw RecordingTargetBlocked(unknown.diagnostic + " 请查看接收会话并核对发送记录。")
                } finally { guard?.invoke(null) }
            }
            fun transmit(row: RecordingFile, staged: File, size: Long, details: RecordingFile, part: String?, hash: String?) {
                val participant = if (includeCallParticipant()) recordingCallParticipant(details) else null
                try {
                    transmitOnce(row, staged, size, details, participant, part, hash)
                } catch (_: CaptionConsentRevoked) {
                    transmitOnce(row, staged, size, details, null, part, hash)
                }
            }
            try {
                checkRevision()
                val details = describe(file)
                val checkRead = { active(); checkSelected() }
                val plan = if (file.size < 0 || file.size > RECORDING_SINGLE_LIMIT) {
                    status("正在校验录音内容")
                    open(file).use { planRecordingParts(it, checkRead) }.also {
                        if (file.size >= 0 && it.size != file.size) throw SourceChanged()
                        checkRevision()
                    }
                } else null
                if (plan != null && plan.size > RECORDING_SINGLE_LIMIT) {
                    val hash = android.util.Base64.encodeToString(plan.digest, android.util.Base64.NO_WRAP)
                    checkDigest(hash)
                    if (journal.reviewLegacyIfNeeded(file, target, hash))
                        throw RecordingTargetBlocked("旧版录音回执需要核对，请到原会话确认。")
                    if (!journal.hasSent(target, hash)) {
                        journal.noteUploadEvent(file.id, "observed", UploadLogStage.READABLE)
                        open(file).use { input ->
                            sendRecordingParts(cache, file, target, plan, input, journal, checkRead) { row, staged, size, partLabel ->
                                status(partLabel)
                                transmit(row, staged, size, details, partLabel, null)
                            }
                        }
                        journal.put(file, target, "sent", digest = hash, logStage = UploadLogStage.RESULT)
                        onParentSent()
                    } else journal.put(file, target, "skip", "此目标已有相同内容的回执。", digest = hash, logStatus = "skip",
                        issue = UploadIssue.of("AUDIO-DUPLICATE"))
                } else {
                    val digest = MessageDigest.getInstance("SHA-256")
                    OriginalMediaStage.withStaged(cache, checkRead, { consume ->
                        open(file).use { input -> consume(DigestInputStream(input, digest)) }
                    }) { staged, size ->
                        if (file.size >= 0 && size != file.size) throw SourceChanged()
                        checkRevision()
                        journal.noteUploadEvent(file.id, "observed", UploadLogStage.READABLE)
                        val hash = android.util.Base64.encodeToString(digest.digest(), android.util.Base64.NO_WRAP)
                        checkDigest(hash)
                        if (journal.reviewLegacyIfNeeded(file, target, hash))
                            throw RecordingTargetBlocked("旧版录音回执需要核对，请到原会话确认。")
                        if (!journal.hasSent(target, hash)) {
                            status("正在发送录音")
                            transmit(file, staged, size, details, null, hash)
                            onParentSent()
                        } else journal.put(file, target, "skip", "此目标已有相同内容的回执。", digest = hash, logStatus = "skip",
                            issue = UploadIssue.of("AUDIO-DUPLICATE"))
                    }
                }
                observed.remove(file.id)
            } catch (_: SelectionChanged) {
                observed.remove(file.id)
            } catch (_: UnconfirmedContent) {
                journal.put(file, target, "changed", "文件内容已变化，请重新选择本文件。",
                    issue = UploadIssue.of("MEDIA-CHANGED"))
                observed.remove(file.id)
            } catch (_: SourceChanged) {
                journal.noteUploadEvent(file.id, "retry", UploadLogStage.READ_RETRY, UploadIssue.of("MEDIA-CHANGED"))
                observed.remove(file.id)
            } catch (failure: MediaFailure) {
                if (failure.scope != FailureScope.ITEM) {
                    val issue = UploadIssue.fromLegacyDetail(failure.diagnostic)
                    journal.noteUploadEvent(file.id, "fail", issue.failureStage(failure.diagnostic), issue)
                    if (failure.scope == FailureScope.BOT_AUTH && failure.code == "TG-401") {
                        if (!onRejectedCredential(401)) throw RecordingProblem("Telegram 已拒绝此令牌。请检查手机存储并保存新令牌。")
                        throw RecordingProblem("Telegram 已拒绝此令牌。请更换本任务的机器人令牌，再核验接收目标。")
                    }
                    if (failure.scope == FailureScope.CHANNEL) throw RecordingTargetBlocked(failure.diagnostic)
                    throw RecordingProblem(failure.diagnostic)
                }
                if (failure.code in setOf("MEDIA-READ", "MEDIA-EMPTY", "MEDIA-STAGE"))
                    tryReadingLater(file, failure.diagnostic)
                else {
                    val issue = UploadIssue.fromLegacyDetail(failure.diagnostic)
                    journal.put(file, target, failure.status, failure.diagnostic,
                        logStage = issue.failureStage(failure.diagnostic), issue = issue)
                }
            } catch (_: IOException) {
                tryReadingLater(file, "[AUDIO-READ] 暂时无法读取录音。")
            }
        }
    }
}
