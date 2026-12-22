package app.handy.bench

import android.os.Debug
import app.handy.core.SAMPLE_RATE
import app.handy.core.Settings
import app.handy.core.TextCleanup
import app.handy.engine.GpuState
import app.handy.engine.SpeechEngine
import app.handy.engine.Transcription
import app.handy.models.SpeechModel
import kotlinx.coroutines.CancellationException

data class BenchResult(
    val modelId: String,
    val name: String,
    val loadMs: Long,
    /** Time for the clip with the model warm, as in everyday use. */
    val transcribeMs: Long,
    val audioSeconds: Float,
    val memoryMb: Int,
    val text: String,
    /** Share of words that are wrong, when the right text is known. */
    val errorRate: Float?,
    val failed: Boolean = false,
    /** Where it ran, or null if this phone leaves no choice. */
    val gpu: Boolean? = null,
) {
    val timesRealTime: Float get() = audioSeconds * 1000 / transcribeMs.coerceAtLeast(1)
}

/** Runs one recording through several models on this phone, on the CPU and on the GPU, one after the other. */
class Benchmark(private val engine: SpeechEngine) {
    suspend fun run(models: List<SpeechModel>, audio: ShortArray, reference: String?, settings: Settings, onStart: (SpeechModel) -> Unit, onResult: (BenchResult) -> Unit) {
        engine.benchmarking = true
        engine.busy = true
        try {
            for (model in models) {
                onStart(model)
                val expected = reference?.takeIf(String::isNotBlank)
                val current = settings.copy(selectedModel = model.id)
                val works = engine.prepareGpu(model.id)
                val choice = works || engine.gpu.value == GpuState.FAILED
                if (works) onResult(measure(model, audio, expected, current.copy(gpu = true)).copy(gpu = true))
                onResult(measure(model, audio, expected, current.copy(gpu = false)).copy(gpu = false.takeIf { choice }))
            }
        } finally {
            engine.unload()
            engine.busy = false
            engine.benchmarking = false
        }
    }

    private suspend fun measure(model: SpeechModel, audio: ShortArray, reference: String?, settings: Settings): BenchResult {
        val seconds = audio.size.toFloat() / SAMPLE_RATE
        return try {
            engine.unload()
            val before = memoryMb()
            val load = engine.warmUp(model.id, settings.gpu)
            Transcription(engine, settings).finish(audio)
            val begin = System.nanoTime()
            val result = Transcription(engine, settings).finish(audio)
            val elapsed = (System.nanoTime() - begin) / 1_000_000
            val text = TextCleanup.clean(result.text, result.language, settings, result.wordsPrompted)
            BenchResult(model.id, model.name, load, elapsed, seconds, (memoryMb() - before).coerceAtLeast(0), text, reference?.let { wordErrorRate(it, text) })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            BenchResult(model.id, model.name, 0, 0, seconds, 0, "", null, failed = true)
        }
    }

    /** Includes the model file's pages, which Android can take back when it needs memory. */
    private fun memoryMb(): Int = Debug.MemoryInfo().also(Debug::getMemoryInfo).totalPss / 1024
}

/** Word error rate, ignoring case and punctuation. */
fun wordErrorRate(reference: String, text: String): Float {
    fun words(s: String) = s.lowercase().split(Regex("[^\\p{L}\\p{N}']+")).filter(String::isNotEmpty)
    val expected = words(reference)
    val actual = words(text)
    if (expected.isEmpty()) return if (actual.isEmpty()) 0f else 1f
    var previous = IntArray(actual.size + 1) { it }
    for (i in 1..expected.size) {
        val current = IntArray(actual.size + 1)
        current[0] = i
        for (j in 1..actual.size) {
            current[j] = minOf(previous[j - 1] + if (expected[i - 1] == actual[j - 1]) 0 else 1, previous[j] + 1, current[j - 1] + 1)
        }
        previous = current
    }
    return previous[actual.size].toFloat() / expected.size
}
