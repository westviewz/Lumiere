package com.lumiere.app.data

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppModeTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `from parses known values and falls back to Video`() {
        assertEquals(AppMode.Video, AppMode.from(null))
        assertEquals(AppMode.Video, AppMode.from(""))
        assertEquals(AppMode.Video, AppMode.from("unknown"))
        assertEquals(AppMode.Video, AppMode.from("Video"))
        assertEquals(AppMode.Video, AppMode.from("video"))
        assertEquals(AppMode.Music, AppMode.from("Music"))
        assertEquals(AppMode.Music, AppMode.from("music"))
    }

    @Test
    fun `app_mode is classified as a device preference`() {
        assertFalse(AccountKeys.isAccount("app_mode"))
    }

    @Test
    fun `SettingsStore persists selected mode across readers`() = runBlocking {
        val file = temp.newFolder().resolve(SettingsStore.FILE_NAME)
        val store = SettingsStore.openDataStore(file)
        val settings = SettingsStore(store)

        assertEquals(AppMode.Video, settings.appMode.first())

        settings.setAppMode(AppMode.Music)
        assertEquals(AppMode.Music, settings.appMode.first())

        // A second wrapper over the same DataStore reads back Music immediately.
        val reader = SettingsStore(store)
        assertEquals(AppMode.Music, reader.appMode.first())

        settings.setAppMode(AppMode.Video)
        assertEquals(AppMode.Video, reader.appMode.first())
    }
}
