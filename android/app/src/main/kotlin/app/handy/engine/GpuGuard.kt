package app.handy.engine

import java.io.File

/**
 * Remembers whether this phone's GPU can be trusted. A bad driver can take the whole app down, which
 * nothing in the app can catch. So each risky step is written down first and crossed out afterwards.
 * If one is still there at the next start and the app [crashed], the GPU gets a strike.
 *
 * Also remembers for which models the GPU is worth it, so that is measured only once. [system] names
 * the Android version, because an update can bring a different driver.
 */
class GpuGuard(dir: File, private val system: String, crashed: () -> Boolean) {
    private val strikesFile = File(dir, "gpu-strikes")
    private val speedFile = File(dir, "gpu-speed")
    private var strikes = 0

    init {
        val saved = runCatching { strikesFile.readText() }.getOrDefault("")
        strikes = saved.removeSuffix(BUSY).toIntOrNull() ?: 0
        if (saved.endsWith(BUSY)) {
            if (crashed()) strikes++
            write()
        }
    }

    /** Two, because a single crash can have another cause. */
    val blocked: Boolean get() = strikes >= LIMIT

    internal inline fun <T> watch(step: () -> T): T {
        write(busy = true)
        return try {
            step()
        } finally {
            write()
        }
    }

    /** A dictation worked, so earlier strikes don't count. */
    fun trust() = set(0)

    /** Wrong text or an error: no second chance until the user asks for one. */
    fun block() = set(LIMIT)

    /** Whether the GPU was worth it for this model, or null if that hasn't been measured. */
    fun worthIt(model: String): Boolean? = speeds()[model]

    fun remember(model: String, worthIt: Boolean) {
        val all = speeds() + (model to worthIt)
        speedFile.writeText((listOf(system) + all.map { (name, good) -> "$good $name" }).joinToString("\n"))
    }

    fun forgetSpeeds() {
        speedFile.delete()
    }

    private fun speeds(): Map<String, Boolean> {
        val lines = runCatching { speedFile.readLines() }.getOrDefault(emptyList())
        if (lines.firstOrNull() != system) return emptyMap()
        return lines.drop(1).associate { it.substringAfter(' ') to it.startsWith("true") }
    }

    private fun set(count: Int) {
        if (count == strikes) return
        strikes = count
        write()
    }

    internal fun write(busy: Boolean = false) {
        if (strikes == 0 && !busy) strikesFile.delete() else strikesFile.writeText("$strikes${if (busy) BUSY else ""}")
    }

    private companion object {
        const val LIMIT = 2
        const val BUSY = " busy"
    }
}

enum class GpuState {
    /** The engine hasn't started yet. */
    UNKNOWN,

    /** No GPU the engine can use. */
    MISSING,
    READY,

    /** Works, but the processor is faster with the selected model. */
    SLOW,

    /** Crashed, failed or produced wrong text. */
    FAILED,

    /** Gets another chance when the app next starts. */
    LATER,
}
