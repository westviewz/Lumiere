package com.lumiere.app.music

import com.lumiere.app.data.AccountOwner
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.ChatKind
import com.lumiere.app.data.ChatSummary
import com.lumiere.app.data.ChatSync
import com.lumiere.app.data.FolderMembership
import com.lumiere.app.data.GoneReason
import com.lumiere.app.data.Profile
import com.lumiere.app.data.testBook
import dev.g000sha256.tdl.dto.Animation
import dev.g000sha256.tdl.dto.Audio
import dev.g000sha256.tdl.dto.Document
import dev.g000sha256.tdl.dto.File
import dev.g000sha256.tdl.dto.FormattedText
import dev.g000sha256.tdl.dto.LocalFile
import dev.g000sha256.tdl.dto.Message
import dev.g000sha256.tdl.dto.MessageAnimation
import dev.g000sha256.tdl.dto.MessageAudio
import dev.g000sha256.tdl.dto.MessageContent
import dev.g000sha256.tdl.dto.MessageDocument
import dev.g000sha256.tdl.dto.MessageSchedulingState
import dev.g000sha256.tdl.dto.MessageSchedulingStateSendWhenOnline
import dev.g000sha256.tdl.dto.MessageSelfDestructType
import dev.g000sha256.tdl.dto.MessageSelfDestructTypeTimer
import dev.g000sha256.tdl.dto.MessageSenderUser
import dev.g000sha256.tdl.dto.MessageSendingState
import dev.g000sha256.tdl.dto.MessageSendingStatePending
import dev.g000sha256.tdl.dto.MessageText
import dev.g000sha256.tdl.dto.MessageTopic
import dev.g000sha256.tdl.dto.MessageTopicForum
import dev.g000sha256.tdl.dto.MessageVideo
import dev.g000sha256.tdl.dto.MessageVideoNote
import dev.g000sha256.tdl.dto.MessageVoiceNote
import dev.g000sha256.tdl.dto.Minithumbnail
import dev.g000sha256.tdl.dto.RemoteFile
import dev.g000sha256.tdl.dto.RestrictionInfo
import dev.g000sha256.tdl.dto.Thumbnail
import dev.g000sha256.tdl.dto.ThumbnailFormatJpeg
import dev.g000sha256.tdl.dto.Video
import dev.g000sha256.tdl.dto.VideoNote
import dev.g000sha256.tdl.dto.VoiceNote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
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

class MusicDiscoveryTest {

    private lateinit var tempDir: JavaFile
    private lateinit var store: MusicSourcesStore

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("lumiere-music-discovery").toFile()
        switchProfile(null)
        store = MusicSourcesStore(tempDir)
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
    fun `valid music messages extract metadata formats topics and protection`() {
        val mp3 = message(
            id = 101L,
            chatId = -1001L,
            topicId = MessageTopicForum(42),
            mediaAlbumId = 888L,
            canBeSaved = false,
            content = audioContent(
                fileId = 501,
                title = "Midnight City",
                performer = "M83",
                fileName = "M83 - Midnight City.mp3",
                mimeType = "audio/mpeg",
                duration = 243,
                size = 8_500_000L,
                thumbFileId = 9001,
                miniThumb = byteArrayOf(1, 2, 3),
            ),
        )
        val flac = message(
            id = 102L,
            chatId = -1001L,
            content = audioContent(
                fileId = 502,
                title = "",
                performer = "",
                fileName = "02 - Daft Punk - Giorgio by Moroder.flac",
                mimeType = "audio/flac",
                duration = 544,
                size = 52_000_000L,
            ),
        )

        val mappedMp3 = MusicMapper.fromMessage(mp3, chatProtected = true, profileFolder = "p2")
        assertNotNull(mappedMp3)
        assertEquals(MusicMessageId(-1001L, 101L), mappedMp3!!.stableId)
        assertEquals(42, mappedMp3.topicId)
        assertEquals(888L, mappedMp3.albumId)
        assertEquals("p2", mappedMp3.profileFolder)
        assertEquals(501, mappedMp3.fileId)
        assertEquals("Midnight City", mappedMp3.title)
        assertEquals("M83", mappedMp3.artist)
        assertEquals("mp3", mappedMp3.format)
        assertEquals(243, mappedMp3.durationSec)
        assertEquals(9001, mappedMp3.thumbnailFileId)
        assertEquals(MusicSourceKind.TelegramAudio, mappedMp3.sourceKind)
        assertFalse(mappedMp3.canBeSaved)

        val mappedFlac = MusicMapper.fromMessage(flac, chatProtected = false)
        assertNotNull(mappedFlac)
        assertEquals("Daft Punk", mappedFlac!!.artist)
        assertEquals("Giorgio by Moroder", mappedFlac.title)
        assertEquals("flac", mappedFlac.format)
        assertTrue(mappedFlac.canBeSaved)
    }

    @Test
    fun `valid audio documents fall back cleanly when sent as Telegram files`() {
        val octetFlac = message(
            id = 201L,
            chatId = 55L,
            content = documentContent(
                fileId = 601,
                fileName = "01. Radiohead - Everything In Its Right Place.flac",
                mimeType = "application/octet-stream",
                size = 31_000_000L,
                caption = "Lossless vinyl rip",
            ),
        )
        val wavDoc = message(
            id = 202L,
            chatId = 55L,
            content = documentContent(
                fileId = 602,
                fileName = "master_mix.wav",
                mimeType = "audio/wav",
                size = 18_000_000L,
                caption = "Studio Master\nSecond line ignored",
            ),
        )
        val genericDocWithMusicMime = message(
            id = 203L,
            chatId = 55L,
            content = documentContent(
                fileId = 603,
                fileName = "",
                mimeType = "audio/mp4",
                size = 4_200_000L,
                caption = "Unreleased Demo",
            ),
        )

        val t1 = MusicMapper.fromMessage(octetFlac)
        assertNotNull(t1)
        assertEquals(MusicSourceKind.AudioDocument, t1!!.sourceKind)
        assertEquals("flac", t1.format)
        assertEquals("Radiohead", t1.artist)
        assertEquals("Everything In Its Right Place", t1.title)

        val t2 = MusicMapper.fromMessage(wavDoc)
        assertNotNull(t2)
        assertEquals("wav", t2!!.format)
        assertEquals("master mix", t2.title)

        val t3 = MusicMapper.fromMessage(genericDocWithMusicMime)
        assertNotNull(t3)
        assertEquals("m4a", t3!!.format)
        assertEquals("Unreleased Demo", t3.title)
    }

