package dev.lowspecdeck.runtime

import android.content.Context
import android.util.Log
import dev.lowspecdeck.config.DeviceClassifier
import dev.lowspecdeck.hardware.AndroidHardwareSource
import dev.lowspecdeck.hardware.HardwareProfiler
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
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

enum class RuntimePhase { CHECKING, NOT_INSTALLED, INSTALLING, READY, FAILED }

data class RuntimeUiState(
    val phase: RuntimePhase = RuntimePhase.CHECKING,
    val message: String = "Checking runtime...",
    val progressAssetId: String? = null,
    val progressStage: InstallStage? = null,
    val progressFraction: Float? = null,
    val selfTest: SelfTestResult? = null,
    val selfTestRunning: Boolean = false,
    val disableSeccompAcceleration: Boolean = false,
)

/**
 * Application-scoped owner of the runtime. It lives in the Application object, not an Activity, so a
 * rotation or recreation never cancels a download. Downloads still stop if Android kills the process;
 * they resume from the .part file next time. No foreground service is used (none is needed yet).
 */
class RuntimeController(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val dirs = RuntimeDirs(File(appContext.filesDir, "runtime"))

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followSslRedirects(false) // never follow an https -> http downgrade
        .build()
    private val fileOps = AndroidFileOps()
    val processes = ProotProcessManager(scope, dirs.logs)
    val commands = ProotCommandBuilder(dirs)
    /** Set by the stack layer once it exists; lets the installer run guest-side extraction for .tar.xz assets. */
    @Volatile var guestXz: SuspendArchiveExtractor? = null
    val installer = AssetInstaller(dirs, ResumableDownloader(client), TarGzExtractor(fileOps), fileOps,
        guestXz = SuspendArchiveExtractor { a, d, strip, progress -> (guestXz ?: error("guest extractor not configured")).extract(a, d, strip, progress) })
    private val bootstrapper = RootfsBootstrapper(dirs, installer, ::preflight)

    private val _state = MutableStateFlow(RuntimeUiState())
    val state: StateFlow<RuntimeUiState> = _state.asStateFlow()
    private var installJob: Job? = null

    init {
        scope.launch {
            val report = runCatching { installer.recover() }.getOrNull()
            report?.let { Log.i(TAG, "Recovery: $it") }
            refresh()
        }
    }

    fun hardwareProfile() = HardwareProfiler(AndroidHardwareSource(appContext)).profile()

    private fun preflight(): List<String> {
        val profile = HardwareProfiler(AndroidHardwareSource(appContext)).profile()
        return DeviceClassifier.classify(profile).blockers
    }

    private fun refresh() {
        val ready = bootstrapper.isReady()
        _state.update {
            it.copy(
                phase = if (ready) RuntimePhase.READY else RuntimePhase.NOT_INSTALLED,
                message = if (ready) "Runtime installed" else "Runtime not installed (about ${(DefaultAssets.ROOTFS.archiveBytes / (1024 * 1024))} MB download)",
                progressAssetId = null, progressStage = null, progressFraction = null,
            )
        }
    }

    fun install() {
        if (installJob?.isActive == true) return
        installJob = scope.launch {
            _state.update { it.copy(phase = RuntimePhase.INSTALLING, message = "Starting...", selfTest = null) }
            try {
                when (val r = bootstrapper.bootstrap { p ->
                    val frac = p.bytesTotal?.takeIf { it > 0 }?.let { (p.bytesDone.toFloat() / it).coerceIn(0f, 1f) }
                    _state.update { it.copy(message = "${p.assetId}: ${p.stage.name.lowercase()}", progressAssetId = p.assetId, progressStage = p.stage, progressFraction = frac) }
                }) {
                    is BootstrapResult.Refused -> _state.update { it.copy(phase = RuntimePhase.FAILED, message = "This device cannot run the runtime: " + r.reasons.joinToString(" ")) }
                    is BootstrapResult.Ready -> refresh()
                }
            } catch (e: CancellationException) {
                _state.update { it.copy(phase = RuntimePhase.NOT_INSTALLED, message = "Install cancelled; the download can resume.") }
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Install failed", e)
                _state.update { it.copy(phase = RuntimePhase.FAILED, message = "Install failed: ${e.javaClass.simpleName}: ${e.message}") }
            }
        }
    }

    fun cancelInstall() { installJob?.cancel() }

    fun prootOptions() = ProotOptions(disableSeccompAcceleration = _state.value.disableSeccompAcceleration)

    fun setDisableSeccomp(value: Boolean) = _state.update { it.copy(disableSeccompAcceleration = value) }

    fun runSelfTest() {
        if (_state.value.selfTestRunning) return
        scope.launch {
            _state.update { it.copy(selfTestRunning = true, selfTest = null) }
            val options = ProotOptions(disableSeccompAcceleration = _state.value.disableSeccompAcceleration)
            val result = RuntimeSelfTest(processes, commands).run(options)
            _state.update { it.copy(selfTestRunning = false, selfTest = result) }
        }
    }

    /** Wired to Application.onTrimMemory. Nothing is cached yet; Phase 6 adds real release logic. */
    fun onTrimMemory(level: Int) { Log.i(TAG, "onTrimMemory($level), running sessions=${processes.sessions.size}") }

    companion object { private const val TAG = "LowSpecRuntime" }
}
