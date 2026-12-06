package com.local.tgphotosync

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** A boundary belongs to an enabled source and a particular version of a media index. */
internal class HomeRecordingBoundary(private val context: Context, private val run: String) {
    private data class Fence(val version: String, val generation: Long, val second: Long,
                             val existingInSecond: Set<Long> = emptySet(), val rebased: Boolean = false) {
        fun includes(row: RecordingLibrary.Entry): Boolean {
            if (rebased && row.file.modified < second * 1_000L) return false
            if (generation >= 0) return row.generationAdded > generation
            return row.added > second ||
                (row.added == second && RecordingLibrary.rowNumber(row.file) !in existingInSecond)
        }

        fun toJson() = JSONObject().put("version", version).put("generation", generation).put("second", second)
            .put("existing", JSONArray(existingInSecond)).put("rebased", rebased)
    }

    private data class Period(val from: Fence, val until: Fence) {
        fun includes(row: RecordingLibrary.Entry) = from.includes(row) && !until.includes(row)
        fun toJson() = JSONObject().put("from", from.toJson()).put("until", until.toJson())
    }

    private data class Window(val from: Fence, val past: List<Period> = emptyList(), val until: Fence? = null) {
        fun includes(row: RecordingLibrary.Entry) = (from.includes(row) && until?.includes(row) != true) ||
            past.any { it.includes(row) }
        val oldest get() = past.firstOrNull()?.from ?: from
        fun toJson() = from.toJson().put("past", JSONArray(past.map { it.toJson() })).put("until", until?.toJson())
    }

    private companion object {
        // Only points sampled while this very session was active may close its consent window.
        // Do not sample MediaStore after the pause click; a slow volume could include later additions.
        var sampledRun: String? = null
        val sampled = mutableMapOf<String, Fence>()
    }

    /** 开关与各卷当时的边界一起保存，服务稍后扫描也能找回期间新增的录音。 */
    fun mark(edit: SharedPreferences.Editor, origins: Set<HomeRecordingOrigin>, opening: Boolean, resume: Boolean) {
        if (origins.isEmpty()) return
        val points = if (!opening) synchronized(HomeRecordingSync) {
            if (sampledRun == run) sampled.toMap() else emptyMap()
        } else RecordingLibrary.availableVolumes(context).associateWith { volume ->
            val version = mediaIndexVersion(context, volume) ?: throw IOException("无法确定录音存储卷")
            capture(volume, version, false)
        }
        if (opening && points.isEmpty()) throw IOException("没有可读的录音存储卷")
        for (origin in origins) {
            val old = if (resume) load(origin) else emptyMap()
            val next = if (opening) points.mapValues { (volume, now) ->
                val prior = old[volume]?.takeIf { it.from.version == now.version }
                val past = prior?.past.orEmpty().toMutableList()
                prior?.until?.let { end -> if (prior.from != end) past.add(Period(prior.from, end)) }
                Window(now, past)
            } else old.mapValues { (volume, window) ->
                val end = points[volume]?.takeIf { it.version == window.from.version &&
                    it.generation >= window.from.generation && it.second >= window.from.second }
                window.copy(until = end ?: window.from)
            }
            edit.putString(HomeRecordingSync.boundaryKey(origin), JSONObject(next.mapValues { it.value.toJson() }).toString())
        }
    }

    internal data class Candidate(val entry: RecordingLibrary.Entry, val origin: HomeRecordingOrigin, val marker: String,
                                  val volume: String, val version: String) {
        fun selected(context: Context): Boolean = HomeRecordingSync.current(context, origin, marker)

        fun currentFile(context: Context): RecordingFile? {
            if (!selected(context) || mediaIndexVersion(context, volume) != version) return null
            val current = RecordingLibrary.liveMetadata(context, entry.file) ?: return null
            if (current.homeOrigin != entry.homeOrigin || current.generationAdded != entry.generationAdded ||
                current.added != entry.added || !entry.file.sameVersion(current.file) ||
                mediaIndexVersion(context, volume) != version || !selected(context)) return null
            return current.file
        }
    }

    private class VolumeScan(val version: String, val fences: Map<HomeRecordingOrigin, Window>,
                             val markers: Map<HomeRecordingOrigin, String>, val refreshed: Long) {
        var generation = -1L
        val candidates = mutableMapOf<String, Candidate>()
    }
    private val scans = mutableMapOf<String, VolumeScan>()

    fun forgetTerminal(ids: Set<String>) {
        if (ids.isNotEmpty()) scans.values.forEach { it.candidates.keys.removeAll(ids) }
    }