    @Test
    fun `voice messages and speech clips are strictly excluded`() {
        val messages = listOf(
            message(id = 301L, chatId = 10L, content = voiceNoteContent(fileId = 701, duration = 45)),
            message(
                id = 302L,
                chatId = 10L,
                content = documentContent(fileId = 702, fileName = "PTT-20261213-WA0001.opus", mimeType = "audio/opus", size = 50_000L),
            ),
            message(
                id = 303L,
                chatId = 10L,
                content = audioContent(fileId = 703, title = "", performer = "", fileName = "voice_1234.ogg", mimeType = "audio/ogg", duration = 22, size = 48_000L),
            ),
            message(
                id = 304L,
                chatId = 10L,
                content = audioContent(fileId = 704, title = "", performer = "", fileName = "call_recording_01.mp3", mimeType = "audio/mpeg", duration = 95, size = 500_000L),
            ),
            message(
                id = 305L,
                chatId = 10L,
                content = documentContent(fileId = 705, fileName = "dictaphone.amr", mimeType = "audio/amr", size = 32_000L),
            ),
            message(
                id = 306L,
                chatId = 10L,
                content = audioContent(fileId = 706, title = "", performer = "", fileName = "clip.mp3", mimeType = "audio/mpeg", duration = 8, size = 128_000L),
            ),
        )

        val screened = MusicMapper.screen(messages, chatProtected = false)
        assertTrue(screened.tracks.isEmpty())
        assertEquals(messages.size, screened.dropped)
    }

    @Test
    fun `videos video notes animations and archives are excluded`() {
        val messages = listOf(
            message(id = 401L, chatId = 10L, content = videoContent(fileId = 801, fileName = "concert.mp4", mimeType = "video/mp4")),
            message(id = 402L, chatId = 10L, content = videoNoteContent(fileId = 802)),
            message(id = 403L, chatId = 10L, content = animationContent(fileId = 803, fileName = "loop.mp4", mimeType = "video/mp4")),
            message(
                id = 404L,
                chatId = 10L,
                content = documentContent(fileId = 804, fileName = "Live.2026.mkv", mimeType = "video/x-matroska", size = 900_000_000L),
            ),
            message(
                id = 405L,
                chatId = 10L,
                content = audioContent(fileId = 805, title = "Fake", performer = "Fake", fileName = "clip.mp4", mimeType = "video/mp4", duration = 120, size = 4_000_000L),
            ),
            message(
                id = 406L,
                chatId = 10L,
                content = documentContent(fileId = 806, fileName = "discography.part1.rar", mimeType = "application/x-rar-compressed", size = 250_000_000L),
            ),
        )

        val screened = MusicMapper.screen(messages, chatProtected = false)
        assertTrue(screened.tracks.isEmpty())
        assertEquals(messages.size, screened.dropped)
    }

    @Test
    fun `unrelated documents stubs self destructing unsent and restricted messages are excluded`() {
        val baseAudio = audioContent(
            fileId = 901,
            title = "Real Track",
            performer = "Real Artist",
            fileName = "Real Artist - Real Track.mp3",
            mimeType = "audio/mpeg",
            duration = 200,
            size = 5_000_000L,
        )
        val excluded = listOf(
            message(id = 501L, chatId = 10L, content = documentContent(fileId = 902, fileName = "booklet.pdf", mimeType = "application/pdf", size = 1_500_000L)),
            message(id = 502L, chatId = 10L, content = documentContent(fileId = 903, fileName = "album.zip", mimeType = "application/zip", size = 80_000_000L)),
            message(id = 503L, chatId = 10L, content = documentContent(fileId = 904, fileName = "lyrics.srt", mimeType = "text/plain", size = 4_096L)),
            message(id = 504L, chatId = 10L, content = documentContent(fileId = 905, fileName = "cover.jpg", mimeType = "image/jpeg", size = 300_000L)),
            message(id = 505L, chatId = 10L, content = documentContent(fileId = 906, fileName = "empty.mp3", mimeType = "audio/mpeg", size = 512L)),
            message(id = 506L, chatId = 10L, content = baseAudio, selfDestructType = MessageSelfDestructTypeTimer(10)),
            message(id = 507L, chatId = 10L, content = baseAudio, sendingState = MessageSendingStatePending(1)),
            message(id = 508L, chatId = 10L, content = baseAudio, schedulingState = MessageSchedulingStateSendWhenOnline()),
            message(id = 509L, chatId = 10L, content = baseAudio, restrictionInfo = RestrictionInfo("copyright", false)),
            message(id = 510L, chatId = 10L, content = MessageText(FormattedText("hello", emptyArray()), null, null)),
        )

        val screened = MusicMapper.screen(excluded, chatProtected = false)
        assertTrue(screened.tracks.isEmpty())
        assertEquals(excluded.size, screened.dropped)
        assertFalse(MusicMapper.isMusicContent(excluded[0].content))
        assertTrue(MusicMapper.isMusicContent(baseAudio))
    }

