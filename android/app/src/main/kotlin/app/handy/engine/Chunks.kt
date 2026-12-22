package app.handy.engine

import app.handy.core.SAMPLE_RATE

/** Sample positions [start, end). */
data class Span(val start: Int, val end: Int) {
    val length: Int get() = end - start
}

/**
 * Splits speech at pauses. Whisper tends to stop at a long pause and drop everything after it, so
 * those always start a new chunk; short ones only do once a chunk is long, to keep sentences whole.
 */
object Chunks {
    private const val LONG_PAUSE = SAMPLE_RATE * 8 / 10
    private const val SHORT_PAUSE = SAMPLE_RATE * 3 / 10
    private const val ENOUGH = SAMPLE_RATE * 12

    /** What the models take at once. A single longer span stays whole. */
    const val MAX = SAMPLE_RATE * 28

    fun group(speech: List<Span>): List<List<Span>> {
        val chunks = mutableListOf<MutableList<Span>>()
        var length = 0
        for (span in speech) {
            val pause = span.start - (chunks.lastOrNull()?.last()?.end ?: 0)
            if (chunks.isEmpty() || pause >= LONG_PAUSE || pause >= SHORT_PAUSE && length >= ENOUGH || length + span.length > MAX) {
                chunks += mutableListOf<Span>()
                length = 0
            }
            chunks.last() += span
            length += span.length
        }
        return chunks
    }

    /**
     * The chunks that later speech can't change any more, and the position up to which [total]
     * samples are then done: everything followed by another chunk or by a long pause.
     */
    fun finished(speech: List<Span>, total: Int): Pair<List<List<Span>>, Int> {
        val chunks = group(speech)
        val open = if (chunks.isNotEmpty() && total - speech.last().end < LONG_PAUSE) 1 else 0
        val done = chunks.dropLast(open)
        if (done.isEmpty()) return done to 0
        val end = done.last().last().end
        val next = chunks.getOrNull(done.size)?.first()?.start ?: total
        return done to (end + next) / 2
    }

    /** Whether [text] is far less than anyone says in [chunk], so the model must have skipped some. */
    fun isTooLittle(text: String, chunk: List<Span>): Boolean =
        chunk.size > 1 && chunk.sumOf(Span::length) >= 5 * SAMPLE_RATE && text.length * SAMPLE_RATE < 4L * chunk.sumOf(Span::length)

    /** Two halves, split at the longest pause. */
    fun halve(chunk: List<Span>): List<List<Span>> {
        val at = (1 until chunk.size).maxBy { chunk[it].start - chunk[it - 1].end }
        return listOf(chunk.take(at), chunk.drop(at))
    }

    /** Speech only, padded with silence to [min] samples: models do badly on very short clips. */
    fun assemble(samples: ShortArray, spans: List<Span>, min: Int): ShortArray {
        val out = ShortArray(maxOf(spans.sumOf(Span::length), min))
        var at = 0
        for (span in spans) {
            samples.copyInto(out, at, span.start, span.end)
            at += span.length
        }
        return out
    }
}
