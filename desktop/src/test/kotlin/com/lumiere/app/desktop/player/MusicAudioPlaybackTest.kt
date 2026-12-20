package com.lumiere.app.desktop.player

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.Assert.assertTrue
import org.openani.mediamp.source.UriMediaData
import java.nio.file.Files

class MusicAudioPlaybackTest {
    @Test fun `audio engine opens seeks and pauses a silent local song`() = runBlocking {
        val file = Files.createTempFile("lumiere-music-", ".mp3").toFile()
        val source = checkNotNull(javaClass.getResourceAsStream("/music-silence.mp3"))
        source.use { input -> file.outputStream().use { input.copyTo(it) } }
        try {
            withContext(Dispatchers.Main) {
                val engine = MpvPlaybackEngine(audioOnly = true)
                try {
                    withTimeout(15000) {
                        engine.open(UriMediaData(file.absolutePath), 0L, OpenPrefs(muted = true))
                        assertTrue(engine.state.value.error.orEmpty(), engine.state.value.opened)
                        while (engine.state.value.durationMs < 7000L || engine.state.value.positionMs <= 0L) delay(100)
                        engine.seekToExact(4000L)
                        while (engine.state.value.positionMs < 3600L) delay(100)
                        engine.pause()
                        while (engine.state.value.playing) delay(100)
                    }
                } finally {
                    engine.close()
                }
            }
        } finally {
            file.delete()
        }
    }
}
