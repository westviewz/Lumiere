package com.lumiere.app.music

import com.lumiere.app.data.ChatKind
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Metadata-only Music sync document carried by the viewer's own Saved Messages. */
data class MusicCloudSource(val key: MusicSourceKey, val at: Long, val source: MusicSourceSpec?)
data class MusicCloudPlaylist(val id: String, val at: Long, val playlist: MusicPlaylist?)
data class MusicCloudManual(val id: MusicMessageId, val at: Long, val present: Boolean)
data class MusicCloudHistory(val counts: Map<String, Int>, val lastPlayedAt: Long) {
    val total: Int get() = counts.values.sumOf { it.toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}
data class MusicCloudDocument(
    val account: Long,
    val sources: Map<MusicSourceKey, MusicCloudSource> = emptyMap(),
    val playlists: Map<String, MusicCloudPlaylist> = emptyMap(),
    val history: Map<MusicMessageId, MusicCloudHistory> = emptyMap(),
    val manual: Map<MusicMessageId, MusicCloudManual> = emptyMap(),
)

object MusicCloudDocuments {
    const val MAX_BYTES = 1024 * 1024
    private const val MAX_PLAIN_BYTES = 16 * 1024 * 1024

    /** Newer source/playlist edits win. Deletions survive older copies; per-device play counters merge by maximum. */
    fun merge(a: MusicCloudDocument, b: MusicCloudDocument): MusicCloudDocument {
        require(a.account == b.account)
        val sources = (a.sources.values + b.sources.values).groupBy { it.key }.mapValues { (_, values) ->
            values.maxWith(compareBy<MusicCloudSource>({ it.at }, { it.source == null }, { it.source.toString() }))
        }
        val playlists = (a.playlists.values + b.playlists.values).groupBy { it.id }.mapValues { (_, values) ->
            values.maxWith(compareBy<MusicCloudPlaylist>({ it.at }, { it.playlist == null }, { it.playlist.toString() }))
        }
        val history = (a.history.entries + b.history.entries).groupBy { it.key }.mapValues { (_, values) ->
            val counts = values.flatMap { it.value.counts.entries }.groupBy({ it.key }, { it.value }).mapValues { it.value.max() }
            MusicCloudHistory(counts, values.maxOf { it.value.lastPlayedAt })
        }
        val manual = (a.manual.values + b.manual.values).groupBy { it.id }.mapValues { (_, values) ->
            values.maxWith(compareBy<MusicCloudManual>({ it.at }, { !it.present }))
        }
        return MusicCloudDocument(a.account, sources, playlists, history, manual)
    }

    /** Observe local changes against the last applied document. A missing previously live record becomes a tombstone. */
    fun capture(base: MusicCloudDocument, sourceSpecs: List<MusicSourceSpec>, library: MusicLibraryStore.Snapshot,
        observed: Map<MusicMessageId, Int>, device: String, now: Long, manualIds: Set<MusicMessageId> = emptySet()): MusicCloudDocument {
        val sources = base.sources.toMutableMap()
        val localSources = sourceSpecs.associateBy { it.key }
        for ((key, spec) in localSources) {
            val previous = sources[key]
            if (previous?.source != spec) sources[key] = MusicCloudSource(key,
                if (previous == null) spec.addedAtMs.takeIf { it > 0 } ?: now else maxOf(now, previous.at + 1), spec)
        }
        for ((key, previous) in base.sources) if (previous.source != null && key !in localSources) {
            sources[key] = MusicCloudSource(key, maxOf(now, previous.at + 1), null)
        }
        val playlists = base.playlists.toMutableMap()
        val localPlaylists = library.playlists.associateBy { it.id }
        for ((id, playlist) in localPlaylists) {
            val previous = playlists[id]
            if (previous?.playlist != playlist) playlists[id] = MusicCloudPlaylist(id,
                if (previous == null) playlist.updatedAtMs.takeIf { it > 0 } ?: now else maxOf(playlist.updatedAtMs, previous.at + 1), playlist)
        }
        for ((id, previous) in base.playlists) if (previous.playlist != null && id !in localPlaylists) {
            playlists[id] = MusicCloudPlaylist(id, maxOf(now, previous.at + 1), null)
        }
        val history = base.history.toMutableMap()
        for (track in library.tracksById.values) {
            if (track.playCount <= 0) continue
            val id = track.stableId
            val old = history[id]
            val delta = (track.playCount - (observed[id] ?: 0)).coerceAtLeast(0)
            val previous = old?.counts.orEmpty()
            if (delta > 0 || track.lastPlayedAtMs > (old?.lastPlayedAt ?: 0L)) {
                val count = ((previous[device] ?: 0).toLong() + delta).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                history[id] = MusicCloudHistory(previous + (device to count), maxOf(track.lastPlayedAtMs, old?.lastPlayedAt ?: 0L))
            }
        }
        val manual = base.manual.toMutableMap()
        for (id in manualIds) if (manual[id]?.present != true) manual[id] = MusicCloudManual(id, maxOf(now, (manual[id]?.at ?: 0) + 1), true)
        for ((id, previous) in base.manual) if (previous.present && id !in manualIds) manual[id] = MusicCloudManual(id, maxOf(now, previous.at + 1), false)
        return MusicCloudDocument(base.account, sources, playlists, history, manual)
    }

