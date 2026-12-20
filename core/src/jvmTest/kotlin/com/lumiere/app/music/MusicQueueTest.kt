package com.lumiere.app.music

import com.lumiere.app.data.Accounts
import com.lumiere.app.data.Profile
import com.lumiere.app.data.testBook
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

class MusicQueueTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("lumiere-music-queue").toFile()
        switchProfile(null)
    }

    @After
    fun tearDown() {
        Accounts.resetForTest(null)
        tempDir.deleteRecursively()
    }

    private fun switchProfile(folder: String?) {
        val book = testBook(File(tempDir, "book-${folder ?: "main"}").apply { mkdirs() })
        if (folder != null) {
            book.update { it.copy(profiles = it.profiles + Profile(folder, folder), activeId = folder) }
        }
        Accounts.resetForTest(book)
    }

    private fun track(idx: Int, durationSec: Int = 180): MusicQueueItem = MusicQueueItem(
        stableId = MusicMessageId(-100L, idx.toLong()),
        title = "Track $idx",
        artist = "Artist $idx",
        album = "Album ${(idx - 1) / 3 + 1}",
        durationSec = durationSec,
        mimeType = "audio/mpeg",
        format = "MP3",
        artworkCacheKey = "art-$idx",
        cachedFileId = 900 + idx,
        mediaUri = "file:///music/track-$idx.mp3",
    )

    @Test
    fun `queue initialization enqueue playNext remove and reorder preserve valid active track`() {
        val t1 = track(1)
        val t2 = track(2)
        val t3 = track(3)
        val t4 = track(4)
        val t5 = track(5)

        var state = MusicQueueMachine.setQueue(MusicQueueState(), listOf(t1, t2, t3), startIndex = 1, playWhenReady = true)
        assertEquals(t2, state.activeTrack)
        assertEquals(1, state.currentIndex)
        assertEquals(MusicPlaybackPhase.Buffering, state.phase)
        assertTrue(state.hasNext)
        assertTrue(state.hasPreviousTrack)

        // playNext inserts immediately after active track t2 (at index 2)
        state = MusicQueueMachine.playNext(state, t4)
        assertEquals(listOf(t1, t2, t4, t3), state.items)
        assertEquals(1, state.currentIndex)
        assertEquals(t2, state.activeTrack)

        // Advance moves to t4 inserted right next
        state = MusicQueueMachine.skipToNext(state)
        assertEquals(2, state.currentIndex)
        assertEquals(t4, state.activeTrack)

        // Enqueue appends to tail without disrupting current track
        state = MusicQueueMachine.enqueue(state, listOf(t5))
        assertEquals(listOf(t1, t2, t4, t3, t5), state.items)
        assertEquals(t4, state.activeTrack)

        // Move item backward across active track keeps active track unchanged (t4 moves from 2 -> 4 via other element move)
        state = MusicQueueMachine.moveItem(state, fromIndex = 4, toIndex = 0)
        assertEquals(listOf(t5, t1, t2, t4, t3), state.items)
        assertEquals(3, state.currentIndex)
        assertEquals(t4, state.activeTrack)

        // Remove item before current shifts currentIndex left cleanly
        state = MusicQueueMachine.removeAt(state, 1) // removes t1
        assertEquals(listOf(t5, t2, t4, t3), state.items)
        assertEquals(2, state.currentIndex)
        assertEquals(t4, state.activeTrack)

        // Remove active item advances cleanly to next item at that position (t3)
        state = MusicQueueMachine.onPlaybackProgress(state, positionMs = 45_000L, durationMs = 180_000L, phase = MusicPlaybackPhase.Playing)
        state = MusicQueueMachine.removeAt(state, 2) // removes t4
        assertEquals(listOf(t5, t2, t3), state.items)
        assertEquals(2, state.currentIndex)
        assertEquals(t3, state.activeTrack)
        assertEquals(0L, state.positionMs)

        // Remove last remaining track clears gracefully
        state = MusicQueueMachine.removeAt(state, 2)
        state = MusicQueueMachine.removeAt(state, 1)
        state = MusicQueueMachine.removeAt(state, 0)
        assertTrue(state.isEmpty)
        assertEquals(MusicQueueMachine.NO_INDEX, state.currentIndex)
        assertEquals(MusicPlaybackPhase.Idle, state.phase)
    }

    @Test
    fun `shuffle keeps current track pinned first maintains playNext and move integrity and disables linearly`() {
        val tracks = (1..6).map { track(it) }
        var state = MusicQueueMachine.setQueue(MusicQueueState(), tracks, startIndex = 2, playWhenReady = true)
        assertEquals(tracks[2], state.activeTrack)

        state = MusicQueueMachine.setShuffleEnabled(state, enabled = true, random = Random(42L))
        assertTrue(state.shuffleEnabled)
        assertTrue(MusicQueueMachine.isValidPermutation(state.shuffleOrder, tracks.size))
        // Currently playing track index (2) stays pinned at position 0 of shuffleOrder
        assertEquals(2, state.shuffleOrder.first())
        assertEquals(tracks[2], state.activeTrack)

        // playNext places track immediately after active track in shuffle traversal too
        val extra = track(99)
        state = MusicQueueMachine.playNext(state, extra)
        assertEquals(7, state.items.size)
        assertTrue(MusicQueueMachine.isValidPermutation(state.shuffleOrder, 7))
        assertEquals(tracks[2], state.activeTrack)
        val afterPlayNext = MusicQueueMachine.skipToNext(state)
        assertEquals(extra, afterPlayNext.activeTrack)

        // Reordering while shuffled keeps every shuffle slot pointing at the exact same track object
        val expectedOrderIds = state.playbackOrder.map { state.items[it].stableId }
        val moved = MusicQueueMachine.moveItem(state, fromIndex = 0, toIndex = 6)
        assertEquals(tracks[2], moved.activeTrack)
        assertEquals(expectedOrderIds, moved.playbackOrder.map { moved.items[it].stableId })

        // Removing element in shuffled queue preserves remaining permutation targets
        val targetNextId = expectedOrderIds[2]
        val removedMiddleIdx = moved.playbackOrder[1]
        val afterRemove = MusicQueueMachine.removeAt(moved, removedMiddleIdx)
        assertTrue(MusicQueueMachine.isValidPermutation(afterRemove.shuffleOrder, afterRemove.items.size))
        assertEquals(targetNextId, afterRemove.items[afterRemove.playbackOrder[1]].stableId)

        // Disabling shuffle retains exact current track in canonical list order
        val unshuffled = MusicQueueMachine.setShuffleEnabled(moved, enabled = false)
        assertFalse(unshuffled.shuffleEnabled)
        assertTrue(unshuffled.shuffleOrder.isEmpty())
        assertEquals(tracks[2], unshuffled.activeTrack)
    }

    @Test
    fun `repeat modes off all and one govern automatic completion and previous threshold restarts`() {
        val tracks = (1..3).map { track(it, durationSec = 100) }

        // Repeat Off: finishes cleanly on last track
        var state = MusicQueueMachine.setQueue(
            MusicQueueState(repeatMode = MusicRepeatMode.Off),
            tracks,
            startIndex = 2,
            playWhenReady = true,
        )
        assertFalse(state.hasNext)
        state = MusicQueueMachine.onPlaybackProgress(state, 100_000L, 100_000L, MusicPlaybackPhase.Playing, playWhenReady = true)
        state = MusicQueueMachine.onTrackEnded(state)
        assertEquals(MusicPlaybackPhase.Ended, state.phase)
        assertFalse(state.playWhenReady)
        assertEquals(tracks[2], state.activeTrack)

        // Previous threshold (> 3s restarts same track; <= 3s goes to previous)
        val pastThreshold = MusicQueueMachine.onPlaybackProgress(state, 5_500L, 100_000L, MusicPlaybackPhase.Playing, playWhenReady = true)
        val restarted = MusicQueueMachine.skipToPrevious(pastThreshold)
        assertEquals(2, restarted.currentIndex)
        assertEquals(0L, restarted.positionMs)
        val steppedBack = MusicQueueMachine.skipToPrevious(restarted)
        assertEquals(1, steppedBack.currentIndex)

        // Repeat All: wraps forward at tail and backward at head
        var all = MusicQueueMachine.setRepeatMode(steppedBack, MusicRepeatMode.All)
        all = MusicQueueMachine.jumpToIndex(all, 2, playWhenReady = true)
        assertTrue(all.hasNext)
        all = MusicQueueMachine.onTrackEnded(all)
        assertEquals(0, all.currentIndex)
        assertTrue(all.hasPreviousTrack)
        all = MusicQueueMachine.skipToPrevious(all)
        assertEquals(2, all.currentIndex)

        // Repeat One: replays current track on natural completion, while manual Next steps forward
        var one = MusicQueueMachine.setRepeatMode(MusicQueueMachine.jumpToIndex(all, 1, playWhenReady = true), MusicRepeatMode.One)
        one = MusicQueueMachine.onPlaybackProgress(one, 99_900L, 100_000L, MusicPlaybackPhase.Playing, playWhenReady = true)
        val looped = MusicQueueMachine.onTrackEnded(one)
        assertEquals(1, looped.currentIndex)
        assertEquals(0L, looped.positionMs)
        assertEquals(MusicPlaybackPhase.Playing, looped.phase)

        val manualNext = MusicQueueMachine.skipToNext(looped, fromTrackEnd = false)
        assertEquals(2, manualNext.currentIndex)
    }

    @Test
    fun `lyricsState helper feeds Media3 millisecond position directly into Phase 5 lyrics timing`() {
        val raw = """
            [00:05.00] Line one
            [00:12.50] Line two
            [00:20.00] Line three
        """.trimIndent()
        val parsed = LrcParser.parse(raw)
        val doc = MusicLyricsDocument(
            providerId = LrclibLyricsProvider.PROVIDER_ID,
            kind = LyricsKind.Synced,
            rawSyncedLrc = raw,
            syncedLines = parsed.lines,
        )
        var state = MusicQueueMachine.setQueue(MusicQueueState(), listOf(track(1, durationSec = 40)))
        state = MusicQueueMachine.onPlaybackProgress(state, positionMs = 14_200L, durationMs = 40_000L, phase = MusicPlaybackPhase.Playing)

        val lyrics = state.lyricsState(doc)
        assertNotNull(lyrics)
        assertEquals(1, lyrics!!.activeIndex)
        assertEquals("Line two", lyrics.activeLine!!.text)
        assertEquals("Line three", lyrics.nextLine!!.text)
        assertEquals(14_200L, state.positionMs)
    }

    @Test
    fun `playback store persists state atomically recovers corrupt snapshot isolates profiles and cleans up on purge`() {
        val storeDir = File(tempDir, "playback-store")
        val store = MusicPlaybackStore(storeDir)

        val tracks = (1..3).map { track(it, durationSec = 240) }
        var state = MusicQueueMachine.setQueue(MusicQueueState(), tracks, startIndex = 1, playWhenReady = true)
        state = MusicQueueMachine.setShuffleEnabled(state, true, Random(7L))
        state = MusicQueueMachine.setRepeatMode(state, MusicRepeatMode.All)
        state = MusicQueueMachine.onPlaybackProgress(state, positionMs = 72_500L, durationMs = 240_000L, phase = MusicPlaybackPhase.Playing, playWhenReady = true)

        assertTrue(store.save(state))
        val firstSaveOrder = state.shuffleOrder

        // Reopen store after simulated process restart: restores exact queue, position & order, always paused initially
        val reopened = MusicPlaybackStore(storeDir)
        val restored = reopened.currentState()
        assertEquals(3, restored.items.size)
        assertEquals(tracks[1].stableId, restored.activeTrack!!.stableId)
        assertEquals(72_500L, restored.positionMs)
        assertEquals(MusicRepeatMode.All, restored.repeatMode)
        assertTrue(restored.shuffleEnabled)
        assertEquals(firstSaveOrder, restored.shuffleOrder)
        assertFalse(restored.playWhenReady)
        assertEquals(MusicPlaybackPhase.Paused, restored.phase)

        // Second write creates .bak of previous state; corrupting primary recovers seamlessly from .bak
        val updated = MusicQueueMachine.onPlaybackProgress(state, positionMs = 100_000L, durationMs = 240_000L)
        assertTrue(reopened.save(updated))
        val mainFile = File(storeDir, "music_playback.json")
        assertTrue(mainFile.isFile)
        mainFile.writeText("{corrupted-json", Charsets.UTF_8)

        val recovered = MusicPlaybackStore(storeDir).currentState()
        assertEquals(3, recovered.items.size)
        assertEquals(72_500L, recovered.positionMs) // recovered from .bak cleanly

        // Corrupt out-of-range fields inside JSON repair cleanly through sanitizer
        mainFile.writeText(
            """{"schemaVersion":1,"currentIndex":99,"shuffleEnabled":true,"shuffleOrder":[9,9],"repeatMode":"Off","positionMs":9999999,"items":[{"chatId":-1,"messageId":2,"title":"Restored","durationSec":50}]}""",
            Charsets.UTF_8,
        )
        val healed = MusicPlaybackStore(storeDir).currentState()
        assertEquals(0, healed.currentIndex)
        assertEquals(listOf(0), healed.shuffleOrder)
        assertEquals(50_000L, healed.positionMs)

        // Profile isolation & stale owner guard
        val mainOwner = Accounts.stamp
        switchProfile("profileB")
        assertTrue(reopened.currentState().isEmpty)
        assertFalse(reopened.save(updated, owner = mainOwner)) // stale write refused
        assertNull(reopened.stateIfCurrent(mainOwner))

        val bTrack = track(77)
        val bState = MusicQueueMachine.setQueue(MusicQueueState(), listOf(bTrack), startIndex = 0)
        assertTrue(reopened.save(bState))
        assertEquals(listOf(bTrack), reopened.currentState().items)

        // Switching back preserves original profile state intact
        switchProfile(null)
        assertEquals(1, reopened.currentState().items.size)

        // Purging profile B cleans its scoped file completely
        reopened.purgeProfile("profileB")
        switchProfile("profileB")
        assertTrue(reopened.currentState().isEmpty)
    }

    @Test
    fun `thousand track queue navigation flags respect repeat and shuffle bounds accurately`() {
        val many = (1..1_000).map { track(it) }
        val start = MusicQueueMachine.setQueue(MusicQueueState(), many, startIndex = 0)
        assertTrue(start.hasNext)
        assertFalse(start.hasPreviousTrack)
        assertFalse(start.hasPreviousAction)

        val tail = MusicQueueMachine.jumpToIndex(start, 999)
        assertFalse(tail.hasNext)
        assertTrue(tail.hasPreviousTrack)
        assertTrue(tail.hasPreviousAction)

        val looped = MusicQueueMachine.setRepeatMode(tail, MusicRepeatMode.All)
        assertTrue(looped.hasNext)

        val shuffled = MusicQueueMachine.setShuffleEnabled(start, enabled = true, random = Random(7))
        assertTrue(shuffled.shuffleEnabled)
        assertEquals(0, shuffled.shuffleOrder.first())
        assertTrue(shuffled.hasNext)
        assertFalse(shuffled.hasPreviousTrack)
    }
}
