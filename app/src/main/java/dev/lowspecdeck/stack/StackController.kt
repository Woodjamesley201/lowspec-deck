package dev.lowspecdeck.stack

import android.util.Log
import dev.lowspecdeck.config.DeviceClassifier
import dev.lowspecdeck.config.LowSpecConfigGenerator
import dev.lowspecdeck.display.DisplayServer
import dev.lowspecdeck.model.BackendVersions
import dev.lowspecdeck.model.ComponentVersion
import dev.lowspecdeck.model.ConfigRequest
import dev.lowspecdeck.model.PerformancePreset
import dev.lowspecdeck.runtime.InstallProgress
import dev.lowspecdeck.runtime.ProotSession
import dev.lowspecdeck.runtime.RuntimeController
import dev.lowspecdeck.runtime.RuntimePhase
import dev.lowspecdeck.runtime.StackAssets
import dev.lowspecdeck.runtime.runToCompletion
import dev.lowspecdeck.steam.InstalledGame
import dev.lowspecdeck.steam.LaunchTarget
import dev.lowspecdeck.steam.SteamCmdSession
import dev.lowspecdeck.steam.SteamLibrary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import dev.lowspecdeck.steam.SteamCmdProtocol

enum class StackPhase { NEEDS_RUNTIME, NOT_INSTALLED, INSTALLING, READY, FAILED }

data class StackUiState(
    val phase: StackPhase = StackPhase.NEEDS_RUNTIME,
    val message: String = "",
    val progress: InstallProgress? = null,
    val log: List<String> = emptyList(),
    val games: List<InstalledGame> = emptyList(),
    val displayRunning: Boolean = false,
    val activity: String? = null,
    val steamClientInstalled: Boolean = false,
    val steamClientArgs: String = DEFAULT_STEAM_ARGS,
    val error: String? = null,
) {
    companion object {
        /** Community-reported flags for Steam's CEF browser under Wine; Steam ignores flags it does not whitelist. Editable. */
        const val DEFAULT_STEAM_ARGS = "-no-cef-sandbox -cef-disable-gpu -cef-disable-gpu-compositing"
    }
}

/**
 * Application-scoped coordinator for the Windows-compatibility stack: component install, the Xvfb display,
 * SteamCMD login, game install and launch, and the optional full Steam client. Everything here is experimental
 * and has only been verified by unit tests and compilation, not on a physical device.
 */
