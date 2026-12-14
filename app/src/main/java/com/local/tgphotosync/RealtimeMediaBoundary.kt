package com.local.tgphotosync

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.BaseColumns
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import org.json.JSONException
import org.json.JSONObject

internal enum class RealtimeMediaScope { HISTORY, LIVE, UNVERIFIED }

internal class RealtimeMediaBoundary private constructor(
    private val sinceSeconds: Long,
    private val volumeCheckpoints: Map<String, VolumeCheckpoint?>
) {
    internal data class VolumeCheckpoint @JvmOverloads constructor(
        val version: String,
        val generation: Long,
        val pending: Map<String, Long> = emptyMap(),
        val recoveredAt: Long? = null,
        val laterVolume: Boolean = false,
        val firstMount: Boolean = false,
        val existingInSecond: Set<String>? = null,
        val measuredSecond: Long? = null
    )

    internal class Snapshot @JvmOverloads constructor(
        private val sinceSeconds: Long,
        private val activeVolumes: Map<String, VolumeCheckpoint>,
        private val legacyVolumes: Set<String>,
        private val usesGenerations: Boolean,
        val allOriginalVolumesOnline: Boolean = true,
        val unavailableVolumes: Set<String> = emptySet()
    ) {
        private val epochs = activeVolumes.mapValues { mediaIndexEpoch(it.value.version) }

        val recoveredVolumes = activeVolumes.filterValues { it.recoveredAt != null }.mapValues { it.value.version }

        // 只缩小查询范围。重建后旧行交给独立盘点，范围内的候选仍逐条 classify。
        fun selection(volume: String, version: String): MediaSelection? {
            val point = activeVolumes[volume] ?: return null
            if (point.version != version) return null
            val since = point.recoveredAt ?: sinceSeconds
            val added = MediaStore.MediaColumns.DATE_ADDED
            if (!usesGenerations) return MediaSelection("($added >= ? OR $added IS NULL OR $added <= 0)",
                arrayOf(since.toString()))
            val generation = MediaStore.MediaColumns.GENERATION_ADDED
            val floor = point.pending.values.minOrNull()?.let { minOf(point.generation, it - 1) } ?: point.generation
            return MediaSelection("($generation > ? OR $added >= ? OR $generation IS NULL OR $generation <= 0)",
                arrayOf(floor.toString(), since.toString()))
        }

        fun canAssociateLegacy(item: MediaItem): Boolean {
            val volume = item.uri.pathSegments.firstOrNull() ?: return false
            val checkpoint = activeVolumes[volume] ?: return false
            return checkpoint.recoveredAt == null && epochs[volume] == item.id.substringAfter('!', "")
        }

        private enum class Discovery(val scope: RealtimeMediaScope) {
            HISTORY(RealtimeMediaScope.HISTORY), LIVE(RealtimeMediaScope.LIVE),
            UNVERIFIED(RealtimeMediaScope.UNVERIFIED), BACKFILL(RealtimeMediaScope.UNVERIFIED),
            NEW_DOWNLOAD(RealtimeMediaScope.LIVE)
        }

        fun classify(item: MediaItem): RealtimeMediaScope = discovery(item).scope

        fun isBackfill(item: MediaItem): Boolean = discovery(item) == Discovery.BACKFILL

        fun confirmedNewDownload(item: MediaItem): Boolean = discovery(item) == Discovery.NEW_DOWNLOAD

        // 新代次只证明相册刚登记过这一行。暂停后同一版索引也可能重新收录整批旧文件。
        // 同秒及暂缺修改时间的候选仍按原规则等写入完成，后续扫描会用补齐的时间重新判断。
        private fun newlyIndexed(item: MediaItem, recoveredAt: Long?): Discovery {
            if (recoveredAt != null) {
                return if (item.modified >= recoveredAt) Discovery.LIVE else Discovery.UNVERIFIED
            }
            if (item.modified <= 0) return Discovery.LIVE
            // 首次开启可能已过去数周。今天重建的旧行即使晚于首次基准也要保护。
            val oldOnArrival = (item.added ?: 0L) - item.modified >= 86_400L
            if (item.modified >= sinceSeconds && !oldOnArrival) return Discovery.LIVE
            // 下载目录可以使系统自动设置 IS_DOWNLOAD。放行保留原时间的新下载还需可确认的保存应用。
            return if (item.origin == PhotoOrigin.DOWNLOAD && item.trustedFreshSource && (item.added ?: 0L) >= sinceSeconds)
                Discovery.NEW_DOWNLOAD else Discovery.BACKFILL
        }

        private fun discovery(item: MediaItem): Discovery {
            val volume = item.uri.pathSegments.firstOrNull() ?: return Discovery.UNVERIFIED
            val checkpoint = activeVolumes[volume]
            if ('!' in item.id && epochs[volume] != item.id.substringAfter('!')) return Discovery.UNVERIFIED
            val recoveredAt = checkpoint?.recoveredAt
            // 首次见到的卷只把有双重旧时间证据的内容交给历史任务。
            // 已见过的卷重建时行号可能重用，旧记录继续留待核对。
            if (checkpoint?.firstMount == true && (item.added ?: 0) in 1L..sinceSeconds && item.modified in 1L..sinceSeconds) {
                return Discovery.HISTORY
            }
            if (usesGenerations) {
                val boundary = checkpoint ?: return Discovery.UNVERIFIED
                val generation = item.generationAdded?.takeIf { it > 0 }
                if (generation != null) {
                    // 扫描本身排除了待发布行。仅对基准时确实处于待发布状态的同一条目认作新增。
                    val key = item.id.substringBefore('@')
                    if (boundary.pending[key] == generation) return Discovery.LIVE
                    if (generation > boundary.generation) return newlyIndexed(item, recoveredAt)
                    return if (recoveredAt == null) Discovery.HISTORY else Discovery.UNVERIFIED
                }
                // 只在已确认是同一个媒体索引时，缺少代次的记录才能使用入库时间兜底。
            } else if (volume !in legacyVolumes) {
                return Discovery.UNVERIFIED
            }
            val added = item.added?.takeIf { it > 0 } ?: return Discovery.UNVERIFIED
            if (!usesGenerations && added == checkpoint?.measuredSecond && checkpoint.existingInSecond != null &&
                added == (recoveredAt ?: sinceSeconds) && item.id.substringBefore('@') !in checkpoint.existingInSecond) {
                return newlyIndexed(item, recoveredAt)
            }
            if (added > (recoveredAt ?: sinceSeconds)) return newlyIndexed(item, recoveredAt)
            return if (recoveredAt == null) Discovery.HISTORY else Discovery.UNVERIFIED
        }
    }

    fun snapshot(context: Context): Snapshot = synchronized(Companion) {
        // 服务与历史统计可能并发扫描，始终从最后一次已落盘的版本合并各卷基准。
        val current = load(context) ?: this
        val mounted = availableVolumes(context).orEmpty()
        val updated = current.volumeCheckpoints.toMutableMap()
        val active = mutableMapOf<String, VolumeCheckpoint>()
        val usesGenerations = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        for (volume in mounted) {
            val version = mediaIndexVersion(context, volume) ?: continue
            val existing = updated[volume]
            if (existing?.version == version && (!usesGenerations || existing.generation >= 0)) {
                active[volume] = existing
                continue
            }
            val now = System.currentTimeMillis() / 1000L
            val captured = captureVolume(context, volume, now) ?: continue
            val oldTimeOnly = !usesGenerations && volume in updated && existing == null
            val checkpoint = if (oldTimeOnly) captured else captured.copy(
                recoveredAt = now, laterVolume = volume !in updated || existing?.laterVolume == true,
                firstMount = volume !in updated
            )
            active[volume] = checkpoint
            updated[volume] = checkpoint
        }
        if (updated != current.volumeCheckpoints) {
            RealtimeMediaBoundary(current.sinceSeconds, updated).save(context)
        }
        val allOriginalOnline = updated.all { (volume, checkpoint) ->
            checkpoint?.laterVolume == true || (volume in active && checkpoint?.recoveredAt == null)
        }
        // 已重建但可读取的索引仍可逐行判断；卷本身缺席或无法取得基准时，
        // 不能把一次只读到部分存储的历史扫描报成整轮完成。
        val unavailable = (mounted - active.keys) + current.volumeCheckpoints
            .filterValues { it?.laterVolume != true }.keys.minus(mounted)
        Snapshot(current.sinceSeconds, active, active.keys, usesGenerations, allOriginalOnline, unavailable)
    }

    private fun save(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        check(prefs.edit().putString(BOUNDARY, encode()).commit()) { "无法保存实时同步的本机相册基准" }
    }

    private fun encode(): String {
        val volumes = JSONObject()
        for ((name, checkpoint) in volumeCheckpoints) {
            volumes.put(name, if (checkpoint == null) JSONObject.NULL else JSONObject()
                .put("version", checkpoint.version).put("generation", checkpoint.generation)
                .put("pending", JSONObject(checkpoint.pending))
                .put("recovered_at", checkpoint.recoveredAt).put("later_volume", checkpoint.laterVolume)
                .put("first_mount", checkpoint.firstMount).put("measured_second", checkpoint.measuredSecond)
                .put("existing_in_second", checkpoint.existingInSecond?.let { org.json.JSONArray(it.toList()) }))
        }
        return JSONObject().put("since_seconds", sinceSeconds).put("volumes", volumes).toString()
    }

    companion object {
        private const val PREFS_NAME = "tg_realtime_boundary"
        private const val BOUNDARY = "boundary_v1"
        private const val READ_ERROR = "无法读取实时同步的本机相册基准"
        private const val PENDING_RECENT_SECONDS = 15 * 60L
        private const val MAX_PENDING_PER_COLLECTION = 128

        fun load(context: Context): RealtimeMediaBoundary? {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val stored = try { prefs.getString(BOUNDARY, null) } catch (_: ClassCastException) {
                throw IllegalStateException(READ_ERROR)
            }
            return stored?.let(::decode)
        }

        @Synchronized
        fun loadOrCapture(context: Context): RealtimeMediaBoundary {
            load(context)?.let { return it }
            val since = System.currentTimeMillis() / 1000L
            check(since > 0) { READ_ERROR }
            val volumes = availableVolumes(context)?.takeIf { it.isNotEmpty() }
                ?: throw IllegalStateException(READ_ERROR)
            val checkpoints = volumes.associateWith { volume -> captureVolume(context, volume, since) }
            check(checkpoints.values.any { it != null }) { READ_ERROR }
            val baseline = RealtimeMediaBoundary(since, checkpoints)
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (!prefs.edit().putString(BOUNDARY, baseline.encode()).commit()) {
                prefs.edit().remove(BOUNDARY).commit()
                throw IllegalStateException("无法保存实时同步的本机相册基准")
            }
            return baseline
        }

        private fun availableVolumes(context: Context): Set<String>? = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.getExternalVolumeNames(context)
            else setOf(MediaStore.VOLUME_EXTERNAL)
        } catch (_: RuntimeException) {
            null
        }

        private fun captureVolume(context: Context, volume: String, since: Long? = null): VolumeCheckpoint? {
            val version = mediaIndexVersion(context, volume) ?: return null
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                val second = since ?: return null
                val ids = mutableSetOf<String>()
                for ((uri, prefix) in listOf(MediaStore.Images.Media.getContentUri(volume) to "img_",
                    MediaStore.Video.Media.getContentUri(volume) to "vid_")) {
                    try {
                        val cursor = context.contentResolver.query(uri, arrayOf(BaseColumns._ID),
                            "${MediaStore.MediaColumns.DATE_ADDED} = ?", arrayOf(second.toString()), null) ?: return null
                        cursor.use { while (it.moveToNext()) ids.add(prefix + it.getLong(0)) }
                    } catch (_: RuntimeException) { return null }
                }
                return if (mediaIndexVersion(context, volume) == version) VolumeCheckpoint(version, -1,
                    existingInSecond = ids, measuredSecond = second) else null
            }
            val generation = try { MediaStore.getGeneration(context, volume) } catch (_: RuntimeException) {
                return null
            }
            if (generation < 0) return null
            val pending = since?.let {
                pendingRows(context, MediaStore.Images.Media.getContentUri(volume), "img_", it, generation) +
                    pendingRows(context, MediaStore.Video.Media.getContentUri(volume), "vid_", it, generation)
            }.orEmpty()
            // 读取中若相册索引重建，前后版本不同的代次不可比较。
            return if (mediaIndexVersion(context, volume) == version) {
                VolumeCheckpoint(version, generation, pending)
            } else null
        }

        @RequiresApi(Build.VERSION_CODES.R)
        private fun pendingRows(
            context: Context, collection: Uri, prefix: String, since: Long, generation: Long
        ): Map<String, Long> {
            val pending = MediaStore.MediaColumns.IS_PENDING
            val added = MediaStore.MediaColumns.DATE_ADDED
            val addedGeneration = MediaStore.MediaColumns.GENERATION_ADDED
            val modifiedGeneration = MediaStore.MediaColumns.GENERATION_MODIFIED
            val args = Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_EXCLUDE)
            }
            // 只读取公开 API 可见的索引状态。部分系统不会公开其他应用的待发布行。
            return try {
                context.contentResolver.query(
                    collection, arrayOf(BaseColumns._ID, pending, added, addedGeneration, modifiedGeneration), args, null
                )?.use { cursor ->
                    val idIndex = cursor.getColumnIndexOrThrow(BaseColumns._ID)
                    val pendingIndex = cursor.getColumnIndexOrThrow(pending)
                    val addedIndex = cursor.getColumnIndexOrThrow(added)
                    val generationIndex = cursor.getColumnIndexOrThrow(addedGeneration)
                    val modifiedIndex = cursor.getColumnIndexOrThrow(modifiedGeneration)
                    buildMap {
                        repeat(MAX_PENDING_PER_COLLECTION) {
                            if (!cursor.moveToNext()) return@buildMap
                            val first = cursor.getString(addedIndex)?.toLongOrNull() ?: return@repeat
                            val epoch = cursor.getString(generationIndex)?.toLongOrNull() ?: return@repeat
                            val id = cursor.getLong(idIndex)
                            // 已发布的旧文件也可能因编辑再次进入待发布状态。只采用首代仍未变的确证。
                            if (cursor.getInt(pendingIndex) == 1 && id > 0 &&
                                cursor.getString(modifiedIndex)?.toLongOrNull() == epoch &&
                                first in (since - PENDING_RECENT_SECONDS)..since && epoch in 1..generation) {
                                put("$prefix$id", epoch)
                            }
                        }
                    }
                }.orEmpty()
            } catch (_: RuntimeException) {
                emptyMap()
            }
        }

        private fun decode(stored: String): RealtimeMediaBoundary = try {
            val value = JSONObject(stored)
            val since = value.getLong("since_seconds")
            val volumes = value.getJSONObject("volumes")
            val decoded = buildMap {
                for (volume in volumes.keys()) {
                    val checkpoint = if (volumes.isNull(volume)) null else {
                        val entry = volumes.getJSONObject(volume)
                        val version = entry.getString("version")
                        val generation = entry.getLong("generation")
                        check(version.isNotBlank() && generation >= -1) { READ_ERROR }
                        val pending = entry.optJSONObject("pending")
                        val pendingRows = buildMap {
                            if (pending != null) for (key in pending.keys()) put(key, pending.getLong(key))
                        }
                        val recovered = if (entry.has("recovered_at")) entry.getLong("recovered_at") else null
                        VolumeCheckpoint(version, generation, pendingRows, recovered, entry.optBoolean("later_volume"),
                            entry.optBoolean("first_mount"), entry.optJSONArray("existing_in_second")?.let { ids ->
                                (0 until ids.length()).mapTo(HashSet(), ids::getString)
                            }, entry.optLong("measured_second", -1))
                    }
                    check(volume.isNotBlank()) { READ_ERROR }
                    put(volume, checkpoint)
                }
            }
            check(since > 0 && decoded.isNotEmpty()) { READ_ERROR }
            RealtimeMediaBoundary(since, decoded)
        } catch (_: JSONException) {
            throw IllegalStateException(READ_ERROR)
        }
    }
}