    @Test
    fun `duplicates are merged cleanly while preserving manual flags`() = runBlocking {
        val chatId = -200L
        val fake = FakeMusicTdGateway().apply {
            chats = listOf(ChatSummary(chatId, "Synthwave Channel", null, 0, ChatKind.Channel))
            accessible[chatId] = MusicChatAccess.Accessible(false)
            audioPages[key(chatId, 0, 0L)] = MusicSearchBatch.Ok(
                listOf(
                    message(id = 30L, chatId = chatId, content = audioContent(fileId = 300, title = "Nightcall", performer = "Kavinsky", fileName = "Nightcall.mp3")),
                    message(id = 20L, chatId = chatId, content = audioContent(fileId = 200, title = "Resonance", performer = "HOME", fileName = "Resonance.mp3")),
                ),
                nextFromMessageId = 15L,
            )
            audioPages[key(chatId, 0, 15L)] = MusicSearchBatch.Ok(
                listOf(
                    // Overlap / repeated message during pagination shift + older unique track
                    message(id = 20L, chatId = chatId, content = audioContent(fileId = 209, title = "Resonance", performer = "HOME", fileName = "Resonance.mp3")),
                    message(id = 10L, chatId = chatId, content = audioContent(fileId = 100, title = "Turbo Killer", performer = "Carpenter Brut", fileName = "Turbo Killer.mp3")),
                ),
                nextFromMessageId = 0L,
            )
            docPages[key(chatId, 0, 0L)] = MusicSearchBatch.Ok(emptyList(), nextFromMessageId = 0L)
            messages[MusicMessageId(chatId, 20L)] = MusicMessageFetch.Found(
                message(id = 20L, chatId = chatId, content = audioContent(fileId = 200, title = "Resonance", performer = "HOME", fileName = "Resonance.mp3")),
                chatProtected = false,
            )
        }

        val repo = MusicDiscoveryRepository(store, fake)
        repo.selectSource(fake.chats.first())
        val manualOutcome = repo.addManualTrack(chatId, 20L)
        assertTrue(manualOutcome is MusicMessageResolution.Available)
        val manualList = listOf((manualOutcome as MusicMessageResolution.Available).track)

        val scan = repo.scanSource(MusicSourceKey(chatId))!!
        assertEquals(listOf(30L, 20L, 10L), scan.tracks.map { it.messageId })

        val merged = repo.deduplicate(manualList, scan.tracks)
        assertEquals(3, merged.size)
        val track20 = merged.first { it.messageId == 20L }
        assertTrue(track20.manual)
        assertEquals(209, track20.fileId)
    }

    @Test
    fun `pagination advances cursors resumes from disk and stops early on incremental scan`() = runBlocking {
        val chatId = -300L
        val fake = FakeMusicTdGateway().apply {
            chats = listOf(ChatSummary(chatId, "Hi-Res Music", null, 0, ChatKind.Channel))
            accessible[chatId] = MusicChatAccess.Accessible(false)
            // Initial Audio: 2 pages (ids 400 -> next 250 -> id 100 -> next 0)
            audioPages[key(chatId, 0, 0L)] = MusicSearchBatch.Ok(
                listOf(message(id = 400L, chatId = chatId, content = audioContent(fileId = 1, title = "Track 400", performer = "A", fileName = "t400.mp3"))),
                nextFromMessageId = 250L,
            )
            audioPages[key(chatId, 0, 250L)] = MusicSearchBatch.Ok(
                listOf(message(id = 100L, chatId = chatId, content = audioContent(fileId = 2, title = "Track 100", performer = "A", fileName = "t100.mp3"))),
                nextFromMessageId = 0L,
            )
            // Initial Document: 1 page only (id 350 -> next 0)
            docPages[key(chatId, 0, 0L)] = MusicSearchBatch.Ok(
                listOf(message(id = 350L, chatId = chatId, content = documentContent(fileId = 3, fileName = "B - Track 350.flac", mimeType = "audio/flac", size = 20_000_000L))),
                nextFromMessageId = 0L,
            )
        }

        val repo = MusicDiscoveryRepository(store, fake)
        val sourceKey = MusicSourceKey(chatId)
        assertTrue(repo.selectSource(fake.chats.first()))

        // Step 1 page only
        val page1 = repo.scanNextPage(sourceKey)
        assertEquals(listOf(400L, 350L), page1.tracks.map { it.messageId })
        assertFalse(page1.done)
        assertEquals(250L, page1.nextCursor.audioCursor)
        assertFalse(page1.nextCursor.audioDone)
        assertTrue(page1.nextCursor.documentDone)

        // Recreate store & repo from disk and verify resumption does NOT re-ask fromMessageId = 0
        val reopenedRepo = MusicDiscoveryRepository(MusicSourcesStore(tempDir), fake)
        fake.recordedSearches.clear()
        val resumed = reopenedRepo.scanSource(sourceKey)!!
        assertTrue(resumed.completed)
        assertEquals(listOf(100L), resumed.tracks.map { it.messageId })
        assertEquals(400L, resumed.cursor.newestSeenMessageId)
        assertEquals(listOf(MusicSearchFilter.Audio to 250L), fake.recordedSearches.map { it.second to it.third })

        // Now new post id 500 arrives; incremental scan fetches page from 0L, sees 500 and watermark 400 -> stops without hitting 250L
        fake.audioPages[fake.key(chatId, 0, 0L)] = MusicSearchBatch.Ok(
            listOf(
                message(id = 500L, chatId = chatId, content = audioContent(fileId = 4, title = "Track 500", performer = "New", fileName = "t500.mp3")),
                message(id = 400L, chatId = chatId, content = audioContent(fileId = 1, title = "Track 400", performer = "A", fileName = "t400.mp3")),
            ),
            nextFromMessageId = 250L,
        )
        fake.docPages[fake.key(chatId, 0, 0L)] = MusicSearchBatch.Ok(
            listOf(message(id = 350L, chatId = chatId, content = documentContent(fileId = 3, fileName = "B - Track 350.flac", mimeType = "audio/flac", size = 20_000_000L))),
            nextFromMessageId = 0L,
        )

        fake.recordedSearches.clear()
        val incremental = reopenedRepo.scanSource(sourceKey)!!
        assertTrue(incremental.completed)
        assertEquals(listOf(500L), incremental.tracks.map { it.messageId })
        assertEquals(500L, incremental.cursor.newestSeenMessageId)
        assertTrue(fake.recordedSearches.none { it.third == 250L })
    }

