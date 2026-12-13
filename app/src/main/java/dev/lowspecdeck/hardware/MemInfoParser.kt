package dev.lowspecdeck.hardware

/** Values from /proc/meminfo converted to bytes. Missing keys stay null. */
data class ParsedMemInfo(
    val memTotalBytes: Long?,
    val memAvailableBytes: Long?,
    val swapTotalBytes: Long?,
    val swapFreeBytes: Long?,
)

object MemInfoParser {
    fun parse(text: String): ParsedMemInfo {
        val kb = HashMap<String, Long>()
        for (line in text.lineSequence()) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val key = line.substring(0, idx).trim()
            val number = line.substring(idx + 1).trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull() ?: continue
            kb[key] = number
        }
        fun bytes(key: String) = kb[key]?.let { it * 1024L }
        return ParsedMemInfo(bytes("MemTotal"), bytes("MemAvailable"), bytes("SwapTotal"), bytes("SwapFree"))
    }
}
