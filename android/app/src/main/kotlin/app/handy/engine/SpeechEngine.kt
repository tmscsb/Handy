package app.handy.engine

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import app.handy.R
import app.handy.bench.wordErrorRate
import app.handy.core.SAMPLE_RATE
import app.handy.core.Settings
import app.handy.core.Wav
import app.handy.models.ModelStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import kotlin.coroutines.coroutineContext

data class Recognized(val text: String, val language: String?, val wordsPrompted: Boolean = false)

/** The parts of the engine dictation needs; tests replace it. */
interface Recognizer {
    suspend fun findSpeech(samples: ShortArray): List<Span>
    suspend fun recognize(samples: ShortArray, settings: Settings): Recognized
}

class ModelMissingException : Exception("No speech model installed")

/**
 * Owns the native models. Every native call runs on one thread, because transcribe.cpp allows a
 * single computation per model at a time. The model is loaded on demand and dropped when idle.
 */
class SpeechEngine(
    context: Context,
    private val models: ModelStore,
    private val settings: () -> Settings,
    private val scope: CoroutineScope,
    private val guard: GpuGuard = GpuGuard(context.noBackupFilesDir, Build.FINGERPRINT) { crashedLastTime(context) },
) : Recognizer {
    private val resources = context.resources
    private val thread = Executors.newSingleThreadExecutor { Thread(it, "handy-engine") }.asCoroutineDispatcher()
    private val libDir = context.applicationInfo.nativeLibraryDir
    private var started = false

    private val lock = Any()
    private var asr = 0L
    private var asrPath: String? = null
    private var traits: ModelTraits? = null
    private var vad = 0L
    private var langId = 0L
    private var lastLanguage: String? = null
    private var cores = Cores(0, 0)

    /** Models that have proven themselves on the GPU since the app started. */
    private val proven = mutableSetOf<String>()
    private var asrOnGpu = false
    private var langIdOnGpu = false
    @Volatile private var preparing = false
    private val gpuState = MutableStateFlow(GpuState.UNKNOWN)
    val gpu: StateFlow<GpuState> = gpuState.asStateFlow()
    private var idle: Job? = null

    private val loadingState = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = loadingState.asStateFlow()

    val isLoaded: Boolean get() = asr != 0L

    private suspend fun <T> native(block: suspend () -> T): T = withContext(thread) {
        idle?.cancel()
        if (!started) {
            val allowed = !guard.blocked
            fun init() = Native.init(libDir.encodeToByteArray(), allowed)
            val status = if (allowed) guard.watch(::init) else init()
            if (status != 0) throw EngineException(status, "No compute backend")
            started = true
            gpuState.value = if (!allowed) GpuState.FAILED else if (Native.hasGpu()) GpuState.READY else GpuState.MISSING
            Log.i("HandyEngine", "GPU: ${gpuState.value}")
        }
        try {
            block()
        } finally {
            scheduleUnload()
        }
    }

    suspend fun probe(file: File): ModelTraits = native { ModelTraits.parse(Native.probe(file.path.encodeToByteArray())) }

    /** Loads the selected model so it is ready when the user stops speaking. Returns the load time. */
    suspend fun warmUp(modelId: String = settings().selectedModel, gpu: Boolean = settings().gpu): Long = native {
        chooseCores()
        val time = load(models.fileOf(modelId) ?: throw ModelMissingException(), gpu)
        if (settings().vad) loadVad()
        if (settings().preferredLanguages.size > 1) loadLangId()
        time
    }

    /** What Android allows depends on what is on screen, so this is asked before each dictation. */
    private fun chooseCores() {
        val now = fastCores(coreRatings, coreClocks, Native.allowedCores())
        if (now == cores) return
        if (now.threads != cores.threads) free()
        Native.useCores(now.mask)
        cores = now
        Log.i("HandyEngine", "Using ${now.threads} threads on cores ${now.mask.toString(2)}")
    }

    private fun loadVad() {
        if (vad == 0L) vad = Native.vadLoad(models.helper(VAD).path.encodeToByteArray(), VAD_THREADS)
    }

    private fun loadLangId() {
        val gpu = asrOnGpu && LANG_ID in proven
        if (langId != 0L && langIdOnGpu == gpu) return
        if (langId != 0L) Native.langIdFree(langId)
        langId = 0
        langId = Native.langIdLoad(models.helper(LANG_ID).path.encodeToByteArray(), cores.threads, gpu)
        langIdOnGpu = gpu
    }

    /**
     * Gets a model ready on the GPU, once per app start. The first run takes seconds, because the
     * driver has to compile everything; until then, dictation uses the CPU. The model must understand
     * the sample there, and must not be slower than on the CPU. Returns whether it runs on the GPU.
     */
    suspend fun prepareGpu(modelId: String = settings().selectedModel): Boolean = native {
        val file = models.fileOf(modelId) ?: return@native false
        if (gpuState.value != GpuState.READY && gpuState.value != GpuState.SLOW) return@native false
        if (file.path !in proven) {
            if (interrupted()) return@native false
            preparing = true
            try {
                guard.watch { prove(file) }
            } catch (e: EngineException) {
                proven -= file.path
                // Interrupted by a dictation: another time.
                if (e.status != ABORTED) giveUpOnGpu(e)
                return@native false
            } finally {
                preparing = false
                free()
            }
        }
        gpuState.value = if (guard.worthIt(file.name) == false) GpuState.SLOW else GpuState.READY
        true
    }

    private fun prove(file: File) {
        val sample = Wav.read(resources.openRawResource(R.raw.sample_en))
        fun run(): Pair<String, Long> {
            if (interrupted()) throw EngineException(ABORTED, "Interrupted")
            val hint = "en".takeIf { traits!!.takesLanguageHint }?.encodeToByteArray()
            val begin = System.nanoTime()
            val text = Native.asrRun(asr, sample, 0, sample.size, hint, false, null)[0].decodeToString()
            return text to (System.nanoTime() - begin) / 1_000_000
        }
        chooseCores()
        proven += file.path
        load(file, gpu = true, always = true)
        val errors = wordErrorRate(SAMPLE_TEXT, run().first)
        if (errors > MAX_ERRORS) throw EngineException(0, "Wrong text")
        if (LANG_ID !in proven) {
            val id = Native.langIdLoad(models.helper(LANG_ID).path.encodeToByteArray(), cores.threads, true)
            try {
                val codes = arrayOf("en", "de", "zh").map(String::encodeToByteArray).toTypedArray()
                if (Native.langIdRun(id, sample, 0, LANG_ID_SAMPLES, codes).decodeToString() == "en") proven += LANG_ID
            } finally {
                Native.langIdFree(id)
            }
        }
        if (guard.worthIt(file.name) == null) {
            val gpu = run().second
            load(file, gpu = false)
            val cpu = run().second
            // The GPU needs far less power, so it may take a little longer.
            guard.remember(file.name, worthIt = gpu <= cpu * 5 / 4)
            Log.i("HandyEngine", "${file.name}: GPU $gpu ms, CPU $cpu ms")
        }
    }

    /** Dictation goes first. */
    private fun interrupted() = busy && !benchmarking

    private fun giveUpOnGpu(reason: Exception) {
        Log.w("HandyEngine", "Not using the GPU: ${reason.message}")
        guard.block()
        proven.clear()
        gpuState.value = GpuState.FAILED
    }

    /** The user wants to give the GPU another chance. */
    suspend fun retryGpu() = native {
        guard.trust()
        guard.forgetSpeeds()
        // If it was blocked when the app started, the driver isn't loaded, and that is only possible then.
        gpuState.value = if (Native.hasGpu()) GpuState.READY else GpuState.LATER
    }

    /** [always]: also when the CPU is faster, to compare them. */
    private fun load(file: File, gpu: Boolean, always: Boolean = benchmarking): Long {
        val onGpu = gpu && file.path in proven && (always || guard.worthIt(file.name) != false)
        if (asr != 0L && asrPath == file.path && asrOnGpu == onGpu) return 0
        if (cores.threads == 0) chooseCores()
        free()
        loadingState.value = true
        val begin = System.nanoTime()
        try {
            val handle = Native.asrLoad(file.path.encodeToByteArray(), cores.threads, onGpu)
            synchronized(lock) { asr = handle }
            asrPath = file.path
            asrOnGpu = onGpu
            traits = ModelTraits.parse(Native.asrInfo(handle))
        } finally {
            loadingState.value = false
        }
        return (System.nanoTime() - begin) / 1_000_000
    }

    override suspend fun findSpeech(samples: ShortArray): List<Span> = native {
        loadVad()
        Native.vadRun(vad, samples, 0, samples.size, VAD_THRESHOLD, VAD_MIN_SILENCE_MS, VAD_PAD_MS, Chunks.MAX / (SAMPLE_RATE / 1000))
            .toList().chunked(2) { (start, end) -> Span(start.coerceAtLeast(0), end.coerceAtMost(samples.size)) }
    }

    override suspend fun recognize(samples: ShortArray, settings: Settings): Recognized = native {
        val file = models.fileOf(settings.selectedModel) ?: throw ModelMissingException()
        load(file, settings.gpu)
        if (!asrOnGpu) return@native run(samples, settings)
        try {
            guard.watch { run(samples, settings) }.also { guard.trust() }
        } catch (e: EngineException) {
            // Cancelling also ends up here, and then there is nothing to rescue.
            coroutineContext.ensureActive()
            if (e.status == ABORTED) throw e
            load(file, gpu = false)
            // Only if the CPU can do it, the GPU was the problem.
            run(samples, settings).also { giveUpOnGpu(e) }
        }
    }

    private suspend fun run(samples: ShortArray, settings: Settings): Recognized {
        val traits = traits!!
        val language = pickLanguage(traits, settings.preferredLanguages) { allowed ->
            loadLangId()
            val codes = allowed.map(String::encodeToByteArray).toTypedArray()
            Native.langIdRun(langId, samples, 0, minOf(samples.size, LANG_ID_SAMPLES), codes).decodeToString().ifEmpty { lastLanguage }
        }
        lastLanguage = language ?: lastLanguage
        val vocabulary = settings.customWords.takeIf { traits.takesVocabulary && it.isNotEmpty() }
        val translate = settings.translateToEnglish && traits.translates && language != "en"

        Native.asrSetAbort(asr, false)
        // Checked after clearing the flag, so a cancel can't slip in between.
        coroutineContext.ensureActive()
        val (text, detected) = Native.asrRun(
            asr, samples, 0, samples.size, language?.encodeToByteArray(), translate,
            vocabulary?.map(String::encodeToByteArray)?.toTypedArray(),
        ).map { it.decodeToString() }
        val spoken = language ?: detected.ifEmpty { traits.languages.singleOrNull() }
        return Recognized(text.trim(), if (translate) "en" else spoken, wordsPrompted = vocabulary != null)
    }

    /** Stops a running transcription. Cancel its coroutine first. */
    fun abort() {
        synchronized(lock) { if (asr != 0L) Native.asrSetAbort(asr, true) }
    }

    suspend fun unload() = withContext(thread) { free() }

    private fun free() {
        synchronized(lock) {
            if (asr != 0L) Native.asrFree(asr)
            asr = 0
        }
        asrPath = null
        traits = null
        if (langId != 0L) Native.langIdFree(langId)
        langId = 0
    }

    private fun scheduleUnload() {
        idle?.cancel()
        val timeout = settings().unloadTimeout.millis ?: return
        if (asr == 0L) return
        idle = scope.launch {
            // "Immediately" still has to survive from the warm-up to the end of a dictation.
            while (busy) delay(1_000)
            delay(timeout)
            unload()
        }
    }

    /** Set while a dictation is in progress, so the model isn't dropped under it. */
    @Volatile var busy = false
        set(value) {
            field = value
            if (preparing && interrupted()) abort()
        }

    /** Models are being compared, so nothing else is going on. */
    @Volatile var benchmarking = false

    companion object {
        const val VAD = "silero-vad-v6.2"
        const val LANG_ID = "lang-id-voxlingua107-ecapa"
        private const val VAD_THRESHOLD = 0.3f
        private const val VAD_MIN_SILENCE_MS = 400
        private const val VAD_PAD_MS = 200

        /** As opposed to being updated, stopped by the user or cleared from memory. */
        private fun crashedLastTime(context: Context): Boolean {
            val last = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 1).firstOrNull()
            return last != null && last.reason in setOf(ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_SIGNALED)
        }

        private const val VAD_THREADS = 1
        private const val ABORTED = 13
        private const val MAX_ERRORS = 0.3f

        /** The transcript of res/raw/sample_en.wav. */
        const val SAMPLE_TEXT = "And so, my fellow Americans, ask not what your country can do for you, ask what you can do for your country."

        /** Slow, and no more often right with 10 seconds than with 4. */
        private const val LANG_ID_SAMPLES = 5 * SAMPLE_RATE

        private val coreCount = Runtime.getRuntime().availableProcessors()
        private fun readCores(file: String) = (0 until coreCount).mapNotNull { cpu ->
            runCatching { File("/sys/devices/system/cpu/cpu$cpu/$file").readText().trim().toLong() }.getOrNull()
        }

        private val coreRatings by lazy { readCores("cpu_capacity") }
        private val coreClocks by lazy { readCores("cpufreq/cpuinfo_max_freq") }

        /**
         * The fast ones among the cores Android allows at the moment ([allowed], as bits): a slow core
         * holds back every step the others are waiting on. While another app is on screen, the fastest
         * core is often off limits.
         *
         * [ratings] are Android's own (fastest = 1024). Phones without them still tell clock speeds,
         * where the slowest group is taken to be the slow cores.
         */
        fun fastCores(ratings: List<Long>, clocks: List<Long>, allowed: Long): Cores {
            val open = (0 until 63).filter { allowed shr it and 1L != 0L }
            val rated = open.isNotEmpty() && open.last() < ratings.size
            val speeds = if (rated) ratings else clocks
            // Every core alike, or the phone won't say: leave half to the rest of the system.
            val half = Cores(allowed, (open.size / 2).coerceIn(minOf(2, maxOf(open.size, 1)), 6))
            if (open.isEmpty() || open.last() >= speeds.size) return half
            val ranked = open.sortedByDescending { speeds[it] }
            val fast = ranked.filter { if (rated) speeds[it] * 2 >= speeds[ranked.first()] else speeds[it] > speeds.min() }
            if (fast.isEmpty() || fast.size == open.size && open.size > 4) return half
            val picked = (if (fast.size == 1) ranked.take(2) else fast).take(6)
            return Cores(picked.fold(0L) { mask, core -> mask or (1L shl core) }, picked.size)
        }
    }
}

