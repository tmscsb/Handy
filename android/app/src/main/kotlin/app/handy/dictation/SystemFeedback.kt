package app.handy.dictation

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.SoundPool
import app.handy.core.Settings
import app.handy.core.SoundTheme

/** Start and stop chimes, and pausing other apps' audio while the mic is open. */
class SystemFeedback(private val context: Context, private val settings: () -> Settings) : Feedback {
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var pool: SoundPool? = null
    private var theme = SoundTheme.OFF
    private var start = 0
    private var stop = 0

    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .build()
    private var holdsFocus = false

    /** Loads the chosen sounds ahead of time, so the first chime isn't late. */
    fun prepare() {
        val wanted = settings().soundTheme
        if (wanted == theme) return
        theme = wanted
        pool?.release()
        pool = null
        if (wanted == SoundTheme.OFF) return
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build()
        pool = SoundPool.Builder().setMaxStreams(2).setAudioAttributes(attributes).build().also {
            start = context.assets.openFd("sounds/${wanted.file}_start.wav").use { file -> it.load(file, 1) }
            stop = context.assets.openFd("sounds/${wanted.file}_stop.wav").use { file -> it.load(file, 1) }
        }
    }

    private fun play(sound: Int) {
        pool?.play(sound, 0.6f, 0.6f, 1, 0, 1f)
    }

    override fun started() {
        prepare()
        if (settings().muteWhileRecording) {
            holdsFocus = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        play(start)
    }

    override fun stopped() {
        release()
        play(stop)
    }

    override fun cancelled() = release()

    override fun failed() = release()

    private fun release() {
        if (holdsFocus) audio.abandonAudioFocusRequest(focus)
        holdsFocus = false
    }
}
