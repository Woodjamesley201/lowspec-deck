package dev.lowspecdeck.display

/**
 * Builds xdotool command lines for the input bridge. Every value is either an integer, a name checked
 * against a strict pattern, or single-quoted text, so nothing a user types can inject shell syntax.
 * The lines are consumed by `eval "xdotool $line"` in a guest shell loop (see [InputBridge]).
 */
object XdotoolCommands {
    private val KEY_NAME = Regex("[A-Za-z0-9_+]{1,40}")

    fun move(x: Int, y: Int) = "mousemove ${x.coerceAtLeast(0)} ${y.coerceAtLeast(0)}"
    fun click(button: Int, repeat: Int = 1): String { require(button in 1..5); return "click --repeat ${repeat.coerceIn(1, 3)} $button" }
    fun mouseDown(button: Int): String { require(button in 1..3); return "mousedown $button" }
    fun mouseUp(button: Int): String { require(button in 1..3); return "mouseup $button" }
    fun key(name: String): String { require(KEY_NAME.matches(name)) { "Invalid key name" }; return "key --clearmodifiers $name" }
    fun type(text: String): String? {
        val clean = text.filter { it >= ' ' && it != '\u007f' }.take(256)
        if (clean.isEmpty()) return null
        return "type --delay 12 -- " + quote(clean)
    }

    fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"
}
