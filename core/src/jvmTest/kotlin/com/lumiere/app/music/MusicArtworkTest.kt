package com.lumiere.app.music

import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.Profile
import com.lumiere.app.data.testBook
import com.lumiere.app.online.HttpRequest
import com.lumiere.app.online.HttpResponse
import com.lumiere.app.online.HttpTransport
import com.lumiere.app.platform.IOException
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
import java.io.File
import java.nio.file.Files

class MusicArtworkTest {

    private lateinit var tempDir: File
    private lateinit var libraryStore: MusicLibraryStore
    private lateinit var artworkCache: MusicArtworkCache
    private var virtualClockMs = 10_000_000L
    private val recordedSleeps = mutableListOf<Long>()

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("lumiere-music-artwork").toFile()
        virtualClockMs = 10_000_000L
        recordedSleeps.clear()
        switchProfile(null)
        libraryStore = MusicLibraryStore(File(tempDir, "library"))
        artworkCache = MusicArtworkCache(
            baseDir = File(tempDir, "artwork-cache"),
            now = { virtualClockMs },
        )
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

    private fun provider(http: HttpTransport, maxRetries: Int = 2) = MusicBrainzArtworkProvider(
        appVersion = "1.4.6-test",
        http = http,
        now = { virtualClockMs },
        sleep = { ms ->
            recordedSleeps += ms
            virtualClockMs += ms
        },
        maxRetries = maxRetries,
        jitterMs = { 0L },
    )

    @Test
    fun `musicbrainz parses recordings prefers official release matches remaster and redirects caa`() = runBlocking {
        val requests = mutableListOf<HttpRequest>()
        val jpegBytes = fakeJpeg(size = 200)
        val http = HttpTransport { req ->
            requests += req
            when {
                req.url.startsWith("https://musicbrainz.org/ws/2/recording?") -> HttpResponse(
                    code = 200,
                    body = """
                        {
                          "recordings": [
                            {
                              "id": "rec-wrong-dur",
                              "title": "Midnight City",
                              "score": 90,
                              "length": 720000,
                              "artist-credit": [{"name": "M83", "joinphrase": "", "artist": {"id": "a1", "name": "M83"}}],
                              "releases": [{"id": "rel-medley", "title": "Live Medley", "status": "Bootleg", "date": "2012", "release-group": {"id": "rg-medley", "primary-type": "Album", "secondary-types": ["Live"]}}]
                            },
                            {
                              "id": "rec-m83",
                              "title": "Midnight City",
                              "score": 99,
                              "length": 243000,
                              "artist-credit": [{"name": "M83", "joinphrase": "", "artist": {"id": "a1", "name": "M83"}}],
                              "releases": [
                                {"id": "rel-bootleg", "title": "Midnight Bootleg", "status": "Bootleg", "date": "2011", "release-group": {"id": "rg-boot", "primary-type": "Album"}},
                                {"id": "rel-studio", "title": "Hurry Up, We're Dreaming (Deluxe Edition)", "status": "Official", "date": "2011-10-18", "release-group": {"id": "rg-studio", "primary-type": "Album"}}
                              ]
                            }
                          ]
                        }
                    """.trimIndent().encodeToByteArray(),
                )
                req.url == "https://coverartarchive.org/release/rel-studio/front-500" -> HttpResponse(
                    code = 307,
                    headers = mapOf("Location" to "https://ia800501.us.archive.org/12/items/mbid-rel-studio/cover.jpg"),
                )
                req.url == "https://ia800501.us.archive.org/12/items/mbid-rel-studio/cover.jpg" -> HttpResponse(
                    code = 200,
                    headers = mapOf("Content-Type" to "image/jpeg"),
                    body = jpegBytes,
                )
                else -> HttpResponse(404)
            }
        }

        val track = sampleTrack(
            chatId = -999888L,
            messageId = 4242L,
            cachedFileId = 777,
            title = "Midnight City",
            artist = "M83",
            album = "Hurry Up, We're Dreaming",
            durationSec = 244,
        )
        assertTrue(libraryStore.upsertTrack(track))

        val coordinator = MusicArtworkCoordinator(libraryStore, artworkCache, listOf(provider(http)), clockMs = { virtualClockMs })
        val outcome = coordinator.enrichTrack(track.stableId)
        assertTrue(outcome is TrackArtworkEnrichmentResult.Enriched)
        val enriched = outcome as TrackArtworkEnrichmentResult.Enriched
        assertEquals(ArtworkSourcePriority.RemoteProvider, enriched.artwork.priority)
        assertTrue(enriched.artwork is ResolvedMusicArtwork.RemoteCached)
        assertEquals("rec-m83", enriched.mbids.recordingId)
        assertEquals("rel-studio", enriched.mbids.releaseId)
        assertEquals("rg-studio", enriched.mbids.releaseGroupId)

        val stored = libraryStore.currentSnapshot().tracksById[track.stableId]!!
        assertEquals(2011, stored.year)
        assertEquals("rel-studio", stored.albumMbid)
        assertTrue(stored.artworkCacheKey.isNotBlank())
        assertTrue(File((enriched.artwork as ResolvedMusicArtwork.RemoteCached).cachedFilePath).readBytes().contentEquals(jpegBytes))

        // Privacy & User-Agent verification
        assertTrue(requests.all { it.headers["User-Agent"].orEmpty().startsWith("Lumiere/1.4.6-test (+https://github.com/westviewz/Lumiere)") })
        assertTrue(requests.none { req -> req.url.contains("999888") || req.url.contains("4242") || req.url.contains("777") })
    }

