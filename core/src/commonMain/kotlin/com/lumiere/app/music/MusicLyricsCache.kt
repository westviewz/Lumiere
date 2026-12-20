package com.lumiere.app.music

import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.json.JSONArray
import com.lumiere.app.json.JSONObject
import com.lumiere.app.online.MetaKeep
import com.lumiere.app.platform.Logger
import com.lumiere.app.platform.sha256
import java.io.File

/**
 * Profile-scoped, content-addressed disk cache for retrieved lyrics (`Synced`, `Plain`,
 * `Instrumental`, and verified `NotFound` answers).
 *
 * - Keys are SHA-256 hashes of `providerId|query.cacheKey()`, storing no plaintext titles or
 *   Telegram identifiers in filenames.
 * - Matches expire after [foundTtlMs] (60d); verified missing results expire after [missTtlMs] (7d).
 * - Transient HTTP/network failures are never cached.
 * - Deletes cached files automatically when a Telegram profile is purged ([Accounts.onPurge]).
 */
class MusicLyricsCache(
    private val baseDir: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val foundTtlMs: Long = FOUND_TTL_MS,
    private val missTtlMs: Long = MISS_TTL_MS,
) {

    init {
        require(foundTtlMs in 1..MAX_TTL_MS && missTtlMs in 1..MAX_TTL_MS) {
            "Lyrics cache TTL must be between 1 ms and MAX_TTL_MS"
        }
        Accounts.onPurge { folder -> purgeProfile(folder) }
    }

    private val lock = Any()

    /** Returns a fresh cached [MusicLyricsLookupResult] for [owner], or null if absent/expired/corrupt. */
    fun get(
        providerId: String,
        query: LyricsLookupQuery,
        owner: AccountStamp = Accounts.stamp,
    ): MusicLyricsLookupResult? = synchronized(lock) {
        val file = File(profileDir(owner.folder), sha256Hex("$providerId|${query.cacheKey()}") + ".json")
        if (!file.isFile) return null
        val json = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull() ?: run {
            file.delete()
            return null
        }
        val found = json.optBoolean("found", false)
        val savedAt = json.optLong("saved", 0L)
        val ttl = if (found) foundTtlMs else missTtlMs
        if (savedAt <= 0L || now() - savedAt > ttl) {
            file.delete()
            return null
        }
        if (!found) return MusicLyricsLookupResult.NotFound

        val docObj = json.optJSONObject("document") ?: run {
            file.delete()
            return null
        }
        val decoded = decodeDocument(docObj) ?: run {
            file.delete()
            return null
        }
        MusicLyricsLookupResult.Found(decoded)
    }

    /** Persists a [MusicLyricsLookupResult.Found] or [MusicLyricsLookupResult.NotFound] entry. */
    fun put(
        providerId: String,
        query: LyricsLookupQuery,
        result: MusicLyricsLookupResult,
        owner: AccountStamp = Accounts.stamp,
    ) {
        if (result is MusicLyricsLookupResult.TransientFailure) return
        synchronized(lock) {
            if (owner != Accounts.stamp) return
            val dir = profileDir(owner.folder)
            dir.mkdirs()
            val file = File(dir, sha256Hex("$providerId|${query.cacheKey()}") + ".json")
            val json = JSONObject()
                .put("saved", now())
                .put("providerId", providerId)
                .put("found", result is MusicLyricsLookupResult.Found)
            if (result is MusicLyricsLookupResult.Found) {
                json.put("document", encodeDocument(result.document))
            }
            writeThroughTemp(file, json.toString().toByteArray(Charsets.UTF_8))
        }
    }

    /** Deletes expired or unreadable lyrics cache files for [owner]. */
    fun prune(owner: AccountStamp = Accounts.stamp) = synchronized(lock) {
        val dir = profileDir(owner.folder)
        val at = now()
        dir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val json = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
            val found = json?.optBoolean("found", false) == true
            val ttl = if (found) foundTtlMs else missTtlMs
            val saved = json?.optLong("saved", 0L) ?: 0L
            if (json == null || saved <= 0L || at - saved > ttl) {
                file.delete()
            }
        }
    }

    fun totalBytes(owner: AccountStamp = Accounts.stamp): Long = synchronized(lock) {
        val dir = profileDir(owner.folder)
        if (!dir.exists()) return@synchronized 0L
        dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun purgeProfile(folder: String?) = synchronized(lock) {
        runCatching { profileDir(folder).deleteRecursively() }
        Unit
    }

    private fun encodeDocument(doc: MusicLyricsDocument): JSONObject {
        val syncedArr = JSONArray()
        for (line in doc.syncedLines) {
            val lineObj = JSONObject()
                .put("t", line.timeMs)
                .put("txt", line.text)
            if (line.endTimeMs != null) lineObj.put("end", line.endTimeMs)
            if (line.words.isNotEmpty()) {
                val wArr = JSONArray()
                for (word in line.words) {
                    wArr.put(JSONObject().put("t", word.timeMs).put("txt", word.text))
                }
                lineObj.put("words", wArr)
            }
            syncedArr.put(lineObj)
        }
        return JSONObject()
            .put("providerId", doc.providerId)
            .put("externalId", doc.externalId)
            .put("kind", doc.kind.name)
            .put("matchedTitle", doc.matchedTitle)
            .put("matchedArtist", doc.matchedArtist)
            .put("matchedAlbum", doc.matchedAlbum)
            .put("durationSec", doc.durationSec)
            .put("instrumental", doc.instrumental)
            .put("rawSyncedLrc", doc.rawSyncedLrc)
            .put("syncedLines", syncedArr)
            .put("plainLines", JSONArray(doc.plainLines))
            .put("rawPlainLyrics", doc.rawPlainLyrics)
            .put("offsetMs", doc.offsetMs)
            .put("confidence", doc.confidence)
            .put("fetchedAtMs", doc.fetchedAtMs)
    }

    private fun decodeDocument(obj: JSONObject): MusicLyricsDocument? {
        val kindName = obj.optString("kind")
        val kind = LyricsKind.entries.firstOrNull { it.name == kindName } ?: return null
        val syncedLines = ArrayList<SyncedLyricLine>()
        val rawSyncedArr = obj.optJSONArray("syncedLines")
        if (rawSyncedArr != null) {
            for (i in 0 until rawSyncedArr.length()) {
                val lObj = rawSyncedArr.optJSONObject(i) ?: continue
                val timeMs = lObj.optLong("t", -1L)
                if (timeMs < 0L) continue
                val endTimeMs = if (lObj.has("end") && !lObj.isNull("end")) lObj.optLong("end") else null
                val words = ArrayList<SyncedLyricWord>()
                val wArr = lObj.optJSONArray("words")
                if (wArr != null) {
                    for (w in 0 until wArr.length()) {
                        val wObj = wArr.optJSONObject(w) ?: continue
                        val wt = wObj.optLong("t", -1L)
                        if (wt >= 0L) words += SyncedLyricWord(wt, wObj.optString("txt"))
                    }
                }
                syncedLines += SyncedLyricLine(
                    timeMs = timeMs,
                    text = lObj.optString("txt"),
                    endTimeMs = endTimeMs,
                    words = words,
                )
            }
        }
        val plainLines = ArrayList<String>()
        val rawPlainArr = obj.optJSONArray("plainLines")
        if (rawPlainArr != null) {
            for (i in 0 until rawPlainArr.length()) {
                plainLines += rawPlainArr.optString(i)
            }
        }
        return MusicLyricsDocument(
            providerId = obj.optString("providerId"),
            externalId = obj.optString("externalId"),
            kind = kind,
            matchedTitle = obj.optString("matchedTitle"),
            matchedArtist = obj.optString("matchedArtist"),
            matchedAlbum = obj.optString("matchedAlbum"),
            durationSec = obj.optInt("durationSec", 0),
            instrumental = obj.optBoolean("instrumental", false),
            rawSyncedLrc = obj.optString("rawSyncedLrc"),
            syncedLines = syncedLines,
            plainLines = plainLines,
            rawPlainLyrics = obj.optString("rawPlainLyrics"),
            offsetMs = obj.optLong("offsetMs", 0L),
            confidence = obj.optDouble("confidence", 0.0),
            fetchedAtMs = obj.optLong("fetchedAtMs", 0L),
        )
    }

    private fun writeThroughTemp(target: File, bytes: ByteArray): Boolean {
        val temp = File(target.parentFile, target.name + ".tmp")
        return runCatching {
            temp.writeBytes(bytes)
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            target.isFile
        }.getOrElse {
            Logger.w(TAG, "Lyrics cache write failed for ${target.name}: ${it.message}")
            runCatching { temp.delete() }
            false
        }
    }

    private fun profileDir(folder: String?): File =
        Accounts.scopedFile(baseDir, folder)

    companion object {
        private const val TAG = "MusicLyricsCache"
        const val MAX_TTL_MS = MetaKeep.MAX_TTL_MS
        const val FOUND_TTL_MS = MetaKeep.FOUND_TTL_MS
        const val MISS_TTL_MS = MetaKeep.MISS_TTL_MS

        internal fun sha256Hex(input: String): String =
            sha256(input.encodeToByteArray()).toHexLower()
    }
}
