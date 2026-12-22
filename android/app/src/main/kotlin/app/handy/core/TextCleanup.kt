package app.handy.core

/** Transcript cleanup. Port of src-tauri/src/audio_toolkit/text.rs, by way of python/src/handy/text.py. */
object TextCleanup {

    /** Same order as desktop: custom words, filler words, then normalization. */
    fun clean(raw: String, language: String?, settings: Settings, wordsPrompted: Boolean = false): String {
        val corrected = if (wordsPrompted) raw else applyCustomWords(raw, settings.customWords, settings.wordCorrectionThreshold)
        val text = normalize(removeFillerWords(corrected, language, settings.fillerWordRemoval))
        // Short, wordless clips often come back as just "." or "?".
        return if (text.any(Char::isLetterOrDigit)) text else ""
    }

    // ---- custom words ----------------------------------------------------------------------

    private class Key(val word: String, val key: String)

    private fun matchKey(word: String) = word.filter(Char::isLetterOrDigit).lowercase()

    private fun isFuzzyKey(key: String) = key.isNotEmpty() && key.all { it in 'a'..'z' || it in '0'..'9' }

    private fun keysOf(word: String): List<Key> {
        val primary = matchKey(word)
        val expanded = if ('&' in word) matchKey(word.replace("&", " and ")) else primary
        return listOf(primary, expanded).distinct().filter(::isFuzzyKey).map { Key(word, it) }
    }

    private fun bestMatch(candidate: String, keys: List<Key>, threshold: Double): Pair<String, Double>? {
        if (!isFuzzyKey(candidate) || candidate.length > 50) return null
        var best: Pair<String, Double>? = null
        for (k in keys) {
            val longest = maxOf(candidate.length, k.key.length)
            if (kotlin.math.abs(candidate.length - k.key.length) > maxOf(longest * 0.25, 2.0)) continue
            val distance = levenshtein(candidate, k.key).toDouble() / longest
            val soundsAlike = candidate.all { it in 'a'..'z' } && k.key.all { it in 'a'..'z' } && soundex(candidate) == soundex(k.key)
            val score = if (soundsAlike) distance * 0.3 else distance
            if (score < threshold && score < (best?.second ?: Double.MAX_VALUE)) best = k.word to score
        }
        return best
    }

    private fun prefixOf(word: String) = word.takeWhile { !it.isLetterOrDigit() }

    private fun suffixOf(word: String) = word.takeLastWhile { !it.isLetterOrDigit() }

    private fun matchCase(original: String, replacement: String): String = when {
        original.all(Char::isUpperCase) -> replacement.uppercase()
        original.firstOrNull()?.isUpperCase() == true -> replacement.replaceFirstChar(Char::uppercase)
        else -> replacement
    }

    /** Replaces near-misses of the user's own vocabulary, looking at up to three words at a time. */
    fun applyCustomWords(text: String, customWords: List<String>, threshold: Double): String {
        if (customWords.isEmpty()) return text
        val keys = customWords.flatMap(::keysOf)
        val words = text.split(WHITESPACE).filter(String::isNotEmpty)
        val out = mutableListOf<String>()
        var i = 0
        while (i < words.size) {
            var best: Triple<Int, String, Double>? = null
            for (n in 3 downTo 1) {
                if (i + n > words.size) continue
                val span = words.subList(i, i + n)
                // Never merge words across punctuation.
                if (span.dropLast(1).any { suffixOf(it).isNotEmpty() }) continue
                val (word, score) = bestMatch(span.joinToString("") { matchKey(it) }, keys, threshold) ?: continue
                if (score < (best?.third ?: Double.MAX_VALUE)) best = Triple(n, word, score)
            }
            if (best == null) {
                out += words[i++]
            } else {
                val (n, word) = best
                out += prefixOf(words[i]) + matchCase(words[i], word) + suffixOf(words[i + n - 1])
                i += n
            }
        }
        return out.joinToString(" ")
    }

    fun levenshtein(a: String, b: String): Int {
        var previous = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val current = IntArray(b.length + 1)
            current[0] = i
            for (j in 1..b.length) {
                val substitution = previous[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(substitution, previous[j] + 1, current[j - 1] + 1)
            }
            previous = current
        }
        return previous[b.length]
    }

    /** American Soundex: H and W don't separate equal codes, vowels do. */
    fun soundex(word: String): String {
        fun code(c: Char) = when (c) {
            in "bfpv" -> '1'
            in "cgjkqsxz" -> '2'
            in "dt" -> '3'
            'l' -> '4'
            in "mn" -> '5'
            'r' -> '6'
            'h', 'w' -> '-'
            else -> '0'
        }
        val w = word.lowercase()
        val out = StringBuilder().append(w[0].uppercaseChar())
        var last = code(w[0])
        for (c in w.drop(1)) {
            val digit = code(c)
            if (digit == '-') continue
            if (digit != '0' && digit != last) out.append(digit)
            last = digit
            if (out.length == 4) break
        }
        return out.toString().padEnd(4, '0')
    }

    // ---- filler words ----------------------------------------------------------------------

    private val UNIVERSAL_FILLERS =
        listOf("uh", "uhm", "umm", "uhh", "uhhh", "ehh", "ehm", "ahm", "hmm", "hm", "mmm", "хм", "ммм")

    /** Fillers that are real words elsewhere ("um" is Portuguese), so they need a known language. */
    private val FILLERS_BY_LANGUAGE = mapOf(
        "en" to listOf("um", "ah", "eh"),
        "de" to listOf("äh", "ähm"),
        "fr" to listOf("euh"),
    )

    fun removeFillerWords(text: String, language: String?, enabled: Boolean = true): String {
        if (!enabled) return text
        val gated = FILLERS_BY_LANGUAGE[language?.split('-', '_')?.first()].orEmpty()
        return (UNIVERSAL_FILLERS + gated).fold(text) { acc, word -> removeWord(acc, word) }
    }

    private fun removeWord(text: String, word: String): String {
        val pattern = Regex("(?<![\\p{L}\\p{N}_])${Regex.escape(word)}(?![\\p{L}\\p{N}_])[,.]?", RegexOption.IGNORE_CASE)
        val kept = StringBuilder()
        var owesCapital = false
        fun push(segment: String) {
            val index = if (owesCapital) segment.indexOfFirst(Char::isLetterOrDigit) else -1
            if (index < 0) {
                kept.append(segment)
            } else {
                owesCapital = false
                kept.append(segment, 0, index).append(segment[index].uppercase()).append(segment, index + 1, segment.length)
            }
        }
        var resume = 0
        for (match in pattern.findAll(text)) {
            push(text.substring(resume, match.range.first))
            val opensSentence = kept.trimEnd().let { it.isEmpty() || it.last() in ".!?…" }
            if (match.value.first().isUpperCase() && opensSentence) owesCapital = true
            resume = match.range.last + 1
        }
        push(text.substring(resume))
        return kept.toString()
    }

    // ---- normalization ---------------------------------------------------------------------

    private val WHITESPACE = Regex("\\s+")

    /** "I I I think" becomes "I think"; a plain double ("no no") is left alone. */
    fun collapseStutters(text: String): String {
        val words = text.split(WHITESPACE).filter(String::isNotEmpty)
        val out = mutableListOf<String>()
        var i = 0
        while (i < words.size) {
            var run = 1
            if (words[i].all(Char::isLetter)) {
                while (i + run < words.size && words[i + run].equals(words[i], ignoreCase = true)) run++
            }
            out += words[i]
            i += if (run >= 3) run else 1
        }
        return out.joinToString(" ")
    }

    fun normalize(text: String): String = collapseStutters(text)
}