/** Cores to run on, as bits, and how many threads to use there. */
data class Cores(val mask: Long, val threads: Int)

/**
 * The language to tell the model, or null to let it decide. Mirrors the Python port: no preference
 * means any language, one means always that one, several means the likeliest of them.
 */
fun pickLanguage(traits: ModelTraits, preferred: List<String>, detect: (List<String>) -> String?): String? {
    if (!traits.takesLanguageHint) return null
    val allowed = preferred.filter { it in traits.languages }
    return when {
        allowed.size == 1 -> allowed[0]
        allowed.size > 1 -> detect(allowed)?.takeIf { it in allowed } ?: allowed[0]
        traits.detectsLanguage -> null
        // The model needs to be told and nobody has: ask the detector about everything it knows.
        else -> detect(traits.languages) ?: traits.languages.firstOrNull { it == "en" } ?: traits.languages.first()
    }
}

/** Turns one recording into text, a chunk at a time. */
class Transcription(private val recognizer: Recognizer, private val settings: Settings) {
    private val parts = mutableListOf<Recognized>()

    @Volatile private var discarded = false

    /** What the last pause was worth: the text of everything said up to it, if nothing was added since. */
    private var ahead: Pair<List<Span>, List<Recognized>>? = null

    /** Samples already transcribed. */
    var done = 0
        private set

