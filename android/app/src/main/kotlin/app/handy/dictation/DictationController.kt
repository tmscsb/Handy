package app.handy.dictation

import app.handy.audio.AudioSource
import app.handy.core.History
import app.handy.core.SAMPLE_RATE
import app.handy.core.Settings
import app.handy.core.TextCleanup
import app.handy.engine.ModelMissingException
import app.handy.engine.Recognizer
import app.handy.engine.Transcription
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface DictationState {
    data object Idle : DictationState

    /** [held]: recording lasts as long as the finger stays down. */
    data class Recording(val held: Boolean) : DictationState
    data object Working : DictationState
}

/** Codes only; the UI has the words. */
enum class Notice(val isError: Boolean) {
    NO_SPEECH(false),
    COPIED(false),
    COPIED_OTHER_APP(false),
    COPIED_PASSWORD(false),
    HOLD_TO_TALK(false),
    SNOOZED(false),
    MIC_PERMISSION(true),
    MIC_UNAVAILABLE(true),
    MIC_SILENT(true),
    MODEL_MISSING(true),
    FAILED(true),
}

/** Where the text goes. Returns a notice when it couldn't go into a text field. */
fun interface TextTarget {
    suspend fun deliver(text: String): Notice?
}

/** Loading, unloading and stopping of the model behind a [Recognizer]. */
interface EngineControl {
    suspend fun warmUp()
    fun abort()
    fun setBusy(busy: Boolean)
}

interface Feedback {
    fun started()
    fun stopped()
    fun cancelled()
    fun failed()
}

/** Record, transcribe, deliver. All methods are called on the main thread. */
class DictationController(
    private val scope: CoroutineScope,
    private val source: AudioSource,
    private val recognizer: Recognizer,
    private val engine: EngineControl,
    private val settings: () -> Settings,
    private val history: (text: String, language: String?, audio: ShortArray, settings: Settings) -> Unit,
    private val feedback: Feedback,
    /** Battery Saver is on: do nothing that may turn out to be for nothing. */
    private val isSaving: () -> Boolean = { false },
    private val hasMicPermission: () -> Boolean,
) {
    private val mutableState = MutableStateFlow<DictationState>(DictationState.Idle)
    val state: StateFlow<DictationState> = mutableState.asStateFlow()

    private val mutableNotices = MutableSharedFlow<Notice>(extraBufferCapacity = 4)
    val notices: SharedFlow<Notice> = mutableNotices.asSharedFlow()

    val level: StateFlow<Float> get() = source.level

    private var job: Job? = null
    private var advancing: Job? = null
    private var target: TextTarget? = null
    private var transcription: Transcription? = null

    fun notify(notice: Notice) {
        mutableNotices.tryEmit(notice)
        if (notice.isError) feedback.failed()
    }

    fun toggle(target: TextTarget) {
        when (state.value) {
            is DictationState.Recording -> stop()
            DictationState.Idle -> start(held = false, target)
            DictationState.Working -> Unit
        }
    }

    fun start(held: Boolean, target: TextTarget) {
        if (state.value != DictationState.Idle) return
        if (!hasMicPermission()) return notify(Notice.MIC_PERMISSION)
        try {
            source.start()
        } catch (_: Exception) {
            return notify(Notice.MIC_UNAVAILABLE)
        }
        this.target = target
        val transcription = Transcription(recognizer, settings()).also { this.transcription = it }
        mutableState.value = DictationState.Recording(held)
        engine.setBusy(true)
        feedback.started()
        // Load the model while the user speaks, then keep up with long dictations.
        advancing = scope.launch {
            try {
                engine.warmUp()
                keepUp(transcription)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // finish() runs into the same problem and reports it.
            }
        }
    }

    /** Transcribes while the user speaks: what is finished, and in a pause also what may be. */
    private suspend fun keepUp(transcription: Transcription) {
        val saving = isSaving()
        var looked = 0
        var handled = 0 to 0
        while (true) {
            delay(100)
            val size = source.size
            val quiet = source.quiet
            val pause = when {
                saving -> 0
                quiet >= LONG_PAUSE -> 2
                quiet >= PAUSE -> 1
                else -> 0
            }
            // Where the voice ended, and how long ago: each is worth one look.
            val moment = size - quiet to pause
            val due = if (pause > 0) size - quiet > transcription.done && !(handled.first in moment.first - SLACK..moment.first + SLACK && handled.second >= pause)
            else size - transcription.done >= Transcription.EARLY_AFTER && size - looked >= LOOK_EVERY
            if (!due) continue
            // Once begun, a part is finished even if the user stops now: its text is needed.
            val advanced = withContext(NonCancellable) { transcription.advance(source.samples(transcription.done), paused = pause > 0) }
            looked = size
            if (!advanced) handled = moment
        }
    }

    fun stop() {
        if (state.value !is DictationState.Recording) return
        source.stop()
        feedback.stopped()
        mutableState.value = DictationState.Working
        val transcription = transcription!!
        val target = target!!
        val settings = settings()
        val early = advancing
        job = scope.launch {
            try {
                early?.cancelAndJoin()
                val audio = source.samples(0)
                if (audio.isNotEmpty() && audio.all { it.toInt() == 0 }) {
                    // Android feeds silence when the mic is blocked in quick settings or by a call.
                    return@launch notify(Notice.MIC_SILENT)
                }
                val result = transcription.finish(source.samples(transcription.done))
                val text = TextCleanup.clean(result.text, result.language, settings, result.wordsPrompted)
                if (text.isEmpty()) return@launch notify(Notice.NO_SPEECH)
                history(text, result.language, audio, settings)
                target.deliver(text)?.let(::notify)
            } catch (e: CancellationException) {
                throw e
            } catch (_: ModelMissingException) {
                notify(Notice.MODEL_MISSING)
            } catch (_: Exception) {
                // An aborted run also ends up here, after the user cancelled.
                if (isActive) notify(Notice.FAILED)
            } finally {
                if (state.value == DictationState.Working && this@DictationController.transcription === transcription) finished()
            }
        }
    }

    fun cancel() {
        val was = state.value
        if (was == DictationState.Idle) return
        transcription?.discard()
        job?.cancel()
        advancing?.cancel()
        engine.abort()
        if (was is DictationState.Recording) source.stop()
        feedback.cancelled()
        finished()
    }

    private fun finished() {
        job = null
        advancing = null
        transcription = null
        target = null
        engine.setBusy(false)
        mutableState.value = DictationState.Idle
    }

    private companion object {
        /** Long enough for speech detection to call it a pause, which takes 0.4 s. */
        const val PAUSE = SAMPLE_RATE / 2

        /** Long enough to be sure that nothing more joins the last sentence. */
        const val LONG_PAUSE = SAMPLE_RATE * 12 / 10
        const val LOOK_EVERY = SAMPLE_RATE * 5 / 2
        const val SLACK = SAMPLE_RATE / 10
    }
}