    @Test
    fun `deleted disappearing messages and inaccessible chats are handled safely`() = runBlocking {
        val goodChat = -401L
        val deletedChat = -402L
        val privateChat = -403L

        val fake = FakeMusicTdGateway().apply {
            chats = listOf(
                ChatSummary(goodChat, "Archive Mix", null, 0, ChatKind.Channel),
                ChatSummary(deletedChat, "Deleted Channel", null, 0, ChatKind.Channel),
                ChatSummary(privateChat, "Private Group", null, 0, ChatKind.Group),
            )
            accessible[goodChat] = MusicChatAccess.Accessible(false)
            accessible[deletedChat] = MusicChatAccess.Failed(400, "CHAT_ID_INVALID")
            accessible[privateChat] = MusicChatAccess.Failed(403, "CHANNEL_PRIVATE")

            // Simulate deleted window on page 1 (empty messages with nextFromMessageId = 900) followed by valid track on page 2
            audioPages[key(goodChat, 0, 0L)] = MusicSearchBatch.Ok(emptyList(), nextFromMessageId = 900L)
            audioPages[key(goodChat, 0, 900L)] = MusicSearchBatch.Ok(
                listOf(message(id = 850L, chatId = goodChat, content = audioContent(fileId = 85, title = "Survivor", performer = "Band", fileName = "Survivor.mp3"))),
                nextFromMessageId = 0L,
            )
            docPages[key(goodChat, 0, 0L)] = MusicSearchBatch.Ok(emptyList(), nextFromMessageId = 0L)

            // Manual anchors: 1 gone (404), 1 edited into non-music text, 1 offline error (kept!), 1 valid
            messages[MusicMessageId(goodChat, 1L)] = MusicMessageFetch.Failed(404, "MESSAGE_ID_INVALID")
            messages[MusicMessageId(goodChat, 2L)] = MusicMessageFetch.Found(
                message(id = 2L, chatId = goodChat, content = audioContent(fileId = 22, title = "Manual Hit", performer = "Singer", fileName = "hit.mp3")),
                chatProtected = false,
            )
            messages[MusicMessageId(goodChat, 3L)] = MusicMessageFetch.Found(
                message(id = 3L, chatId = goodChat, content = audioContent(fileId = 33, title = "Edited Soon", performer = "Someone", fileName = "soon.mp3")),
                chatProtected = false,
            )
            messages[MusicMessageId(goodChat, 4L)] = MusicMessageFetch.Found(
                message(id = 4L, chatId = goodChat, content = audioContent(fileId = 44, title = "Offline Safe", performer = "Artist", fileName = "safe.mp3")),
                chatProtected = false,
            )
        }

        val repo = MusicDiscoveryRepository(store, fake)
        repo.selectSource(fake.chats[0])
        repo.selectSource(fake.chats[1])
        repo.selectSource(fake.chats[2])

        // Unavailable chat fails cleanly without breaking enabled goodChat
        val batch = repo.scanEnabledSources()
        assertFalse(batch.abortedByProfileSwitch)
        assertEquals(listOf(850L), batch.tracks.map { it.messageId })
        val deletedResult = batch.sourceResults.first { it.source.chatId == deletedChat }
        assertEquals(MusicSourceUnavailableReason.ChatGone, deletedResult.unavailableReason)
        val privateResult = batch.sourceResults.first { it.source.chatId == privateChat }
        assertEquals(MusicSourceUnavailableReason.ChatClosed, privateResult.unavailableReason)

        // Manual resolution & deletion/offline resilience
        assertTrue(repo.addManualTrack(goodChat, 1L) is MusicMessageResolution.Gone)
        assertTrue(repo.addManualTrack(goodChat, 2L) is MusicMessageResolution.Available)
        assertTrue(repo.addManualTrack(goodChat, 3L) is MusicMessageResolution.Available)
        assertTrue(repo.addManualTrack(goodChat, 4L) is MusicMessageResolution.Available)

        // Now message 3 becomes non-music text, and message 4 temporarily hits offline timeout
        fake.messages[MusicMessageId(goodChat, 3L)] = MusicMessageFetch.Found(
            message(id = 3L, chatId = goodChat, content = MessageText(FormattedText("edited", emptyArray()), null, null)),
            chatProtected = false,
        )
        fake.messages[MusicMessageId(goodChat, 4L)] = MusicMessageFetch.Failed(0, "network timeout")

        val refreshedManual = repo.scanManualTracks()
        assertEquals(listOf(2L), refreshedManual.map { it.messageId })
        assertTrue(MusicMessageId(goodChat, 3L) !in store.currentSnapshot().manualTracks)
        assertTrue("Transient offline anchor must be retained", MusicMessageId(goodChat, 4L) in store.currentSnapshot().manualTracks)
    }

