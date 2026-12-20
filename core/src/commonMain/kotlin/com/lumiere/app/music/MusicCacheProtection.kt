package com.lumiere.app.music

import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts

/**
 * Shared in-process cache protection registry preventing [com.lumiere.app.data.WatchCacheRules]
 * eviction and stray cleanup from deleting Telegram cache files currently used by active Music
 * streaming or pending offline Music downloads.
 *
 * Scoped to active [AccountStamp] and automatically cleared on Telegram profile switches so IDs
 * from one profile never protect unrelated files in another profile.
 */
object MusicCacheProtection {

    private val lock = Any()
    private val streamingRefCounts = HashMap<Pair<String?, Int>, Int>()
    private val downloadingRefCounts = HashMap<Pair<String?, Int>, Int>()

    init {
        Accounts.onSwitch { clearAll() }
    }

    fun beginStreaming(owner: AccountStamp, fileId: Int) {
        if (fileId <= 0 || owner != Accounts.stamp) return
        synchronized(lock) {
            val key = owner.folder to fileId
            streamingRefCounts[key] = (streamingRefCounts[key] ?: 0) + 1
        }
    }

    fun endStreaming(owner: AccountStamp, fileId: Int) {
        if (fileId <= 0) return
        synchronized(lock) {
            val key = owner.folder to fileId
            val left = (streamingRefCounts[key] ?: 0) - 1
            if (left > 0) streamingRefCounts[key] = left else streamingRefCounts.remove(key)
        }
    }

    fun beginDownload(owner: AccountStamp, fileId: Int) {
        if (fileId <= 0 || owner != Accounts.stamp) return
        synchronized(lock) {
            val key = owner.folder to fileId
            downloadingRefCounts[key] = (downloadingRefCounts[key] ?: 0) + 1
        }
    }

    fun endDownload(owner: AccountStamp, fileId: Int) {
        if (fileId <= 0) return
        synchronized(lock) {
            val key = owner.folder to fileId
            val left = (downloadingRefCounts[key] ?: 0) - 1
            if (left > 0) downloadingRefCounts[key] = left else downloadingRefCounts.remove(key)
        }
    }

    fun isStreaming(fileId: Int, owner: AccountStamp = Accounts.stamp): Boolean {
        if (fileId <= 0) return false
        return synchronized(lock) { (streamingRefCounts[owner.folder to fileId] ?: 0) > 0 }
    }

    fun isDownloading(fileId: Int, owner: AccountStamp = Accounts.stamp): Boolean {
        if (fileId <= 0) return false
        return synchronized(lock) { (downloadingRefCounts[owner.folder to fileId] ?: 0) > 0 }
    }

    fun isProtected(fileId: Int, owner: AccountStamp = Accounts.stamp): Boolean {
        if (fileId <= 0) return false
        val key = owner.folder to fileId
        return synchronized(lock) {
            (streamingRefCounts[key] ?: 0) > 0 || (downloadingRefCounts[key] ?: 0) > 0
        }
    }

    /** Returns every currently protected TDLib `fileId` belonging to [owner] (active profile). */
    fun protectedFileIds(owner: AccountStamp = Accounts.stamp): Set<Int> {
        val folder = owner.folder
        return synchronized(lock) {
            buildSet {
                streamingRefCounts.forEach { (key, count) ->
                    if (key.first == folder && count > 0) add(key.second)
                }
                downloadingRefCounts.forEach { (key, count) ->
                    if (key.first == folder && count > 0) add(key.second)
                }
            }
        }
    }

    fun clearProfile(folder: String?) {
        synchronized(lock) {
            streamingRefCounts.keys.removeAll { it.first == folder }
            downloadingRefCounts.keys.removeAll { it.first == folder }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            streamingRefCounts.clear()
            downloadingRefCounts.clear()
        }
    }
}
