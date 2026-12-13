package dev.lowspecdeck.steam

/** What SteamCMD's console text says it is waiting for or has finished. Detection is by text and therefore heuristic. */
enum class SteamCmdSignal { PROMPT, GUARD_CODE, TWO_FACTOR_CODE, MOBILE_CONFIRM, PASSWORD, LOGIN_OK, LOGIN_FAILED }

/**
 * Recognizes SteamCMD console text. The phrases below are the ones SteamCMD has printed in the versions the
 * author has seen documented (Valve developer wiki, community reports); Valve can change them at any time, so
 * the UI always shows the raw console and lets the user type any line, and nothing here is relied on for security.
 */
object SteamCmdProtocol {
    private val FAIL_MARKERS = listOf(
        "invalid password", "login failure", "account logon denied", "rate limit exceeded",
        "invalid login auth code", "two-factor code mismatch", "failed login with result code", "no connection",
        "account not found", "ratelimitexceeded", "expired",
    )

    /** [text] is everything printed since the last command was sent. The most specific, latest-relevant signal wins. */
    fun classify(text: String): SteamCmdSignal? {
        val t = text.lowercase()
        val trimmed = t.trimEnd()
        if (FAIL_MARKERS.any { it in t } && !t.contains("logged in ok")) return SteamCmdSignal.LOGIN_FAILED
        if (t.contains("logged in ok") || t.contains("waiting for user info...ok")) {
            return SteamCmdSignal.LOGIN_OK
        }
        if (trimmed.endsWith("two-factor code:")) return SteamCmdSignal.TWO_FACTOR_CODE
        if (trimmed.endsWith("steam guard code:")) return SteamCmdSignal.GUARD_CODE
        if (trimmed.endsWith("password:")) return SteamCmdSignal.PASSWORD
        if (t.contains("confirm the login in the steam mobile app") || t.contains("approve this sign in")) return SteamCmdSignal.MOBILE_CONFIRM
        if (trimmed.endsWith("steam>")) return SteamCmdSignal.PROMPT
        return null
    }

    private val USER = Regex("[A-Za-z0-9_.@-]{2,64}")
    private val GUARD = Regex("[A-Za-z0-9]{5,8}")
    private val APP_ID = Regex("[0-9]{1,10}")

    fun validUser(u: String) = USER.matches(u)
    fun validGuardCode(c: String) = GUARD.matches(c.trim())
    fun validAppId(id: String) = APP_ID.matches(id)

    /** Passwords may contain any printable character, but never a line break or control character (stdin is line based). */
    fun validPassword(p: String) = p.isNotEmpty() && p.length <= 256 && p.none { it < ' ' || it == '\u007f' }

    fun loginLine(user: String, password: String?): String {
        require(validUser(user)) { "Invalid user name" }
        if (password == null) return "login $user"
        require(validPassword(password)) { "Invalid password characters" }
        return "login $user $password"
    }

    fun guardLine(code: String): String { require(validGuardCode(code)); return "set_steam_guard_code ${code.trim().uppercase()}" }

    /** Installs into a per-app directory of the guest, given as a Windows path because steamcmd.exe is a Windows program. */
    fun installLines(appId: String, guestGamesDir: String): List<String> {
        require(validAppId(appId))
        val winDir = "Z:" + "$guestGamesDir/$appId".replace('/', '\\')
        return listOf("force_install_dir $winDir", "app_update $appId validate")
    }

    fun infoLine(appId: String): String { require(validAppId(appId)); return "app_info_print $appId" }
}
