package app.handy.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable enum class Activation { @SerialName("hold_or_toggle") HOLD_OR_TOGGLE, @SerialName("push_to_talk") PUSH_TO_TALK, @SerialName("toggle") TOGGLE }

@Serializable enum class BubbleMode { @SerialName("text_field") TEXT_FIELD, @SerialName("keyboard") KEYBOARD, @SerialName("always") ALWAYS, @SerialName("never") NEVER }

@Serializable enum class InsertMethod { @SerialName("auto") AUTO, @SerialName("paste") PASTE, @SerialName("none") NONE }

@Serializable enum class SoundTheme(val file: String) { @SerialName("off") OFF(""), @SerialName("marimba") MARIMBA("marimba"), @SerialName("pop") POP("pop") }

@Serializable enum class ThemeMode { @SerialName("system") SYSTEM, @SerialName("light") LIGHT, @SerialName("dark") DARK }

@Serializable
enum class UnloadTimeout(val millis: Long?) {
    @SerialName("immediately") IMMEDIATELY(0),
    @SerialName("min2") MIN2(120_000),
    @SerialName("min5") MIN5(300_000),
    @SerialName("min15") MIN15(900_000),
    @SerialName("never") NEVER(null),
}

@Serializable
enum class Retention(val seconds: Long?) {
    /** Nothing is ever written to disk. */
    @SerialName("off") OFF(null),
    @SerialName("preserve_limit") LIMIT(null),
    @SerialName("days3") DAYS3(3 * 86_400L),
    @SerialName("weeks2") WEEKS2(14 * 86_400L),
    @SerialName("months3") MONTHS3(90 * 86_400L),
    @SerialName("never") FOREVER(null),
}

/** Names and defaults follow desktop Handy where a setting exists on both. */
@Serializable
data class Settings(
    @SerialName("onboarding_completed") val onboardingCompleted: Boolean = false,
    @SerialName("shortcut_activation") val activation: Activation = Activation.HOLD_OR_TOGGLE,
    @SerialName("bubble_mode") val bubbleMode: BubbleMode = BubbleMode.TEXT_FIELD,
    @SerialName("bubble_on_right") val bubbleOnRight: Boolean = true,
    /** Height on screen, 0 (top) to 1 (bottom). */
    @SerialName("bubble_height") val bubbleHeight: Float = 0.45f,
    @SerialName("haptics") val haptics: Boolean = true,
    @SerialName("sound_theme") val soundTheme: SoundTheme = SoundTheme.OFF,
    @SerialName("mute_while_recording") val muteWhileRecording: Boolean = false,
    @SerialName("selected_model") val selectedModel: String = "",
    @SerialName("preferred_languages") val preferredLanguages: List<String> = emptyList(),
    @SerialName("translate_to_english") val translateToEnglish: Boolean = false,
    @SerialName("custom_words") val customWords: List<String> = emptyList(),
    @SerialName("word_correction_threshold") val wordCorrectionThreshold: Double = 0.18,
    @SerialName("filler_word_removal_enabled") val fillerWordRemoval: Boolean = true,
    @SerialName("vad_enabled") val vad: Boolean = true,
    @SerialName("use_gpu") val gpu: Boolean = true,
    @SerialName("insert_method") val insertMethod: InsertMethod = InsertMethod.AUTO,
    @SerialName("copy_to_clipboard") val copyToClipboard: Boolean = false,
    @SerialName("smart_spacing") val smartSpacing: Boolean = true,
    @SerialName("append_trailing_space") val trailingSpace: Boolean = false,
    @SerialName("auto_submit") val autoSubmit: Boolean = false,
    @SerialName("model_unload_timeout") val unloadTimeout: UnloadTimeout = UnloadTimeout.MIN5,
    @SerialName("history_limit") val historyLimit: Int = 20,
    @SerialName("recording_retention_period") val retention: Retention = Retention.LIMIT,
    @SerialName("keep_audio") val keepAudio: Boolean = false,
    @SerialName("theme") val theme: ThemeMode = ThemeMode.SYSTEM,
)

class SettingsStore(private val file: File) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
        prettyPrint = true
    }
    private val state = MutableStateFlow(load())
    val flow: StateFlow<Settings> = state.asStateFlow()
    val value: Settings get() = state.value

    private fun load(): Settings {
        if (!file.exists()) return Settings()
        return runCatching { json.decodeFromString<Settings>(file.readText()) }.getOrElse {
            // Unreadable: keep it aside and start over rather than crash on every launch.
            file.renameTo(File(file.path + ".bak"))
            Settings()
        }
    }

    @Synchronized
    fun update(change: (Settings) -> Settings) {
        val next = change(state.value)
        if (next == state.value) return
        val temp = File(file.path + ".tmp")
        temp.writeText(json.encodeToString(Settings.serializer(), next))
        temp.renameTo(file)
        state.value = next
    }
}
