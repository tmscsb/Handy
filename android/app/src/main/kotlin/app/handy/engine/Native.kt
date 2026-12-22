package app.handy.engine

/** [status] is a transcribe_status from transcribe.h. */
class EngineException(val status: Int, message: String) : Exception(message)

/** JNI surface of handy_jni.cpp. Strings are UTF-8 bytes. Nothing here is thread-safe except [asrSetAbort]. */
internal object Native {
    init {
        System.loadLibrary("handy_jni")
    }

    external fun init(libDir: ByteArray, allowGpu: Boolean): Int
    external fun hasGpu(): Boolean
    external fun probe(path: ByteArray): Array<ByteArray>

    external fun allowedCores(): Long
    external fun useCores(mask: Long): Boolean

    external fun asrLoad(path: ByteArray, threads: Int, gpu: Boolean): Long
    external fun asrInfo(handle: Long): Array<ByteArray>
    external fun asrRun(
        handle: Long, samples: ShortArray, from: Int, to: Int, language: ByteArray?, translate: Boolean, vocabulary: Array<ByteArray>?,
    ): Array<ByteArray>
    external fun asrSetAbort(handle: Long, abort: Boolean)
    external fun asrFree(handle: Long)

    external fun vadLoad(path: ByteArray, threads: Int): Long
    external fun vadRun(
        handle: Long, samples: ShortArray, from: Int, to: Int, threshold: Float, minSilenceMs: Int, padMs: Int, maxSpeechMs: Int,
    ): IntArray
    external fun vadFree(handle: Long)

    external fun langIdLoad(path: ByteArray, threads: Int, gpu: Boolean): Long
    external fun langIdRun(handle: Long, samples: ShortArray, from: Int, to: Int, allowed: Array<ByteArray>): ByteArray
    external fun langIdFree(handle: Long)
}

/** What a model file says about itself. */
data class ModelTraits(
    val isSpeechToText: Boolean,
    val architecture: String,
    val translates: Boolean,
    val takesVocabulary: Boolean,
    val detectsLanguage: Boolean,
    val languages: List<String>,
) {
    /** Parakeet hears the language itself and has no way to be told. */
    val takesLanguageHint: Boolean get() = architecture != "parakeet" && languages.size > 1

    companion object {
        private const val ROLE_ASR = 1

        internal fun parse(raw: Array<ByteArray>): ModelTraits {
            val fields = raw.map { it.decodeToString() }
            return ModelTraits(
                isSpeechToText = fields[0].toInt() and ROLE_ASR != 0,
                architecture = fields[1],
                translates = fields[2] == "1",
                takesVocabulary = fields[3] == "1",
                detectsLanguage = fields[4] == "1",
                languages = fields.drop(5),
            )
        }
    }
}