    @Test
    fun `ambiguous weak generic queries retain placeholder without bad matches`() = runBlocking {
        var calls = 0
        val http = HttpTransport { _ ->
            calls++
            HttpResponse(
                code = 200,
                body = """
                    {
                      "recordings": [
                        {
                          "id": "rec-a",
                          "title": "Echo",
                          "score": 80,
                          "artist-credit": [{"name": "Alpha Band", "joinphrase": ""}],
                          "releases": [{"id": "rel-a", "title": "First Album", "status": "Official", "release-group": {"id": "rg-a", "primary-type": "Album"}}]
                        },
                        {
                          "id": "rec-b",
                          "title": "Echo",
                          "score": 79,
                          "artist-credit": [{"name": "Beta Orchestra", "joinphrase": ""}],
                          "releases": [{"id": "rel-b", "title": "Second Suite", "status": "Official", "release-group": {"id": "rg-b", "primary-type": "Album"}}]
                        }
                      ]
                    }
                """.trimIndent().encodeToByteArray(),
            )
        }
        val mb = provider(http)

        // Generic / artistless track must not even call external HTTP
        val weak = sampleTrack(chatId = -1L, messageId = 1L, title = "Untitled track", artist = "", album = "")
        val artistless = sampleTrack(chatId = -1L, messageId = 2L, title = "Echo", artist = "", album = "")
        assertEquals(MusicArtworkMatchResult.NoMatch, mb.lookup(ArtworkLookupQuery.fromTrack(weak)))
        assertEquals(MusicArtworkMatchResult.NoMatch, mb.lookup(ArtworkLookupQuery.fromTrack(artistless)))
        assertEquals(0, calls)

        // Artist filter rejects unrelated Beta Orchestra cleanly and prefers Alpha Band
        val matchedAlpha = mb.lookup(ArtworkLookupQuery(title = "Echo", artist = "Alpha Band", album = "Unknown Album X"))
        assertTrue(matchedAlpha is MusicArtworkMatchResult.Matched)
        assertEquals("rec-a", (matchedAlpha as MusicArtworkMatchResult.Matched).mbids.recordingId)

        // Conflicting close candidates under the same artist without album disambiguation stay NoMatch/Placeholder
        val conflictHttp = HttpTransport { _ ->
            HttpResponse(
                code = 200,
                body = """
                    {
                      "recordings": [
                        {
                          "id": "rec-1",
                          "title": "Home",
                          "score": 82,
                          "artist-credit": [{"name": "The Collective", "joinphrase": ""}],
                          "releases": [{"id": "rel-1", "title": "Blue Horizon", "status": "Official", "release-group": {"id": "rg-1", "primary-type": "Album"}}]
                        },
                        {
                          "id": "rec-2",
                          "title": "Home",
                          "score": 80,
                          "artist-credit": [{"name": "The Collective", "joinphrase": ""}],
                          "releases": [{"id": "rel-2", "title": "Red Sky", "status": "Official", "release-group": {"id": "rg-2", "primary-type": "Album"}}]
                        }
                      ]
                    }
                """.trimIndent().encodeToByteArray(),
            )
        }
        val track = sampleTrack(chatId = -1L, messageId = 3L, title = "Home", artist = "The Collective", album = "Something Else")
        assertTrue(libraryStore.upsertTrack(track))
        val coord = MusicArtworkCoordinator(libraryStore, artworkCache, listOf(provider(conflictHttp)), clockMs = { virtualClockMs })
        val res = coord.enrichTrack(track.stableId)
        assertEquals(TrackArtworkEnrichmentResult.NoMatch, res)
        assertEquals(ResolvedMusicArtwork.Placeholder, coord.resolveArtwork(libraryStore.currentSnapshot().tracksById[track.stableId]!!))
    }