    fun toJson(doc: MusicCloudDocument): JSONObject = JSONObject()
        .put("format", "lumiere-music-sync").put("version", 1).put("account", doc.account)
        .put("sources", JSONArray().apply { doc.sources.values.sortedBy { it.key.storageKey }.forEach { entry ->
            val row = JSONObject().put("chat", entry.key.chatId).put("topic", entry.key.topicId).put("at", entry.at)
            entry.source?.let { row.put("title", it.title).put("kind", it.kind.name).put("topicName", it.topicName ?: "")
                .put("enabled", it.enabled).put("addedAt", it.addedAtMs) } ?: row.put("deleted", true)
            put(row)
        } })
        .put("playlists", JSONArray().apply { doc.playlists.values.sortedBy { it.id }.forEach { entry ->
            val row = JSONObject().put("id", entry.id).put("at", entry.at)
            entry.playlist?.let { row.put("name", it.name).put("created", it.createdAtMs).put("updated", it.updatedAtMs)
                .put("tracks", JSONArray(it.trackIds.map { id -> id.storageKey })) } ?: row.put("deleted", true)
            put(row)
        } })
        .put("manual", JSONArray().apply { doc.manual.values.sortedBy { it.id.storageKey }.forEach { entry ->
            put(JSONObject().put("id", entry.id.storageKey).put("at", entry.at).put("present", entry.present))
        } })
        .put("history", JSONArray().apply { doc.history.entries.sortedBy { it.key.storageKey }.forEach { (id, value) ->
            val counts = JSONObject(); value.counts.toSortedMap().forEach { (device, count) -> counts.put(device, count) }
            put(JSONObject().put("id", id.storageKey).put("at", value.lastPlayedAt).put("counts", counts))
        } })

    fun fromJson(json: JSONObject, account: Long): MusicCloudDocument {
        require(json.getString("format") == "lumiere-music-sync" && json.getInt("version") == 1 && json.getLong("account") == account)
        fun rows(key: String, limit: Int): List<JSONObject> {
            val array = json.getJSONArray(key); require(array.length() <= limit)
            return List(array.length()) { array.getJSONObject(it) }
        }
        val sources = rows("sources", 10000).associate { row ->
            val key = MusicSourceKey(row.getLong("chat"), row.getInt("topic")); require(key.chatId != 0L && key.topicId >= 0)
            val spec = if (row.optBoolean("deleted")) null else MusicSourceSpec(key.chatId, row.getString("title").take(512),
                ChatKind.valueOf(row.getString("kind")), key.topicId, row.optString("topicName").take(512).ifBlank { null },
                row.getBoolean("enabled"), row.getLong("addedAt"))
            key to MusicCloudSource(key, row.getLong("at"), spec)
        }
        val playlists = rows("playlists", 10000).associate { row ->
            val id = row.getString("id"); require(id.isNotBlank() && id.length <= 128)
            val playlist = if (row.optBoolean("deleted")) null else {
                val tracks = row.getJSONArray("tracks"); require(tracks.length() <= 100000)
                MusicPlaylist(id, row.getString("name").take(512), List(tracks.length()) {
                    requireNotNull(MusicMessageReferenceParser.parse(tracks.getString(it)))
                }.distinct(), row.getLong("created"), row.getLong("updated"))
            }
            id to MusicCloudPlaylist(id, row.getLong("at"), playlist)
        }
        val history = rows("history", 200000).associate { row ->
            val id = requireNotNull(MusicMessageReferenceParser.parse(row.getString("id")))
            val counts = row.getJSONObject("counts"); require(counts.length() <= 500)
            val deviceCounts = counts.keys().asSequence().associateWith { key ->
                require(key.length in 1..128); counts.getInt(key).also { require(it >= 0) }
            }
            id to MusicCloudHistory(deviceCounts, row.getLong("at"))
        }
        val manual = if (!json.has("manual")) emptyMap() else rows("manual", 200000).associate { row ->
            val id = requireNotNull(MusicMessageReferenceParser.parse(row.getString("id")))
            id to MusicCloudManual(id, row.getLong("at"), row.getBoolean("present"))
        }
        return MusicCloudDocument(account, sources, playlists, history, manual)
    }

    fun encode(doc: MusicCloudDocument): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(toJson(doc).toString().toByteArray(Charsets.UTF_8)) }
        return output.toByteArray().also { require(it.size <= MAX_BYTES) { "Music sync file is too large" } }
    }

    fun decode(bytes: ByteArray, account: Long): MusicCloudDocument {
        require(bytes.size <= MAX_BYTES)
        val output = ByteArrayOutputStream()
        GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer); if (count < 0) break
                require(output.size() + count <= MAX_PLAIN_BYTES)
                output.write(buffer, 0, count)
            }
        }
        return fromJson(JSONObject(output.toString(Charsets.UTF_8.name())), account)
    }
}