    @Test
    fun `expired fileIds are refreshed dynamically from td getMessage without download`() = runBlocking {
        val chatId = -500L
        val msgId = 777L
        val fake = FakeMusicTdGateway()
        fake.messages[MusicMessageId(chatId, msgId)] = MusicMessageFetch.Found(
            message(
                id = msgId,
                chatId = chatId,
                content = audioContent(fileId = 1234, title = "Fresh Stream", performer = "Echo", fileName = "Fresh Stream.mp3", size = 6_000_000L),
            ),
            chatProtected = false,
        )
        fake.files[1234] = MusicFileFetch.Ok(
            File(1234, 6_000_000L, 6_000_000L, LocalFile("", true, true, false, false, 0L, 0L, 0L), RemoteFile("r1", "u1", false, true, 6_000_000L)),
        )

        val repo = MusicDiscoveryRepository(store, fake)
        val ready = repo.resolveCurrentFileId(MusicMessageId(chatId, msgId))
        assertTrue(ready is MusicFileResolution.Ready)
        val ok = ready as MusicFileResolution.Ready
        assertEquals(1234, ok.fileId)
        assertNull(ok.localPath)
        assertFalse(ok.isDownloadingCompleted)

        // Later TDLib regenerates ephemeral fileId from 1234 -> 5678
        fake.messages[MusicMessageId(chatId, msgId)] = MusicMessageFetch.Found(
            message(
                id = msgId,
                chatId = chatId,
                content = audioContent(fileId = 5678, title = "Fresh Stream", performer = "Echo", fileName = "Fresh Stream.mp3", size = 6_000_000L),
            ),
            chatProtected = false,
        )
        fake.files[5678] = MusicFileFetch.Ok(
            File(5678, 6_000_000L, 6_000_000L, LocalFile("/cache/fresh.mp3", true, true, false, true, 0L, 6_000_000L, 6_000_000L), RemoteFile("r2", "u2", false, true, 6_000_000L)),
        )

        val refreshed = repo.resolveCurrentFileId(MusicMessageId(chatId, msgId)) as MusicFileResolution.Ready
        assertEquals(5678, refreshed.fileId)
        assertEquals("/cache/fresh.mp3", refreshed.localPath)
        assertTrue(refreshed.isDownloadingCompleted)

        // Deleted file reported by getFile becomes Gone
        fake.files[5678] = MusicFileFetch.Failed(404, "File not found")
        val gone = repo.resolveCurrentFileId(MusicMessageId(chatId, msgId))
        assertEquals(MusicFileResolution.Gone(GoneReason.Deleted), gone)
    }

    @Test
    fun `profiles remain strictly isolated across switches stale scans and purge`() = runBlocking {
        val mainChat = ChatSummary(-601L, "Main Music", null, 0, ChatKind.Channel)
        val secondChat = ChatSummary(-602L, "Second Profile Music", null, 0, ChatKind.Channel)

        val fake = FakeMusicTdGateway().apply {
            accessible[mainChat.id] = MusicChatAccess.Accessible(false)
            accessible[secondChat.id] = MusicChatAccess.Accessible(false)
            audioPages[key(mainChat.id, 0, 0L)] = MusicSearchBatch.Ok(
                listOf(message(id = 11L, chatId = mainChat.id, content = audioContent(fileId = 11, title = "Main Song", performer = "A", fileName = "main.mp3"))),
                nextFromMessageId = 0L,
            )
            docPages[key(mainChat.id, 0, 0L)] = MusicSearchBatch.Ok(emptyList(), nextFromMessageId = 0L)
        }

        val repo = MusicDiscoveryRepository(store, fake)
        switchProfile(null)
        val mainStamp = Accounts.stamp
        assertTrue(repo.selectSource(mainChat))
        assertEquals(listOf(mainChat.id), repo.selectedSources().map { it.chatId })

        // Switch to profile "p2": main profile's source must not be visible
        switchProfile("p2")
        assertTrue(repo.selectedSources().isEmpty())
        assertTrue(repo.selectSource(secondChat))
        assertEquals(listOf(secondChat.id), repo.selectedSources().map { it.chatId })

        // A stale coroutine carrying mainStamp must not mutate or scan after switch to p2
        val staleScan = kotlinx.coroutines.withContext(AccountOwner(mainStamp)) {
            repo.scanEnabledSources()
        }
        assertTrue(staleScan.abortedByProfileSwitch)
        assertFalse(repo.selectSource(mainChat, owner = mainStamp))
        assertEquals(listOf(secondChat.id), repo.selectedSources().map { it.chatId })

        // Mid-scan profile switch abort
        val gate = CompletableDeferred<Unit>()
        val slowFake = FakeMusicTdGateway().apply {
            accessible[secondChat.id] = MusicChatAccess.Accessible(false)
            beforeSearchHook = { gate.await() }
            audioPages[key(secondChat.id, 0, 0L)] = MusicSearchBatch.Ok(emptyList(), nextFromMessageId = 0L)
            docPages[key(secondChat.id, 0, 0L)] = MusicSearchBatch.Ok(emptyList(), nextFromMessageId = 0L)
        }
        val slowRepo = MusicDiscoveryRepository(store, slowFake)
        val p2Stamp = Accounts.stamp
        val running = async {
            kotlinx.coroutines.withContext(AccountOwner(p2Stamp)) {
                slowRepo.scanSource(MusicSourceKey(secondChat.id))
            }
        }
        delay(30)
        switchProfile(null)
        gate.complete(Unit)
        assertNull(running.await())

        // Purging "p2" deletes its persisted file without affecting main profile
        assertTrue(JavaFile(tempDir, "music_sources-p2.json").isFile)
        store.purgeProfile("p2")
        assertFalse(JavaFile(tempDir, "music_sources-p2.json").exists())
        assertEquals(listOf(mainChat.id), repo.selectedSources().map { it.chatId })
    }

