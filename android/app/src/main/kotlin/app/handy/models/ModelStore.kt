package app.handy.models

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

@Serializable
data class CatalogModel(
    val id: String,
    val name: String,
    val description: String = "",
    val license: String = "",
    val languages: List<String> = emptyList(),
    val translate: Boolean = false,
    val quant: String,
    val filename: String,
    val size: Long,
    val sha256: String,
    val url: String,
    val bundled: Boolean,
)

@Serializable
private data class CatalogFile(val engine: String, val default: String? = null, val models: List<CatalogModel>, val helpers: List<CatalogModel>)

private val JSON = Json { ignoreUnknownKeys = true }

/** A row on the Models screen. [catalog] is null for a file the user brought that Handy doesn't know. */
data class SpeechModel(val id: String, val name: String, val size: Long, val installed: Boolean, val catalog: CatalogModel?) {
    val bundled: Boolean get() = catalog?.bundled == true
}

sealed interface ImportResult {
    data class Added(val id: String, val name: String) : ImportResult
    data object NotAModel : ImportResult
    data object NoSpace : ImportResult
    data object Unreadable : ImportResult
}

/**
 * Speech models on this phone. The app has no network access: models are either packed in the APK
 * or picked by the user from a file, and known ones are checked against the catalog's SHA-256.
 */
class ModelStore(private val context: Context) {
    private val dir = File(context.noBackupFilesDir, "models").apply { mkdirs() }
    private val catalog: CatalogFile =
        context.assets.open("models.json").use { JSON.decodeFromString(it.readBytes().decodeToString()) }

    val defaultModel: String? get() = catalog.default

    private val state = MutableStateFlow<List<SpeechModel>>(emptyList())
    val models: StateFlow<List<SpeechModel>> = state.asStateFlow()

    private val progressState = MutableStateFlow<Float?>(null)

    /** 0 to 1 while a file is being imported. */
    val importProgress: StateFlow<Float?> = progressState.asStateFlow()

    init {
        // Left over from an import that was cut off.
        dir.listFiles { file -> file.name.endsWith(PART) }?.forEach(File::delete)
        refresh()
    }

    fun refresh() {
        val known = catalog.models.map { model ->
            SpeechModel(model.id, model.name, model.size, model.bundled || target(model).length() == model.size, model)
        }
        val custom = dir.listFiles { file -> file.name.startsWith(CUSTOM) && !file.name.endsWith(PART) }.orEmpty().sorted().map { file ->
            SpeechModel(file.name, file.name.removePrefix(CUSTOM).removeSuffix(".gguf"), file.length(), true, null)
        }
        state.value = known + custom
    }

    fun find(id: String): SpeechModel? = state.value.find { it.id == id }

    private fun target(model: CatalogModel) = File(dir, model.filename)

    /** The model's file, unpacking it from the APK the first time. Null if it isn't installed. */
    fun fileOf(id: String): File? {
        val model = find(id)?.takeIf(SpeechModel::installed) ?: return null
        return model.catalog?.let(::ensure) ?: File(dir, model.id)
    }

    /** Gets everything that comes with the app ready to load. */
    fun unpack() {
        catalog.helpers.forEach(::ensure)
        catalog.models.filter(CatalogModel::bundled).forEach(::ensure)
    }

    fun helper(id: String): File = ensure(catalog.helpers.first { it.id == id })

    @Synchronized
    private fun ensure(model: CatalogModel): File {
        val file = target(model)
        if (file.length() == model.size) return file
        val part = File(file.path + PART)
        context.assets.open("models/${model.filename}").use { input -> part.outputStream().use { input.copyTo(it, BUFFER) } }
        if (!part.renameTo(file)) throw IOException("Could not store ${model.filename}")
        return file
    }

    /** Copies a model file in. [isSpeechModel] is asked about files the catalog doesn't know. */
    suspend fun import(uri: Uri, isSpeechModel: suspend (File) -> Boolean): ImportResult = withContext(Dispatchers.IO) {
        var name = "model.gguf"
        var size = -1L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                name = c.getString(0) ?: name
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        if (size > dir.usableSpace - SPARE_BYTES) return@withContext ImportResult.NoSpace
        val input = runCatching { context.contentResolver.openInputStream(uri) }.getOrNull() ?: return@withContext ImportResult.Unreadable
        val part = File(dir, "import$PART")
        try {
            progressState.value = 0f
            val digest = input.use { copy(it, part, size) } ?: return@withContext ImportResult.NotAModel
            val known = catalog.models.find { it.sha256 == digest }
            if (known == null && !isSpeechModel(part)) return@withContext ImportResult.NotAModel
            val file = known?.let(::target) ?: File(dir, CUSTOM + safeName(name))
            if (!part.renameTo(file)) return@withContext ImportResult.Unreadable
            refresh()
            ImportResult.Added(known?.id ?: file.name, find(known?.id ?: file.name)!!.name)
        } catch (_: IOException) {
            ImportResult.Unreadable
        } finally {
            part.delete()
            progressState.value = null
        }
    }

    /** Returns the SHA-256, or null as soon as it's clear this isn't a GGUF file. */
    private suspend fun copy(input: InputStream, to: File, size: Long): String? {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER)
        var total = 0L
        to.outputStream().use { output ->
            while (true) {
                coroutineContext.ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                if (total == 0L && !isGguf(buffer, n)) return null
                digest.update(buffer, 0, n)
                output.write(buffer, 0, n)
                total += n
                if (size > 0) progressState.value = (total.toFloat() / size).coerceAtMost(1f)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }.takeIf { total > 0 }
    }

    /** Unload the model first. Bundled ones are part of the app and stay. */
    fun delete(id: String) {
        val model = find(id) ?: return
        if (model.bundled) return
        (model.catalog?.let(::target) ?: File(dir, model.id)).delete()
        refresh()
    }

    companion object {
        private const val PART = ".part"
        private const val CUSTOM = "custom-"
        private const val BUFFER = 1 shl 20
        private const val SPARE_BYTES = 200L shl 20

        fun isGguf(head: ByteArray, n: Int) = n >= 4 && String(head, 0, 4, Charsets.ISO_8859_1) == "GGUF"

        /** A file name can come from any app, so it must not be able to leave the models folder. */
        fun safeName(name: String): String {
            val base = name.removeSuffix(".gguf").replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").trim('.', ' ').take(80)
            return base.ifEmpty { "model" } + ".gguf"
        }
    }
}