    fun scan(): List<Candidate> {
        val markers = HomeRecordingSync.markers(context)
        val versions = RecordingLibrary.availableVolumes(context).mapNotNull { volume ->
            mediaIndexVersion(context, volume)?.let { volume to it }
        }.toMap()
        if (versions.isEmpty()) throw IOException("系统媒体库暂时无法确定录音的新增范围。")
        val updates = mutableMapOf<HomeRecordingOrigin, String>()
        val boundaries = markers.mapValues { (origin, _) ->
            val saved = load(origin)
            val next = saved.toMutableMap()
            for ((volume, version) in versions) {
                if (saved[volume]?.from?.version != version) next[volume] = Window(capture(volume, version, saved.isNotEmpty()))
            }
            if (saved != next) updates[origin] = JSONObject(next.mapValues { it.value.toJson() }).toString()
            next
        }
        if (!HomeRecordingSync.saveBoundaries(context, run, markers, updates)) return emptyList()
        val result = mutableListOf<Candidate>()
        scans.keys.retainAll(versions.keys)
        for ((volume, version) in versions) {
            val fences = boundaries.mapNotNull { (origin, volumes) -> volumes[volume]?.let { origin to it } }.toMap()
            val limits = fences.values.map { it.oldest }
            if (limits.isEmpty()) { scans.remove(volume); continue }
            val now = android.os.SystemClock.elapsedRealtime()
            val point = capture(volume, version, false)
            synchronized(HomeRecordingSync) {
                if (HomeRecordingSync.session(context) != run) return emptyList()
                if (sampledRun != run) { sampled.clear(); sampledRun = run }
                sampled[volume] = point
            }
            val generation = point.generation
            val cached = scans[volume]?.takeIf { generation >= it.generation && generation >= 0 &&
                it.version == version && it.fences == fences && it.markers == markers && now - it.refreshed < 900_000L }
            val state = cached ?: VolumeScan(version, fences, markers, now)
            if (cached != null && generation == cached.generation) {
                result.addAll(cached.candidates.values)
                continue
            }
            val base = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) MediaSelection(
                "${MediaStore.MediaColumns.GENERATION_ADDED} > ?", arrayOf(limits.minOf { it.generation }.toString())
            ) else MediaSelection(
                "${MediaStore.MediaColumns.DATE_ADDED} >= ?", arrayOf(limits.minOf { it.second }.toString())
            )
            val selection = if (cached == null) base else MediaSelection(
                "(${base.sql}) AND generation_modified > ?", base.args + cached.generation.toString())
            val rows = RecordingLibrary.liveEntries(context, volume, selection)
            // 删除、移入回收站、移出录音目录的行不会出现在增量结果里。
            if (cached != null && cached.candidates.isNotEmpty()) {
                val ids = cached.candidates.values.map { RecordingLibrary.rowNumber(it.entry.file).toString() }
                val visible = RecordingLibrary.entriesForIds(context, volume, ids).mapTo(hashSetOf()) { it.file.id }
                cached.candidates.keys.retainAll(visible)
            }
            if (mediaIndexVersion(context, volume) != version) continue
            for (row in rows) {
                state.candidates.remove(row.file.id)
                val origin = row.homeOrigin ?: continue
                if (fences[origin]?.includes(row) == true)
                    state.candidates[row.file.id] = Candidate(row, origin, checkNotNull(markers[origin]), volume, version)
            }
            state.generation = generation
            scans[volume] = state
            result.addAll(state.candidates.values)
        }
        return result.sortedWith(compareBy({ it.entry.file.modified }, { it.entry.file.id }, { it.volume }))
    }

    private fun capture(volume: String, version: String, rebased: Boolean): Fence {
        val now = System.currentTimeMillis() / 1000
        // 授权文件夹没有媒体库编号，按保存时间（秒）划定新增范围。
        val folder = volume == RecordingFolders.VOLUME
        val generation = if (!folder && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try { MediaStore.getGeneration(context, volume) } catch (_: RuntimeException) {
                throw IOException("录音媒体库暂时无法建立新增范围。")
            }
        } else -1L
        if (!folder && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && generation < 0)
            throw IOException("录音媒体库暂时无法建立新增范围。")
        val existing = if (generation < 0) RecordingLibrary.existingInSecond(context, volume, now) else emptySet()
        if (mediaIndexVersion(context, volume) != version) throw IOException("录音媒体库正在更新，稍后继续。")
        return Fence(version, generation, now, existing, rebased)
    }

    private fun decodeFence(saved: JSONObject): Fence {
        val existing = saved.getJSONArray("existing")
        return Fence(saved.getString("version"), saved.getLong("generation"), saved.getLong("second"),
            (0 until existing.length()).mapTo(HashSet(), existing::getLong), saved.getBoolean("rebased"))
    }

    private fun load(origin: HomeRecordingOrigin): Map<String, Window> {
        val raw = RecordingSettings.prefs(context).getString(HomeRecordingSync.boundaryKey(origin), null) ?: return emptyMap()
        val json = JSONObject(raw)
        return buildMap {
            for (volume in json.keys()) {
                val saved = json.getJSONObject(volume)
                val past = saved.optJSONArray("past")
                val periods = (0 until (past?.length() ?: 0)).map { i ->
                    val period = checkNotNull(past).getJSONObject(i)
                    Period(decodeFence(period.getJSONObject("from")), decodeFence(period.getJSONObject("until")))
                }
                put(volume, Window(decodeFence(saved), periods, saved.optJSONObject("until")?.let(::decodeFence)))
            }
        }
    }
}
