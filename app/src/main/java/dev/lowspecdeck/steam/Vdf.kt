package dev.lowspecdeck.steam

/**
 * Parser for Valve's KeyValues text format ("key" "value" pairs and nested "key" { ... } blocks), used by
 * appmanifest_*.acf files and by SteamCMD's app_info_print output. Duplicate keys: the last one wins.
 * Lenient on purpose: unknown or malformed trailing text is ignored rather than failing the whole parse.
 */
object Vdf {
    @Suppress("UNCHECKED_CAST")
    fun parse(text: String): Map<String, Any> {
        val tokens = tokenize(text)
        var i = 0
        fun block(): Map<String, Any> {
            val map = LinkedHashMap<String, Any>()
            while (i < tokens.size) {
                val t = tokens[i]
                if (t == Token.Close) { i++; return map }
                if (t !is Token.Str) { i++; continue }
                val key = t.value; i++
                if (i >= tokens.size) break
                when (val v = tokens[i]) {
                    is Token.Str -> { map[key] = v.value; i++ }
                    Token.Open -> { i++; map[key] = block() }
                    Token.Close -> { /* key without value; the close is handled by the loop */ }
                }
            }
            return map
        }
        return block()
    }

    /** First block that appears after a header such as "AppID : 440 ..." lines: starts at the first quoted key followed by '{'. */
    fun parseFirstBlock(text: String): Map<String, Any> {
        val tokens = tokenize(text)
        for (i in 0 until tokens.size - 1) {
            if (tokens[i] is Token.Str && tokens[i + 1] == Token.Open) {
                val start = text.indexOf("\"${(tokens[i] as Token.Str).value}\"")
                if (start >= 0) return parse(text.substring(start))
            }
        }
        return emptyMap()
    }

    @Suppress("UNCHECKED_CAST")
    fun path(map: Map<String, Any>, vararg keys: String): Any? {
        var cur: Any? = map
        for (k in keys) cur = (cur as? Map<String, Any>)?.get(k) ?: return null
        return cur
    }

    private sealed interface Token {
        data class Str(val value: String) : Token
        object Open : Token
        object Close : Token
    }

    private fun tokenize(s: String): List<Token> {
        val out = ArrayList<Token>()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '{' -> { out += Token.Open; i++ }
                c == '}' -> { out += Token.Close; i++ }
                c == '"' -> {
                    val sb = StringBuilder(); i++
                    while (i < s.length && s[i] != '"') {
                        if (s[i] == '\\' && i + 1 < s.length) {
                            when (val n = s[i + 1]) { 'n' -> sb.append('\n'); 't' -> sb.append('\t'); '\\' -> sb.append('\\'); '"' -> sb.append('"'); else -> sb.append('\\').append(n) }
                            i += 2
                        } else { sb.append(s[i]); i++ }
                    }
                    i++
                    out += Token.Str(sb.toString())
                }
                c == '/' && i + 1 < s.length && s[i + 1] == '/' -> { while (i < s.length && s[i] != '\n') i++ }
                else -> i++ // whitespace or stray text (e.g. SteamCMD log lines)
            }
        }
        return out
    }
}
