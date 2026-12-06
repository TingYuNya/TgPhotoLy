package com.local.tgphotosync

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

/** The rows counted for confirmation are the entire scope of that run, including after a process restart. */
internal class HistoricalRecordingInventory private constructor(
    private val items: Map<Key, Stamp>,
    val sources: Set<RecordingOrigin>,
    val continueOnline: Boolean = false
) {
    private data class Key(val id: String, val volume: String)
    private data class Stamp(val version: String, val generation: Long, val added: Long, val origin: String,
                             val source: String, val name: String, val size: Long, val modified: Long, val changed: Long,
                             val digest: String? = null) {
        fun matches(row: RecordingLibrary.Entry, currentVersion: String?): Boolean =
            version == currentVersion && origin == row.origin.name && source == row.homeOrigin?.name.orEmpty() &&
                name == row.file.name && size == row.file.size && modified == row.file.modified &&
                changed == row.generationModified && generation == row.generationAdded && added == row.added
    }

    val confirmedCount get() = items.size

    internal data class Choice(val id: String, val name: String, val volume: String, val origin: RecordingOrigin,
                               val size: Long, val modified: Long)
    val choices = items.map { (key, stamp) -> Choice(key.id, stamp.name, key.volume, RecordingOrigin.valueOf(stamp.origin),
        stamp.size, stamp.modified) }
    val counts = choices.groupingBy { it.origin }.eachCount()
    val confirmedVersions = items.entries.associate { (key, stamp) ->
        key.id to RecordingRevision(stamp.size, stamp.modified, stamp.changed, stamp.digest)
    }

    fun missingExamples(ids: Set<String>): List<String> {
        return items.asSequence().filter { it.key.id !in ids }.take(3).map { it.value.name }.toList()
    }

    internal data class Saved(val inventory: HistoricalRecordingInventory, val target: String, val revision: Long)

    internal data class Scan(val files: List<RecordingFile>, val offline: Map<String, Int>, val offlineIds: Set<String>)

    fun scan(context: Context): List<RecordingFile> = inspect(context).files

    fun inspect(context: Context): Scan {
        if (!RecordingLibrary.granted(context)) throw SecurityException()
        return inspect(RecordingLibrary.availableVolumes(context), { mediaIndexVersion(context, it) },
            { volume, ids -> RecordingLibrary.entriesForIds(context, volume, ids) })
    }

    internal fun inspect(mounted: Set<String>, version: (String) -> String?,
                         lookup: (String, List<String>) -> List<RecordingLibrary.Entry>): Scan {
        val files = mutableListOf<RecordingFile>()
        val offline = mutableMapOf<String, Int>()
        for ((volume, keys) in items.keys.groupBy { it.volume }) {
            val before = if (volume in mounted) version(volume) else null
            if (before == null) {
                offline[volume] = keys.size
                continue
            }
            val rows = try {
                lookup(volume, keys.map { it.id.substringBefore('@').removePrefix("aud_") })
            } catch (_: IOException) { null }
            if (rows == null || version(volume) != before) {
                offline[volume] = keys.size
                continue
            }
            for (row in rows) {
                val stamp = items[Key(row.file.id, row.volume)] ?: continue
                if (stamp.matches(row, before)) files.add(row.file.copy(expectedDigest = stamp.digest))
            }
        }
        return Scan(files.sortedWith(compareBy({ it.modified }, { it.id })), offline,
            items.keys.filter { it.volume in offline }.mapTo(hashSetOf()) { it.id })
    }

    fun select(context: Context, ids: Set<String>, continueOnline: Boolean): HistoricalRecordingInventory {
        require(ids.isNotEmpty())
        val selected = items.filterKeys { it.id in ids }
        require(selected.size == ids.size)
        val subset = HistoricalRecordingInventory(selected, sources, continueOnline)
        val scan = subset.inspect(context)
        val files = scan.files.associateBy { it.id }
        val verified = selected.mapValues { (key, stamp) ->
            val changed = "「${stamp.name}」已变化或存储卷不可读，请重新选择文件。"
            val file = files[key.id] ?: throw RecordingProblem(changed)
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            val input = context.contentResolver.openInputStream(file.uri) ?: throw RecordingProblem(changed)
            input.use {
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val count = it.read(buffer)
                    if (count < 0) break
                    if (count == 0) throw IOException()
                    digest.update(buffer, 0, count)
                }
            }
            if (subset.currentFile(context, file) == null) throw RecordingProblem(changed)
            stamp.copy(digest = Base64.getEncoder().encodeToString(digest.digest()))
        }
        return HistoricalRecordingInventory(verified, sources, continueOnline)
    }

    fun withOfflinePolicy(continueOnline: Boolean) = HistoricalRecordingInventory(items, sources, continueOnline)

    fun currentFile(context: Context, file: RecordingFile): RecordingFile? {
        if (!RecordingLibrary.granted(context)) throw SecurityException()
        val row = RecordingLibrary.liveMetadata(context, file) ?: return null
        return row.file.takeIf { matches(row, mediaIndexVersion(context, row.volume)) }
    }

    private fun matches(row: RecordingLibrary.Entry, version: String?): Boolean =
        items[Key(row.file.id, row.volume)]?.matches(row, version) == true

    fun save(context: Context, run: String, target: String, revision: Long) {
        require(items.isNotEmpty() && items.values.all { it.digest != null })
        val stored = file(context)
        val out = stored.startWrite()
        try {
            val rows = JSONArray()
            for ((key, stamp) in items) {
                rows.put(JSONArray().put(key.id).put(key.volume).put(stamp.version).put(stamp.generation).put(stamp.added)
                    .put(stamp.origin).put(stamp.source).put(stamp.name).put(stamp.size).put(stamp.modified)
                    .put(stamp.changed).put(stamp.digest))
            }
            val root = JSONObject().put("format", 3).put("session", run).put("target", target).put("revision", revision)
                .put("continueOnline", continueOnline).put("rows", rows)
            out.write(root.toString().toByteArray(Charsets.UTF_8))
            stored.finishWrite(out)
        } catch (error: Exception) {
            stored.failWrite(out)
            throw error
        }
    }

    companion object {
        fun capture(context: Context, rows: List<RecordingLibrary.Entry>, versions: Map<String, String?>,
                    sources: Set<RecordingOrigin>, previewOnly: Boolean = false): HistoricalRecordingInventory {
            val usedVolumes = rows.map { it.volume }.toSet()
            if (usedVolumes.any { versions[it] == null || mediaIndexVersion(context, it) != versions[it] }) {
                throw IOException("录音媒体库正在更新，请重新统计后开启补传。")
            }
            val inventory = catalog(rows, versions, sources)
            return if (previewOnly || rows.isEmpty()) inventory else inventory.select(context, rows.map { it.file.id }.toSet(), false)
        }

        internal fun catalog(rows: List<RecordingLibrary.Entry>, versions: Map<String, String?>,
                             sources: Set<RecordingOrigin>): HistoricalRecordingInventory {
            val stamps = rows.associate { row ->
                require(row.origin in sources)
                Key(row.file.id, row.volume) to Stamp(checkNotNull(versions[row.volume]), row.generationAdded, row.added,
                    row.origin.name, row.homeOrigin?.name.orEmpty(), row.file.name, row.file.size, row.file.modified, row.generationModified)
            }
            return HistoricalRecordingInventory(stamps, sources.toSet())
        }

        fun load(context: Context, run: String): Saved? {
            val raw = try { file(context).readFully() } catch (_: java.io.FileNotFoundException) { return null }
            val root = JSONObject(raw.toString(Charsets.UTF_8))
            if (root.getString("session") != run || root.optInt("format") != 3) return null
            val rows = root.getJSONArray("rows")
            val items = buildMap {
                for (index in 0 until rows.length()) {
                    val row = rows.getJSONArray(index)
                    put(Key(row.getString(0), row.getString(1)), Stamp(row.getString(2), row.getLong(3), row.getLong(4),
                        row.getString(5), row.getString(6), row.getString(7), row.getLong(8), row.getLong(9), row.getLong(10),
                        row.getString(11)))
                }
            }
            return Saved(HistoricalRecordingInventory(items, emptySet(), root.getBoolean("continueOnline")),
                root.getString("target"), root.getLong("revision"))
        }

        private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "historical_recording_inventory.json"))
    }
}
