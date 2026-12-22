package app.handy

import app.handy.core.Activation
import app.handy.core.HistoryEntry
import app.handy.core.Retention
import app.handy.core.Settings
import app.handy.core.SettingsStore
import app.handy.core.Wav
import app.handy.core.expired
import app.handy.engine.GpuGuard
import app.handy.models.ModelStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StorageTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `settings survive a restart`() {
        val file = File(folder.root, "settings.json")
        SettingsStore(file).update { it.copy(customWords = listOf("Kubernetes", "Árvíz"), activation = Activation.TOGGLE) }
        val again = SettingsStore(file).value
        assertEquals(listOf("Kubernetes", "Árvíz"), again.customWords)
        assertEquals(Activation.TOGGLE, again.activation)
        assertEquals(listOf("settings.json"), folder.root.list()!!.toList())
    }

    @Test fun `a GPU that crashes the app twice is left alone`() {
        fun start(crashed: Boolean = false) = GpuGuard(folder.root, "Android 16") { crashed }
        // The app ends while a step is going on.
        fun end(crashed: Boolean): GpuGuard {
            start().write(busy = true)
            return start(crashed)
        }
        repeat(5) { assertFalse("stopped or updated, not crashed", end(crashed = false).blocked) }
        assertFalse("once can be bad luck", end(crashed = true).blocked)
        start().watch { }
        assertFalse("a crash elsewhere", start(crashed = true).blocked)
        assertTrue("a second time", end(crashed = true).blocked)
        assertTrue("and it stays that way", start().blocked)
        start().trust()
        assertFalse(start().blocked)
        assertThrows(IllegalStateException::class.java) { start().watch { error("an error is no crash") } }
        assertFalse(start(crashed = true).blocked)
        start().block()
        assertTrue(start().blocked)
    }

    @Test fun `GPU speeds are measured again after a system update`() {
        fun guard(system: String) = GpuGuard(folder.root, system) { false }
        assertEquals(null, guard("Android 16").worthIt("a model.gguf"))
        guard("Android 16").remember("a model.gguf", false)
        guard("Android 16").remember("b.gguf", true)
        assertEquals(false, guard("Android 16").worthIt("a model.gguf"))
        assertEquals(true, guard("Android 16").worthIt("b.gguf"))
        assertEquals(null, guard("Android 17").worthIt("a model.gguf"))
    }

    @Test fun `unknown settings and values fall back to defaults`() {
        val file = File(folder.root, "settings.json").apply { writeText("""{"from_the_future": 1, "sound_theme": "gong", "haptics": false}""") }
        val value = SettingsStore(file).value
        assertEquals(Settings().soundTheme, value.soundTheme)
        assertFalse(value.haptics)
    }

    @Test fun `a broken settings file is set aside`() {
        val file = File(folder.root, "settings.json").apply { writeText("{oops") }
        assertEquals(Settings(), SettingsStore(file).value)
        assertEquals("{oops", File(folder.root, "settings.json.bak").readText())
    }

    @Test fun `privacy defaults`() {
        val defaults = Settings()
        assertFalse(defaults.keepAudio)
        assertFalse(defaults.copyToClipboard)
        assertEquals(Retention.LIMIT, defaults.retention)
    }

    private fun entry(id: Long, at: Long, saved: Boolean = false) = HistoryEntry(id, at, saved, "text", null, "")

    @Test fun `retention keeps starred entries`() {
        val now = 100 * 86_400L
        val entries = listOf(entry(4, now), entry(3, now - 86_400), entry(2, now - 5 * 86_400, saved = true), entry(1, now - 5 * 86_400))
        fun gone(retention: Retention, limit: Int = 20) = expired(entries, retention, limit, now).map(HistoryEntry::id)
        assertEquals(listOf(1L), gone(Retention.DAYS3))
        assertEquals(emptyList<Long>(), gone(Retention.WEEKS2))
        assertEquals(emptyList<Long>(), gone(Retention.FOREVER))
        assertEquals(listOf(4L, 3L, 1L), gone(Retention.OFF))
        assertEquals(listOf(3L, 1L), gone(Retention.LIMIT, 1))
        assertEquals(emptyList<Long>(), gone(Retention.LIMIT, 3))
    }

    @Test fun `wav round trip`() {
        val samples = shortArrayOf(0, 1, -1, Short.MAX_VALUE, Short.MIN_VALUE)
        val file = File(folder.root, "a.wav")
        Wav.write(file, samples)
        assertArrayEquals(samples, Wav.read(file.inputStream()))
        assertThrows(IllegalArgumentException::class.java) { Wav.read("definitely not a wav file".byteInputStream()) }
    }

    @Test fun `the packed sample is readable`() = assertEquals(11f, Wav.read(File("src/main/res/raw/sample_en.wav").inputStream()).size / 16_000f, 0.1f)

    @Test fun `imported names cannot leave the folder`() {
        assertEquals("_.._etc_passwd.gguf", ModelStore.safeName("/../etc/passwd"))
        assertEquals("model.gguf", ModelStore.safeName("..gguf"))
        assertEquals("model.gguf", ModelStore.safeName(""))
        assertEquals("whisper-magyar_v2.gguf", ModelStore.safeName("whisper-magyar_v2.gguf"))
        for (name in listOf("../../x", "a/b\\c", "..", "x\u0000y", "z".repeat(400))) {
            val safe = ModelStore.safeName(name)
            assertTrue(safe, '/' !in safe && '\\' !in safe && '\u0000' !in safe && safe.length < 100)
            assertEquals(folder.root.canonicalFile, File(folder.root, "custom-$safe").canonicalFile.parentFile)
        }
    }

    @Test fun `only gguf files pass the first look`() {
        assertTrue(ModelStore.isGguf("GGUF\u0003".toByteArray(), 5))
        assertFalse(ModelStore.isGguf("PK\u0003\u0004".toByteArray(), 4))
        assertFalse(ModelStore.isGguf("GGUF".toByteArray(), 3))
    }
}
