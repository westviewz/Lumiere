package com.lumiere.app.music

import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.json.JSONArray
import com.lumiere.app.json.JSONObject
import com.lumiere.app.online.MetaKeep
import com.lumiere.app.online.MetadataCache
import com.lumiere.app.platform.Logger
import com.lumiere.app.platform.sha256
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Profile-scoped, content-addressed disk cache for Music artwork provider answers and validated
 * artwork image binaries, modeled on [com.lumiere.app.online.MetadataCache].
 *
 * - Answers expire after [foundTtlMs] (60d) for matches or [missTtlMs] (7d) for verified no-match.
 * - Transient failures (`503`, `429`, I/O errors) are never cached as permanent misses.
 * - Image files are validated on both write and read and trimmed oldest-first under [imageCapBytes].
 * - Deleting a Telegram profile triggers [purgeProfile] via [Accounts.onPurge].
 */
class MusicArtworkCache(
    private val baseDir: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val foundTtlMs: Long = FOUND_TTL_MS,
    private val missTtlMs: Long = MISS_TTL_MS,
    private val imageTtlMs: Long = MAX_TTL_MS,
    private val imageCapBytes: Long = IMAGE_CAP_BYTES,
) {

    init {
        require(foundTtlMs in 1..MAX_TTL_MS && missTtlMs in 1..MAX_TTL_MS && imageTtlMs in 1..MAX_TTL_MS) {
            "Artwork cache TTL must be between 1 ms and MAX_TTL_MS"
        }
        Accounts.onPurge { folder -> purgeProfile(folder) }
    }

    private val lock = Any()
    private val imageTotals = ConcurrentHashMap<String, Long>()

    /** Returns a fresh cached provider answer, or null if absent, expired, or corrupt. */
    fun lookupAnswer(
        providerId: String,
        query: ArtworkLookupQuery,
        owner: AccountStamp = Accounts.stamp,
    ): MusicArtworkMatchResult? = synchronized(lock) {
        val dir = profileDir(owner.folder)
        val file = File(File(dir, ANSWERS_DIR), sha256Hex("$providerId|${query.cacheKey()}") + ".json")
        if (!file.isFile) return null
        val json = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull() ?: run {
            file.delete()
            return null
        }
        val matched = json.optBoolean("matched", false)
        val ttl = if (matched) foundTtlMs else missTtlMs
        val savedAt = json.optLong("saved", 0L)
        if (savedAt <= 0L || now() - savedAt > ttl) {
            file.delete()
            return null
        }
        if (!matched) return MusicArtworkMatchResult.NoMatch

        val primaryUrl = json.optString("primaryArtworkUrl").ifBlank { null }
        val fallbacksArray = json.optJSONArray("fallbackArtworkUrls")
        val fallbacks = if (fallbacksArray != null) {
            (0 until fallbacksArray.length()).mapNotNull { idx ->
                fallbacksArray.optString(idx).takeIf { it.isNotBlank() }
            }
        } else {
            emptyList()
        }
        val mbObj = json.optJSONObject("mbids")
        val mbids = if (mbObj != null) {
            MusicBrainzIds(
                recordingId = mbObj.optString("recordingId"),
                releaseId = mbObj.optString("releaseId"),
                releaseGroupId = mbObj.optString("releaseGroupId"),
                year = mbObj.optInt("year", 0),
                matchedTitle = mbObj.optString("matchedTitle"),
                matchedArtist = mbObj.optString("matchedArtist"),
                matchedAlbum = mbObj.optString("matchedAlbum"),
                isVariousArtists = mbObj.optBoolean("isVariousArtists", false),
                confidence = mbObj.optDouble("confidence", 0.0),
            )
        } else {
            MusicBrainzIds()
        }
        MusicArtworkMatchResult.Matched(
            providerId = json.optString("providerId").ifBlank { providerId },
            primaryArtworkUrl = primaryUrl,
            fallbackArtworkUrls = fallbacks,
            mbids = mbids,
        )
    }

    /** Caches a [MusicArtworkMatchResult.Matched] or verified [MusicArtworkMatchResult.NoMatch]. */
    fun putAnswer(
        providerId: String,
        query: ArtworkLookupQuery,
        result: MusicArtworkMatchResult,
        owner: AccountStamp = Accounts.stamp,
    ) {
        if (result is MusicArtworkMatchResult.TransientFailure) return
        synchronized(lock) {
            if (owner != Accounts.stamp) return
            val answersDir = File(profileDir(owner.folder), ANSWERS_DIR)
            answersDir.mkdirs()
            val file = File(answersDir, sha256Hex("$providerId|${query.cacheKey()}") + ".json")
            val json = JSONObject()
                .put("saved", now())
                .put("providerId", providerId)
                .put("matched", result is MusicArtworkMatchResult.Matched)
            if (result is MusicArtworkMatchResult.Matched) {
                if (result.primaryArtworkUrl != null) {
                    json.put("primaryArtworkUrl", result.primaryArtworkUrl)
                }
                if (result.fallbackArtworkUrls.isNotEmpty()) {
                    json.put("fallbackArtworkUrls", JSONArray(result.fallbackArtworkUrls))
                }
                val mb = result.mbids
                json.put(
                    "mbids",
                    JSONObject()
                        .put("recordingId", mb.recordingId)
                        .put("releaseId", mb.releaseId)
                        .put("releaseGroupId", mb.releaseGroupId)
                        .put("year", mb.year)
                        .put("matchedTitle", mb.matchedTitle)
                        .put("matchedArtist", mb.matchedArtist)
                        .put("matchedAlbum", mb.matchedAlbum)
                        .put("isVariousArtists", mb.isVariousArtists)
                        .put("confidence", mb.confidence),
                )
            }
            writeThroughTemp(file, json.toString().toByteArray(Charsets.UTF_8))
        }
    }

    /** Returns the cached image file for [url], or null if missing, expired, or corrupt. */
    fun imageForUrl(url: String, owner: AccountStamp = Accounts.stamp): File? =
        imageByKey(imageCacheKey(url), owner)

    /** Returns the cached image file identified by [cacheKey] if fresh and valid, else null. */
    fun imageByKey(cacheKey: String, owner: AccountStamp = Accounts.stamp): File? {
        if (cacheKey.isBlank()) return null
        return synchronized(lock) {
            val file = File(File(profileDir(owner.folder), IMAGES_DIR), cacheKey)
            if (!file.isFile) return@synchronized null
            if (now() - file.lastModified() > imageTtlMs || !isReadableValidImage(file)) {
                file.delete()
                imageTotals.remove(owner.folder.orEmpty())
                return@synchronized null
            }
            file
        }
    }

    /**
     * Validates and stores [bytes] for [url], enforcing [imageCapBytes] oldest-first eviction.
     * Returns the cache key (`sha256(url)`), or null if validation or writing failed.
     */
    fun putImage(
        url: String,
        bytes: ByteArray,
        owner: AccountStamp = Accounts.stamp,
    ): String? {
        if (bytes.size < MusicBrainzArtworkProvider.MIN_IMAGE_BYTES ||
            bytes.size > MusicBrainzArtworkProvider.MAX_IMAGE_BYTES ||
            MusicBrainzArtworkProvider.detectImageMime(bytes) == null
        ) {
            return null
        }
        return synchronized(lock) {
            if (owner != Accounts.stamp) return@synchronized null
            val key = imageCacheKey(url)
            val imagesDir = File(profileDir(owner.folder), IMAGES_DIR)
            imagesDir.mkdirs()
            val target = File(imagesDir, key)
            if (!writeThroughTemp(target, bytes)) return@synchronized null
            target.setLastModified(now())
            trimImagesLocked(owner.folder, imagesDir, keep = target)
            key
        }
    }

    /** Removes expired answers/images and enforces [imageCapBytes] for [owner]. */
    fun prune(owner: AccountStamp = Accounts.stamp) = synchronized(lock) {
        val dir = profileDir(owner.folder)
        val at = now()
        File(dir, ANSWERS_DIR).listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val json = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
            val matched = json?.optBoolean("matched", false) == true
            val ttl = if (matched) foundTtlMs else missTtlMs
            val saved = json?.optLong("saved", 0L) ?: 0L
            if (json == null || saved <= 0L || at - saved > ttl) {
                file.delete()
            }
        }
        val imagesDir = File(dir, IMAGES_DIR)
        imagesDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            if (at - file.lastModified() > imageTtlMs || !isReadableValidImage(file)) {
                file.delete()
            }
        }
        imageTotals.remove(owner.folder.orEmpty())
        imagesDir.listFiles()?.filter { it.isFile }?.maxByOrNull { it.lastModified() }?.let { newest ->
            trimImagesLocked(owner.folder, imagesDir, keep = newest)
        }
    }

    /** Total cached artwork image bytes for [owner]. */
    fun imageBytes(owner: AccountStamp = Accounts.stamp): Long = synchronized(lock) {
        File(profileDir(owner.folder), IMAGES_DIR).listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
    }

    /** Total cache directory bytes (answers + images) for [owner]. */
    fun totalBytes(owner: AccountStamp = Accounts.stamp): Long = synchronized(lock) {
        val dir = profileDir(owner.folder)
        if (!dir.exists()) return@synchronized 0L
        dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    /** Clears all cached artwork answers and images for the deleted profile [folder]. */
    fun purgeProfile(folder: String?) = synchronized(lock) {
        imageTotals.remove(folder.orEmpty())
        runCatching { profileDir(folder).deleteRecursively() }
        Unit
    }

    private fun trimImagesLocked(folder: String?, imagesDir: File, keep: File) {
        val folderKey = folder.orEmpty()
        val tracked = imageTotals[folderKey]
        if (tracked != null && tracked >= 0L) {
            val estimate = tracked + keep.length()
            if (estimate <= imageCapBytes) {
                imageTotals[folderKey] = estimate
                return
            }
        }
        val all = imagesDir.listFiles()?.filter { it.isFile } ?: return
        var total = all.sumOf { it.length() }
        if (total > imageCapBytes) {
            for (file in all.sortedBy { it.lastModified() }) {
                if (total <= imageCapBytes) break
                if (file == keep) continue
                val size = file.length()
                if (file.delete()) total -= size
            }
        }
        imageTotals[folderKey] = total
    }

    private fun isReadableValidImage(file: File): Boolean {
        val len = file.length()
        if (len < MusicBrainzArtworkProvider.MIN_IMAGE_BYTES || len > MusicBrainzArtworkProvider.MAX_IMAGE_BYTES) {
            return false
        }
        val header = ByteArray(16)
        val readCount = runCatching {
            FileInputStream(file).use { it.read(header) }
        }.getOrDefault(-1)
        if (readCount < 12) return false
        return MusicBrainzArtworkProvider.detectImageMime(header) != null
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
            Logger.w(TAG, "Artwork cache write failed for ${target.name}: ${it.message}")
            runCatching { temp.delete() }
            false
        }
    }

    private fun profileDir(folder: String?): File =
        Accounts.scopedFile(baseDir, folder)

    companion object {
        private const val TAG = "MusicArtworkCache"
        private const val ANSWERS_DIR = "answers"
        private const val IMAGES_DIR = "images"

        const val MAX_TTL_MS = MetaKeep.MAX_TTL_MS
        const val FOUND_TTL_MS = MetaKeep.FOUND_TTL_MS
        const val MISS_TTL_MS = MetaKeep.MISS_TTL_MS
        const val IMAGE_CAP_BYTES = MetadataCache.IMAGE_CAP_BYTES

        fun imageCacheKey(url: String): String = sha256Hex(url)

        fun embeddedArtworkUrl(id: MusicMessageId): String = "embedded://${id.chatId}/${id.messageId}"

        fun embeddedCacheKey(id: MusicMessageId): String = imageCacheKey(embeddedArtworkUrl(id))

        internal fun sha256Hex(input: String): String =
            sha256(input.encodeToByteArray()).toHexLower()
    }
}
