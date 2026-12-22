package app.handy

import app.handy.bench.wordErrorRate
import app.handy.core.Settings
import app.handy.core.Spacing
import app.handy.core.TextCleanup
import app.handy.core.TextCleanup.applyCustomWords
import app.handy.core.TextCleanup.collapseStutters
import app.handy.core.TextCleanup.normalize
import app.handy.core.TextCleanup.removeFillerWords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The first part mirrors python/tests/test_text.py, itself a port of the Rust tests. */
class TextTest {
    @Test fun `custom words, exact and fuzzy`() {
        assertEquals("Hello World", applyCustomWords("hello world", listOf("Hello", "World"), 0.5))
        assertEquals("I use ChatGPT daily", applyCustomWords("I use chat gpt daily", listOf("ChatGPT"), 0.18))
    }

    @Test fun `custom words spoken as several words`() =
        assertEquals("we pay with ChargeBee every month", applyCustomWords("we pay with Charge B every month", listOf("ChargeBee"), 0.18))

    @Test fun `custom words keep punctuation and case`() {
        assertEquals("Kubernetes, please.", applyCustomWords("Kubernetis, please.", listOf("Kubernetes"), 0.3))
        assertEquals("KUBERNETES", applyCustomWords("KUBERNETIS", listOf("Kubernetes"), 0.3))
    }

    @Test fun `custom words do not cross punctuation`() {
        val out = applyCustomWords("Charge B, che", listOf("ChargeBee"), 0.18)
        assertTrue(out, out.startsWith("ChargeBee,") && out.endsWith("che"))
    }

    @Test fun `no custom words changes nothing`() = assertEquals("anything", applyCustomWords("anything", emptyList(), 0.5))

    @Test fun `fillers, everywhere and per language`() {
        assertEquals("so  I think", removeFillerWords("so uh I think", null))
        assertEquals("um, I think", removeFillerWords("um, I think", null))
        assertEquals("So I think", normalize(removeFillerWords("Um, so I think", "en")))
        assertEquals("é um carro", removeFillerWords("é um carro", "pt"))
        assertEquals("uh hi", removeFillerWords("uh hi", "en", enabled = false))
    }

    @Test fun `fillers inside other words stay`() = assertEquals("the human hums", removeFillerWords("the human hums", "en"))

    @Test fun stutters() {
        assertEquals("I think", collapseStutters("I I I I think"))
        assertEquals("no no way", collapseStutters("no no way"))
        assertEquals("a b", normalize("  a   b  "))
    }

    @Test fun `clean drops wordless output and trusts prompted words`() {
        assertEquals("", TextCleanup.clean(" . ", "en", Settings()))
        assertEquals("", TextCleanup.clean("Uh.", "en", Settings()))
        val settings = Settings(customWords = listOf("ChatGPT"))
        assertEquals("ask ChatGPT", TextCleanup.clean("ask chat gpt", "en", settings))
        assertEquals("ask chat gpt", TextCleanup.clean("ask chat gpt", "en", settings, wordsPrompted = true))
    }

    @Test fun `hungarian accents survive`() =
        assertEquals("Árvíztűrő tükörfúrógép.", TextCleanup.clean("Árvíztűrő tükörfúrógép.", "hu", Settings(customWords = listOf("Handy"))))

    private fun join(before: String?, text: String, trailing: Boolean = false, after: String? = null) = Spacing.join(before, after, text, smart = true, trailing = trailing)

    @Test fun `spacing against what is already there`() {
        assertEquals(" world", join("hello", "world"))
        assertEquals("world", join("hello ", "world"))
        assertEquals("world", join("line\n", "world"))
        assertEquals("world", join("", "world"))
        assertEquals("world", join(null, "world"))
        assertEquals("world", join("(", "world"))
        assertEquals(" World", join("Hello.", "World"))
        assertEquals(", world", join("hello", ", world"))
        assertEquals("世界", join("你好", "世界"))
        assertEquals("world", Spacing.join("hello", "you", "world", smart = false, trailing = false))
        assertEquals(" world ", join("hello", "world", trailing = true))
        assertEquals("", join("hello", "", after = "x"))
        assertEquals("Hello ", join("", "Hello", after = "world"))
        assertEquals("Hello", join("", "Hello", after = " world"))
        assertEquals("Hello", join("", "Hello", after = ", world"))
        assertEquals("one space, not two", " big ", join("a", "big", trailing = true, after = "dog"))
    }

    @Test fun `splice at the cursor, over a selection, and without one`() {
        assertEquals("ab-X-cd" to 5, Spacing.splice("abcd", 2, 2, "-X-"))
        assertEquals("aXd" to 2, Spacing.splice("abcd", 1, 3, "X"))
        assertEquals("aXd" to 2, Spacing.splice("abcd", 3, 1, "X"))
        assertEquals("abcdX" to 5, Spacing.splice("abcd", -1, -1, "X"))
        assertEquals("abcdX" to 5, Spacing.splice("abcd", 2, 99, "X"))
        assertEquals("X" to 1, Spacing.splice("", 0, 0, "X"))
    }

    @Test fun `word error rate`() {
        assertEquals(0f, wordErrorRate("Hello, world!", "hello world"), 0f)
        assertEquals(0.5f, wordErrorRate("hello world", "hello word"), 0.001f)
        assertEquals(1f, wordErrorRate("hello world", ""), 0f)
        assertEquals(0.5f, wordErrorRate("hello world", "hello big world"), 0.001f)
        assertEquals(0f, wordErrorRate("Jó napot", "jó napot."), 0f)
    }
}