    @Test
    fun `compilation albums and various artists match cleanly`() = runBlocking {
        val pngBytes = fakePng(size = 200)
        val http = HttpTransport { req ->
            when {
                req.url.contains("recording") && req.url.contains("Kavinsky") -> HttpResponse(
                    code = 200,
                    body = """
                        {
                          "recordings": [
                            {
                              "id": "rec-kav",
                              "title": "Nightcall",
                              "score": 98,
                              "length": 258000,
                              "artist-credit": [{"name": "Kavinsky", "joinphrase": ""}],
                              "releases": [
                                {"id": "rel-drive", "title": "Drive (Original Motion Picture Soundtrack)", "status": "Official", "date": "2011", "artist-credit": [{"name": "Various Artists", "joinphrase": ""}], "release-group": {"id": "rg-drive", "primary-type": "Album", "secondary-types": ["Compilation", "Soundtrack"]}}
                              ]
                            }
                          ]
                        }
                    """.trimIndent().encodeToByteArray(),
                )
                req.url.contains("recording") && req.url.contains("Summer") -> HttpResponse(
                    code = 200,
                    body = """
                        {
                          "recordings": [
                            {
                              "id": "rec-va",
                              "title": "Summer Hits Mix",
                              "score": 92,
                              "artist-credit": [{"name": "Various Artists", "joinphrase": ""}],
                              "releases": [
                                {"id": "rel-va-2020", "title": "Ibiza Anthology", "status": "Official", "date": "2020", "release-group": {"id": "rg-va", "primary-type": "Album", "secondary-types": ["Compilation"]}}
                              ]
                            }
                          ]
                        }
                    """.trimIndent().encodeToByteArray(),
                )
                req.url.endsWith("/front-500") -> HttpResponse(200, mapOf("Content-Type" to "image/png"), pngBytes)
                else -> HttpResponse(404)
            }
        }

        val track1 = sampleTrack(-2L, 1L, title = "Nightcall", artist = "Kavinsky", album = "Drive", durationSec = 258)
        val track2 = sampleTrack(-2L, 2L, title = "Summer Hits Mix", artist = "Various Artists", album = "Ibiza Anthology")
        assertTrue(libraryStore.upsertBatch(listOf(track1, track2)))

        val coord = MusicArtworkCoordinator(libraryStore, artworkCache, listOf(provider(http)), clockMs = { virtualClockMs })
        val r1 = coord.enrichTrack(track1.stableId) as TrackArtworkEnrichmentResult.Enriched
        assertEquals("rel-drive", r1.mbids.releaseId)
        assertTrue(r1.mbids.isVariousArtists)

        val r2 = coord.enrichTrack(track2.stableId) as TrackArtworkEnrichmentResult.Enriched
        assertEquals("rel-va-2020", r2.mbids.releaseId)
    }