    /**
     * Transcribes what can be safely finished while recording goes on. [pending] is the audio
     * from [done] onwards. Returns whether anything was consumed.
     *
     * [paused]: the user just stopped speaking, perhaps for good. What they said last is then
     * transcribed ahead of time, and [finish] uses it if they indeed added nothing.
     */
    suspend fun advance(pending: ShortArray, paused: Boolean = false): Boolean {
        if (!settings.vad || !paused && pending.size < EARLY_AFTER) return false
        val speech = recognizer.findSpeech(pending)
        val (chunks, end) = Chunks.finished(speech, pending.size)
        if (chunks.isEmpty()) {
            if (paused) Chunks.group(speech).singleOrNull()?.let { ahead = place(it) to run(pending, it) }
            return false
        }
        // Text and position move together, so a failure half way never repeats or drops words.
        parts += chunks.flatMap { run(pending, it) }
        done += end
        return true
    }

    /** Transcribes the rest and returns the whole text. */
    suspend fun finish(pending: ShortArray): Recognized {
        val speech = if (settings.vad) recognizer.findSpeech(pending) else listOf(Span(0, pending.size))
        parts += Chunks.group(speech.filter { it.length > 0 }).flatMap { run(pending, it) }
        done += pending.size
        return Recognized(
            text = parts.map(Recognized::text).filter(String::isNotEmpty).joinToString(" "),
            language = parts.lastOrNull { it.language != null }?.language,
            wordsPrompted = parts.any(Recognized::wordsPrompted),
        )
    }

    /** The user cancelled: stop at the next chunk. */
    fun discard() {
        discarded = true
    }

    private suspend fun run(samples: ShortArray, chunk: List<Span>): List<Recognized> {
        if (discarded) throw CancellationException("Dictation cancelled")
        ahead?.let { (place, text) -> if (place == place(chunk)) return text }
        val whole = recognizer.recognize(Chunks.assemble(samples, chunk, MIN_CLIP), settings)
        if (!Chunks.isTooLittle(whole.text, chunk)) return listOf(whole)
        val halves = Chunks.halve(chunk).flatMap { run(samples, it) }
        return if (halves.sumOf { it.text.length } > whole.text.length) halves else listOf(whole)
    }

    /** Where a chunk is in the whole recording. The same place means the same audio. */
    private fun place(chunk: List<Span>) = chunk.map { Span(it.start + done, it.end + done) }

    companion object {
        /** Worth looking for a finished chunk from here on. */
        const val EARLY_AFTER = 5 * SAMPLE_RATE
        private const val MIN_CLIP = SAMPLE_RATE * 5 / 4
    }
}
