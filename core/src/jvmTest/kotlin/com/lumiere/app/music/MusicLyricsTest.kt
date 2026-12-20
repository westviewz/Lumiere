package com.lumiere.app.music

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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MusicLyricsTest {

    private lateinit var tempDir: File
    private lateinit var lyricsCache: MusicLyricsCache
    private var virtualClockMs = 50_000_000L

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("lumiere-music-lyrics").toFile()
        virtualClockMs = 50_000_000L
        switchProfile(null)
        lyricsCache = MusicLyricsCache(
            baseDir = File(tempDir, "lyrics-cache"),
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

    private fun provider(http: HttpTransport, maxRetries: Int = 2) = LrclibLyricsProvider(
        appVersion = "1.4.6-test",
        http = http,
        now = { virtualClockMs },
        sleep = { ms -> virtualClockMs += ms },
        maxRetries = maxRetries,
        jitterMs = { 0L },
    )

    @Test
    fun `lrc parser and media3 playback position lookup handle timestamps offsets multi tags and word timing`() {
        val raw = """
            [ti:Midnight City]
            [ar:M83]
            [offset:500]
            [00:10.5] Waiting in a car
            [00:15.25][00:45.125] Chorus line here
            [00:20.00]
            [00:30.000] <00:30.00>Night <00:30.60>begins
        """.trimIndent()

        val parsed = LrcParser.parse(raw)
        assertEquals(500L, parsed.offsetMs)
        assertEquals(4, parsed.lines.size)

        // Shifted earlier by offset 500ms: 10.5s -> 10_000ms, 15.25s -> 14_750ms, break 20.00s -> 19_500ms
        assertEquals(10_000L, parsed.lines[0].timeMs)
        assertEquals("Waiting in a car", parsed.lines[0].text)
        assertEquals(14_750L, parsed.lines[1].timeMs)
        assertEquals(19_499L, parsed.lines[1].endTimeMs) // Bounded by blank instrumental break at 19_500ms!
        assertEquals(29_500L, parsed.lines[2].timeMs)
        assertEquals("Night begins", parsed.lines[2].text)
        assertEquals(listOf(SyncedLyricWord(29_500L, "Night"), SyncedLyricWord(30_100L, "begins")), parsed.lines[2].words)
        assertEquals(44_625L, parsed.lines[3].timeMs)
        assertEquals("Chorus line here", parsed.lines[3].text)

        val doc = MusicLyricsDocument(
            providerId = LrclibLyricsProvider.PROVIDER_ID,
            kind = LyricsKind.Synced,
            rawSyncedLrc = raw,
            syncedLines = parsed.lines,
            offsetMs = parsed.offsetMs,
        )

        // Media3 position lookups
        val beforeStart = doc.stateAt(4_000L)
        assertEquals(-1, beforeStart.activeIndex)
        assertNull(beforeStart.activeLine)
        assertEquals("Waiting in a car", beforeStart.nextLine?.text)
        assertTrue(beforeStart.isInInstrumentalGap)

        val midFirst = doc.stateAt(12_375L)
        assertEquals(0, midFirst.activeIndex)
        assertEquals("Waiting in a car", midFirst.activeLine?.text)
        assertFalse(midFirst.isInInstrumentalGap)
        assertEquals(0.5f, midFirst.progressInLineFraction, 0.02f)

        val duringBreak = doc.stateAt(22_000L)
        assertEquals(1, duringBreak.activeIndex)
        assertTrue(duringBreak.isInInstrumentalGap)

        val onRepeatedChorus = doc.stateAt(45_000L)
        assertEquals(3, onRepeatedChorus.activeIndex)
        assertEquals("Chorus line here", onRepeatedChorus.activeLine?.text)
    }

    @Test
    fun `lrclib get and search fallback match synced plain and instrumental with strict privacy headers`() = runBlocking {
        val requests = mutableListOf<HttpRequest>()
        val syncedLrc = "[00:05.00] First line\n[00:12.00] Second line"

        val http = HttpTransport { req ->
            requests += req
            when {
                req.url.startsWith("https://lrclib.net/api/get?") && req.url.contains("Midnight") -> HttpResponse(
                    code = 200,
                    body = """
                        {
                          "id": 1001,
                          "trackName": "Midnight City",
                          "artistName": "M83",
                          "albumName": "Hurry Up, We're Dreaming",
                          "duration": 243.0,
                          "instrumental": false,
                          "plainLyrics": "First line\nSecond line",
                          "syncedLyrics": ${org.jsonString(syncedLrc)}
                        }
                    """.trimIndent().encodeToByteArray(),
                )
                req.url.startsWith("https://lrclib.net/api/get?") && req.url.contains("Acoustic") -> HttpResponse(code = 404)
                req.url.startsWith("https://lrclib.net/api/search?") && req.url.contains("Acoustic") -> HttpResponse(
                    code = 200,
                    body = """
                        [
                          {
                            "id": 2001,
                            "trackName": "Acoustic Echo",
                            "artistName": "Kiasmos",
                            "albumName": "Kiasmos (Deluxe)",
                            "duration": 310.0,
                            "instrumental": false,
                            "plainLyrics": "Only plain text verse one\nPlain verse two",
                            "syncedLyrics": null
                          },
                          {
                            "id": 2002,
                            "trackName": "Acoustic Echo (2015 Remaster)",
                            "artistName": "Kiasmos",
                            "albumName": "Kiasmos",
                            "duration": 311.0,
                            "instrumental": false,
                            "plainLyrics": "Only plain text verse one\nPlain verse two",
                            "syncedLyrics": "[00:10.00] Only plain text verse one\n[00:20.00] Plain verse two"
                          }
                        ]
                    """.trimIndent().encodeToByteArray(),
                )
                req.url.contains("Orion") -> HttpResponse(
                    code = 200,
                    body = """
                        {
                          "id": 3001,
                          "trackName": "Orion",
                          "artistName": "Metallica",
                          "albumName": "Master of Puppets",
                          "duration": 507.0,
                          "instrumental": true,
                          "plainLyrics": null,
                          "syncedLyrics": null
                        }
                    """.trimIndent().encodeToByteArray(),
                )
                else -> HttpResponse(404)
            }
        }

        val coord = MusicLyricsCoordinator(lyricsCache, listOf(provider(http)))

        // Track with rich Telegram internals that MUST NEVER reach LRCLIB
        val syncedTrack = sampleTrack(
            chatId = -987654L,
            messageId = 555666L,
            cachedFileId = 999888,
            title = "Midnight City",
            artist = "M83",
            album = "Hurry Up, We're Dreaming",
            durationSec = 243,
            rawCaption = "Forwarded from SecretMusicGroup",
        )
        val out1 = coord.lyricsForTrack(syncedTrack) as TrackLyricsOutcome.Available
        assertFalse(out1.fromCache)
        assertEquals(LyricsKind.Synced, out1.document.kind)
        assertEquals("1001", out1.document.externalId)
        assertEquals(2, out1.document.syncedLines.size)

        // /api/get 404 -> /api/search fallback prefers Synced LRC record 2002
        val searchTrack = sampleTrack(-1L, 2L, title = "Acoustic Echo", artist = "Kiasmos", album = "Kiasmos", durationSec = 310)
        val out2 = coord.lyricsForTrack(searchTrack) as TrackLyricsOutcome.Available
        assertEquals(LyricsKind.Synced, out2.document.kind)
        assertEquals("2002", out2.document.externalId)

        // Instrumental handling
        val instTrack = sampleTrack(-1L, 3L, title = "Orion", artist = "Metallica", album = "Master of Puppets", durationSec = 507)
        val out3 = coord.lyricsForTrack(instTrack) as TrackLyricsOutcome.Available
        assertEquals(LyricsKind.Instrumental, out3.document.kind)
        assertTrue(out3.document.instrumental)

        // Privacy & identification header verification
        assertTrue(requests.all { it.headers["User-Agent"].orEmpty().startsWith("Lumiere/1.4.6-test (+https://github.com/westviewz/Lumiere)") })
        assertTrue(requests.all { it.headers["Lrclib-Client"] == it.headers["User-Agent"] })
        assertTrue(requests.none { req ->
            req.url.contains("987654") || req.url.contains("555666") || req.url.contains("999888") || req.url.contains("SecretMusicGroup")
        })
    }

    @Test
    fun `rejects weak queries duration drift and ambiguous conflicts cleanly`() = runBlocking {
        var calls = 0
        val http = HttpTransport { req ->
            calls++
            when {
                req.url.contains("Track") && req.url.contains("search") -> HttpResponse(
                    code = 200,
                    body = """
                        [
                          {
                            "id": 1,
                            "trackName": "Track",
                            "artistName": "Band Alpha",
                            "albumName": "First",
                            "duration": 200,
                            "syncedLyrics": "[00:01.00] Line"
                          },
                          {
                            "id": 2,
                            "trackName": "Track",
                            "artistName": "Band Beta",
                            "albumName": "Second",
                            "duration": 200,
                            "syncedLyrics": "[00:01.00] Other line"
                          }
                        ]
                    """.trimIndent().encodeToByteArray(),
                )
                req.url.contains("Drift") && req.url.contains("search") -> HttpResponse(
                    code = 200,
                    body = """
                        [
                          {
                            "id": 3,
                            "trackName": "Drift Song",
                            "artistName": "Synth",
                            "albumName": "Live at Wembley",
                            "duration": 420,
                            "syncedLyrics": "[00:05.00] Way off sync live extended cut"
                          }
                        ]
                    """.trimIndent().encodeToByteArray(),
                )
                req.url.contains("EmptyRec") -> HttpResponse(
                    code = 200,
                    body = """[{"id": 4, "trackName": "EmptyRec", "artistName": "Zero", "albumName": "", "instrumental": false, "plainLyrics": "", "syncedLyrics": ""}]""".encodeToByteArray(),
                )
                else -> HttpResponse(404)
            }
        }

        val coord = MusicLyricsCoordinator(lyricsCache, listOf(provider(http)))

        // Generic / artistless queries must NOT hit LRCLIB at all
        assertEquals(TrackLyricsOutcome.NotFound, coord.lyricsForQuery(LyricsLookupQuery(title = "Untitled track")))
        assertEquals(TrackLyricsOutcome.NotFound, coord.lyricsForQuery(LyricsLookupQuery(title = "Audio", artist = "Unknown")))
        assertEquals(TrackLyricsOutcome.NotFound, coord.lyricsForQuery(LyricsLookupQuery(title = "Bare Name")))
        assertEquals(0, calls)

        // > 15s duration drift rejected for Synced LRC (180s track vs 420s live cut)
        val drift = coord.lyricsForQuery(LyricsLookupQuery(title = "Drift Song", artist = "Synth", durationSec = 180))
        assertEquals(TrackLyricsOutcome.NotFound, drift)

        // Wrong artist mismatch & ambiguous various-artist compilation conflicts rejected
        val emptyRecord = coord.lyricsForQuery(LyricsLookupQuery(title = "EmptyRec", artist = "Zero"))
        assertEquals(TrackLyricsOutcome.NotFound, emptyRecord)

        val ambiguous = coord.lyricsForQuery(LyricsLookupQuery(title = "Track", artist = "Various Artists", album = "Compilation"))
        assertEquals(TrackLyricsOutcome.NotFound, ambiguous)
    }

    @Test
    fun `rate limiting http 429 retry and malformed json return transient failure without negative cache poisoning`() = runBlocking {
        val requestTimes = mutableListOf<Long>()
        var hits = 0
        val http = HttpTransport { req ->
            requestTimes += virtualClockMs
            hits++
            when {
                hits == 1 -> HttpResponse(429, headers = mapOf("Retry-After" to "2"))
                hits == 2 -> throw IOException("Reset by peer")
                req.url.contains("/api/get") -> HttpResponse(404)
                else -> HttpResponse(
                    code = 200,
                    body = """
                        [{
                          "id": 77,
                          "trackName": "Resilient",
                          "artistName": "Echo",
                          "albumName": "Dawn",
                          "duration": 180,
                          "instrumental": false,
                          "plainLyrics": "Survive the retry",
                          "syncedLyrics": null
                        }]
                    """.trimIndent().encodeToByteArray(),
                )
            }
        }

        val coord = MusicLyricsCoordinator(lyricsCache, listOf(provider(http, maxRetries = 2)))
        val track = sampleTrack(-2L, 1L, title = "Resilient", artist = "Echo", album = "Dawn", durationSec = 180)
        val ok = coord.lyricsForTrack(track) as TrackLyricsOutcome.Available
        assertEquals(LyricsKind.Plain, ok.document.kind)
        assertEquals(listOf("Survive the retry"), ok.document.plainLines)
        assertTrue(requestTimes[1] - requestTimes[0] >= 2_000L) // Honored Retry-After 2s
        assertTrue(requestTimes[2] - requestTimes[1] >= 1_000L) // Honored backoff + rate limit
        assertTrue(requestTimes[3] - requestTimes[2] >= 250L)   // Enforced LRCLIB rate gap between /get and /search

        // Persistent 503 or malformed JSON returns TransientFailure and NEVER caches NotFound
        val malformedHttp = HttpTransport { HttpResponse(200, body = "{bad json".encodeToByteArray()) }
        val failCoord = MusicLyricsCoordinator(lyricsCache, listOf(provider(malformedHttp, maxRetries = 0)))
        val q = LyricsLookupQuery(title = "Broken Payload", artist = "Artist", album = "Album", durationSec = 180)
        val failOutcome = failCoord.lyricsForQuery(q)
        assertTrue(failOutcome is TrackLyricsOutcome.TransientFailure)
        assertNull(lyricsCache.get(LrclibLyricsProvider.PROVIDER_ID, q))
    }

    @Test
    fun `cache hits ttl expiry metadata change rematch corruption recovery and profile isolation work reliably`() = runBlocking {
        var calls = 0
        val shortTtlCache = MusicLyricsCache(
            baseDir = File(tempDir, "short-cache"),
            now = { virtualClockMs },
            foundTtlMs = 5_000L,
            missTtlMs = 2_000L,
        )
        val http = HttpTransport { req ->
            calls++
            when {
                req.url.contains("Updated+Title") -> HttpResponse(
                    200,
                    body = """
                        {
                          "id": 902,
                          "trackName": "Updated Title",
                          "artistName": "Band",
                          "duration": 210,
                          "syncedLyrics": "[00:02.00] Rematched lyric"
                        }
                    """.trimIndent().encodeToByteArray(),
                )
                req.url.contains("First+Title") -> HttpResponse(
                    200,
                    body = """
                        {
                          "id": 901,
                          "trackName": "First Title",
                          "artistName": "Band",
                          "duration": 200,
                          "syncedLyrics": "[00:01.00] First lyric"
                        }
                    """.trimIndent().encodeToByteArray(),
                )
                else -> HttpResponse(404)
            }
        }

        val coord = MusicLyricsCoordinator(shortTtlCache, listOf(provider(http)))
        val t1 = sampleTrack(-3L, 1L, title = "First Title", artist = "Band", durationSec = 200)
        val first = coord.lyricsForTrack(t1) as TrackLyricsOutcome.Available
        assertFalse(first.fromCache)
        assertEquals(1, calls)

        // Second lookup hits local disk cache cleanly
        val reopenedCoord = MusicLyricsCoordinator(
            MusicLyricsCache(File(tempDir, "short-cache"), now = { virtualClockMs }, foundTtlMs = 5_000L, missTtlMs = 2_000L),
            listOf(provider(http)),
        )
        val cachedHit = reopenedCoord.lyricsForTrack(t1) as TrackLyricsOutcome.Available
        assertTrue(cachedHit.fromCache)
        assertEquals("First lyric", cachedHit.document.syncedLines.first().text)
        assertEquals(1, calls)

        // Corrupting the cache file on disk falls back gracefully without failing
        val cacheDir = File(tempDir, "short-cache")
        cacheDir.listFiles()?.forEach { f -> f.writeText("{corrupt", Charsets.UTF_8) }
        val recovered = reopenedCoord.lyricsForTrack(t1) as TrackLyricsOutcome.Available
        assertFalse(recovered.fromCache)
        assertEquals(2, calls)

        // Changing track metadata produces a new cache key and fetches new lyrics
        val edited = t1.copy(title = "Updated Title", durationSec = 210)
        val rematched = coord.lyricsForTrack(edited) as TrackLyricsOutcome.Available
        assertEquals("Rematched lyric", rematched.document.syncedLines.first().text)
        assertEquals(3, calls)

        // Found TTL expires cleanly after 5s
        virtualClockMs += 6_000L
        assertNull(shortTtlCache.get(LrclibLyricsProvider.PROVIDER_ID, LyricsLookupQuery.fromTrack(edited)))

        // Profile "p2" isolation & purge
        switchProfile("p2")
        val p2Res = coord.lyricsForTrack(edited) as TrackLyricsOutcome.Available
        assertFalse(p2Res.fromCache) // Isolated profile cache!
        assertEquals(4, calls)
        assertTrue(File(tempDir, "short-cache-p2").isDirectory)
        shortTtlCache.purgeProfile("p2")
        assertFalse(File(tempDir, "short-cache-p2").exists())

        // Mid-flight profile switch abort
        switchProfile(null)
        val staleStamp = Accounts.stamp
        val gate = CompletableDeferred<Unit>()
        val blockingHttp = HttpTransport { req ->
            gate.await()
            http.send(req)
        }
        val slowCoord = MusicLyricsCoordinator(shortTtlCache, listOf(provider(blockingHttp)))
        val pending = async {
            slowCoord.lyricsForQuery(LyricsLookupQuery(title = "First Title", artist = "Band", durationSec = 200), forceRefresh = true, owner = staleStamp)
        }
        delay(20)
        switchProfile("p2")
        gate.complete(Unit)
        assertEquals(TrackLyricsOutcome.AbortedByProfileSwitch, pending.await())
    }

    @Test
    fun `noisy ripper titles and semicolon multi-artist tags resolve lyrics via search fallback`() = runBlocking {
        assertEquals("Chiri Thottu", MusicMetadataNormalizer.cleanTitleForLookup("01-Chiri Thottu-MusiCStore"))
        assertEquals("Galatta", MusicMetadataNormalizer.cleanTitleForLookup("Galatta (From \"Aavesham\") - SenSongs"))
        assertEquals(
            listOf("Sushin Shyam", "Vinayak Sasikumar"),
            MusicMetadataNormalizer.splitArtistNames("Sushin Shyam;Vinayak Sasikumar"),
        )

        val requests = mutableListOf<String>()
        val http = HttpTransport { req ->
            requests += req.url
            when {
                req.url.contains("/api/get") -> HttpResponse(404)
                req.url.contains("/api/search") -> HttpResponse(
                    code = 200,
                    body = """
                        [
                          {
                            "id": 9901,
                            "trackName": "Chiri Thottu",
                            "artistName": "Chinmayi, Justin Prabhakaran",
                            "albumName": "Sarvam Maya",
                            "duration": 272,
                            "syncedLyrics": "[00:05.00] Chiri thottu unarthiyathum"
                          }
                        ]
                    """.trimIndent().encodeToByteArray(),
                )
                else -> HttpResponse(404)
            }
        }

        val coord = MusicLyricsCoordinator(lyricsCache, listOf(provider(http)))
        val noisyTrack = sampleTrack(
            chatId = -99L,
            messageId = 77L,
            title = "01-Chiri Thottu-MusiCStore",
            artist = "Chinmayi;Justin Prabhakaran",
            album = "Sarvam Maya",
            durationSec = 272,
        )
        val outcome = coord.lyricsForTrack(noisyTrack)
        assertTrue(outcome is TrackLyricsOutcome.Available)
        val doc = (outcome as TrackLyricsOutcome.Available).document
        assertEquals(LyricsKind.Synced, doc.kind)
        assertEquals("Chiri thottu unarthiyathum", doc.syncedLines.first().text)
        assertTrue(requests.any { it.contains("/api/search") })
        assertTrue(LyricsLookupQuery.fromTrack(noisyTrack).cacheKey().startsWith("v2|"))
    }

    @Test
    fun `offline allowRemoteLookup false returns cached lyrics and avoids network on miss`() = runBlocking {
        var httpCalls = 0
        val http = HttpTransport { req ->
            httpCalls++
            if (req.url.contains("Offline+Cached")) {
                HttpResponse(
                    200,
                    body = """
                        {
                          "id": 9902,
                          "trackName": "Offline Cached",
                          "artistName": "Band",
                          "duration": 200,
                          "syncedLyrics": "[00:05.00] Saved line"
                        }
                    """.trimIndent().encodeToByteArray(),
                )
            } else {
                HttpResponse(404)
            }
        }
        val coord = MusicLyricsCoordinator(lyricsCache, listOf(provider(http)))
        val cachedTrack = sampleTrack(-10L, 1L, title = "Offline Cached", artist = "Band", durationSec = 200)
        val uncachedTrack = sampleTrack(-10L, 2L, title = "Uncached Song", artist = "Band", durationSec = 210)

        val warm = coord.lyricsForTrack(cachedTrack) as TrackLyricsOutcome.Available
        assertFalse(warm.fromCache)
        assertEquals(1, httpCalls)

        // Offline lookup hits cached lyrics with zero HTTP requests.
        val offlineHit = coord.lyricsForTrack(cachedTrack, allowRemoteLookup = false) as TrackLyricsOutcome.Available
        assertTrue(offlineHit.fromCache)
        assertEquals("Saved line", offlineHit.document.syncedLines.first().text)
        assertEquals(1, httpCalls)

        // Uncached track returns NotFound without touching the network.
        val offlineMiss = coord.lyricsForTrack(uncachedTrack, allowRemoteLookup = false)
        assertEquals(TrackLyricsOutcome.NotFound, offlineMiss)
        assertEquals(1, httpCalls)
    }

    private fun sampleTrack(
        chatId: Long,
        messageId: Long,
        cachedFileId: Int = 1,
        title: String,
        artist: String,
        album: String = "",
        durationSec: Int = 200,
        rawCaption: String = "",
    ): MusicLibraryTrack = MusicMetadataNormalizer.refreshGroupingKeys(
        MusicLibraryTrack(
            chatId = chatId,
            messageId = messageId,
            cachedFileId = cachedFileId,
            title = title,
            artist = artist,
            album = album,
            durationSec = durationSec,
            rawCaption = rawCaption,
        ),
    )

    private object org {
        fun jsonString(raw: String): String =
            "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
    }
}
