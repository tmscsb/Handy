package app.handy

import app.handy.core.Settings
import app.handy.engine.Chunks
import app.handy.engine.Cores
import app.handy.engine.ModelTraits
import app.handy.engine.Recognized
import app.handy.engine.Recognizer
import app.handy.engine.Span
import app.handy.engine.SpeechEngine.Companion.fastCores
import app.handy.engine.Transcription
import app.handy.engine.pickLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private const val S = 16_000

class EngineTest {
    // ---- chunks ----

    /** Spans in tenths of a second. */
    private fun spans(vararg at: Pair<Int, Int>) = at.map { Span(it.first * S / 10, it.second * S / 10) }

    @Test fun `long pauses always split, short ones only long chunks`() {
        val (a, b, c) = spans(0 to 15, 25 to 60, 65 to 90)
        assertEquals("1 s pause, then 0.5 s", listOf(listOf(a), listOf(b, c)), Chunks.group(listOf(a, b, c)))
        val long = spans(0 to 130, 135 to 200)
        assertEquals("0.5 s pause after 13 s", long.map(::listOf), Chunks.group(long))
        val breath = spans(0 to 130, 132 to 200)
        assertEquals("a breath doesn't split", listOf(breath), Chunks.group(breath))
        val endless = spans(0 to 270, 271 to 540)
        assertEquals("never more than the model takes", endless.map(::listOf), Chunks.group(endless))
        assertEquals(emptyList<List<Span>>(), Chunks.group(emptyList()))
    }

    @Test fun `a chunk is finished once a long pause or another chunk follows`() {
        val (a, b) = spans(0 to 30, 50 to 80)
        assertEquals("still speaking", listOf(listOf(a)) to 4 * S, Chunks.finished(listOf(a, b), 8 * S))
        assertEquals("silent for a second", listOf(listOf(a), listOf(b)) to 85 * S / 10, Chunks.finished(listOf(a, b), 9 * S))
        assertEquals("one open sentence", emptyList<List<Span>>() to 0, Chunks.finished(listOf(a), 3 * S))
        assertEquals("nothing said", emptyList<List<Span>>() to 0, Chunks.finished(emptyList(), 9 * S))
    }

    @Test fun `too little text for the time is noticed`() {
        val chunk = spans(0 to 15, 20 to 90)
        assertTrue(Chunks.isTooLittle("And then I got fired.", chunk))
        assertFalse(Chunks.isTooLittle("And then I got fired. How can you get fired from a company you started?", chunk))
        assertFalse("nowhere to split", Chunks.isTooLittle("Hm.", spans(0 to 90)))
        assertFalse("too short to tell", Chunks.isTooLittle("Hm.", spans(0 to 10, 12 to 20)))
        assertEquals(listOf(spans(0 to 10, 12 to 20), spans(30 to 40)), Chunks.halve(spans(0 to 10, 12 to 20, 30 to 40)))
    }

    @Test fun `assembled audio is speech only, padded to the minimum`() {
        val samples = shortArrayOf(1, 2, 3, 4, 5, 6)
        assertArrayEquals(shortArrayOf(2, 3, 6), Chunks.assemble(samples, listOf(Span(1, 3), Span(5, 6)), 0))
        assertArrayEquals(shortArrayOf(1, 0, 0), Chunks.assemble(samples, listOf(Span(0, 1)), 3))
    }

    // ---- language ----

    private fun traits(arch: String = "whisper", detects: Boolean = true, languages: List<String> = listOf("en", "de", "hu")) =
        ModelTraits(true, arch, translates = true, takesVocabulary = true, detectsLanguage = detects, languages = languages)

    @Test fun `language choice`() {
        fun pick(preferred: List<String>, traits: ModelTraits = traits(), heard: String? = "de") = pickLanguage(traits, preferred) { heard }
        assertNull(pick(emptyList()))
        assertEquals("hu", pick(listOf("hu")))
        assertEquals("de", pick(listOf("hu", "de")))
        assertEquals("hu", pick(listOf("hu", "en")))
        assertEquals("hu", pick(listOf("hu", "de"), heard = null))
        assertEquals("a language the model lacks is ignored", "de", pick(listOf("fi", "de"), heard = "fi"))
        assertNull("only unsupported ones: let the model decide", pick(listOf("fi")))
        assertNull("parakeet can't be told", pick(listOf("hu"), traits("parakeet")))
        assertNull("single-language model", pick(listOf("en"), traits(languages = listOf("en"))))
        assertEquals("a model that must be told", "de", pick(emptyList(), traits(detects = false)))
        assertEquals("en", pick(emptyList(), traits(detects = false), heard = null))
    }