    @Test
    fun `cover art archive falls back from missing release to release group and rejects corrupt images`() = runBlocking {
        val validWebp = fakeWebp(size = 180)
        val http = HttpTransport { req ->
            when (req.url) {
                "https://musicbrainz.org/ws/2/recording?query=recording%3A%22Subzero%22+AND+artist%3A%22Artist%22&fmt=json&limit=10" -> HttpResponse(
                    code = 200,
                    body = """
                        {
                          "recordings": [{
                            "id": "rec-sub",
                            "title": "Subzero",
                            "score": 97,
                            "artist-credit": [{"name": "Artist", "joinphrase": ""}],
                            "releases": [
                              {"id": "rel-html-corrupt", "title": "Zero", "status": "Official", "release-group": {"id": "rg-sub", "primary-type": "Album"}},
                              {"id": "rel-missing", "title": "Zero", "status": "Official", "release-group": {"id": "rg-sub", "primary-type": "Album"}}
                            ]
                          }]
                        }
                    """.trimIndent().encodeToByteArray(),
                )
                "https://coverartarchive.org/release/rel-html-corrupt/front-500" -> HttpResponse(
                    code = 200,
                    headers = mapOf("Content-Type" to "text/html"),
                    body = "<html>502 bad gateway</html>".repeat(10).encodeToByteArray(),
                )
                "https://coverartarchive.org/release/rel-missing/front-500" -> HttpResponse(code = 404)
                "https://coverartarchive.org/release-group/rg-sub/front-500" -> HttpResponse(
                    code = 200,
                    headers = mapOf("Content-Type" to "image/webp"),
                    body = validWebp,
                )
                else -> HttpResponse(404)
            }
        }

        val track = sampleTrack(-3L, 1L, title = "Subzero", artist = "Artist", album = "Zero")
        assertTrue(libraryStore.upsertTrack(track))
        val coord = MusicArtworkCoordinator(libraryStore, artworkCache, listOf(provider(http)), clockMs = { virtualClockMs })
        val result = coord.enrichTrack(track.stableId) as TrackArtworkEnrichmentResult.Enriched
        assertTrue(result.artwork is ResolvedMusicArtwork.RemoteCached)
        val file = File((result.artwork as ResolvedMusicArtwork.RemoteCached).cachedFilePath)
        assertTrue(file.readBytes().contentEquals(validWebp))

        // Corrupted file on disk is discarded gracefully rather than crashing
        file.writeBytes("corrupt_bytes_not_an_image".repeat(5).encodeToByteArray())
        assertEquals(ResolvedMusicArtwork.Placeholder, coord.resolveArtwork(libraryStore.currentSnapshot().tracksById[track.stableId]!!))
        assertFalse(file.exists())

        // Missing cover everywhere keeps MBIDs + Placeholder safely without failing
        val missingAllHttp = HttpTransport { req ->
            if (req.url.contains("recording")) {
                HttpResponse(
                    200,
                    body = """
                        {
                          "recordings": [{
                            "id": "rec-nocover",
                            "title": "Obscure Tape",
                            "score": 95,
                            "artist-credit": [{"name": "Indie Band", "joinphrase": ""}],
                            "releases": [{"id": "rel-none", "title": "Demo 99", "status": "Official", "date": "1999", "release-group": {"id": "rg-none", "primary-type": "Album"}}]
                          }]
                        }
                    """.trimIndent().encodeToByteArray(),
                )
            } else {
                HttpResponse(404)
            }
        }
        val tNoCover = sampleTrack(-3L, 2L, title = "Obscure Tape", artist = "Indie Band", album = "Demo 99")
        assertTrue(libraryStore.upsertTrack(tNoCover))
        val c2 = MusicArtworkCoordinator(libraryStore, artworkCache, listOf(provider(missingAllHttp)), clockMs = { virtualClockMs })
        val noCoverOutcome = c2.enrichTrack(tNoCover.stableId) as TrackArtworkEnrichmentResult.Enriched
        assertEquals(ArtworkSourcePriority.Placeholder, noCoverOutcome.artwork.priority)
        assertEquals("rec-nocover", libraryStore.currentSnapshot().tracksById[tNoCover.stableId]!!.recordingMbid)
    }

