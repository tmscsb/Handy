package app.handy

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.handy.bench.wordErrorRate
import app.handy.core.History
import app.handy.core.HistoryEntry
import app.handy.core.Retention
import app.handy.core.SAMPLE_RATE
import app.handy.core.Settings
import app.handy.core.Wav
import app.handy.engine.GpuState
import app.handy.engine.EngineException
import app.handy.engine.SpeechEngine
import app.handy.engine.Transcription
import app.handy.models.ImportResult
import app.handy.models.ModelStore
import app.handy.models.SpeechModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

private const val SAMPLE = "And so, my fellow Americans, ask not what your country can do for you, ask what you can do for your country."

/** The real engine, models and storage on a real Android. */
@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = ModelStore(context)
    private val settings = Settings(selectedModel = store.defaultModel!!)
    private val engine = SpeechEngine(context, store, { settings }, CoroutineScope(Dispatchers.Default))
    private val sample = Wav.read(context.resources.openRawResource(R.raw.sample_en))

    @After fun tearDown() = runBlocking { engine.unload() }

    // ---- privacy ----

    @Test fun noNetworkAccess() {
        val asked = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
            .filterNot { it.startsWith(context.packageName) }
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), asked)
        try {
            Socket().use { it.connect(InetSocketAddress("1.1.1.1", 443), 3000) }
            fail("The app could open a connection")
        } catch (e: java.io.IOException) {
            assertTrue(e.toString(), listOf("EPERM", "EACCES").any(e.toString()::contains))
        }
    }

    // ---- engine ----

    @Test fun transcribesTheSample() = runBlocking {
        val result = Transcription(engine, settings).finish(sample)
        assertTrue(result.text, wordErrorRate(SAMPLE, result.text) < 0.1f)
        assertEquals("en", result.language)
    }

    @Test fun picksAmongPreferredLanguages() = runBlocking {
        val result = Transcription(engine, settings.copy(preferredLanguages = listOf("hu", "en", "de"))).finish(sample)
        assertEquals("en", result.language)
        assertTrue(result.text, wordErrorRate(SAMPLE, result.text) < 0.1f)
    }

    @Test fun silenceAndNoiseGiveNoText() = runBlocking {
        val random = java.util.Random(1)
        assertEquals("", Transcription(engine, settings).finish(ShortArray(5 * SAMPLE_RATE)).text)
        assertEquals("", Transcription(engine, settings).finish(ShortArray(5 * SAMPLE_RATE) { (random.nextGaussian() * 300).toInt().toShort() }).text)
        assertFalse("speech detection answered, the big model was never needed", engine.isLoaded)
    }

    @Test fun findsSpeechBetweenSilence() = runBlocking {
        val silence = ShortArray(4 * SAMPLE_RATE)
        val spans = engine.findSpeech(silence + sample + silence)
        assertTrue(spans.first().start in 3 * SAMPLE_RATE..5 * SAMPLE_RATE)
        assertTrue(spans.last().end in 14 * SAMPLE_RATE..16 * SAMPLE_RATE)
    }

    @Test fun longDictationMatchesItsParts() = runBlocking {
        val pause = ShortArray(SAMPLE_RATE)
        val long = sample + pause + sample + pause + sample
        val transcription = Transcription(engine, settings)
        assertTrue(transcription.advance(long.copyOfRange(0, 24 * SAMPLE_RATE)))
        val text = transcription.finish(long.copyOfRange(transcription.done, long.size)).text
        assertTrue(text, wordErrorRate("$SAMPLE $SAMPLE $SAMPLE", text) < 0.1f)
    }

    @Test fun workDoneInAPauseIsUsedAtTheEnd() = runBlocking {
        val said = sample + ShortArray(SAMPLE_RATE / 2)
        val transcription = Transcription(engine, settings)
        assertFalse(transcription.advance(said, paused = true))
        val begin = System.nanoTime()
        val text = transcription.finish(said + ShortArray(SAMPLE_RATE / 4)).text
        val wait = (System.nanoTime() - begin) / 1_000_000
        assertTrue(text, wordErrorRate(SAMPLE, text) < 0.1f)
        assertTrue("$wait ms", wait < 200)
    }

    @Test fun abortStopsAtOnceAndTheEngineStillWorks() = runBlocking {
        engine.warmUp()
        val job = async(Dispatchers.Default) { runCatching { engine.recognize(sample + sample, settings) } }
        delay(150)
        engine.abort()
        val begin = System.nanoTime()
        assertTrue("aborted", job.await().isFailure)
        assertTrue((System.nanoTime() - begin) / 1_000_000 < 1_500)
        assertTrue(engine.recognize(sample, settings).text.isNotEmpty())
    }

    @Test fun theGpuGivesGoodTextOrIsNotUsed() = runBlocking {
        val works = engine.prepareGpu()
        android.util.Log.i("DeviceTest", "GPU: ${engine.gpu.value}")
        assertEquals(works, engine.gpu.value in listOf(GpuState.READY, GpuState.SLOW))
        assertTrue("never silently wrong", engine.gpu.value != GpuState.UNKNOWN)
        engine.benchmarking = true
        val result = Transcription(engine, settings.copy(preferredLanguages = listOf("en", "de"))).finish(sample)
        assertTrue(result.text, wordErrorRate(SAMPLE, result.text) < 0.1f)
        assertEquals("en", result.language)

        val job = async(Dispatchers.Default) { runCatching { engine.recognize(sample + sample, settings) } }
        delay(150)
        engine.abort()
        assertTrue("aborted", job.await().isFailure)
        assertTrue("stopping is no failure", !works || engine.gpu.value != GpuState.FAILED)
        assertTrue(engine.recognize(sample, settings).text.isNotEmpty())
    }

    @Test fun dictationGoesBeforePreparingTheGpu() = runBlocking {
        val preparing = async(Dispatchers.Default) { engine.prepareGpu() }
        delay(100)
        engine.busy = true
        assertTrue(engine.recognize(sample, settings).text.isNotEmpty())
        engine.busy = false
        preparing.await()
        assertTrue(engine.gpu.value != GpuState.FAILED)
        assertEquals(engine.gpu.value != GpuState.MISSING, engine.prepareGpu())
    }

    @Test fun loadingAndUnloadingDoesNotLeak() = runBlocking {
        fun native() = android.os.Debug.getNativeHeapAllocatedSize() / (1 shl 20)
        repeat(2) { engine.warmUp(); engine.recognize(sample, settings); engine.unload() }
        val before = native()
        repeat(5) { engine.warmUp(); engine.recognize(sample, settings); engine.unload() }
        assertTrue("grew from $before to ${native()} MB", native() - before < 8)
    }

    // ---- models ----

    private fun file(name: String, bytes: ByteArray) = File(context.cacheDir, name).apply { writeBytes(bytes) }

    @Test fun rejectsFilesThatAreNotSpeechModels() = runBlocking {
        val before = store.models.value
        val probe: suspend (File) -> Boolean = { file -> try { engine.probe(file).isSpeechToText } catch (_: EngineException) { false } }
        for (bytes in listOf("PK not a model".toByteArray(), "GGUF".toByteArray() + ByteArray(4096) { it.toByte() }, ByteArray(0))) {
            assertEquals(ImportResult.NotAModel, store.import(Uri.fromFile(file("x.gguf", bytes)), probe))
        }
        // A real GGUF, but one that detects speech instead of writing it down.
        assertEquals(ImportResult.NotAModel, store.import(Uri.fromFile(store.helper(SpeechEngine.VAD)), probe))
        assertEquals(ImportResult.Unreadable, store.import(Uri.fromFile(File("/nope")), probe))
        assertEquals(before, store.models.value)
        assertEquals(emptyList<String>(), File(context.noBackupFilesDir, "models").list()!!.filter { it.endsWith(".part") })
    }

    @Test fun builtInModelStaysWhenDeleted() {
        store.delete(store.defaultModel!!)
        assertTrue(store.find(store.defaultModel!!)!!.installed)
    }

    // ---- history ----

    @Test fun historyKeepsOnlyWhatIsAllowed() {
        context.deleteDatabase("history.db")
        val dir = File(context.cacheDir, "recordings").apply { deleteRecursively() }
        val history = History(context, dir)
        val keep = Settings(historyLimit = 2, retention = Retention.LIMIT)
        history.add("one", "en", sample, keep, now = 1_000)
        assertFalse("audio is kept only when asked for", dir.exists())
        history.setSaved(history.entries.value.single().id, true)
        history.add("two", "en", sample, keep.copy(keepAudio = true), now = 2_000)
        history.add("three", "hu", null, keep, now = 3_000)
        assertEquals(1, dir.list()!!.size)
        history.add("four", null, null, keep, now = 4_000)
        assertEquals(listOf("four", "three", "one"), history.entries.value.map(HistoryEntry::text))
        assertEquals("audio goes with its entry", 0, dir.list()!!.size)
        history.add("secret", null, null, keep.copy(retention = Retention.OFF), now = 5_000)
        assertFalse(history.entries.value.any { it.text == "secret" })
        history.clear()
        assertEquals(emptyList<HistoryEntry>(), history.entries.value)
        val leftovers = context.getDatabasePath("history.db").parentFile!!.listFiles()!!.filter { it.name.startsWith("history.db") }
            .filter { it.readBytes().toString(Charsets.ISO_8859_1).contains("three") }
        assertEquals("deleted text is wiped from the file too", emptyList<File>(), leftovers)
    }

    /**
     * Models too big to ship with the test: push them to /data/local/tmp/handy-models first.
     * Each is imported the way a user would, checked, run and removed.
     */
    @Test fun importedModelsWork() = runBlocking {
        val files = File("/data/local/tmp/handy-models").listFiles { file -> file.name.endsWith(".gguf") }.orEmpty()
        org.junit.Assume.assumeTrue("no models pushed", files.isNotEmpty())
        for (file in files) {
            val added = store.import(Uri.fromFile(file)) { fail("$file should be known by its checksum"); false } as ImportResult.Added
            assertTrue(store.find(added.id)!!.installed)
            val load = engine.warmUp(added.id)
            val begin = System.nanoTime()
            val result = Transcription(engine, settings.copy(selectedModel = added.id)).finish(sample)
            android.util.Log.i("HandyTest", "${added.id}: load $load ms, run ${(System.nanoTime() - begin) / 1_000_000} ms")
            assertTrue("${added.id}: ${result.text}", wordErrorRate(SAMPLE, result.text) < 0.1f)
            engine.unload()
            if (store.find(added.id)?.bundled == false) {
                store.delete(added.id)
                assertFalse(store.find(added.id)!!.installed)
            }
        }
    }

    @Test fun damagedKnownModelIsNotAccepted() = runBlocking {
        val good = store.fileOf(store.defaultModel!!)!!
        val bad = File(context.cacheDir, "bad.gguf")
        good.copyTo(bad, overwrite = true)
        java.io.RandomAccessFile(bad, "rw").use { it.seek(bad.length() / 2); it.write(ByteArray(64) { 0x55 }) }
        val result = store.import(Uri.fromFile(bad)) { true }
        // Still a readable model, so it comes in as the user's own file and never passes for the real one.
        val id = (result as ImportResult.Added).id
        assertNotEquals(store.defaultModel, id)
        assertEquals(null, store.find(id)!!.catalog)
        store.delete(id)
        bad.delete()
        assertEquals(null, store.models.value.find { it.catalog == null }?.let(SpeechModel::id))
    }
}