    @Test fun `the detector is asked only about allowed languages`() {
        var asked: List<String>? = null
        pickLanguage(traits(), listOf("hu", "en", "fi")) { asked = it; "en" }
        assertEquals(listOf("hu", "en"), asked)
    }

    @Test fun `threads go to the fast cores Android allows`() {
        val all = 0xFFL
        val a56 = List(4) { 358L } + List(3) { 914L } + 1024L
        assertEquals("on screen", Cores(0xF0, 4), fastCores(a56, emptyList(), all))
        assertEquals("behind another app, without the fastest core", Cores(0x70, 3), fastCores(a56, emptyList(), 0x7F))
        assertEquals("only slow cores", Cores(0x7, 3), fastCores(a56, emptyList(), 0x7))

        fun byClock(vararg clocks: Long) = fastCores(emptyList(), clocks.toList(), (1L shl clocks.size) - 1)
        assertEquals(Cores(0xF0, 4), byClock(1800, 1800, 1800, 1800, 2400, 2400, 2400, 3000))
        assertEquals("all alike", Cores(all, 4), byClock(*LongArray(8) { 2000 }))
        assertEquals("one big core still gets help", 2, byClock(1800, 1800, 1800, 3000).threads)
        assertEquals("capped", 6, byClock(1000, 1000, *LongArray(8) { 3000 }).threads)
        assertEquals("unknown", Cores(all, 4), fastCores(emptyList(), emptyList(), all))
        assertEquals("a single core", Cores(1, 1), fastCores(emptyList(), emptyList(), 1))

        val clocks = List(6) { 3500L } + List(2) { 4300L }
        assertEquals("no slow cores, though two are faster", 4, fastCores(List(6) { 800L } + List(2) { 1024L }, clocks, all).threads)
        assertEquals("three slow, four medium, one big", 5, fastCores(List(3) { 280L } + List(4) { 800L } + 1024L, clocks, all).threads)
    }

    // ---- transcription ----

    /** Loud samples are speech; the text of a chunk is the distinct sample values in it. */
    private class Fake(private val gap: Int = S / 5) : Recognizer {
        val chunks = mutableListOf<Int>()
        var failOn = -1

        /** Like Whisper on a bad day: only the first word of a chunk comes back. */
        var skips = false

        override suspend fun findSpeech(samples: ShortArray): List<Span> {
            val spans = mutableListOf<Span>()
            var start = -1
            var last = -1
            for (i in samples.indices) if (samples[i] != 0.toShort()) {
                if (start >= 0 && i - last > gap) { spans += Span(start, last + 1); start = i }
                if (start < 0) start = i
                last = i
            }
            if (start >= 0) spans += Span(start, last + 1)
            return spans
        }

        override suspend fun recognize(samples: ShortArray, settings: Settings): Recognized {
            if (chunks.size == failOn) { failOn = -1; error("boom") }
            chunks += samples.size
            val words = samples.filter { it != 0.toShort() }.distinct()
            return Recognized((if (skips) words.take(1) else words).joinToString(" "), "en")
        }
    }

    /** Seconds of "word" n, with pauses (0). */
    private fun audio(vararg parts: Pair<Int, Double>) =
        parts.flatMap { (word, seconds) -> List((seconds * S).toInt()) { word.toShort() } }.toShortArray()

    @Test fun `short dictation is one padded chunk`() = runTest {
        val fake = Fake()
        assertEquals("7", Transcription(fake, Settings()).finish(audio(0 to 1.0, 7 to 0.5, 0 to 1.0)).text)
        assertEquals(listOf(S * 5 / 4), fake.chunks)
    }