    @Test
    fun `rate limiting enforces 1s gap and http 503 retries without caching permanent no match`() = runBlocking {
        val requestTimes = mutableListOf<Long>()
        var attempts = 0
        val http = HttpTransport { req ->
            requestTimes += virtualClockMs
            attempts++
            when {
                attempts == 1 -> HttpResponse(503, headers = mapOf("Retry-After" to "2"))
                attempts == 2 -> throw IOException("Temporary socket drop")
                req.url.contains("recording") -> HttpResponse(
                    200,
                    body = """
                        {
                          "recordings": [{
                            "id": "rec-ok",
                            "title": "Atlas",
                            "score": 99,
                            "artist-credit": [{"name": "Battles", "joinphrase": ""}],
                            "releases": [{"id": "rel-atlas", "title": "Mirrored", "status": "Official", "date": "2007", "release-group": {"id": "rg-atlas", "primary-type": "Album"}}]
                          }]
                        }
                    """.trimIndent().encodeToByteArray(),
                )
                else -> HttpResponse(200, body = fakeJpeg(200))
            }
        }

        val track = sampleTrack(-4L, 1L, title = "Atlas", artist = "Battles", album = "Mirrored")
        assertTrue(libraryStore.upsertTrack(track))
        val mb = provider(http, maxRetries = 2)
        val coord = MusicArtworkCoordinator(libraryStore, artworkCache, listOf(mb), clockMs = { virtualClockMs })

        val result = coord.enrichTrack(track.stableId)
        assertTrue(result is TrackArtworkEnrichmentResult.Enriched)
        assertEquals(4, attempts) // 503 + IOException + 200 search + 200 image
        assertTrue(requestTimes[1] - requestTimes[0] >= 2_000L) // Honored Retry-After >= 2s + limiter gap
        assertTrue(requestTimes[2] - requestTimes[1] >= 1_050L) // Honored backoff + 1s rate limit
        assertTrue(requestTimes[3] - requestTimes[2] >= 1_050L) // Cover Art Archive also politely spaced

        // Persistent 503 returns TransientFailure and NEVER caches NoMatch
        val always503 = HttpTransport { _ -> HttpResponse(503) }
        val failTrack = sampleTrack(-4L, 2L, title = "Outage Song", artist = "Band", album = "Album")
        assertTrue(libraryStore.upsertTrack(failTrack))
        val failCoord = MusicArtworkCoordinator(libraryStore, artworkCache, listOf(provider(always503, maxRetries = 1)), clockMs = { virtualClockMs })
        val failed = failCoord.enrichTrack(failTrack.stableId)
        assertTrue(failed is TrackArtworkEnrichmentResult.TransientFailure)
        assertNull(artworkCache.lookupAnswer(MusicBrainzArtworkProvider.PROVIDER_ID, ArtworkLookupQuery.fromTrack(failTrack)))
        assertEquals(0L, libraryStore.currentSnapshot().tracksById[failTrack.stableId]!!.artworkCheckedAtMs)

        // Coming back online later recovers cleanly without needing force=true!
        val recoveredHttp = HttpTransport { req ->
            when {
                req.url.contains("recording") -> HttpResponse(
                    200,
                    body = """
                        {
                          "recordings": [{
                            "id": "rec-recovered",
                            "title": "Outage Song",
                            "score": 98,
                            "artist-credit": [{"name": "Band", "joinphrase": ""}],
                            "releases": [{"id": "rel-recovered", "title": "Album", "status": "Official", "release-group": {"id": "rg-recovered", "primary-type": "Album"}}]
                          }]
                        }
                    """.trimIndent().encodeToByteArray(),
                )
                else -> HttpResponse(200, body = fakeJpeg(190))
            }
        }
        val onlineCoord = MusicArtworkCoordinator(libraryStore, artworkCache, listOf(provider(recoveredHttp, maxRetries = 1)), clockMs = { virtualClockMs })
        val recovered = onlineCoord.enrichTrack(failTrack.stableId)
        assertTrue(recovered is TrackArtworkEnrichmentResult.Enriched)
        assertTrue((recovered as TrackArtworkEnrichmentResult.Enriched).artwork is ResolvedMusicArtwork.RemoteCached)
    }

