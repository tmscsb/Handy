package app.handy

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.PowerManager
import android.util.Log
import app.handy.audio.Recorder
import app.handy.bench.Benchmark
import app.handy.core.History
import app.handy.core.SettingsStore
import app.handy.dictation.DictationController
import app.handy.dictation.DictationState
import app.handy.dictation.EngineControl
import app.handy.dictation.SystemFeedback
import app.handy.engine.SpeechEngine
import app.handy.models.ModelStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File

/** Everything the bubble and the settings screens share. */
class HandyApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var settings: SettingsStore private set
    lateinit var models: ModelStore private set
    lateinit var history: History private set
    lateinit var engine: SpeechEngine private set
    lateinit var dictation: DictationController private set
    lateinit var benchmark: Benchmark private set

    /** The bubble stays away until this time (epoch milliseconds). Opening the app brings it back. */
    val snoozedUntil = MutableStateFlow(0L)

    override fun onCreate() {
        super.onCreate()
        settings = SettingsStore(File(noBackupFilesDir, "settings.json"))
        models = ModelStore(this)
        if (models.find(settings.value.selectedModel)?.installed != true) {
            models.defaultModel?.let { id -> settings.update { it.copy(selectedModel = id) } }
        }
        history = History(this, File(noBackupFilesDir, "recordings"))
        engine = SpeechEngine(this, models, { settings.value }, scope)
        benchmark = Benchmark(engine)
        val recorder = Recorder()
        val feedback = SystemFeedback(this) { settings.value }
        dictation = DictationController(
            scope = scope,
            source = recorder,
            recognizer = engine,
            engine = object : EngineControl {
                override suspend fun warmUp() {
                    engine.warmUp()
                }

                override fun abort() = engine.abort()

                override fun setBusy(busy: Boolean) {
                    engine.busy = busy
                    // The recording isn't needed once a dictation is over.
                    if (!busy) {
                        recorder.clear()
                        // In case the dictation got in its way.
                        prepareGpu()
                    }
                }
            },
            settings = { settings.value },
            history = { text, language, audio, current -> scope.launch(Dispatchers.IO) { history.add(text, language, audio, current) } },
            feedback = feedback,
            isSaving = { getSystemService(PowerManager::class.java).isPowerSaveMode },
            hasMicPermission = { checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
        )
        scope.launch(Dispatchers.IO) {
            history.reload()
            history.prune(settings.value)
            feedback.prepare()
            // The first dictation shouldn't have to wait for these to be unpacked.
            runCatching { models.unpack() }.onFailure { Log.w("Handy", "Unpacking failed: ${it.message}") }
            settings.flow.map { it.selectedModel }.distinctUntilChanged().collect { prepareGpu() }
        }
    }

    /** Can be called at any time: does nothing if there is nothing to do. */
    fun prepareGpu() {
        scope.launch {
            if (!settings.value.gpu) return@launch
            // While the phone is locked, Android gives an app only the slowest cores.
            val inUse = getSystemService(PowerManager::class.java).isInteractive && !getSystemService(KeyguardManager::class.java).isKeyguardLocked
            if (!inUse) return@launch waitForUnlock()
            // Dictation runs into the same problem and reports it.
            runCatching { engine.prepareGpu() }.onFailure { Log.w("Handy", "GPU not prepared: ${it.message}") }
        }
    }

    private var waiting = false

    private fun waitForUnlock() {
        if (waiting) return
        waiting = true
        registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                unregisterReceiver(this)
                waiting = false
                prepareGpu()
            }
        }, IntentFilter(Intent.ACTION_USER_PRESENT).apply { addAction(Intent.ACTION_SCREEN_ON) }, RECEIVER_NOT_EXPORTED)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND && dictation.state.value == DictationState.Idle && !engine.busy) {
            scope.launch { engine.unload() }
        }
    }
}
