package com.lumiere.app.desktop.os

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** WP-52: Launch at login. Each OS's place is a fake or a temp folder, so every OS runs the same checks. */
class LaunchAtLoginTest {

    private class FakeBackend(var entry: String? = null, var failWrite: Boolean = false, var failRemove: Boolean = false) :
        LaunchAtLogin.LoginBackend {
        override fun read() = entry
        override fun write(command: String) {
            if (failWrite) error("denied")
            entry = command
        }
        override fun remove() {
            if (failRemove) error("denied")
            entry = null
        }
    }

    private val self = if (OsInfo.isWindows) "C:\\Apps\\TMPlayer\\TMPlayer.exe" else "/opt/tmplayer/bin/tmplayer"

    @Test
    fun `off by default and the state is what the OS holds`() {
        val backend = FakeBackend()
        val login = LaunchAtLogin(backend) { self }
        assertEquals(LaunchAtLogin.State.Off, login.state())
        backend.entry = self
        assertEquals(LaunchAtLogin.State.On, login.state())
        // Removed in Task Manager or Startup Applications: the switch follows.
        backend.entry = null
        assertEquals(LaunchAtLogin.State.Off, login.state())
    }

    @Test
    fun `an entry of another copy is said so and turning on takes it over`() {
        val backend = FakeBackend(entry = "/old/place/tmplayer")
        val login = LaunchAtLogin(backend) { self }
        assertEquals(LaunchAtLogin.State.OtherCopy, login.state())
        val result = login.set(true)
        assertTrue(result.ok)
        assertEquals(LaunchAtLogin.State.On, result.state)
        assertEquals(self, backend.entry)
    }

    @Test
    fun `a write that fails reads back the truth and says it did not work`() {
        val backend = FakeBackend(failWrite = true)
        val login = LaunchAtLogin(backend) { self }
        val on = login.set(true)
        assertFalse(on.ok)
        assertEquals(LaunchAtLogin.State.Off, on.state)

        backend.entry = self
        backend.failRemove = true
        val off = login.set(false)
        assertFalse(off.ok)
        assertEquals(LaunchAtLogin.State.On, off.state)
    }

    @Test
    fun `a backend that throws on read counts as off`() {
        val login = LaunchAtLogin(object : LaunchAtLogin.LoginBackend {
            override fun read(): String? = error("registry gone")
            override fun write(command: String) = Unit
            override fun remove() = Unit
        }) { self }
        assertEquals(LaunchAtLogin.State.Off, login.state())
    }

    @Test
    fun `a run that cannot register itself offers nothing and writes nothing`() {
        val backend = FakeBackend()
        val login = LaunchAtLogin(backend) { null }
        assertEquals(LaunchAtLogin.State.Unavailable, login.state())
        assertFalse(login.set(true).ok)
        assertNull(backend.entry)
    }

    @Test
    fun `a development run, a Flatpak and a Snap are not registered`() {
        assertNull(LaunchAtLogin.selfCommand(emptyMap()) { null })
        val file = Files.createTempFile("tmplayer-self", "").toFile()
        try {
            assertEquals(file.path, LaunchAtLogin.selfCommand(emptyMap()) { if (it == "jpackage.app-path") file.path else null })
            assertNull(LaunchAtLogin.selfCommand(mapOf("FLATPAK_ID" to "x")) { file.path })
            assertNull(LaunchAtLogin.selfCommand(mapOf("SNAP" to "/snap/x")) { file.path })
            // An AppImage is started by its own file.
            assertEquals(file.path, LaunchAtLogin.selfCommand(mapOf("APPIMAGE" to file.path)) { "/tmp/.mount/x" })
            // A path that is not there is not offered.
            assertNull(LaunchAtLogin.selfCommand(emptyMap()) { "/nowhere/tmplayer" })
        } finally {
            file.delete()
        }
    }

    @Test
    fun `the Windows Run key holds a quoted command and reads it back unquoted`() {
        val values = mutableMapOf<String, String>()
        val key = object : RunKeyApi {
            override fun get(name: String) = values[name]
            override fun set(name: String, value: String) { values[name] = value }
            override fun delete(name: String) { values.remove(name) }
        }
        val backend = WindowsRunKey(key)
        backend.write("C:\\Program Files\\TMPlayer\\TMPlayer.exe")
        assertEquals("\"C:\\Program Files\\TMPlayer\\TMPlayer.exe\"", values["TMPlayer"])
        assertEquals("C:\\Program Files\\TMPlayer\\TMPlayer.exe", backend.read())
        // Another program's own entries are left alone.
        values["Other"] = "x"
        backend.remove()
        assertNull(backend.read())
        assertEquals("x", values["Other"])
        assertEquals("C:\\a\\b.exe", WindowsRunKey.unquote("C:\\a\\b.exe --flag"))
        assertEquals("", WindowsRunKey.unquote(""))
    }
}