    @Test
    fun `cache hits expiry image eviction metadata rematching priority and profile isolation work properly`() = runBlocking {
        var searchCalls = 0
        var imageCalls = 0
        val smallCapCache = MusicArtworkCache(
            baseDir = File(tempDir, "capped-cache"),
            now = { virtualClockMs },
            foundTtlMs = 5_000L,
            missTtlMs = 2_000L,
            imageCapBytes = 250L,
        )

        val http = HttpTransport { req ->
            when {
                req.url.contains("recording") && req.url.contains("Renamed") -> {
                    searchCalls++
                    HttpResponse(
                        200,
                        body = """
                            {
                              "recordings": [{
                                "id": "rec-new",
                                "title": "Renamed Hit",
                                "score": 98,
                                "artist-credit": [{"name": "Artist B", "joinphrase": ""}],
                                "releases": [{"id": "rel-new", "title": "Album B", "status": "Official", "release-group": {"id": "rg-new", "primary-type": "Album"}}]
                              }]
                            }
                        """.trimIndent().encodeToByteArray(),
                    )
                }
                req.url.contains("recording") -> {
                    searchCalls++
                    HttpResponse(
                        200,
                        body = """
                            {
                              "recordings": [{
                                "id": "rec-orig",
                                "title": "Original Song",
                                "score": 98,
                                "artist-credit": [{"name": "Artist A", "joinphrase": ""}],
                                "releases": [{"id": "rel-orig", "title": "Album A", "status": "Official", "release-group": {"id": "rg-orig", "primary-type": "Album"}}]
                              }]
                            }
                        """.trimIndent().encodeToByteArray(),
                    )
                }
                req.url.contains("rel-orig") -> {
                    imageCalls++
                    HttpResponse(200, body = fakeJpeg(160))
                }
                req.url.contains("rel-new") -> {
                    imageCalls++
                    HttpResponse(200, body = fakePng(160))
                }
                else -> HttpResponse(404)
            }
        }

        // Priority test: Telegram high-res thumbnail skips remote HTTP entirely!
        val telegramThumbTrack = sampleTrack(-5L, 1L, title = "Original Song", artist = "Artist A", album = "Album A", thumbnailFileId = 9001)
        val remoteTrack = sampleTrack(-5L, 2L, title = "Original Song", artist = "Artist A", album = "Album A")
        val sameAlbumSibling = sampleTrack(-5L, 3L, title = "Original Song", artist = "Artist A", album = "Album A")
        assertTrue(libraryStore.upsertBatch(listOf(telegramThumbTrack, remoteTrack, sameAlbumSibling)))

        val coord = MusicArtworkCoordinator(libraryStore, smallCapCache, listOf(provider(http)), clockMs = { virtualClockMs })
        assertEquals(TrackArtworkEnrichmentResult.SkippedHigherPriority, coord.enrichTrack(telegramThumbTrack.stableId))
        assertEquals(0, searchCalls)

        // First enrichment fetches MB + image; sibling hits both cached answer and cached image -> zero new HTTP calls!
        assertTrue(coord.enrichTrack(remoteTrack.stableId) is TrackArtworkEnrichmentResult.Enriched)
        assertTrue(coord.enrichTrack(sameAlbumSibling.stableId) is TrackArtworkEnrichmentResult.Enriched)
        assertEquals(1, searchCalls)
        assertEquals(1, imageCalls)

        // Repeated call on unchanged track skips work cleanly
        assertEquals(TrackArtworkEnrichmentResult.AlreadyCurrent, coord.enrichTrack(remoteTrack.stableId))
        assertEquals(1, searchCalls)

        // Editing metadata invalidates hash -> forces fresh rematch AND LRU cache cap evicts oldest cover (160 + 160 > 250)
        val edited = libraryStore.currentSnapshot().tracksById[remoteTrack.stableId]!!.copy(
            title = "Renamed Hit",
            artist = "Artist B",
            album = "Album B",
        )
        assertTrue(libraryStore.upsertTrack(MusicMetadataNormalizer.refreshGroupingKeys(edited)))
        virtualClockMs += 100L
        val rematched = coord.enrichTrack(remoteTrack.stableId) as TrackArtworkEnrichmentResult.Enriched
        assertEquals("rec-new", rematched.mbids.recordingId)
        assertEquals(2, searchCalls)
        assertEquals(2, imageCalls)
        assertTrue(smallCapCache.imageBytes() <= 250L)

        // Embedded artwork locator overrides Telegram & remote priorities
        val embeddedCoord = MusicArtworkCoordinator(
            libraryStore,
            smallCapCache,
            listOf(provider(http)),
            embeddedArtworkLocator = { tr -> if (tr.messageId == 2L) "/offline/track2.flac" else null },
            clockMs = { virtualClockMs },
        )
        assertEquals(ResolvedMusicArtwork.Embedded("/offline/track2.flac"), embeddedCoord.resolveArtwork(libraryStore.currentSnapshot().tracksById[remoteTrack.stableId]!!))

        // TTL expiry re-enables lookup
        virtualClockMs += 6_000L
        assertNull(smallCapCache.lookupAnswer(MusicBrainzArtworkProvider.PROVIDER_ID, ArtworkLookupQuery(title = "Renamed Hit", artist = "Artist B", album = "Album B")))

        // Profile isolation & purge
        switchProfile("p2")
        val p2Track = sampleTrack(-5L, 99L, title = "Renamed Hit", artist = "Artist B", album = "Album B")
        assertTrue(libraryStore.upsertTrack(p2Track))
        assertTrue(coord.enrichTrack(p2Track.stableId) is TrackArtworkEnrichmentResult.Enriched)
        assertEquals(3, searchCalls) // p2 has isolated cache directory!
        assertTrue(File(tempDir, "capped-cache-p2").isDirectory)
        smallCapCache.purgeProfile("p2")
        assertFalse(File(tempDir, "capped-cache-p2").exists())

        // Background switch safety: stale coroutine carrying main profile cannot enrich p2
        switchProfile(null)
        val staleMainStamp = Accounts.stamp
        val gate = CompletableDeferred<Unit>()
        val blockingHttp = HttpTransport { req ->
            gate.await()
            http.send(req)
        }
        val slowCoord = MusicArtworkCoordinator(libraryStore, smallCapCache, listOf(provider(blockingHttp)), clockMs = { virtualClockMs })
        val pending = async {
            slowCoord.enrichTrack(remoteTrack.stableId, force = true, owner = staleMainStamp)
        }
        delay(20)
        switchProfile("p2")
        gate.complete(Unit)
        assertEquals(TrackArtworkEnrichmentResult.TrackNotFoundOrSwitched, pending.await())
    }