    @Test fun `silence never reaches the model`() = runTest {
        val fake = Fake()
        assertEquals("", Transcription(fake, Settings()).finish(audio(0 to 5.0)).text)
        assertEquals("", Transcription(fake, Settings()).finish(ShortArray(0)).text)
        assertEquals(emptyList<Int>(), fake.chunks)
    }

    @Test fun `without speech detection everything is sent`() = runTest {
        val fake = Fake()
        Transcription(fake, Settings(vad = false)).finish(audio(0 to 5.0))
        assertEquals(listOf(5 * S), fake.chunks)
    }

    @Test fun `a long dictation done early has each word once, in order`() = runTest {
        val words = (1..14).flatMap { listOf(it to 4.0, 0 to 1.0) }.toTypedArray()
        val all = audio(*words)
        val transcription = Transcription(Fake(), Settings())
        var at = 0
        while (at < all.size) {
            at = minOf(at + 5 * S / 2, all.size)
            transcription.advance(all.copyOfRange(transcription.done, at))
        }
        assertTrue("most of it is done before the end", transcription.done > all.size / 2)
        val result = transcription.finish(all.copyOfRange(transcription.done, all.size))
        // The same word can straddle two chunks only if a cut fell inside it.
        assertEquals((1..14).joinToString(" "), result.text)
        assertEquals(all.size, transcription.done)
    }

    @Test fun `text the model skipped is recovered`() = runTest {
        val fake = Fake().apply { skips = true }
        assertEquals("1 2 3", Transcription(fake, Settings()).finish(audio(1 to 3.0, 0 to 0.4, 2 to 3.0, 0 to 0.4, 3 to 3.0)).text)
    }

    @Test fun `what was said before a pause is ready when the user stops there`() = runTest {
        val fake = Fake()
        val transcription = Transcription(fake, Settings())
        val said = audio(1 to 2.0, 0 to 0.6)
        assertFalse(transcription.advance(said, paused = true))
        assertEquals("transcribed in the pause", 1, fake.chunks.size)
        assertEquals("1", transcription.finish(said + audio(0 to 0.3)).text)
        assertEquals("and not again", 1, fake.chunks.size)
    }

    @Test fun `going on after a pause changes nothing`() = runTest {
        val fake = Fake()
        val transcription = Transcription(fake, Settings())
        val said = audio(1 to 2.0, 0 to 0.6)
        transcription.advance(said, paused = true)
        assertEquals("1 2", transcription.finish(said + audio(2 to 2.0)).text)
        assertEquals("the guess and the real thing", 2, fake.chunks.size)
    }

    @Test fun `a pause that grows long uses the work already done`() = runTest {
        val fake = Fake()
        val transcription = Transcription(fake, Settings())
        val said = audio(1 to 2.0, 0 to 0.6)
        transcription.advance(said, paused = true)
        assertTrue(transcription.advance(said + audio(0 to 0.6), paused = true))
        assertEquals(1, fake.chunks.size)
        assertEquals("1 1", transcription.finish(audio(0 to 0.5, 1 to 2.0, 0 to 0.6)).text)
        assertEquals("the same words at another place are not mixed up", 2, fake.chunks.size)
    }

    @Test fun `no pause means no early cut`() = runTest {
        val transcription = Transcription(Fake(), Settings())
        assertFalse(transcription.advance(audio(1 to 25.0)))
        assertEquals(0, transcription.done)
    }

    @Test fun `a failed early part is done again at the end`() = runTest {
        val all = audio(1 to 14.0, 0 to 1.0, 2 to 14.0, 0 to 1.0, 3 to 2.0)
        val fake = Fake().apply { failOn = 1 }
        val transcription = Transcription(fake, Settings())
        try {
            // Two groups: the second one fails after the first succeeded.
            transcription.advance(all)
            fail("should have thrown")
        } catch (_: IllegalStateException) {
        }
        assertEquals(0, transcription.done)
        assertEquals("1 2 3", transcription.finish(all).text)
    }

    @Test fun `discarding stops before the next chunk`() = runTest {
        val fake = Fake()
        val transcription = Transcription(fake, Settings()).apply { discard() }
        try {
            transcription.finish(audio(1 to 2.0))
            fail("should have been cancelled")
        } catch (_: CancellationException) {
        }
        assertEquals(emptyList<Int>(), fake.chunks)
    }
}
