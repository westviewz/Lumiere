package com.lumiere.app.music

import kotlin.test.*

class MusicCloudSyncTest {
    @Test fun `two devices merge edits deletions and independent listens without duplicates`() {
        val song = MusicLibraryTrack(10, 1, title = "Song", playCount = 4, lastPlayedAtMs = 100)
        val source = MusicSourceSpec(10, "Music", addedAtMs = 10)
        val playlist = MusicPlaylist("one", "Mix", listOf(song.stableId), 10, 20)
        val snapshot = MusicLibraryStore.Snapshot(tracksById = mapOf(song.stableId to song), playlists = listOf(playlist))
        val empty = MusicCloudDocument(123)
        val first = MusicCloudDocuments.capture(empty, listOf(source), snapshot, emptyMap(), "deviceA", 100, setOf(song.stableId))
        val other = MusicCloudDocuments.capture(empty, listOf(source), snapshot.copy(tracksById = mapOf(song.stableId to song.copy(playCount = 3, lastPlayedAtMs = 200))), emptyMap(), "deviceB", 200)
        val merged = MusicCloudDocuments.merge(first, other)
        assertEquals(7, merged.history.getValue(song.stableId).total)
        assertEquals(merged, MusicCloudDocuments.merge(merged, first))
        assertEquals(merged, MusicCloudDocuments.decode(MusicCloudDocuments.encode(merged), 123))
        assertFails { MusicCloudDocuments.decode(MusicCloudDocuments.encode(merged), 999) }
        val changed = snapshot.copy(tracksById = mapOf(song.stableId to song.copy(playCount = 8, lastPlayedAtMs = 300)), playlists = emptyList())
        val deleted = MusicCloudDocuments.capture(merged, emptyList(), changed, mapOf(song.stableId to 7), "deviceA", 300)
        val final = MusicCloudDocuments.merge(merged, deleted)
        assertNull(final.sources.getValue(source.key).source)
        assertNull(final.playlists.getValue(playlist.id).playlist)
        assertFalse(final.manual.getValue(song.stableId).present)
        assertEquals(8, final.history.getValue(song.stableId).total)
    }
}