    @Test
    fun `disabled sources are skipped cancellation propagates and network errors preserve cursor`() = runBlocking {
        val chatId = -700L
        val fake = FakeMusicTdGateway().apply {
            chats = listOf(ChatSummary(chatId, "FLAC Archive", null, 0, ChatKind.Channel))
            accessible[chatId] = MusicChatAccess.Accessible(false)
            audioPages[key(chatId, 0, 0L)] = MusicSearchBatch.Ok(
                listOf(message(id = 200L, chatId = chatId, content = audioContent(fileId = 20, title = "Page 1", performer = "X", fileName = "p1.mp3"))),
                nextFromMessageId = 150L,
            )
            audioPages[key(chatId, 0, 150L)] = MusicSearchBatch.Failed(429, "Too Many Requests: retry after 12")
            docPages[key(chatId, 0, 0L)] = MusicSearchBatch.Ok(emptyList(), nextFromMessageId = 0L)
        }

        val repo = MusicDiscoveryRepository(store, fake)
        // availableChats never auto-selects sources or searches messages
        val chatList = repo.availableChats()
        assertEquals(1, chatList.chats.size)
        assertTrue(repo.selectedSources().isEmpty())
        assertTrue(fake.recordedSearches.isEmpty())

        // Select then disable: must not scan
        val spec = MusicSourceSpec(chatId, "FLAC Archive", enabled = true)
        assertTrue(repo.selectSource(spec))
        assertTrue(repo.setSourceEnabled(spec.key, false))
        val disabledScan = repo.scanEnabledSources()
        assertTrue(disabledScan.tracks.isEmpty())
        assertTrue(fake.recordedSearches.isEmpty())

        // Re-enable and hit FloodWait on page 2: page 1 cursor (150L) stays intact!
        assertTrue(repo.setSourceEnabled(spec.key, true))
        val floodResult = repo.scanSource(spec.key)!!
        assertEquals(MusicSourceUnavailableReason.FloodWait, floodResult.unavailableReason)
        assertFalse(floodResult.completed)
        assertEquals(150L, floodResult.cursor.audioCursor)
        assertEquals(listOf(200L), floodResult.tracks.map { it.messageId })

        // Fix network and resume from saved cursor 150L
        fake.audioPages[fake.key(chatId, 0, 150L)] = MusicSearchBatch.Ok(
            listOf(message(id = 100L, chatId = chatId, content = audioContent(fileId = 10, title = "Page 2", performer = "X", fileName = "p2.mp3"))),
            nextFromMessageId = 0L,
        )
        val recovered = repo.scanSource(spec.key)!!
        assertTrue(recovered.completed)
        assertNull(recovered.unavailableReason)
        assertEquals(listOf(100L), recovered.tracks.map { it.messageId })

        // Cancellation propagates rather than turning into an error result
        val cancelFake = FakeMusicTdGateway().apply {
            accessible[chatId] = MusicChatAccess.Accessible(false)
            beforeSearchHook = { throw CancellationException("User cancelled scan") }
        }
        val cancelRepo = MusicDiscoveryRepository(store, cancelFake)
        assertTrue(cancelRepo.resetSourceCursor(spec.key))
        var cancelled = false
        try {
            cancelRepo.scanSource(spec.key)
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test
    fun `forum topics empty chat rescan and backup recovery work cleanly`() = runBlocking {
        val forumChat = ChatSummary(-800L, "Music Forum", null, 0, ChatKind.Group)
        val musicTopic = MusicTopicSummary(id = 42, name = "Lossless Albums", hasAudioOrFiles = true)
        val fake = FakeMusicTdGateway().apply {
            chats = listOf(forumChat)
            topics[forumChat.id] = listOf(musicTopic)
            accessible[forumChat.id] = MusicChatAccess.Accessible(false)
            // Initially empty topic, later gets a post
            audioPages[key(forumChat.id, 42, 0L)] = MusicSearchBatch.Ok(emptyList(), 0L)
            docPages[key(forumChat.id, 42, 0L)] = MusicSearchBatch.Ok(emptyList(), 0L)
        }

        val repo = MusicDiscoveryRepository(store, fake)
        assertEquals(listOf(musicTopic), repo.chatTopics(forumChat.id))
        assertTrue(repo.selectSource(forumChat, musicTopic))

        val initialEmpty = repo.scanSource(MusicSourceKey(forumChat.id, 42))!!
        assertTrue(initialEmpty.completed)
        assertTrue(initialEmpty.tracks.isEmpty())

        // Later a FLAC file arrives in topic 42 -> incremental rescan discovers it even after empty initial scan
        fake.docPages[fake.key(forumChat.id, 42, 0L)] = MusicSearchBatch.Ok(
            listOf(
                message(
                    id = 910L,
                    chatId = forumChat.id,
                    topicId = MessageTopicForum(42),
                    content = documentContent(fileId = 91, fileName = "Burial - Untrue.flac", mimeType = "audio/flac", size = 35_000_000L),
                ),
            ),
            nextFromMessageId = 0L,
        )
        val rescan = repo.scanSource(MusicSourceKey(forumChat.id, 42))!!
        assertTrue(rescan.tracks.size == 1)
        assertEquals(42, rescan.tracks.first().topicId)

        // Store backup recovery: corrupt primary JSON and verify .bak is read cleanly
        val primary = JavaFile(tempDir, "music_sources.json")
        val backup = JavaFile(tempDir, "music_sources.json.bak")
        primary.copyTo(backup, overwrite = true)
        primary.writeText("{corrupt json", Charsets.UTF_8)
        val recoveredStore = MusicSourcesStore(tempDir)
        assertEquals(listOf(MusicSourceKey(forumChat.id, 42)), recoveredStore.currentSnapshot().sources.map { it.key })

        // Deleted forum topic is classified as TopicGone
        fake.docPages[fake.key(forumChat.id, 42, 0L)] = MusicSearchBatch.Failed(400, "TOPIC_ID_INVALID")
        fake.audioPages[fake.key(forumChat.id, 42, 0L)] = MusicSearchBatch.Failed(400, "TOPIC_ID_INVALID")
        val topicGone = MusicDiscoveryRepository(recoveredStore, fake).scanSource(MusicSourceKey(forumChat.id, 42))!!
        assertEquals(MusicSourceUnavailableReason.TopicGone, topicGone.unavailableReason)
    }

    @Test
    fun `peekChatAudioPage browses unselected chat without mutating sources and reference parser handles ids and links`() = runBlocking {
        assertEquals(MusicMessageId(-1001234567890L, 42L), MusicMessageReferenceParser.parse("-1001234567890:42"))
        assertEquals(MusicMessageId(-1001234567890L, 55L), MusicMessageReferenceParser.parse("https://t.me/c/1234567890/55"))
        assertEquals(MusicMessageId(-1001234567890L, 99L), MusicMessageReferenceParser.parse("t.me/c/1234567890/7/99?single"))
        assertEquals(null, MusicMessageReferenceParser.parse("not-a-link"))

        val fake = FakeMusicTdGateway()
        val store = MusicSourcesStore(tempDir)
        val repo = MusicDiscoveryRepository(store, fake)
        val unchosenChat = ChatSummary(id = -100999L, title = "Crate Dig", miniThumbnail = null, photoFileId = 0, kind = ChatKind.Channel)
        fake.chats = listOf(unchosenChat)
        fake.accessible[unchosenChat.id] = MusicChatAccess.Accessible(hasProtectedContent = false)
        fake.audioPages[fake.key(unchosenChat.id, 0, 0L)] = MusicSearchBatch.Ok(
            messages = listOf(message(50L, unchosenChat.id, audioContent(501, "Picked", "Crate Artist", "pick.flac", "audio/flac", 180, 9_000_000L))),
            nextFromMessageId = 49L,
        )
        fake.docPages[fake.key(unchosenChat.id, 0, 0L)] = MusicSearchBatch.Ok(
            messages = listOf(voiceNoteContent(502, 20).let { message(48L, unchosenChat.id, it) }),
            nextFromMessageId = 0L,
        )

        val page = repo.peekChatAudioPage(unchosenChat.id)
        assertEquals(listOf(MusicMessageId(unchosenChat.id, 50L)), page.tracks.map { it.stableId })
        assertTrue(page.hasMore)
        assertEquals(49L, page.nextAudioMessageId)
        assertTrue(repo.selectedSources().isEmpty())
    }

    @Test
    fun `peekChatAudioPage skips voice-only leading batches and falls back to local ID3 match when text query empty`() = runBlocking {
        val chatId = -100777L
        val songMsg = message(20L, chatId, audioContent(201, "Kiliye (From ARM)", "Dhibu Ninan Thomas", "AUD_0042.m4a", "audio/mp4", 272, 6_000_000L))
        val gateway = object : MusicTdGateway {
            override suspend fun listChats(owner: AccountStamp, refreshFromNetwork: Boolean): ChatSync = ChatSync(emptyList())
            override suspend fun folderMembership(owner: AccountStamp): FolderMembership = FolderMembership()
            override suspend fun listTopics(owner: AccountStamp, chatId: Long): List<MusicTopicSummary> = emptyList()
            override suspend fun inspectChat(owner: AccountStamp, chatId: Long): MusicChatAccess = MusicChatAccess.Accessible(false)
            override suspend fun searchMessages(
                owner: AccountStamp,
                chatId: Long,
                topicId: Int,
                filter: MusicSearchFilter,
                fromMessageId: Long,
                limit: Int,
            ): MusicSearchBatch = when {
                filter == MusicSearchFilter.Audio && fromMessageId == 0L -> MusicSearchBatch.Ok(
                    messages = listOf(message(50L, chatId, voiceNoteContent(500, 12))),
                    nextFromMessageId = 49L,
                )
                filter == MusicSearchFilter.Audio && fromMessageId == 49L -> MusicSearchBatch.Ok(
                    messages = listOf(songMsg),
                    nextFromMessageId = 0L,
                )
                else -> MusicSearchBatch.Ok(emptyList(), 0L)
            }

            override suspend fun searchMessagesWithQuery(
                owner: AccountStamp,
                chatId: Long,
                topicId: Int,
                filter: MusicSearchFilter,
                query: String,
                fromMessageId: Long,
                limit: Int,
            ): MusicSearchBatch = MusicSearchBatch.Ok(emptyList(), 0L) // TDLib didn't index ID3 artist in filename/caption

            override suspend fun getMessage(owner: AccountStamp, chatId: Long, messageId: Long): MusicMessageFetch =
                MusicMessageFetch.Failed(404, "missing")

            override suspend fun getFile(owner: AccountStamp, fileId: Int): MusicFileFetch =
                MusicFileFetch.Failed(404, "missing")
        }

        val repo = MusicDiscoveryRepository(MusicSourcesStore(tempDir), gateway)
        // Batch 1 is only voice notes -> advances automatically to Batch 2 containing real track
        val initialPage = repo.peekChatAudioPage(chatId)
        assertEquals(listOf(MusicMessageId(chatId, 20L)), initialPage.tracks.map { it.stableId })

        // Query matching ID3 performer "Dhibu" succeeds via unfiltered fallback even when searchMessagesWithQuery returns empty
        val queryPage = repo.peekChatAudioPage(chatId, query = "Dhibu")
        assertEquals(listOf(MusicMessageId(chatId, 20L)), queryPage.tracks.map { it.stableId })
    }

    private class FakeMusicTdGateway : MusicTdGateway {
        var chats: List<ChatSummary> = emptyList()
        var folders: FolderMembership = FolderMembership()
        val topics = HashMap<Long, List<MusicTopicSummary>>()
        val accessible = HashMap<Long, MusicChatAccess>()
        val audioPages = HashMap<Triple<Long, Int, Long>, MusicSearchBatch>()
        val docPages = HashMap<Triple<Long, Int, Long>, MusicSearchBatch>()
        val messages = HashMap<MusicMessageId, MusicMessageFetch>()
        val files = HashMap<Int, MusicFileFetch>()
        val recordedSearches: MutableList<Triple<Long, MusicSearchFilter, Long>> =
            java.util.Collections.synchronizedList(mutableListOf())
        var beforeSearchHook: (suspend () -> Unit)? = null

        fun key(chatId: Long, topicId: Int, fromMessageId: Long) = Triple(chatId, topicId, fromMessageId)

        override suspend fun listChats(owner: AccountStamp, refreshFromNetwork: Boolean): ChatSync =
            ChatSync(chats)

        override suspend fun folderMembership(owner: AccountStamp): FolderMembership = folders

        override suspend fun listTopics(owner: AccountStamp, chatId: Long): List<MusicTopicSummary> =
            topics[chatId].orEmpty()

        override suspend fun inspectChat(owner: AccountStamp, chatId: Long): MusicChatAccess =
            accessible[chatId] ?: MusicChatAccess.Failed(400, "CHAT_ID_INVALID")

        override suspend fun searchMessages(
            owner: AccountStamp,
            chatId: Long,
            topicId: Int,
            filter: MusicSearchFilter,
            fromMessageId: Long,
            limit: Int,
        ): MusicSearchBatch {
            beforeSearchHook?.invoke()
            recordedSearches += Triple(chatId, filter, fromMessageId)
            val table = if (filter == MusicSearchFilter.Audio) audioPages else docPages
            return table[key(chatId, topicId, fromMessageId)] ?: MusicSearchBatch.Ok(emptyList(), 0L)
        }

        override suspend fun getMessage(owner: AccountStamp, chatId: Long, messageId: Long): MusicMessageFetch =
            messages[MusicMessageId(chatId, messageId)] ?: MusicMessageFetch.Failed(404, "MESSAGE_ID_INVALID")

        override suspend fun getFile(owner: AccountStamp, fileId: Int): MusicFileFetch =
            files[fileId] ?: MusicFileFetch.Failed(404, "File not found")
    }

    private fun message(
        id: Long,
        chatId: Long,
        content: MessageContent,
        canBeSaved: Boolean = true,
        date: Int = 1_700_000_000,
        topicId: MessageTopic? = null,
        mediaAlbumId: Long = 0L,
        selfDestructType: MessageSelfDestructType? = null,
        sendingState: MessageSendingState? = null,
        schedulingState: MessageSchedulingState? = null,
        restrictionInfo: RestrictionInfo? = null,
    ): Message = Message(
        id = id,
        senderId = MessageSenderUser(1L),
        receiverId = null,
        chatId = chatId,
        sendingState = sendingState,
        schedulingState = schedulingState,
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
        topicId = topicId,
        selfDestructType = selfDestructType,
        selfDestructIn = 0.0,
        autoDeleteIn = 0.0,
        viaBotUserId = 0L,
        guestBotCallerId = null,
        senderBusinessBotUserId = 0L,
        senderBoostCount = 0,
        senderTag = "",
        paidMessageStarCount = 0L,
        authorSignature = "",
        mediaAlbumId = mediaAlbumId,
        effectId = 0L,
        restrictionInfo = restrictionInfo,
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
        remote = RemoteFile("remote-$id", "unique-$id", false, true, size),
    )

    private fun audioContent(
        fileId: Int,
        title: String,
        performer: String,
        fileName: String,
        mimeType: String = "audio/mpeg",
        duration: Int = 180,
        size: Long = 5_000_000L,
        thumbFileId: Int = 0,
        miniThumb: ByteArray? = null,
        caption: String = "",
    ): MessageAudio = MessageAudio(
        audio = Audio(
            duration = duration,
            title = title,
            performer = performer,
            fileName = fileName,
            mimeType = mimeType,
            albumCoverMinithumbnail = miniThumb?.let { Minithumbnail(10, 10, it) },
            albumCoverThumbnail = thumbFileId.takeIf { it > 0 }?.let {
                Thumbnail(ThumbnailFormatJpeg(), 200, 200, tdFile(it, 10_000L))
            },
            externalAlbumCovers = emptyArray(),
            audio = tdFile(fileId, size),
        ),
        caption = FormattedText(caption, emptyArray()),
    )

    private fun documentContent(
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

    private fun voiceNoteContent(fileId: Int, duration: Int): MessageVoiceNote = MessageVoiceNote(
        voiceNote = VoiceNote(
            duration = duration,
            waveform = byteArrayOf(1, 2),
            mimeType = "audio/ogg",
            speechRecognitionResult = null,
            voice = tdFile(fileId, 60_000L),
        ),
        caption = FormattedText("", emptyArray()),
        isListened = false,
    )

    private fun videoContent(fileId: Int, fileName: String, mimeType: String): MessageVideo = MessageVideo(
        video = Video(
            duration = 90,
            width = 1920,
            height = 1080,
            fileName = fileName,
            mimeType = mimeType,
            hasStickers = false,
            supportsStreaming = true,
            minithumbnail = null,
            thumbnail = null,
            video = tdFile(fileId, 40_000_000L),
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

    private fun videoNoteContent(fileId: Int): MessageVideoNote = MessageVideoNote(
        videoNote = VideoNote(
            duration = 15,
            waveform = byteArrayOf(),
            length = 240,
            minithumbnail = null,
            thumbnail = null,
            speechRecognitionResult = null,
            video = tdFile(fileId, 500_000L),
        ),
        isViewed = false,
        isSecret = false,
    )

    private fun animationContent(fileId: Int, fileName: String, mimeType: String): MessageAnimation = MessageAnimation(
        animation = Animation(
            duration = 3,
            width = 320,
            height = 240,
            fileName = fileName,
            mimeType = mimeType,
            hasStickers = false,
            minithumbnail = null,
            thumbnail = null,
            animation = tdFile(fileId, 200_000L),
        ),
        caption = FormattedText("", emptyArray()),
        showCaptionAboveMedia = false,
        hasSpoiler = false,
        isSecret = false,
    )
}
