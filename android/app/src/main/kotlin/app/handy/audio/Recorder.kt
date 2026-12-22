package app.handy.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import app.handy.core.SAMPLE_RATE
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.log10
import kotlin.math.sqrt

/** Where dictation audio comes from; tests replace it. */
interface AudioSource {
    val level: StateFlow<Float>
    val size: Int

    /** Throws if the microphone can't be opened. */
    fun start()
    fun stop()
    fun samples(from: Int): ShortArray

    /** How many samples ago the last loud sound was. */
    val quiet: Int get() = 0
}

/** Measures pauses against how loud the speaker is, not against silence: rooms differ. */
class PauseMeter {
    private var peak = 0f

    @Volatile var quiet = 0
        private set

    fun add(level: Float, samples: Int) {
        peak = maxOf(level, peak - FADE)
        quiet = if (level > peak - DROP) 0 else quiet + samples
    }

    private companion object {
        /** About 14 dB below the voice, on the scale of [Recorder.loudness]. */
        const val DROP = 0.3f
        const val FADE = 0.002f
    }
}

/** 16 kHz mono microphone capture into memory. Audio never touches the disk here. */
class Recorder : AudioSource {
    private val levelState = MutableStateFlow(0f)
    override val level: StateFlow<Float> = levelState.asStateFlow()

    private var buffer = ShortArray(0)

    @Volatile override var size = 0
        private set

    @Volatile private var meter = PauseMeter()
    override val quiet: Int get() = meter.quiet

    @Volatile private var running = false
    private var worker: Thread? = null
    private var lastFrame = CountDownLatch(0)

    @SuppressLint("MissingPermission") // The controller checks before starting.
    override fun start() {
        check(!running)
        // The previous recording may still be letting go of the microphone.
        worker?.join(500)
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minimum, SAMPLE_RATE),
        )
        try {
            check(record.state == AudioRecord.STATE_INITIALIZED) { "Microphone unavailable" }
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone in use" }
        } catch (e: IllegalStateException) {
            record.release()
            throw e
        }
        synchronized(this) {
            buffer = ShortArray(30 * SAMPLE_RATE)
            size = 0
        }
        running = true
        meter = PauseMeter()
        val done = CountDownLatch(1).also { lastFrame = it }
        worker = Thread({ capture(record, done) }, "handy-mic").apply { start() }
    }

    private fun capture(record: AudioRecord, done: CountDownLatch) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val frame = ShortArray(FRAME)
        try {
            while (running) {
                val n = record.read(frame, 0, frame.size)
                if (n <= 0) break
                append(frame, n)
                val level = loudness(frame, n)
                meter.add(level, n)
                levelState.value = level
            }
        } finally {
            done.countDown()
            record.stop()
            record.release()
            levelState.value = 0f
        }
    }

    @Synchronized
    private fun append(frame: ShortArray, n: Int) {
        if (size + n > MAX_SECONDS * SAMPLE_RATE) return
        if (size + n > buffer.size) buffer = buffer.copyOf(buffer.size * 2)
        frame.copyInto(buffer, size, 0, n)
        size += n
    }

    override fun stop() {
        running = false
        // Only for the last bit of audio. Closing the microphone takes longer and needs no waiting.
        lastFrame.await(500, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    override fun samples(from: Int): ShortArray = buffer.copyOfRange(from.coerceAtMost(size), size)

    /** Forgets the recording. */
    @Synchronized
    fun clear() {
        buffer = ShortArray(0)
        size = 0
    }

    companion object {
        private const val FRAME = 512
        const val MAX_SECONDS = 20 * 60

        /** 0 for a quiet room to 1 for close, loud speech. */
        fun loudness(frame: ShortArray, n: Int): Float {
            var sum = 0.0
            for (i in 0 until n) sum += frame[i].toDouble() * frame[i]
            val decibels = 20 * log10(sqrt(sum / n) / 32768 + 1e-9)
            return ((decibels + 55) / 47).coerceIn(0.0, 1.0).toFloat()
        }
    }
}