    @Test
    fun `embedded artwork extractor caches cover without http and normalizes multi-artist ripper tags`() = runBlocking {
        switchProfile(null)
        val embeddedTrack = sampleTrack(
            chatId = -90L,
            messageId = 42L,
            title = "Kiliye (From ARM)",
            artist = "Dhibu Ninan Thomas-MusiCStore",
            album = "",
            durationSec = 272,
        )
        assertTrue(libraryStore.upsertTrack(embeddedTrack))

        var httpCalls = 0
        val countingHttp = HttpTransport {
            httpCalls++
            HttpResponse(code = 404, body = ByteArray(0))
        }
        val embeddedJpeg = fakeJpeg(size = 512)
        val coord = MusicArtworkCoordinator(
            libraryStore = libraryStore,
            cache = artworkCache,
            providers = listOf(provider(countingHttp)),
            clockMs = { virtualClockMs },
            embeddedArtworkExtractor = { t, _ ->
                if (t.stableId == embeddedTrack.stableId) embeddedJpeg else null
            },
        )
        val res = coord.enrichTrack(embeddedTrack.stableId)
        assertTrue(res is TrackArtworkEnrichmentResult.Enriched)
        assertEquals(ArtworkSourcePriority.Embedded, (res as TrackArtworkEnrichmentResult.Enriched).artwork.priority)
        assertEquals(0, httpCalls)

        val persisted = libraryStore.currentSnapshot().tracksById[embeddedTrack.stableId]!!
        assertTrue(persisted.hasEmbeddedArtwork)
        assertEquals(ArtworkSourcePriority.Embedded, persisted.artworkPriority)
        assertNotNull(artworkCache.imageByKey(persisted.artworkCacheKey))
        assertTrue(coord.resolveArtwork(persisted) is ResolvedMusicArtwork.Embedded)

        // Clean multi-artist and ripper tags match MusicBrainz artists reliably
        assertEquals(
            listOf("Christo Xavier"),
            MusicMetadataNormalizer.splitArtistNames("Christo Xavier-MusiCStore"),
        )
        assertEquals(
            listOf("Sushin Shyam", "Vinayak Sasikumar"),
            MusicMetadataNormalizer.splitArtistNames("Sushin Shyam;Vinayak Sasikumar"),
        )
    }

