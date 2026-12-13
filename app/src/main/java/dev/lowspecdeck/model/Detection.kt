package dev.lowspecdeck.model

/**
 * How a piece of information was obtained. The four values are deliberately kept apart so the
 * UI and the config generator never present a guess as a measurement.
 */
enum class Provenance {
    /** Read directly from an Android API, /proc, /sys or the EGL/GLES driver on this device. */
    DETECTED,

    /** Derived by rules from detected data (for example SoC vendor guessed from a board name). */
    INFERRED,

    /** Chosen by the user (global setting or per-game override). */
    USER_CONFIGURED,

    /** Proven by actually exercising the capability (for example a test launch). Never set in Phase 1. */
    RUNTIME_VERIFIED,
}

/** Result of trying to learn one fact about the device. Failure is data, not an exception. */
sealed interface Detection<out T> {
    data class Available<out T>(
        val value: T,
        val provenance: Provenance,
        /** Human-readable origin, e.g. "/proc/meminfo" or "ActivityManager.getMemoryInfo". */
        val source: String,
    ) : Detection<T>

    data class Unavailable(val reason: String) : Detection<Nothing>
}

val <T> Detection<T>.valueOrNull: T?
    get() = (this as? Detection.Available<T>)?.value

/** Outcome of a raw read performed by a [dev.lowspecdeck.hardware.HardwareSource]. */
sealed interface ReadResult<out T> {
    data class Ok<out T>(val value: T) : ReadResult<T>
    data class Failed(val reason: String) : ReadResult<Nothing>
}

/** Dotted numeric version such as "0.4.4", "v0.4.4" or "FEX-2612.1". */
data class ComponentVersion(val raw: String, val parts: List<Int>) : Comparable<ComponentVersion> {
    override fun compareTo(other: ComponentVersion): Int {
        val n = maxOf(parts.size, other.parts.size)
        for (i in 0 until n) {
            val c = parts.getOrElse(i) { 0 }.compareTo(other.parts.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        return 0
    }

    override fun toString(): String = raw

    companion object {
        private val NUMERIC = Regex("""\d+(?:\.\d+)*""")

        fun parse(text: String): ComponentVersion? {
            val match = NUMERIC.find(text) ?: return null
            val parts = match.value.split('.').map { it.toIntOrNull() ?: return null }
            return ComponentVersion(text.trim(), parts)
        }
    }
}
