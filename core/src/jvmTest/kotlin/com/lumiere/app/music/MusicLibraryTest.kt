package com.lumiere.app.music

import com.lumiere.app.data.AccountOwner
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.ChatKind
import com.lumiere.app.data.ChatSummary
import com.lumiere.app.data.ChatSync
import com.lumiere.app.data.FolderMembership
import com.lumiere.app.data.Profile
import com.lumiere.app.data.testBook
import dev.g000sha256.tdl.dto.Audio
import dev.g000sha256.tdl.dto.Document
import dev.g000sha256.tdl.dto.File
import dev.g000sha256.tdl.dto.FormattedText
import dev.g000sha256.tdl.dto.LocalFile
import dev.g000sha256.tdl.dto.Message
import dev.g000sha256.tdl.dto.MessageAudio
import dev.g000sha256.tdl.dto.MessageContent
import dev.g000sha256.tdl.dto.MessageDocument
import dev.g000sha256.tdl.dto.MessageSelfDestructTypeTimer
import dev.g000sha256.tdl.dto.MessageSenderUser
import dev.g000sha256.tdl.dto.MessageText
import dev.g000sha256.tdl.dto.MessageVideo
import dev.g000sha256.tdl.dto.MessageVoiceNote
import dev.g000sha256.tdl.dto.RemoteFile
import dev.g000sha256.tdl.dto.Video
import dev.g000sha256.tdl.dto.VoiceNote
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File as JavaFile
import java.nio.file.Files

class MusicLibraryTest {