class StackController(private val runtime: RuntimeController) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dirs = runtime.dirs
    private val stack = GuestStack(dirs, runtime.commands)
    val library = SteamLibrary(stack.gamesHost)

    private val config by lazy { LowSpecConfigGenerator() }
    @Volatile private var cachedEnv: Map<String, String>? = null

    private val installer = StackInstaller(dirs, runtime.installer, runtime.processes, runtime.commands, stack,
        options = { stack.withBinds(runtime.prootOptions()) }, wineEnv = ::wineEnvironment)

    private val display = DisplayServer(dirs, stack, runtime.processes, { runtime.commands.rootfs }) { argv, env ->
        stack.build(argv, env, runtime.prootOptions())
    }
    fun displayServer() = display

    val steamCmd = SteamCmdSession(runtime.processes, scope) {
        val env = wineEnvironment() + stack.locationEnv() + mapOf("WINEDLLOVERRIDES" to "mscoree,mshtml=")
        stack.build(stack.wineArgv(listOf("Z:\\home\\lowspec\\steamcmd\\steamcmd.exe")), env, runtime.prootOptions(), stack.steamcmdGuest)
    }

    private val _state = MutableStateFlow(StackUiState())
    val state: StateFlow<StackUiState> = _state.asStateFlow()
    private var installJob: Job? = null
    private val gameSessions = mutableListOf<ProotSession>()

    init {
        runtime.guestXz = GuestTarXzExtractor(dirs, runtime.processes, runtime.commands) { runtime.prootOptions() }
        scope.launch {
            runtime.state.collect { refresh() }
        }
        scope.launch {
            // Remember only the account name after a confirmed sign-in.
            steamCmd.ui.collect { ui ->
                val u = ui.user
                if (ui.status == dev.lowspecdeck.steam.SteamCmdStatus.LOGGED_IN && u != null && savedUser() != u) {
                    runCatching { accountFile.parentFile?.mkdirs(); accountFile.writeText(u) }
                }
            }
        }
    }

    fun refresh() {
        val rt = runtime.state.value.phase
        val installed = installer.isReady()
        _state.update {
            it.copy(
                phase = when {
                    it.phase == StackPhase.INSTALLING -> StackPhase.INSTALLING
                    rt != RuntimePhase.READY -> StackPhase.NEEDS_RUNTIME
                    installed -> StackPhase.READY
                    it.phase == StackPhase.FAILED -> StackPhase.FAILED
                    else -> StackPhase.NOT_INSTALLED
                },
                games = library.scan(),
                displayRunning = display.isRunning,
                steamClientInstalled = steamExe().isFile,
            )
        }
    }

    /** Box64/Wine/Steam environment from the Phase 1 generator, so presets and verified-version gating still apply. */
    private fun wineEnvironment(): Map<String, String> {
        cachedEnv?.let { return it }
        val profile = runtime.hardwareProfile()
        val classification = DeviceClassifier.classify(profile)
        val cfg = config.generate(ConfigRequest(
            profile = profile, classification = classification,
            preset = null,
            versions = BackendVersions(box64 = ComponentVersion.parse("0.4.4")),
            gameId = "steam",
        ))
        if (!cfg.launchable) throw IllegalStateException("Device not supported: " + cfg.blockers.joinToString(" "))
        return cfg.environment().also { cachedEnv = it }
    }

    fun installStack() {
        if (installJob?.isActive == true) return
        installJob = scope.launch {
            _state.update { it.copy(phase = StackPhase.INSTALLING, message = "Starting...", log = emptyList(), error = null) }
            try {
                installer.install(
                    onStatus = { m -> _state.update { it.copy(message = m) } },
                    onProgress = { p -> _state.update { it.copy(progress = p) } },
                    onLog = { l -> _state.update { it.copy(log = (it.log + l).takeLast(200)) } },
                )
                _state.update { it.copy(phase = StackPhase.READY, message = "Ready", progress = null) }
                refresh()
            } catch (e: CancellationException) {
                _state.update { it.copy(phase = StackPhase.NOT_INSTALLED, message = "Cancelled; progress is kept and resumes.") }
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Stack install failed", e)
                val tail = (e as? StackInstallException)?.tail?.takeLast(8)?.joinToString("\n").orEmpty()
                _state.update { it.copy(phase = StackPhase.FAILED, message = "Install failed", error = "${e.javaClass.simpleName}: ${e.message}" + if (tail.isNotEmpty()) "\n$tail" else "") }
            }
        }
    }

    fun cancelInstall() { installJob?.cancel() }

    // ------------------------------------------------------------------ display and SteamCMD

    fun startDisplay(onError: (String) -> Unit = {}) {
        scope.launch {
            try { display.start(); refresh() } catch (e: Exception) { Log.e(TAG, "Display failed", e); onError(e.message ?: e.javaClass.simpleName) }
        }
    }

    fun stopDisplay() = scope.launch { display.stop(); refresh() }

    fun startSteamCmd() = steamCmd.start()

    private val accountFile get() = File(dirs.userData, "steam-account.txt")

    /** The account name (never the password) of the last successful sign-in, so the next sign-in can be one tap. */
    fun savedUser(): String? = runCatching { accountFile.takeIf { it.isFile }?.readText()?.trim() }.getOrNull()
        ?.takeIf { SteamCmdProtocol.validUser(it) }

    fun forgetUser() { runCatching { accountFile.delete() } }

    /**
     * One-step sign-in: starts SteamCMD if needed, waits for its prompt, then logs in. With a null password SteamCMD
     * uses its own cached login token, which exists only after one earlier successful sign-in on this device.
     */
    fun signIn(user: String, password: String?) {
        scope.launch {
            if (!steamCmd.isRunning) steamCmd.start()
            if (!steamCmd.awaitReady(10 * 60_000L)) return@launch
            steamCmd.login(user, password)
        }
    }

    fun installGame(appId: String) { steamCmd.installApp(appId, stack.gamesGuest) }

    /**
     * Reads the game's own launch entry from SteamCMD (app_info_print) and stores it. Falls back to a manual pick:
     * the UI offers [SteamLibrary.candidateExecutables] when this returns null.
     */
    suspend fun detectLaunchTarget(game: InstalledGame): LaunchTarget? {
        val text = steamCmd.captureAppInfo(game.appId) ?: return null
        val target = SteamLibrary.launchFromAppInfo(game.appId, text)
        if (target != null && File(game.dir, target.executable).isFile) library.saveLaunch(game, target)
        return target?.takeIf { File(game.dir, it.executable).isFile }
    }

    fun saveManualTarget(game: InstalledGame, relativeExe: String) {
        if (!SteamLibrary.safeRelative(relativeExe)) return
        library.saveLaunch(game, LaunchTarget(relativeExe, emptyList(), null))
    }

    /** Starts the display if needed, then the game's Windows executable under Wine. */
    fun launchGame(game: InstalledGame, onError: (String) -> Unit) {
        val fail = { m: String -> addLog("Error: $m"); onError(m) }
        scope.launch {
            try {
                val target = library.loadLaunch(game) ?: return@launch fail("Pick the game's executable first.")
                if (!display.isRunning) display.start()
                val exeFile = File(game.dir, target.executable)
                if (!exeFile.isFile) return@launch fail("Executable not found: ${target.executable}")
                val cwdRel = target.workingDir ?: exeFile.parentFile!!.relativeTo(game.dir).path
                val cwd = "${stack.gamesGuest}/${game.appId}" + if (cwdRel.isNotEmpty()) "/${cwdRel.replace('\\', '/')}" else ""
                val env = wineEnvironment() + stack.locationEnv() + mapOf(
                    "DISPLAY" to ":0", "WINEDLLOVERRIDES" to "mscoree,mshtml=",
                    "SteamAppId" to game.appId, "SteamGameId" to game.appId,
                )
                val exeName = exeFile.name
                val cmd = stack.build(stack.wineArgv(listOf(exeName) + target.arguments), env, runtime.prootOptions(), cwd)
                gameSessions += track(runtime.processes.start(cmd, "game-${game.appId}"), "game ${game.appId}")
                refresh()
            } catch (e: Exception) { Log.e(TAG, "Launch failed", e); fail(e.message ?: e.javaClass.simpleName) }
        }
    }

    // ------------------------------------------------------------------ full Steam client

    private fun steamExe(): File {
        val std = File(dirs.userData, "prefixes/steam/drive_c/Program Files (x86)/Steam/steam.exe")
        if (std.isFile) return std
        // The installer may have used another location; look a few levels down before giving up.
        val root = File(dirs.userData, "prefixes/steam/drive_c")
        return runCatching { root.walkTopDown().maxDepth(4).firstOrNull { it.isFile && it.name.equals("steam.exe", true) } }.getOrNull() ?: std
    }

    private fun steamGuestPath(): String {
        val rel = steamExe().relativeToOrNull(File(dirs.userData, "prefixes/steam/drive_c"))?.path ?: "Program Files (x86)/Steam/steam.exe"
        return "C:\\" + rel.replace('/', '\\')
    }

    fun setSteamClientArgs(v: String) = _state.update { it.copy(steamClientArgs = v) }

    /** Installs (first time) and starts the official Windows Steam client on the display. Heavy: see README. */
    private val _log = MutableStateFlow<List<String>>(emptyList())
    /** Recent output and errors from launched processes, shown on the display screen so a black screen can be explained. */
    val log: StateFlow<List<String>> = _log.asStateFlow()
    private fun addLog(line: String) = _log.update { (it + line).takeLast(60) }

    private fun track(s: ProotSession, label: String): ProotSession {
        scope.launch { s.output.collect { addLog("[$label] $it") } }
        scope.launch { s.awaitExit(); addLog("[$label] process exited") }
        return s
    }

    fun launchSteamClient(onError: (String) -> Unit) {
        val fail = { m: String -> addLog("Error: $m"); onError(m) }
        addLog("Starting Steam client (install first if needed; this can take many minutes on a phone)")
        scope.launch {
            try {
                if (!display.isRunning) display.start()
                val env = wineEnvironment() + stack.locationEnv() + mapOf("DISPLAY" to ":0", "WINEDLLOVERRIDES" to "mscoree,mshtml=")
                if (!steamExe().isFile) {
                    val setupEnv = env + mapOf("WINEDEBUG" to "err+all,fixme-all")
                    _state.update { it.copy(activity = "Installing the Steam client (silent installer)...") }
                    // NSIS silent switch /S. Install location is the installer's default inside the Wine prefix.
                    val r = runtime.processes.runToCompletion(
                        stack.build(stack.wineArgv(listOf("/opt/installers/SteamSetup.exe", "/S")), setupEnv, runtime.prootOptions()),
                        "steamsetup", timeoutMs = 15 * 60_000L, onLine = { addLog("[setup] $it") },
                    )
                    if (!steamExe().isFile) return@launch fail("Steam installer did not produce steam.exe (exit ${r.exitCode}). Last output: ${r.tail.filter { it.isNotBlank() }.takeLast(6).joinToString(" | ").ifEmpty { "(none)" }}")
                }
                _state.update { it.copy(activity = "Starting the Steam client...") }
                val args = SteamLibrary.splitArgs(_state.value.steamClientArgs)
                val cmd = stack.build(stack.wineArgv(listOf(steamGuestPath()) + args), env, runtime.prootOptions())
                gameSessions += track(runtime.processes.start(cmd, "steam-client"), "steam")
                _state.update { it.copy(activity = null) }
                refresh()
            } catch (e: Exception) {
                Log.e(TAG, "Steam client failed", e)
                _state.update { it.copy(activity = null) }
                fail(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    fun stopEverything() {
        scope.launch {
            runCatching { steamCmd.stop() }
            runCatching { display.stop() }
            runtime.processes.stopAll(2000)
            gameSessions.clear()
            refresh()
        }
    }

    fun send(line: String?) = display.send(line)

    companion object { private const val TAG = "LowSpecStack" }
}