    private fun sampleTrack(
        chatId: Long,
        messageId: Long,
        cachedFileId: Int = 1,
        title: String,
        artist: String,
        album: String,
        durationSec: Int = 200,
        thumbnailFileId: Int = 0,
    ): MusicLibraryTrack = MusicMetadataNormalizer.refreshGroupingKeys(
        MusicLibraryTrack(
            chatId = chatId,
            messageId = messageId,
            cachedFileId = cachedFileId,
            title = title,
            artist = artist,
            album = album,
            durationSec = durationSec,
            thumbnailFileId = thumbnailFileId,
        ),
    )

    private fun fakeJpeg(size: Int): ByteArray = ByteArray(size).apply {
        this[0] = 0xFF.toByte()
        this[1] = 0xD8.toByte()
        this[2] = 0xFF.toByte()
        this[3] = 0xE0.toByte()
    }

    private fun fakePng(size: Int): ByteArray = ByteArray(size).apply {
        this[0] = 0x89.toByte()
        this[1] = 0x50
        this[2] = 0x4E
        this[3] = 0x47
        this[4] = 0x0D
        this[5] = 0x0A
        this[6] = 0x1A
        this[7] = 0x0A
    }

    private fun fakeWebp(size: Int): ByteArray = ByteArray(size).apply {
        "RIFF".encodeToByteArray().copyInto(this, 0)
        "WEBP".encodeToByteArray().copyInto(this, 8)
    }
}
