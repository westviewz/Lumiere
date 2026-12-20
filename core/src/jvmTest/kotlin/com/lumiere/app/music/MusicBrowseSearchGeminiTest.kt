package com.lumiere.app.music

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MusicBrowseSearchGeminiTest {
    @Test fun indexFindsSongsAcrossTwentyThousandTracks() {
        val tracks = (1..20_000).map { i ->
            MusicLibraryTrack(7L, i.toLong(), title = "Song $i", artist = "Artist $i",
                rawFileName = "Malayalam_Song-$i.flac", album = "Album $i")
        }
        val map = tracks.associateBy { it.stableId }
        val source = MusicSourceSpec(7L, "Tamil Hits")
        val index = MusicSearchIndex(map, listOf(source))
        assertEquals(listOf(19_999L), index.matching("song 19999", MusicSearchScope.Title).map { it.messageId })
        assertEquals(listOf(19_999L), index.matching("artist 19999 album 19999", MusicSearchScope.All).map { it.messageId })
        assertEquals(20_000, index.matching("tamil hits", MusicSearchScope.Source).size)
        val start = System.nanoTime()
        repeat(40) {
            assertEquals(1, index.matching("song 19999", MusicSearchScope.Title).size)
        }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        println("40 indexed searches over 20,000 tracks: " + elapsedMs + " ms")
        assertTrue(elapsedMs < 10_000, "Repeated queries should be fast: " + elapsedMs)

        val updated = tracks.last().copy(title = "Fresh track", rawFileName = "")
        val changed = map + (updated.stableId to updated)
        val newIndex = MusicSearchIndex(changed, listOf(source), index)
        assertEquals(listOf(updated.stableId), newIndex.matching("fresh track", MusicSearchScope.Title).map { it.stableId })
    }

    @Test fun artworkAndPlaybackUpdatesDoNotInvalidateSearchResults() = kotlinx.coroutines.runBlocking {
        val folder = kotlin.io.path.createTempDirectory("music-catalog-test").toFile()
        try {
            val store = MusicLibraryStore(folder)
            val song = MusicLibraryTrack(1L, 1L, title = "Track")
            store.upsertTrack(song)
            val revision = store.currentSnapshot().catalogRevision
            store.recordPlay(song.stableId, 1L)
            assertEquals(revision, store.currentSnapshot().catalogRevision)
            val current = store.currentSnapshot().tracksById.getValue(song.stableId)
            store.upsertTrack(current.copy(artworkCacheKey = "cover"))
            assertEquals(revision, store.currentSnapshot().catalogRevision)
            store.upsertTrack(current.copy(title = "New title"))
            assertTrue(store.currentSnapshot().catalogRevision > revision)
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test fun categoriesUseMusicMetadataAndSourceHints() {
        val a = MusicLibraryTrack(7L, 1L, title = "தமிழ் பாடல்", year = 2026, genre = "Pop")
        val b = MusicLibraryTrack(8L, 2L, title = "പാട്ട്", rawFileName = "Song (2025).flac")
        val c = MusicLibraryTrack(9L, 3L, title = "Romanized title", sourceKeys = setOf(MusicSourceKey(9L, 0)))
        val d = MusicLibraryTrack(10L, 4L, title = "Unknown song", telegramDateSec = 1_768_000_000)
        val disabled = a.copy(messageId = 5L, availability = MusicTrackAvailability.DisabledBySource)
        val groups = MusicBrowseCategories.build(listOf(a, b, c, d, disabled),
            listOf(MusicSourceSpec(9L, "Malayalam music"))).associateBy { it.id }
        assertEquals(listOf(a.stableId), groups.getValue("language:Tamil").trackIds)
        assertEquals(listOf(b.stableId, c.stableId), groups.getValue("language:Malayalam").trackIds)
        assertEquals(listOf(a.stableId), groups.getValue("year:2026").trackIds)
        assertEquals(listOf(b.stableId), groups.getValue("year:2025").trackIds)
        assertEquals(listOf(d.stableId), groups.getValue("language:other").trackIds)
        assertEquals(listOf(a.stableId), groups.getValue("genre:Pop").trackIds)
    }

    @Test fun geminiPayloadHasOnlyMusicTagsAndBoundedChoices() {
        val track = MusicLibraryTrack(987654321L, 123456789L, profileFolder = "private-profile",
            title = "Melody @privateuser", artist = "Artist", album = "Album",
            rawCaption = "secret caption", rawFileName = "private-filename",
            sourceKeys = setOf(MusicSourceKey(987654321L, 5)),
            fileName = "private-path", cachedFileId = 789123, playCount = 10,
            lastPlayedAtMs = 1777777777777)
        val request = MusicGemini.request(listOf(track))
        for (secret in listOf("987654321", "123456789", "private-profile", "privateuser",
            "secret caption", "private-filename", "private-path", "789123", "1777777777777")) {
            assertFalse(request.body.contains(secret), secret)
        }
        assertTrue(request.body.contains("Melody"))
        assertTrue(request.body.contains("Artist"))
        val protected = track.copy(messageId = 2L, canBeSaved = false)
        val large = MusicGemini.request((1..400).map { track.copy(messageId = it.toLong()) } + protected)
        assertTrue(large.candidates.size <= 100)
        assertTrue(large.candidates.all { it.canBeSaved })

        val parsed = MusicGemini.decode("""{"candidates":[{"content":{"parts":[{"text":"[1,1,999,0]"}]}}]}""", request.candidates)
        assertEquals(listOf(track), parsed)
    }
    @Test fun geminiClassificationAndLargePicksUseOnlyMusicTags() {
        val track = MusicLibraryTrack(123456789L, 987654321L, title = "Kizhakkupookkum", artist = "Shreya Ghoshal", rawCaption = "private caption")
        val tracks = (1..300).map { track.copy(messageId = it.toLong()) }
        val request = MusicGemini.request(tracks, maximum = 60)
        assertEquals(180, request.candidates.size)
        val choices = (1..70).joinToString(prefix = "[", postfix = "]")
        val response = org.json.JSONObject().put("candidates", org.json.JSONArray().put(org.json.JSONObject().put("content",
            org.json.JSONObject().put("parts", org.json.JSONArray().put(org.json.JSONObject().put("text", choices)))))).toString()
        assertEquals(60, MusicGemini.decode(response, request.candidates, 60).size)
        val batch = MusicGemini.classificationRequest(listOf(track) + tracks)
        assertEquals(MusicGemini.CLASSIFICATION_BATCH, batch.candidates.size)
        assertFalse(batch.body.contains("123456789")); assertFalse(batch.body.contains("987654321")); assertFalse(batch.body.contains("private caption"))
        val resultText = """[{"choice":1,"language":"Malayalam","genre":"Melody","mood":"Romantic","year":2010},{"choice":999,"language":"Tamil"}]"""
        val result = org.json.JSONObject().put("candidates", org.json.JSONArray().put(org.json.JSONObject().put("content",
            org.json.JSONObject().put("parts", org.json.JSONArray().put(org.json.JSONObject().put("text", resultText)))))).toString()
        val analyzed = MusicGemini.decodeClassifications(result, batch.candidates)
        assertEquals(setOf(track.stableId), analyzed.keys)
        val groups = MusicBrowseCategories.build(listOf(track), emptyList(), analyzed).associateBy { it.id }
        assertTrue("language:Malayalam" in groups && "mood:Romantic" in groups && "year:2010" in groups)
        assertEquals(MusicGemini.fingerprint(track), MusicGemini.fingerprint(track.copy(playCount = 25)))
        assertFalse(MusicGemini.fingerprint(track) == MusicGemini.fingerprint(track.copy(title = "New title")))
    }

    @Test fun currentMessageClearsAnExpiredThumbnailHandle() {
        val initial = DiscoveredMusicTrack(7L, 8L, fileId = 42, title = "Song", thumbnailFileId = 900)
        val stored = MusicMetadataNormalizer.normalize(initial, nowMs = 100L)
        val refreshed = MusicMetadataNormalizer.normalize(initial.copy(fileId = 43, thumbnailFileId = 0), existing = stored, nowMs = 200L)
        assertEquals(stored.stableId, refreshed.stableId)
        assertEquals(0, refreshed.thumbnailFileId)
        val received = MusicMetadataNormalizer.normalize(initial.copy(thumbnailFileId = 901), existing = refreshed, nowMs = 300L)
        assertEquals(901, received.thumbnailFileId)
    }

}