    private lateinit var tempDir: JavaFile
    private lateinit var sourcesStore: MusicSourcesStore
    private lateinit var libraryStore: MusicLibraryStore
    private var fakeClockMs = 1_000_000L

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("lumiere-music-library").toFile()
        fakeClockMs = 1_000_000L
        switchProfile(null)
        sourcesStore = MusicSourcesStore(tempDir)
        libraryStore = MusicLibraryStore(tempDir)
    }

    @After
    fun tearDown() {
        Accounts.resetForTest(null)
        tempDir.deleteRecursively()
    }

    private fun switchProfile(folder: String?) {
        val book = testBook(JavaFile(tempDir, "book-${folder ?: "main"}").apply { mkdirs() })
        if (folder != null) {
            book.update { it.copy(profiles = it.profiles + Profile(folder, folder), activeId = folder) }
        }
        Accounts.resetForTest(book)
    }

    @Test
    fun `persistent library reopens across restarts without rewriting full snapshot on single updates`() = runBlocking {
        val chatId = -100L
        val gateway = FakeGateway().apply {
            chats = listOf(ChatSummary(chatId, "Music Vault", null, 0, ChatKind.Channel))
            accessible[chatId] = MusicChatAccess.Accessible(false)
            // >= 8 tracks triggers compacted snapshot first, so subsequent single-track ops prove journal-only writes
            val msgs = (1..10).map { idx ->
                msg(
                    id = idx.toLong(),
                    chatId = chatId,
                    content = audio(
                        fileId = 100 + idx,
                        title = "Track $idx",
                        performer = "Synth Artist",
                        fileName = "0$idx - Synth Artist - Track $idx.mp3",
                        duration = 180 + idx,
                    ),
                )
            }
            audioPages[Triple(chatId, 0, 0L)] = MusicSearchBatch.Ok(msgs.reversed(), 0L)
        }
        val discovery = MusicDiscoveryRepository(sourcesStore, gateway) { ++fakeClockMs }
        val repo = MusicLibraryRepository(libraryStore, discovery) { ++fakeClockMs }
        assertTrue(discovery.selectSource(gateway.chats.first()))

        val sync = repo.syncSource(MusicSourceKey(chatId))
        assertEquals(10, sync.upsertedCount)
        assertTrue(JavaFile(tempDir, MusicLibraryStore.SNAPSHOT_FILE_NAME).isFile)
        val snapshotWritesAfterSync = libraryStore.snapshotWriteCount
        val appendsBeforeSingleOps = libraryStore.journalAppendCount

        // Individual track updates & play history append cleanly without rewriting full snapshot
        val targetId = MusicMessageId(chatId, 3L)
        assertTrue(repo.recordPlayback(targetId, playedAtMs = 5_000_000L))
        assertTrue(repo.updateTrackMetadata(targetId, album = "Neon Nights", year = 2026))
        val playlist = repo.createPlaylist("Night Drive", listOf(targetId))
        assertNotNull(playlist)

        assertEquals(snapshotWritesAfterSync, libraryStore.snapshotWriteCount)
        assertEquals(appendsBeforeSingleOps + 3L, libraryStore.journalAppendCount)
        assertTrue(JavaFile(tempDir, MusicLibraryStore.JOURNAL_FILE_NAME).isFile)

        // Reopen stores cleanly from disk and verify snapshot + journal replay
        val reopenedRepo = MusicLibraryRepository(
            MusicLibraryStore(tempDir),
            MusicDiscoveryRepository(MusicSourcesStore(tempDir), gateway),
        )
        assertEquals(10, reopenedRepo.tracks().size)
        val restored = reopenedRepo.trackById(targetId)!!
        assertEquals(5_000_000L, restored.lastPlayedAtMs)
        assertEquals(1, restored.playCount)
        assertEquals("Neon Nights", restored.album)
        assertEquals(2026, restored.year)
        assertEquals(listOf(targetId), reopenedRepo.playlistTracks(playlist!!.id).map { it.stableId })
    }

    @Test
    fun `incremental updates duplicate prevention and rescan consistency keep existing metadata intact`() = runBlocking {
        val chatId = -200L
        val gateway = FakeGateway().apply {
            chats = listOf(ChatSummary(chatId, "Channel A", null, 0, ChatKind.Channel))
            accessible[chatId] = MusicChatAccess.Accessible(false)
            audioPages[Triple(chatId, 0, 0L)] = MusicSearchBatch.Ok(
                listOf(
                    msg(id = 20L, chatId = chatId, content = audio(fileId = 20, title = "Second", performer = "Echo", fileName = "Second.mp3")),
                    msg(id = 10L, chatId = chatId, content = audio(fileId = 10, title = "First", performer = "Echo", fileName = "First.mp3")),
                ),
                0L,
            )
        }
        val discovery = MusicDiscoveryRepository(sourcesStore, gateway) { ++fakeClockMs }
        val repo = MusicLibraryRepository(libraryStore, discovery) { ++fakeClockMs }
        discovery.selectSource(gateway.chats.first())

        repo.syncSource(MusicSourceKey(chatId))
        assertTrue(repo.updateTrackMetadata(MusicMessageId(chatId, 10L), album = "Curated EP", year = 2025))
        assertTrue(repo.recordPlayback(MusicMessageId(chatId, 10L), playedAtMs = 99_999L))
        val firstAdded = repo.trackById(MusicMessageId(chatId, 10L))!!.addedAtMs

        // New post arrives on Telegram -> incremental rescan indexes 30 while preserving 10 and 20
        gateway.audioPages[Triple(chatId, 0, 0L)] = MusicSearchBatch.Ok(
            listOf(
                msg(id = 30L, chatId = chatId, content = audio(fileId = 30, title = "Third", performer = "Echo", fileName = "Third.mp3")),
                msg(id = 20L, chatId = chatId, content = audio(fileId = 20, title = "Second", performer = "Echo", fileName = "Second.mp3")),
            ),
            0L,
        )
        val inc = repo.syncSource(MusicSourceKey(chatId))
        assertEquals(1, inc.upsertedCount)
        assertEquals(setOf(10L, 20L, 30L), repo.tracks().map { it.messageId }.toSet())
        val firstAfterInc = repo.trackById(MusicMessageId(chatId, 10L))!!
        assertEquals("Curated EP", firstAfterInc.album)
        assertEquals(2025, firstAfterInc.year)
        assertEquals(99_999L, firstAfterInc.lastPlayedAtMs)
        assertEquals(firstAdded, firstAfterInc.addedAtMs)

        // Full rescan after message 20 was deleted from Telegram reconciles library cleanly
        gateway.audioPages[Triple(chatId, 0, 0L)] = MusicSearchBatch.Ok(
            listOf(
                msg(id = 30L, chatId = chatId, content = audio(fileId = 30, title = "Third", performer = "Echo", fileName = "Third.mp3")),
                msg(id = 10L, chatId = chatId, content = audio(fileId = 10, title = "First", performer = "Echo", fileName = "First.mp3")),
            ),
            0L,
        )
        val full = repo.syncSource(MusicSourceKey(chatId), forceFullRescan = true)
        assertEquals(1, full.removedOrGoneCount)
        assertEquals(setOf(10L, 30L), repo.tracks().map { it.messageId }.toSet())
        assertEquals(MusicTrackAvailability.GoneDeleted, repo.trackById(MusicMessageId(chatId, 20L))!!.availability)
    }

    @Test
    fun `manual tracks merge without duplicates survive rescans and preserve content restrictions`() = runBlocking {
        val protectedChat = -300L
        val gateway = FakeGateway().apply {
            chats = listOf(ChatSummary(protectedChat, "Protected Releases", null, 0, ChatKind.Channel))
            accessible[protectedChat] = MusicChatAccess.Accessible(hasProtectedContent = true)
            audioPages[Triple(protectedChat, 0, 0L)] = MusicSearchBatch.Ok(
                listOf(
                    msg(id = 50L, chatId = protectedChat, canBeSaved = false, content = audio(fileId = 500, title = "Protected Track", performer = "Vault", fileName = "Protected.mp3")),
                    msg(id = 51L, chatId = protectedChat, canBeSaved = false, content = audio(fileId = 501, title = "Channel Only", performer = "Vault", fileName = "Only.mp3")),
                ),
                0L,
            )
            messages[MusicMessageId(protectedChat, 50L)] = MusicMessageFetch.Found(
                msg(id = 50L, chatId = protectedChat, canBeSaved = false, content = audio(fileId = 500, title = "Protected Track", performer = "Vault", fileName = "Protected.mp3")),
                chatProtected = true,
            )
        }
        val discovery = MusicDiscoveryRepository(sourcesStore, gateway) { ++fakeClockMs }
        val repo = MusicLibraryRepository(libraryStore, discovery) { ++fakeClockMs }

        // Manually add 50 in protected chat first
        val added = repo.addManualTrack(protectedChat, 50L)
        assertTrue(added is MusicMessageResolution.Available)
        val manualBeforeSync = repo.trackById(MusicMessageId(protectedChat, 50L))!!
        assertTrue(manualBeforeSync.manual)
        assertFalse("Manual addition must not bypass content protection", manualBeforeSync.canBeSaved)

        // Discover same chat as source: no duplicate row, manual stays true, sourceKeys attached
        discovery.selectSource(gateway.chats.first())
        repo.syncSource(MusicSourceKey(protectedChat))
        assertEquals(2, repo.tracks().size)
        val merged = repo.trackById(MusicMessageId(protectedChat, 50L))!!
        assertTrue(merged.manual)
        assertEquals(setOf(MusicSourceKey(protectedChat)), merged.sourceKeys)
        assertFalse(merged.canBeSaved)

        // Removing the source removes channel-only track 51 but preserves manual track 50
        assertTrue(repo.removeSource(MusicSourceKey(protectedChat), removeExclusiveTracks = true))
        assertNull(repo.trackById(MusicMessageId(protectedChat, 51L)))
        val remaining = repo.trackById(MusicMessageId(protectedChat, 50L))!!
        assertTrue(remaining.manual)
        assertTrue(remaining.sourceKeys.isEmpty())

        // Removing manual flag on standalone manual track removes it from library
        assertTrue(repo.removeManualTrack(MusicMessageId(protectedChat, 50L)))
        assertNull(repo.trackById(MusicMessageId(protectedChat, 50L)))
    }

    @Test
    fun `metadata normalization groups case whitespace diacritics and updates cleanly while keeping raw tags`() = runBlocking {
        val chatId = -400L
        val gateway = FakeGateway().apply {
            chats = listOf(ChatSummary(chatId, "Various", null, 0, ChatKind.Channel))
            accessible[chatId] = MusicChatAccess.Accessible(false)
            audioPages[Triple(chatId, 0, 0L)] = MusicSearchBatch.Ok(
                listOf(
                    // Different casing & extra spacing -> same Artist and Album group
                    msg(
                        id = 1L,
                        chatId = chatId,
                        content = audio(
                            fileId = 1,
                            title = "01 - Blinding Lights [320kbps]",
                            performer = "  the   weeknd ",
                            fileName = "01.The.Weeknd.-.After.Hours.-.Blinding.Lights.mp3",
                        ),
                    ),
                    msg(
                        id = 2L,
                        chatId = chatId,
                        content = audio(
                            fileId = 2,
                            title = "Save Your Tears",
                            performer = "The Weeknd",
                            fileName = "The Weeknd - After Hours - Save Your Tears.mp3",
                            caption = "Album:   after   hours ",
                        ),
                    ),
                    // Diacritic match & promo noise stripped from display while rawFileName preserved
                    msg(
                        id = 3L,
                        chatId = chatId,
                        content = document(
                            fileId = 3,
                            fileName = "02 - Beyoncé - Halo (Official Audio) @MusicChannel.flac",
                            mimeType = "audio/flac",
                            size = 30_000_000L,
                        ),
                    ),
                    msg(
                        id = 4L,
                        chatId = chatId,
                        content = audio(
                            fileId = 4,
                            title = "01 - Single Ladies (Remix) [FLAC]",
                            performer = "Beyonce",
                            fileName = "Single Ladies.flac",
                        ),
                    ),
                    // Missing metadata falls back cleanly without breaking groupings
                    msg(
                        id = 5L,
                        chatId = chatId,
                        content = document(
                            fileId = 5,
                            fileName = "Audio.mp3",
                            mimeType = "audio/mpeg",
                            size = 3_000_000L,
                        ),
                    ),
                ),
                0L,
            )
        }
        val discovery = MusicDiscoveryRepository(sourcesStore, gateway) { ++fakeClockMs }
        val repo = MusicLibraryRepository(libraryStore, discovery) { ++fakeClockMs }
        discovery.selectSource(gateway.chats.first())
        repo.syncSource(MusicSourceKey(chatId))

        // Raw values preserved untouched
        val t1 = repo.trackById(MusicMessageId(chatId, 1L))!!
        assertEquals("01 - Blinding Lights [320kbps]", t1.rawTitle)
        assertEquals("  the   weeknd ", t1.rawPerformer)
        assertEquals("Blinding Lights", t1.title)
        assertEquals("the weeknd", t1.artist)
        assertEquals("After Hours", t1.album)
        assertEquals(1, t1.trackNumber)

        val t3 = repo.trackById(MusicMessageId(chatId, 3L))!!
        assertEquals("02 - Beyoncé - Halo (Official Audio) @MusicChannel.flac", t3.rawFileName)
        assertEquals("Halo", t3.title)
        assertEquals(2, t3.trackNumber)
        val t4 = repo.trackById(MusicMessageId(chatId, 4L))!!
        assertEquals("Single Ladies (Remix)", t4.title) // Musical cue (Remix) retained!

        val missing = repo.trackById(MusicMessageId(chatId, 5L))!!
        assertEquals("Untitled track", missing.title)
        assertEquals(MusicMetadataNormalizer.UNKNOWN_ARTIST_KEY, missing.artistKey)
        assertEquals(MusicMetadataNormalizer.UNKNOWN_ALBUM_KEY, missing.albumKey)

        // Grouping: only 3 artist groups (Beyonce, The Weeknd, Unknown artist)
        val artists = repo.artists()
        assertEquals(3, artists.size)
        val weeknd = artists.first { it.key.contains("weeknd") }
        assertEquals("The Weeknd", weeknd.displayName) // Mixed case preferred over all-lowercase
        assertEquals(2, weeknd.trackCount)
        assertEquals(1, weeknd.albumCount)

        val beyonce = artists.first { it.key.contains("beyonce") }
        assertEquals(2, beyonce.trackCount)

        // Albums: "after hours" + "After Hours" merged into single After Hours album!
        val afterHours = repo.albums(query = "after hours")
        assertEquals(1, afterHours.size)
        assertEquals(2, afterHours.first().trackCount)

        // Updating metadata re-assigns artist & album groups cleanly with no orphan groups left behind
        assertTrue(repo.updateTrackMetadata(MusicMessageId(chatId, 5L), title = "Hidden Gem", artist = "The Weeknd", album = "After Hours"))
        assertFalse(repo.artists().any { it.isUnknown })
        assertEquals(3, repo.tracksByAlbum(afterHours.first().key).size)
    }

    @Test
    fun `short legitimate music ambiguous filenames and manual fallback additions work without weakening voice exclusions`() = runBlocking {
        val chatId = -500L
        val gateway = FakeGateway().apply {
            chats = listOf(ChatSummary(chatId, "Mixed Box", null, 0, ChatKind.Group))
            accessible[chatId] = MusicChatAccess.Accessible(false)
            audioPages[Triple(chatId, 0, 0L)] = MusicSearchBatch.Ok(
                listOf(
                    // Legitimate short tracks < 15s (should be accepted automatically!)
                    msg(id = 1L, chatId = chatId, content = audio(fileId = 1, title = "Intro", performer = "", fileName = "01 - Intro.mp3", duration = 10)),
                    msg(id = 2L, chatId = chatId, content = audio(fileId = 2, title = "", performer = "", fileName = "J Dilla - Donuts Intro.mp3", duration = 9)),
                    msg(id = 3L, chatId = chatId, content = audio(fileId = 3, title = "", performer = "", fileName = "02 - Interlude.flac", mimeType = "audio/flac", duration = 10)),
                    // Ambiguous song filenames (should be accepted automatically!)
                    msg(id = 4L, chatId = chatId, content = audio(fileId = 4, title = "", performer = "", fileName = "Voice of Spring.flac", mimeType = "audio/flac", duration = 180)),
                    msg(id = 5L, chatId = chatId, content = audio(fileId = 5, title = "", performer = "", fileName = "Memo from Mars.mp3", duration = 200)),
                    msg(id = 6L, chatId = chatId, content = audio(fileId = 6, title = "", performer = "", fileName = "Record Collector.mp3", duration = 190)),
                    // Voice notes & untagged short lossy clips (MUST remain excluded from automatic discovery!)
                    msg(id = 7L, chatId = chatId, content = voiceNote(fileId = 7, duration = 35)),
                    msg(id = 8L, chatId = chatId, content = audio(fileId = 8, title = "", performer = "", fileName = "voice_1234.ogg", mimeType = "audio/ogg", duration = 22)),
                    msg(id = 9L, chatId = chatId, content = audio(fileId = 9, title = "", performer = "", fileName = "clip.mp3", duration = 8)),
                ),
                0L,
            )
            // Direct lookups for manual additions
            messages[MusicMessageId(chatId, 7L)] = MusicMessageFetch.Found(msg(id = 7L, chatId = chatId, content = voiceNote(fileId = 7, duration = 35)), false)
            messages[MusicMessageId(chatId, 9L)] = MusicMessageFetch.Found(msg(id = 9L, chatId = chatId, content = audio(fileId = 9, title = "", performer = "", fileName = "clip.mp3", duration = 8)), false)
            messages[MusicMessageId(chatId, 10L)] = MusicMessageFetch.Found(msg(id = 10L, chatId = chatId, content = document(fileId = 10, fileName = "memo_guitar_riff.m4a", mimeType = "audio/mp4", size = 120_000L)), false)
            messages[MusicMessageId(chatId, 11L)] = MusicMessageFetch.Found(msg(id = 11L, chatId = chatId, content = document(fileId = 11, fileName = "voice_01.amr", mimeType = "audio/amr", size = 32_000L)), false)
            messages[MusicMessageId(chatId, 12L)] = MusicMessageFetch.Found(msg(id = 12L, chatId = chatId, content = video(fileId = 12)), false)
            messages[MusicMessageId(chatId, 13L)] = MusicMessageFetch.Found(
                msg(id = 13L, chatId = chatId, selfDestructTimer = 15, content = audio(fileId = 13, title = "Secret", performer = "A", fileName = "Secret.mp3")),
                false,
            )
        }

        val discovery = MusicDiscoveryRepository(sourcesStore, gateway) { ++fakeClockMs }
        val repo = MusicLibraryRepository(libraryStore, discovery) { ++fakeClockMs }
        discovery.selectSource(gateway.chats.first())
        repo.syncSource(MusicSourceKey(chatId))

        // Auto-discovery gets 1..6, excludes voice note 7, voice_1234.ogg 8, untagged short clip.mp3 9
        assertEquals(setOf(1L, 2L, 3L, 4L, 5L, 6L), repo.tracks().map { it.messageId }.toSet())

        // Manual additions: untagged short clip 9 and memo_guitar_riff.m4a 10 ARE allowed when user manually picks them!
        assertTrue(repo.addManualTrack(chatId, 9L) is MusicMessageResolution.Available)
        assertTrue(repo.addManualTrack(chatId, 10L) is MusicMessageResolution.Available)
        // But native VoiceNote 7, AMR speech 11, video 12, self-destructing 13 remain STRICTLY rejected even manually!
        assertEquals(MusicMessageResolution.NotMusic, repo.addManualTrack(chatId, 7L))
        assertEquals(MusicMessageResolution.NotMusic, repo.addManualTrack(chatId, 11L))
        assertEquals(MusicMessageResolution.NotMusic, repo.addManualTrack(chatId, 12L))
        assertEquals(MusicMessageResolution.NotMusic, repo.addManualTrack(chatId, 13L))
        assertEquals(setOf(1L, 2L, 3L, 4L, 5L, 6L, 9L, 10L), repo.tracks().map { it.messageId }.toSet())
    }

    @Test
    fun `deleted messages inaccessible chats and temporary offline errors handle lifecycle safely`() = runBlocking {
        val chatId = -600L
        val gateway = FakeGateway().apply {
            chats = listOf(ChatSummary(chatId, "Indie", null, 0, ChatKind.Channel))
            accessible[chatId] = MusicChatAccess.Accessible(false)
            audioPages[Triple(chatId, 0, 0L)] = MusicSearchBatch.Ok(
                listOf(
                    msg(id = 1L, chatId = chatId, content = audio(fileId = 1, title = "Song One", performer = "A", fileName = "one.mp3")),
                    msg(id = 2L, chatId = chatId, content = audio(fileId = 2, title = "Song Two", performer = "A", fileName = "two.mp3")),
                ),
                0L,
            )
            messages[MusicMessageId(chatId, 1L)] = MusicMessageFetch.Found(
                msg(id = 1L, chatId = chatId, content = audio(fileId = 1, title = "Song One", performer = "A", fileName = "one.mp3")),
                false,
            )
            messages[MusicMessageId(chatId, 2L)] = MusicMessageFetch.Found(
                msg(id = 2L, chatId = chatId, content = audio(fileId = 2, title = "Song Two", performer = "A", fileName = "two.mp3")),
                false,
            )
        }
        val discovery = MusicDiscoveryRepository(sourcesStore, gateway) { ++fakeClockMs }
        val repo = MusicLibraryRepository(libraryStore, discovery) { ++fakeClockMs }
        discovery.selectSource(gateway.chats.first())
        repo.syncSource(MusicSourceKey(chatId))
        assertEquals(2, repo.tracks().size)

        // Transient offline failure during sync must NEVER delete existing indexed tracks!
        gateway.accessible[chatId] = MusicChatAccess.Failed(0, "Network timeout")
        val offlineSync = repo.syncSource(MusicSourceKey(chatId))
        assertEquals(MusicSourceUnavailableReason.OfflineOrTimeout, offlineSync.unavailableReason)
        assertEquals(2, repo.tracks().size)

        // Single track verify hitting transient failure sets TemporarilyUnreachable while keeping it active & searchable
        gateway.messages[MusicMessageId(chatId, 1L)] = MusicMessageFetch.Failed(0, "Connection reset")
        val offlineVerify = repo.verifyTrack(MusicMessageId(chatId, 1L))
        assertTrue(offlineVerify is MusicFileResolution.Unreachable)
        val cachedOne = repo.trackById(MusicMessageId(chatId, 1L))!!
        assertEquals(MusicTrackAvailability.TemporarilyUnreachable, cachedOne.availability)
        assertTrue(cachedOne.isActiveInLibrary)
        assertEquals("Song One", cachedOne.title)

        // Edited into non-music text marks GoneNotMusic (hidden from active view, record still inspectable)
        gateway.messages[MusicMessageId(chatId, 2L)] = MusicMessageFetch.Found(
            msg(id = 2L, chatId = chatId, content = MessageText(FormattedText("no longer audio", emptyArray()), null, null)),
            false,
        )
        assertEquals(MusicFileResolution.NotMusic, repo.verifyTrack(MusicMessageId(chatId, 2L)))
        assertEquals(MusicTrackAvailability.GoneNotMusic, repo.trackById(MusicMessageId(chatId, 2L))!!.availability)
        assertEquals(listOf(1L), repo.tracks().map { it.messageId })

        // Inaccessible/closed source marks channel tracks GoneChatClosed cleanly
        gateway.accessible[chatId] = MusicChatAccess.Failed(403, "CHANNEL_PRIVATE")
        val closedSync = repo.syncSource(MusicSourceKey(chatId))
        assertEquals(MusicSourceUnavailableReason.ChatClosed, closedSync.unavailableReason)
        assertEquals(MusicTrackAvailability.GoneChatClosed, repo.trackById(MusicMessageId(chatId, 1L))!!.availability)
        assertTrue(repo.tracks().isEmpty())
        assertEquals(2, repo.tracks(MusicLibraryQuery(includeUnavailable = true)).size)
    }

    @Test
    fun `corruption recovery profile isolation purge search and sorting work reliably`() = runBlocking {
        val chatA = -701L
        val chatB = -702L
        val gateway = FakeGateway().apply {
            accessible[chatA] = MusicChatAccess.Accessible(false)
            accessible[chatB] = MusicChatAccess.Accessible(false)
            audioPages[Triple(chatA, 0, 0L)] = MusicSearchBatch.Ok(
                listOf(
                    msg(id = 1L, chatId = chatA, date = 100, content = audio(fileId = 11, title = "Alpha", performer = "Zebra", fileName = "alpha.mp3", duration = 300)),
                    msg(id = 2L, chatId = chatA, date = 200, content = audio(fileId = 12, title = "Beta", performer = "Aardvark", fileName = "beta.mp3", duration = 120)),
                ),
                0L,
            )
            audioPages[Triple(chatB, 0, 0L)] = MusicSearchBatch.Ok(
                listOf(
                    msg(id = 9L, chatId = chatB, content = audio(fileId = 99, title = "Private Song", performer = "Secret", fileName = "secret.mp3")),
                ),
                0L,
            )
        }
        val discovery = MusicDiscoveryRepository(sourcesStore, gateway) { ++fakeClockMs }
        val repo = MusicLibraryRepository(libraryStore, discovery) { ++fakeClockMs }

        switchProfile(null)
        val mainStamp = Accounts.stamp
        discovery.selectSource(ChatSummary(chatA, "Channel One", null, 0, ChatKind.Channel))
        repo.syncSource(MusicSourceKey(chatA))
        repo.updateTrackMetadata(MusicMessageId(chatA, 1L), album = "Dawn")
        repo.updateTrackMetadata(MusicMessageId(chatA, 2L), album = "Sunset")
        repo.recordPlayback(MusicMessageId(chatA, 2L), playedAtMs = 8_000L)

        // Search scopes & sorts
        assertEquals(listOf("Alpha"), repo.tracks(MusicLibraryQuery(query = "dawn", searchScope = MusicSearchScope.Album)).map { it.title })
        assertEquals(listOf("Beta"), repo.tracks(MusicLibraryQuery(query = "aard", searchScope = MusicSearchScope.Artist)).map { it.title })
        assertEquals(listOf("Alpha", "Beta"), repo.tracks(MusicLibraryQuery(sort = MusicLibrarySort.TitleAsc)).map { it.title })
        assertEquals(listOf("Beta", "Alpha"), repo.tracks(MusicLibraryQuery(sort = MusicLibrarySort.ArtistAsc)).map { it.title })
        assertEquals(listOf("Alpha", "Beta"), repo.tracks(MusicLibraryQuery(sort = MusicLibrarySort.DurationDesc)).map { it.title })
        assertEquals(listOf("Beta"), repo.recentlyPlayed().map { it.title })

        // Force snapshot + write another journal entry + corrupt snapshot & truncate journal tail -> .bak + valid journal recover!
        assertTrue(libraryStore.compact())
        val snapFile = JavaFile(tempDir, MusicLibraryStore.SNAPSHOT_FILE_NAME)
        val bakFile = JavaFile(tempDir, "${MusicLibraryStore.SNAPSHOT_FILE_NAME}.bak")
        val journalFile = JavaFile(tempDir, MusicLibraryStore.JOURNAL_FILE_NAME)
        snapFile.copyTo(bakFile, overwrite = true)
        assertTrue(repo.recordPlayback(MusicMessageId(chatA, 1L), playedAtMs = 9_500L))
        journalFile.appendText("{\"version\":1,\"seq\":999,\"op\":\"corrupt_truncated\n")
        snapFile.writeText("{not valid json", Charsets.UTF_8)

        val recoveredRepo = MusicLibraryRepository(MusicLibraryStore(tempDir), MusicDiscoveryRepository(MusicSourcesStore(tempDir), gateway))
        assertEquals(2, recoveredRepo.tracks().size)
        assertEquals(9_500L, recoveredRepo.trackById(MusicMessageId(chatA, 1L))!!.lastPlayedAtMs)

        // Profile "p2" isolation and stale-owner rejection
        switchProfile("p2")
        assertTrue(repo.tracks().isEmpty())
        assertTrue(discovery.selectSource(ChatSummary(chatB, "P2 Channel", null, 0, ChatKind.Channel)))
        repo.syncSource(MusicSourceKey(chatB))
        assertEquals(listOf("Private Song"), repo.tracks().map { it.title })

        // Stale coroutine belonging to mainStamp cannot mutate p2 library
        val staleSync = withContext(AccountOwner(mainStamp)) { repo.syncSource(MusicSourceKey(chatA)) }
        assertTrue(staleSync.abortedByProfileSwitch)
        assertFalse(repo.recordPlayback(MusicMessageId(chatA, 1L), owner = mainStamp))
        assertEquals(listOf("Private Song"), repo.tracks().map { it.title })

        // Purge p2 deletes snapshot, backup, and journal files completely without affecting main profile
        assertTrue(libraryStore.compact())
        assertTrue(repo.recordPlayback(MusicMessageId(chatB, 9L), playedAtMs = 1_000L))
        assertTrue(JavaFile(tempDir, "music_library-p2.json").isFile)
        assertTrue(JavaFile(tempDir, "music_library-p2.journal").isFile)
        libraryStore.purgeProfile("p2")
        assertFalse(JavaFile(tempDir, "music_library-p2.json").exists())
        assertFalse(JavaFile(tempDir, "music_library-p2.journal").exists())

        switchProfile(null)
        assertEquals(2, repo.tracks().size)
    }

    @Test
    fun `search normalizes hyphenated filenames and supports channel source filtering`() = runBlocking {
        val fake = FakeGateway()
        val repo = MusicLibraryRepository(libraryStore, MusicDiscoveryRepository(sourcesStore, fake))
        val ch1 = -100501L
        val ch2 = -100502L
        sourcesStore.addOrUpdateSource(MusicSourceSpec(ch1, "Malayalam Hits HQ", ChatKind.Channel, enabled = true))
        sourcesStore.addOrUpdateSource(MusicSourceSpec(ch2, "Classical FLAC", ChatKind.Channel, enabled = true))
        libraryStore.upsertTrack(
            MusicLibraryTrack(
                chatId = ch1,
                messageId = 10L,
                sourceKeys = setOf(MusicSourceKey(ch1)),
                title = "01-Chiri Thottu-MusiCStore",
                artist = "Chinmayi",
                album = "Sarvam Maya",
                fileName = "01-Chiri Thottu-MusiCStore.mp3",
            ),
        )
        libraryStore.upsertTrack(
            MusicLibraryTrack(
                chatId = ch2,
                messageId = 20L,
                sourceKeys = setOf(MusicSourceKey(ch2)),
                title = "Moonlight Sonata",
                artist = "Beethoven",
                fileName = "moonlight.flac",
            ),
        )

        assertEquals(listOf(10L), repo.tracks(MusicLibraryQuery(query = "01 chiri")).map { it.messageId })
        assertEquals(listOf(10L), repo.tracks(MusicLibraryQuery(query = "chiri musicstore")).map { it.messageId })
        assertEquals(
            listOf(10L),
            repo.tracks(MusicLibraryQuery(query = "Malayalam Hits", searchScope = MusicSearchScope.Source)).map { it.messageId },
        )
        assertEquals(
            listOf(20L),
            repo.tracks(MusicLibraryQuery(query = "Classical", searchScope = MusicSearchScope.Source)).map { it.messageId },
        )
    }

    @Test
    fun `large multi-page scan commits chunks incrementally retries flood wait and preserves precomputed home lists`() = runBlocking {
        val chatId = -999L
        val totalTracks = 450
        val pageSize = 25
        val allMsgs = (totalTracks downTo 1).map { id ->
            msg(
                id = id.toLong(),
                chatId = chatId,
                date = 1_700_000_000 + id,
                content = audio(
                    fileId = 10_000 + id,
                    title = "Song Number $id",
                    performer = "Artist ${id % 15}",
                    fileName = "track_$id.mp3",
                    duration = 180 + (id % 60),
                ),
            )
        }
        var midScanObservedTracks = 0
        var floodInjected = false
        val gateway = object : FakeGateway() {
            override suspend fun searchMessages(
                owner: AccountStamp,
                chatId: Long,
                topicId: Int,
                filter: MusicSearchFilter,
                fromMessageId: Long,
                limit: Int,
            ): MusicSearchBatch {
                if (filter == MusicSearchFilter.Document) return MusicSearchBatch.Ok(emptyList(), 0L)
                if (!floodInjected && fromMessageId == 401L) {
                    floodInjected = true
                    return MusicSearchBatch.Failed(429, "Too Many Requests: retry after 1")
                }
                val chunk = allMsgs.filter { fromMessageId == 0L || it.id < fromMessageId }.take(limit)
                val next = if (chunk.size == limit) chunk.last().id else 0L
                if (midScanObservedTracks == 0 && libraryStore.currentSnapshot().activeTrackCount >= 250) {
                    midScanObservedTracks = libraryStore.currentSnapshot().activeTrackCount
                }
                return MusicSearchBatch.Ok(chunk, next)
            }
        }.apply {
            chats = listOf(ChatSummary(chatId, "Big Channel", null, 0, ChatKind.Channel))
            accessible[chatId] = MusicChatAccess.Accessible(false)
        }

        val discovery = MusicDiscoveryRepository(sourcesStore, gateway) { ++fakeClockMs }
        val repo = MusicLibraryRepository(libraryStore, discovery) { ++fakeClockMs }
        assertTrue(discovery.selectSource(gateway.chats.first()))

        val sync = repo.syncSource(MusicSourceKey(chatId), pageSize = pageSize)
        assertNull(sync.unavailableReason)
        assertFalse(sync.abortedByProfileSwitch)
        assertTrue("Expected flood wait to be retried automatically", floodInjected)
        assertTrue("Expected incremental chunk commit before final page, got $midScanObservedTracks", midScanObservedTracks >= 250)

        val snap = libraryStore.currentSnapshot()
        assertEquals(totalTracks, snap.activeTrackCount)
        assertEquals(MusicLibraryStore.PRECOMPUTED_SECTION_LIMIT, snap.cachedRecentlyAdded?.size)
        assertEquals(MusicLibraryRepository.DEFAULT_SECTION_LIMIT, repo.recentlyAdded().size)

        // Streaming reopen reads all 450 tracks cleanly from disk
        val reopened = MusicLibraryStore(tempDir).currentSnapshot()
        assertEquals(totalTracks, reopened.activeTrackCount)
    }

    @Test
    fun `streaming snapshot over 500 tracks keeps mini thumbnails for recent home tracks only`() = runBlocking {
        val chatId = -888L
        val largeDir = Files.createTempDirectory("lumiere-music-large").toFile()
        try {
            val largeStore = MusicLibraryStore(largeDir)
            val tracks = (1..520).map { idx ->
                MusicMetadataNormalizer.refreshGroupingKeys(
                    MusicLibraryTrack(
                        chatId = chatId,
                        messageId = idx.toLong(),
                        sourceKeys = setOf(MusicSourceKey(chatId, 0)),
                        cachedFileId = 5_000 + idx,
                        thumbnailFileId = 9_000 + idx,
                        miniThumbnail = byteArrayOf(1, 2, 3, 4),
                        title = "Track $idx",
                        artist = "Artist",
                        addedAtMs = 1_000_000L + idx,
                    ),
                )
            }
            assertTrue(largeStore.upsertBatch(tracks))

            val reopened = MusicLibraryStore(largeDir).currentSnapshot()
            assertEquals(520, reopened.activeTrackCount)
            assertNotNull(
                "Newest tracks on Home must keep miniThumbnail offline",
                reopened.tracksById[MusicMessageId(chatId, 520L)]?.miniThumbnail,
            )
            assertNull(
                "Backlog tracks beyond precomputed Home limit should drop inline miniThumbnail",
                reopened.tracksById[MusicMessageId(chatId, 1L)]?.miniThumbnail,
            )
        } finally {
            largeDir.deleteRecursively()
        }
    }

    @Test
    fun `thousand song album lookup uses pregrouped trackIds and verifyTrack skips unchanged bytes`() = runBlocking {
        val chatId = -991L
        val dir = Files.createTempDirectory("lumiere-music-1k-album").toFile()
        try {
            val libStore = MusicLibraryStore(dir)
            val srcStore = MusicSourcesStore(dir)
            val thumbBytes = byteArrayOf(7, 8, 9, 10)
            val albumKey = MusicMetadataNormalizer.albumGroupingKey("Mega Compilation", "Various")
            val albumTracks = (1..1_000).map { idx ->
                val trackTitle = "Song ${(1001 - idx).toString().padStart(4, '0')}"
                MusicMetadataNormalizer.refreshGroupingKeys(
                    MusicLibraryTrack(
                        chatId = chatId,
                        messageId = idx.toLong(),
                        sourceKeys = setOf(MusicSourceKey(chatId, 0)),
                        cachedFileId = 10_000 + idx,
                        thumbnailFileId = 20_000 + idx,
                        miniThumbnail = thumbBytes,
                        rawTitle = trackTitle,
                        rawPerformer = "Various",
                        rawFileName = "track_$idx.mp3",
                        title = trackTitle,
                        artist = "Various",
                        performer = "Various",
                        album = "Mega Compilation",
                        albumArtist = "Various",
                        fileName = "track_$idx.mp3",
                        mimeType = "audio/mpeg",
                        format = "MP3",
                        durationSec = 200,
                        sizeBytes = 5_000_000L,
                        discNumber = if (idx > 500) 2 else 1,
                        trackNumber = ((idx - 1) % 500) + 1,
                        hasEmbeddedArtwork = true,
                        artworkPriority = ArtworkSourcePriority.TelegramHint,
                        telegramDateSec = 1_700_000_000,
                        addedAtMs = 5_000_000L + idx,
                        lastVerifiedAtMs = 5_000_000L,
                    ),
                )
            }
            val otherTracks = (1..200).map { idx ->
                MusicMetadataNormalizer.refreshGroupingKeys(
                    MusicLibraryTrack(
                        chatId = chatId,
                        messageId = 5_000L + idx,
                        sourceKeys = setOf(MusicSourceKey(chatId, 0)),
                        title = "Other $idx",
                        artist = "Someone Else",
                        album = "Side Album",
                        addedAtMs = 5_000_000L + idx,
                    ),
                )
            }
            assertTrue(libStore.upsertBatch(albumTracks + otherTracks))
            val gateway = FakeGateway().apply {
                chats = listOf(ChatSummary(chatId, "Music Channel", null, 0, ChatKind.Channel))
                accessible[chatId] = MusicChatAccess.Accessible(false)
                // Fresh identical MiniThumbnail array returned by TDLib must not cause spurious journal rewrites
                val first = albumTracks.first()
                messages[first.stableId] = MusicMessageFetch.Found(
                    msg(
                        id = first.messageId,
                        chatId = chatId,
                        content = MessageAudio(
                            audio = Audio(
                                duration = first.durationSec,
                                title = first.rawTitle,
                                performer = first.rawPerformer,
                                fileName = first.rawFileName,
                                mimeType = "audio/mpeg",
                                albumCoverMinithumbnail = dev.g000sha256.tdl.dto.Minithumbnail(10, 10, byteArrayOf(7, 8, 9, 10)),
                                albumCoverThumbnail = dev.g000sha256.tdl.dto.Thumbnail(
                                    dev.g000sha256.tdl.dto.ThumbnailFormatJpeg(),
                                    100,
                                    100,
                                    tdFile(first.thumbnailFileId, 20_000L),
                                ),
                                externalAlbumCovers = emptyArray(),
                                audio = tdFile(first.cachedFileId, first.sizeBytes),
                            ),
                            caption = FormattedText("", emptyArray()),
                        ),
                    ),
                    false,
                )
            }
            val discovery = MusicDiscoveryRepository(srcStore, gateway) { 5_100_000L }
            discovery.selectSource(gateway.chats.first())
            val repo = MusicLibraryRepository(libStore, discovery) { 5_100_000L }

            val resolved = repo.tracksByAlbum(albumKey)
            assertEquals(1_000, resolved.size)
            assertEquals(1L, resolved.first().messageId)
            assertEquals(1000L, resolved.last().messageId)

            // Initial verify aligns any normalized fields; repeated verify within cooldown with a fresh
            // identical miniThumbnail array must skip redundant journal/snapshot writes.
            assertTrue(repo.verifyTrack(albumTracks.first().stableId) is MusicFileResolution.Ready)
            val writesBefore = libStore.journalAppendCount
            val snapsBefore = libStore.snapshotWriteCount
            assertTrue(repo.verifyTrack(albumTracks.first().stableId) is MusicFileResolution.Ready)
            assertEquals(writesBefore, libStore.journalAppendCount)
            assertEquals(snapsBefore, libStore.snapshotWriteCount)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `disabling a source hides exclusive songs restores on re-enable preserves manual and reconciles`() = runBlocking {
        val savedChat = -801L
        val bigChannel = -802L
        val gateway = FakeGateway().apply {
            chats = listOf(
                ChatSummary(savedChat, "Saved Messages", null, 0, ChatKind.Saved),
                ChatSummary(bigChannel, "NEW MP3 SONGS", null, 0, ChatKind.Channel),
            )
            accessible[savedChat] = MusicChatAccess.Accessible(false)
            accessible[bigChannel] = MusicChatAccess.Accessible(false)
            audioPages[Triple(savedChat, 0, 0L)] = MusicSearchBatch.Ok(
                listOf(msg(1L, savedChat, content = audio(101, "Saved Song", "Artist S", "saved.mp3"))),
                0L,
            )
            audioPages[Triple(bigChannel, 0, 0L)] = MusicSearchBatch.Ok(
                listOf(
                    msg(10L, bigChannel, content = audio(201, "Channel Song A", "Artist C", "ch_a.mp3")),
                    msg(11L, bigChannel, content = audio(202, "Channel Song B", "Artist C", "ch_b.mp3")),
                ),
                0L,
            )
            messages[MusicMessageId(bigChannel, 10L)] = MusicMessageFetch.Found(
                msg(10L, bigChannel, content = audio(201, "Channel Song A", "Artist C", "ch_a.mp3")),
                false,
            )
        }
        val discovery = MusicDiscoveryRepository(sourcesStore, gateway) { ++fakeClockMs }
        val repo = MusicLibraryRepository(libraryStore, discovery) { ++fakeClockMs }

        discovery.selectSource(gateway.chats[0])
        discovery.selectSource(gateway.chats[1])
        repo.syncAllSources()
        // Manually pin song 10 so even if channel disables, song 10 stays while song 11 leaves active views
        assertTrue(repo.addManualTrack(bigChannel, 10L) is MusicMessageResolution.Available)
        assertEquals(3, repo.tracks().size)

        // Disabling bigChannel immediately hides exclusive non-manual track (11L) and updates cachedActiveCount
        assertTrue(repo.setSourceEnabled(MusicSourceKey(bigChannel), enabled = false))
        assertEquals(listOf(1L, 10L).sorted(), repo.tracks().map { it.messageId }.sorted())
        val hiddenTrack = repo.trackById(MusicMessageId(bigChannel, 11L))!!
        assertEquals(MusicTrackAvailability.DisabledBySource, hiddenTrack.availability)
        assertEquals(2, libraryStore.currentSnapshot().cachedActiveCount)

        // Re-enabling restores track 11L immediately without requiring a full rescan
        assertTrue(repo.setSourceEnabled(MusicSourceKey(bigChannel), enabled = true))
        assertEquals(3, repo.tracks().size)
        assertEquals(MusicTrackAvailability.Available, repo.trackById(MusicMessageId(bigChannel, 11L))!!.availability)

        // Pre-disabled source left out of sync reconciles cleanly
        discovery.setSourceEnabled(MusicSourceKey(bigChannel), enabled = false)
        assertEquals(3, repo.tracks().size) // raw discovery toggle before reconcile
        assertTrue(repo.reconcileDisabledSources())
        assertEquals(2, repo.tracks().size)

        // Updating embedded artwork preserves Embedded priority
        assertTrue(repo.updateEmbeddedArtwork(MusicMessageId(savedChat, 1L), "deadbeef"))
        val artUpdated = repo.trackById(MusicMessageId(savedChat, 1L))!!
        assertTrue(artUpdated.hasEmbeddedArtwork)
        assertEquals(ArtworkSourcePriority.Embedded, artUpdated.artworkPriority)
        assertEquals("deadbeef", artUpdated.artworkCacheKey)
    }

    private open inner class FakeGateway : MusicTdGateway {
        var chats: List<ChatSummary> = emptyList()
        val accessible = HashMap<Long, MusicChatAccess>()
        val audioPages = HashMap<Triple<Long, Int, Long>, MusicSearchBatch>()
        val docPages = HashMap<Triple<Long, Int, Long>, MusicSearchBatch>()
        val messages = HashMap<MusicMessageId, MusicMessageFetch>()

        override suspend fun listChats(owner: AccountStamp, refreshFromNetwork: Boolean): ChatSync = ChatSync(chats)
        override suspend fun folderMembership(owner: AccountStamp): FolderMembership = FolderMembership()
        override suspend fun listTopics(owner: AccountStamp, chatId: Long): List<MusicTopicSummary> = emptyList()
        override suspend fun inspectChat(owner: AccountStamp, chatId: Long): MusicChatAccess =
            accessible[chatId] ?: MusicChatAccess.Failed(400, "CHAT_ID_INVALID")

        open override suspend fun searchMessages(
            owner: AccountStamp,
            chatId: Long,
            topicId: Int,
            filter: MusicSearchFilter,
            fromMessageId: Long,
            limit: Int,
        ): MusicSearchBatch {
            val map = if (filter == MusicSearchFilter.Audio) audioPages else docPages
            return map[Triple(chatId, topicId, fromMessageId)] ?: MusicSearchBatch.Ok(emptyList(), 0L)
        }

        override suspend fun getMessage(owner: AccountStamp, chatId: Long, messageId: Long): MusicMessageFetch =
            messages[MusicMessageId(chatId, messageId)] ?: MusicMessageFetch.Failed(404, "MESSAGE_ID_INVALID")

        override suspend fun getFile(owner: AccountStamp, fileId: Int): MusicFileFetch =
            MusicFileFetch.Ok(tdFile(fileId, 5_000_000L))
    }

    private fun msg(
        id: Long,
        chatId: Long,
        canBeSaved: Boolean = true,
        date: Int = 1_700_000_000,
        selfDestructTimer: Int? = null,
        content: MessageContent,
    ): Message = Message(
        id = id,
        senderId = MessageSenderUser(1L),
        receiverId = null,
        chatId = chatId,
        sendingState = null,
        schedulingState = null,
        isOutgoing = false,
        isPinned = false,
        isFromOffline = false,
        canBeSaved = canBeSaved,
        hasTimestampedMedia = false,
        isChannelPost = false,
        isPaidStarSuggestedPost = false,
        isPaidGramSuggestedPost = false,
        containsUnreadMention = false,
        containsUnreadPollVotes = false,
        date = date,
        editDate = 0,
        forwardInfo = null,
        importInfo = null,
        interactionInfo = null,
        unreadReactions = emptyArray(),
        factCheck = null,
        suggestedPostInfo = null,
        replyTo = null,
        topicId = null,
        selfDestructType = selfDestructTimer?.let { dev.g000sha256.tdl.dto.MessageSelfDestructTypeTimer(it) },
        selfDestructIn = 0.0,
        autoDeleteIn = 0.0,
        viaBotUserId = 0L,
        guestBotCallerId = null,
        senderBusinessBotUserId = 0L,
        senderBoostCount = 0,
        senderTag = "",
        paidMessageStarCount = 0L,
        authorSignature = "",
        mediaAlbumId = 0L,
        effectId = 0L,
        restrictionInfo = null,
        summaryLanguageCode = "",
        content = content,
        ephemeralContent = null,
        replyMarkup = null,
        ephemeralMessageId = 0,
        chatInstance = 0L,
    )

    private fun tdFile(id: Int, size: Long): File = File(
        id = id,
        size = size,
        expectedSize = size,
        local = LocalFile("", true, true, false, false, 0L, 0L, 0L),
        remote = RemoteFile("r-$id", "u-$id", false, true, size),
    )

    private fun audio(
        fileId: Int,
        title: String,
        performer: String,
        fileName: String,
        mimeType: String = "audio/mpeg",
        duration: Int = 200,
        size: Long = 5_000_000L,
        caption: String = "",
    ): MessageAudio = MessageAudio(
        audio = Audio(
            duration = duration,
            title = title,
            performer = performer,
            fileName = fileName,
            mimeType = mimeType,
            albumCoverMinithumbnail = null,
            albumCoverThumbnail = null,
            externalAlbumCovers = emptyArray(),
            audio = tdFile(fileId, size),
        ),
        caption = FormattedText(caption, emptyArray()),
    )

    private fun document(
        fileId: Int,
        fileName: String,
        mimeType: String,
        size: Long,
        caption: String = "",
    ): MessageDocument = MessageDocument(
        document = Document(
            fileName = fileName,
            mimeType = mimeType,
            minithumbnail = null,
            thumbnail = null,
            document = tdFile(fileId, size),
        ),
        caption = FormattedText(caption, emptyArray()),
    )

    private fun voiceNote(fileId: Int, duration: Int): MessageVoiceNote = MessageVoiceNote(
        voiceNote = VoiceNote(
            duration = duration,
            waveform = byteArrayOf(1),
            mimeType = "audio/ogg",
            speechRecognitionResult = null,
            voice = tdFile(fileId, 50_000L),
        ),
        caption = FormattedText("", emptyArray()),
        isListened = false,
    )

    private fun video(fileId: Int): MessageVideo = MessageVideo(
        video = Video(
            duration = 60,
            width = 1280,
            height = 720,
            fileName = "video.mp4",
            mimeType = "video/mp4",
            hasStickers = false,
            supportsStreaming = true,
            minithumbnail = null,
            thumbnail = null,
            video = tdFile(fileId, 10_000_000L),
        ),
        alternativeVideos = emptyArray(),
        storyboards = emptyArray(),
        cover = null,
        startTimestamp = 0,
        caption = FormattedText("", emptyArray()),
        showCaptionAboveMedia = false,
        hasSpoiler = false,
        isSecret = false,
    )
}
