package dev.lowspecdeck.steam

import dev.lowspecdeck.runtime.ProotCommand
import dev.lowspecdeck.runtime.ProotProcessManager
import dev.lowspecdeck.runtime.ProotSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class SteamCmdStatus { STOPPED, STARTING, READY, LOGGING_IN, NEEDS_GUARD_CODE, NEEDS_MOBILE_CONFIRM, LOGGED_IN, LOGIN_FAILED, BUSY }

data class SteamCmdUi(
    val status: SteamCmdStatus = SteamCmdStatus.STOPPED,
    val user: String? = null,
    val console: List<String> = emptyList(),
    val lastSignal: SteamCmdSignal? = null,
)

/**
 * One interactive Windows steamcmd.exe running under Wine and Box64. Commands go to its stdin and the console
 * is parsed only to show helpful state; the user can always type any line. The password is written to stdin once
 * and never stored, logged or echoed by this app. SteamCMD itself caches a login token (not the password) in its
 * own directory so later `login <user>` calls can work without it; that file belongs to Valve's software.
 */
class SteamCmdSession(
    private val manager: ProotProcessManager,
    private val scope: CoroutineScope,
    private val command: () -> ProotCommand,
) {
    private val _ui = MutableStateFlow(SteamCmdUi())
    val ui: StateFlow<SteamCmdUi> = _ui.asStateFlow()

    private var session: ProotSession? = null
    private var jobs = emptyList<Job>()
    private val sinceLastSend = StringBuilder()
    private val sendLock = Any()

    val isRunning: Boolean get() = session?.isAlive == true

    fun start() {
        if (isRunning) return
        _ui.update { SteamCmdUi(status = SteamCmdStatus.STARTING, console = listOf("Starting SteamCMD (first start downloads Steam's own updates; this can take minutes)...")) }
        val s = try { manager.start(command(), "steamcmd") } catch (e: Exception) {
            _ui.update { it.copy(status = SteamCmdStatus.STOPPED, console = it.console + "Could not start: ${e.message}") }; return
        }
        session = s
        jobs = listOf(
            scope.launch { s.output.collect { line -> _ui.update { it.copy(console = (it.console + line).takeLast(CONSOLE_LINES)) } } },
            scope.launch {
                s.chunks.collect { chunk ->
                    val text = synchronized(sendLock) { sinceLastSend.append(chunk); if (sinceLastSend.length > 4000) sinceLastSend.delete(0, sinceLastSend.length - 4000); sinceLastSend.toString() }
                    SteamCmdProtocol.classify(text)?.let(::onSignal)
                }
            },
            scope.launch {
                s.awaitExit()
                _ui.update { it.copy(status = SteamCmdStatus.STOPPED, console = it.console + "SteamCMD exited.") }
            },
        )
    }

    private fun onSignal(sig: SteamCmdSignal) = _ui.update { cur ->
        val next = when (sig) {
            SteamCmdSignal.PROMPT -> if (cur.status == SteamCmdStatus.STARTING || cur.status == SteamCmdStatus.BUSY) {
                if (cur.user != null && cur.status == SteamCmdStatus.BUSY) SteamCmdStatus.LOGGED_IN else SteamCmdStatus.READY
            } else cur.status
            SteamCmdSignal.GUARD_CODE, SteamCmdSignal.TWO_FACTOR_CODE -> SteamCmdStatus.NEEDS_GUARD_CODE
            SteamCmdSignal.MOBILE_CONFIRM -> SteamCmdStatus.NEEDS_MOBILE_CONFIRM
            SteamCmdSignal.PASSWORD -> SteamCmdStatus.LOGIN_FAILED // we always send the password inline; a password prompt means it was not accepted
            SteamCmdSignal.LOGIN_OK -> SteamCmdStatus.LOGGED_IN
            SteamCmdSignal.LOGIN_FAILED -> SteamCmdStatus.LOGIN_FAILED
        }
        cur.copy(status = next, lastSignal = sig)
    }

    private fun send(line: String, display: String = line): Boolean {
        val s = session ?: return false
        synchronized(sendLock) { sinceLastSend.setLength(0) }
        _ui.update { it.copy(console = (it.console + "> $display").takeLast(CONSOLE_LINES)) }
        return s.writeLine(line)
    }

    /** Suspends until SteamCMD shows its prompt (or is already signed in). False on timeout or if it stopped. */
    suspend fun awaitReady(timeoutMs: Long): Boolean {
        val r = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            ui.first { it.status == SteamCmdStatus.STOPPED && !isRunning || it.status == SteamCmdStatus.READY || it.status == SteamCmdStatus.LOGGED_IN || it.status == SteamCmdStatus.LOGIN_FAILED || it.status == SteamCmdStatus.NEEDS_GUARD_CODE }
        }
        return r != null && r.status != SteamCmdStatus.STOPPED
    }

    fun login(user: String, password: String?) {
        val line = SteamCmdProtocol.loginLine(user, password)
        _ui.update { it.copy(status = SteamCmdStatus.LOGGING_IN, user = user) }
        send(line, display = "login $user ${if (password != null) "********" else "(cached credentials)"}")
    }

    fun submitGuardCode(code: String) {
        val line = SteamCmdProtocol.guardLine(code)
        _ui.update { it.copy(status = SteamCmdStatus.LOGGING_IN) }
        send(line, display = "set_steam_guard_code *****")
    }

    fun installApp(appId: String, gamesGuestDir: String) {
        _ui.update { it.copy(status = SteamCmdStatus.BUSY) }
        SteamCmdProtocol.installLines(appId, gamesGuestDir).forEach { send(it) }
    }

    fun requestAppInfo(appId: String) { send(SteamCmdProtocol.infoLine(appId)) }

    /** Free-form line from the user's console box. Anything the user types is their responsibility. */
    fun raw(line: String) { if (line.none { it < ' ' }) send(line) }

    /**
     * Sends app_info_print and returns what SteamCMD printed, once output has been quiet for 1.5 s. The console
     * view is capped, so this collects lines itself. Returns null if SteamCMD is not running.
     */
    suspend fun captureAppInfo(appId: String, timeoutMs: Long = 90_000): String? {
        val s = session ?: return null
        val lines = java.util.Collections.synchronizedList(ArrayList<String>())
        val job = scope.launch { s.output.collect { lines += it } }
        try {
            val skip = s.output.replayCache.size
            send(SteamCmdProtocol.infoLine(appId))
            var last = -1; var quiet = 0; var waited = 0L
            while (waited < timeoutMs) {
                kotlinx.coroutines.delay(500); waited += 500
                if (lines.size > skip && lines.size == last) { if (++quiet >= 3) break } else { quiet = 0; last = lines.size }
            }
            return synchronized(lines) { lines.drop(skip).joinToString("\n") }
        } finally { job.cancel() }
    }

    suspend fun stop() {
        send("quit")
        session?.stop(3000)
        jobs.forEach { it.cancel() }
        session = null
        _ui.update { it.copy(status = SteamCmdStatus.STOPPED) }
    }

    companion object { const val CONSOLE_LINES = 400 }
}
