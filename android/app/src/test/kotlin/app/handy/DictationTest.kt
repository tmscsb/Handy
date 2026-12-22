package app.handy

import app.handy.audio.AudioSource
import app.handy.audio.PauseMeter
import app.handy.audio.Recorder
import app.handy.core.Activation
import app.handy.core.Settings
import app.handy.dictation.BubbleGesture
import app.handy.dictation.BubbleGesture.Action
import app.handy.dictation.DictationController
import app.handy.dictation.DictationState
import app.handy.dictation.EngineControl
import app.handy.dictation.Feedback
import app.handy.dictation.Notice
import app.handy.dictation.TextTarget
import app.handy.engine.ModelMissingException
import app.handy.engine.Recognized
import app.handy.engine.Recognizer
import app.handy.engine.Span
import app.handy.overlay.isSecret
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DictationTest {
    private class Rig(scope: TestScope) {
        var audio = ShortArray(3 * 16_000) { 5 }
        var micFails = false
        var quiet = 0
        var permission = true
        var saving = false
        var settings = Settings()
        var answer: suspend () -> Recognized = { Recognized("hello world", "en") }
        var warm: suspend () -> Unit = {}
        val delivered = mutableListOf<String>()
        val history = mutableListOf<String>()
        val notices = mutableListOf<Notice>()
        var aborts = 0
        var busy = false
        var open = false
        var recognitions = 0

        val controller = DictationController(
            scope = scope.backgroundScope,
            source = object : AudioSource {
                override val level = MutableStateFlow(0f)
                override val size get() = audio.size
                override val quiet get() = this@Rig.quiet
                override fun start() { if (micFails) error("in use"); open = true }
                override fun stop() { open = false }
                override fun samples(from: Int) = audio.copyOfRange(from, audio.size)
            },
            recognizer = object : Recognizer {
                override suspend fun findSpeech(samples: ShortArray) = if (samples.isEmpty()) emptyList() else listOf(Span(0, samples.size))
                override suspend fun recognize(samples: ShortArray, settings: Settings) = answer().also { recognitions++ }
            },
            engine = object : EngineControl {
                override suspend fun warmUp() = warm()
                override fun abort() { aborts++ }
                override fun setBusy(busy: Boolean) { this@Rig.busy = busy }
            },
            settings = { settings },
            history = { text, _, _, _ -> history += text },
            feedback = object : Feedback {
                override fun started() = Unit
                override fun stopped() = Unit
                override fun cancelled() = Unit
                override fun failed() = Unit
            },
            isSaving = { saving },
            hasMicPermission = { permission },
        ).also { controller -> scope.backgroundScope.launch { controller.notices.collect(notices::add) } }

        val target = TextTarget { delivered += it; null }
        val idle get() = controller.state.value == DictationState.Idle && !busy && !open
    }

    private fun dictation(block: suspend TestScope.(Rig) -> Unit) = runTest(UnconfinedTestDispatcher()) { block(Rig(this)) }

    @Test fun `tap, speak, tap`() = dictation { rig ->
        rig.controller.toggle(rig.target)
        assertEquals(DictationState.Recording(held = false), rig.controller.state.value)
        assertTrue(rig.busy && rig.open)
        rig.controller.toggle(rig.target)
        runCurrent()
        assertEquals(listOf("hello world"), rig.delivered)
        assertEquals(listOf("hello world"), rig.history)
        assertTrue(rig.idle)
        assertEquals(emptyList<Notice>(), rig.notices)
    }

    @Test fun `no permission, no recording`() = dictation { rig ->
        rig.permission = false
        rig.controller.toggle(rig.target)
        assertEquals(listOf(Notice.MIC_PERMISSION), rig.notices)
        assertTrue(rig.idle)
    }

    @Test fun `microphone in use`() = dictation { rig ->
        rig.micFails = true
        rig.controller.toggle(rig.target)
        assertEquals(listOf(Notice.MIC_UNAVAILABLE), rig.notices)
        assertTrue(rig.idle)
    }

    private fun failure(expected: Notice, setup: (Rig) -> Unit) = dictation { rig ->
        setup(rig)
        rig.controller.toggle(rig.target)
        rig.controller.stop()
        runCurrent()
        assertEquals(listOf(expected), rig.notices)
        assertEquals(emptyList<String>(), rig.delivered)
        assertEquals(emptyList<String>(), rig.history)
        assertTrue(rig.idle)
    }

    @Test fun `blocked microphone`() = failure(Notice.MIC_SILENT) { it.audio = ShortArray(16_000) }

    @Test fun `nothing said`() = failure(Notice.NO_SPEECH) { it.answer = { Recognized(".", "en") } }

    @Test fun `stopped before any audio arrived`() = failure(Notice.NO_SPEECH) { it.audio = ShortArray(0) }

    @Test fun `no model`() = failure(Notice.MODEL_MISSING) { rig ->
        rig.warm = { throw ModelMissingException() }
        rig.answer = { throw ModelMissingException() }
    }

    @Test fun `engine failure`() = failure(Notice.FAILED) { it.answer = { error("boom") } }

    @Test fun `undeliverable text is reported and kept in history`() = dictation { rig ->
        rig.controller.toggle { Notice.COPIED }
        rig.controller.stop()
        runCurrent()
        assertEquals(listOf(Notice.COPIED), rig.notices)
        assertEquals(listOf("hello world"), rig.history)
        assertTrue(rig.idle)
    }

    @Test fun `cancel while recording`() = dictation { rig ->
        rig.controller.toggle(rig.target)
        rig.controller.cancel()
        runCurrent()
        assertTrue(rig.idle)
        assertEquals(0, rig.recognitions)
        assertEquals(emptyList<String>(), rig.delivered + rig.history)
    }

    @Test fun `cancel while transcribing, then dictate again at once`() = dictation { rig ->
        val slow = CompletableDeferred<Recognized>()
        rig.answer = { slow.await() }
        rig.controller.toggle(rig.target)
        rig.controller.stop()
        assertEquals(DictationState.Working, rig.controller.state.value)
        rig.controller.cancel()
        assertEquals(1, rig.aborts)
        rig.answer = { Recognized("second", "en") }
        rig.controller.toggle(rig.target)
        assertEquals("the old job must not end the new recording", DictationState.Recording(false), rig.controller.state.value)
        slow.complete(Recognized("first", "en"))
        runCurrent()
        assertTrue(rig.busy)
        rig.controller.stop()
        runCurrent()
        assertEquals(listOf("second"), rig.delivered)
        assertEquals(emptyList<Notice>(), rig.notices)
        assertTrue(rig.idle)
    }

    @Test fun `taps while transcribing are ignored`() = dictation { rig ->
        val slow = CompletableDeferred<Recognized>()
        rig.answer = { slow.await() }
        rig.controller.toggle(rig.target)
        rig.controller.stop()
        rig.controller.toggle(rig.target)
        assertEquals(DictationState.Working, rig.controller.state.value)
        slow.complete(Recognized("once", "en"))
        runCurrent()
        assertEquals(listOf("once"), rig.delivered)
    }

    @Test fun `text goes to the target of the start, not of the stop`() = dictation { rig ->
        val other = mutableListOf<String>()
        rig.controller.toggle(rig.target)
        rig.controller.toggle { other += it; null }
        runCurrent()
        assertEquals(listOf("hello world"), rig.delivered)
        assertEquals(emptyList<String>(), other)
    }

    @Test fun `recording for minutes does not hang or finish by itself`() = dictation { rig ->
        rig.controller.toggle(rig.target)
        advanceTimeBy(5 * 60_000)
        assertEquals(DictationState.Recording(false), rig.controller.state.value)
        rig.controller.stop()
        runCurrent()
        assertTrue(rig.idle)
    }

    // ---- gestures ----

    private fun gesture() = BubbleGesture(slop = 10f, cancelDistance = 100f).apply { down(0f, 0f) }

    @Test fun `tap and hold`() {
        assertEquals(Action.TOGGLE, gesture().up(Activation.HOLD_OR_TOGGLE))
        assertEquals(Action.TOGGLE, gesture().up(Activation.TOGGLE))
        assertEquals(Action.HINT_HOLD, gesture().up(Activation.PUSH_TO_TALK))
        val hold = gesture()
        assertEquals(Action.START_HOLD, hold.held(Activation.PUSH_TO_TALK, recording = false))
        assertEquals("small wobble", Action.NONE, hold.move(50f, 0f))
        assertEquals(Action.STOP, hold.up(Activation.PUSH_TO_TALK))
        assertEquals("tap only", Action.NONE, gesture().held(Activation.TOGGLE, recording = false))
        assertEquals("already recording", Action.NONE, gesture().held(Activation.HOLD_OR_TOGGLE, recording = true))
    }

    @Test fun `sliding away cancels a hold once`() {
        val hold = gesture().apply { held(Activation.HOLD_OR_TOGGLE, false) }
        assertEquals(Action.CANCEL, hold.move(0f, 101f))
        assertEquals(Action.NONE, hold.move(0f, 200f))
        assertEquals(Action.NONE, hold.up(Activation.HOLD_OR_TOGGLE))
    }

    @Test fun `dragging never dictates`() {
        val drag = gesture()
        assertEquals(Action.NONE, drag.move(5f, 5f))
        assertEquals(Action.DRAG_START, drag.move(20f, 0f))
        assertEquals("late hold timer", Action.NONE, drag.held(Activation.HOLD_OR_TOGGLE, false))
        assertEquals(Action.DRAG, drag.move(30f, 0f))
        assertEquals(Action.DROP, drag.up(Activation.HOLD_OR_TOGGLE))
        assertFalse(drag.isDragging)
    }

    @Test fun `an interrupted hold keeps what was said`() {
        val hold = gesture().apply { held(Activation.HOLD_OR_TOGGLE, false) }
        assertEquals(Action.STOP, hold.interrupted())
        assertEquals(Action.NONE, gesture().interrupted())
    }

    // ---- fields and levels ----

    @Test fun `secret fields`() {
        assertTrue(isSecret(0x81)); assertTrue(isSecret(0x91)); assertTrue(isSecret(0xe1)); assertTrue(isSecret(0x12))
        assertFalse(isSecret(0x01)); assertFalse(isSecret(0x21)); assertFalse(isSecret(0x02)); assertFalse(isSecret(0x03))
    }

    @Test fun `loudness runs from silence to shouting`() {
        assertEquals(0f, Recorder.loudness(ShortArray(512), 512), 0f)
        assertEquals(1f, Recorder.loudness(ShortArray(512) { 20_000 }, 512), 0f)
        assertTrue(Recorder.loudness(ShortArray(512) { 1_000 }, 512) in 0.4f..0.8f)
    }

    @Test fun `stopping after a pause needs no more work`() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(this)
        rig.controller.toggle(rig.target)
        advanceTimeBy(1_000)
        assertEquals("still speaking", 0, rig.recognitions)
        rig.quiet = 9_600
        advanceTimeBy(1_000)
        assertEquals("one look per pause", 1, rig.recognitions)
        rig.controller.stop()
        runCurrent()
        assertEquals(listOf("hello world"), rig.delivered)
        assertEquals(1, rig.recognitions)
    }

    @Test fun `Battery Saver does no work ahead`() = dictation { rig ->
        rig.saving = true
        rig.quiet = 9_600
        rig.controller.toggle(rig.target)
        advanceTimeBy(1_000)
        assertEquals(0, rig.recognitions)
        rig.controller.stop()
        runCurrent()
        assertEquals(listOf("hello world"), rig.delivered)
    }

    @Test fun `a pause is measured against the voice, not against silence`() {
        val meter = PauseMeter()
        repeat(30) { meter.add(0.2f, 512) }
        assertEquals("a noisy room before speaking is no pause", 0, meter.quiet)
        repeat(30) { meter.add(0.8f, 512) }
        repeat(20) { meter.add(0.2f, 512) }
        assertEquals(20 * 512, meter.quiet)
        meter.add(0.6f, 512)
        assertEquals("a softer word", 0, meter.quiet)
    }
}
