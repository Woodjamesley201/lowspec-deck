package dev.lowspecdeck.runtime

/**
 * Splits streamed text into lines. Both `\n` and a lone `\r` end a line (console programs such as
 * SteamCMD redraw progress with `\r`); `\r\n` counts once and empty lines are dropped.
 * Text after the last terminator stays buffered until [flush], which is how prompts without a newline are seen.
 */
class LineSplitter {
    private val pending = StringBuilder()

    fun feed(text: String): List<String> {
        val out = ArrayList<String>()
        for (ch in text) {
            if (ch == '\n' || ch == '\r') {
                if (pending.isNotEmpty()) { out += pending.toString(); pending.setLength(0) }
            } else pending.append(ch)
        }
        return out
    }

    /** Text received after the last line terminator, without consuming it. */
    fun partial(): String = pending.toString()

    fun flush(): String? = if (pending.isEmpty()) null else pending.toString().also { pending.setLength(0) }
}
