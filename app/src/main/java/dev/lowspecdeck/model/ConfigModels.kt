package dev.lowspecdeck.model

enum class DeviceTier { UNSUPPORTED, LOW_4GB_CLASS, LOW_6GB_CLASS, HIGHER }

enum class SupportStatus { CANDIDATE, EXPERIMENTAL, UNSUPPORTED }

enum class CpuBackend { BOX64, FEX_EMU }

enum class PerformancePreset { CONSERVATIVE, BALANCED, PERFORMANCE }

enum class VulkanDriverOption { TURNIP, VORTEK, ZINK, VIRGL }

enum class DriverStatus {
    /** Hardware family matches; still needs runtime validation (Phase 3). */
    CANDIDATE,

    /** Needs investigation in Phase 3 before it can be offered. */
    UNVERIFIED,

    NOT_APPLICABLE,
}

data class BackendSupport(
    val status: SupportStatus,
    val reasons: List<String>,
)

data class DeviceClassification(
    val tier: DeviceTier,
    val box64: BackendSupport,
    val fexEmu: BackendSupport,
    /** Blockers make launching Windows games unsupported on this device. */
    val blockers: List<String>,
    val warnings: List<String>,
    /** Rules that produced the classification, for display and tests. */
    val notes: List<String>,
)

/** One generated setting plus where it came from. */
data class ConfigEntry(
    val key: String,
    val value: String,
    val provenance: Provenance,
    val rationale: String,
)

data class BackendVersions(
    val box64: ComponentVersion? = null,
    val fexEmu: ComponentVersion? = null,
    val dxvk: ComponentVersion? = null,
    val wine: ComponentVersion? = null,
) {
    companion object {
        /** Upstream versions whose documentation/config sources were checked when writing the generator. */
        val VERIFIED_AGAINST = BackendVersions(
            box64 = ComponentVersion.parse("0.4.4"),
            fexEmu = ComponentVersion.parse("2612.1"),
            dxvk = ComponentVersion.parse("3.2.1"),
        )
    }
}

/** Guest-visible (inside PRoot) directories. Pure strings so the generator stays JVM-testable. */
data class RuntimeLayout(
    val prefixesDir: String = "/home/lowspec/prefixes",
    val shaderCacheDir: String = "/home/lowspec/.cache/shaders",
    val configDir: String = "/home/lowspec/.config/lowspec",
    /** Absolute guest path of a Vulkan ICD JSON, only known once a driver package is installed. */
    val vulkanIcdJson: String? = null,
)

data class UserSettings(
    val preferredBackend: CpuBackend? = null,
    val cpuThreadLimit: Int? = null,
    val targetFps: Int? = null,
    val verboseLogging: Boolean = false,
)

data class ConfigRequest(
    val profile: HardwareProfile,
    val classification: DeviceClassification,
    val preset: PerformancePreset? = null,
    val versions: BackendVersions = BackendVersions(),
    val layout: RuntimeLayout = RuntimeLayout(),
    val user: UserSettings = UserSettings(),
    val gameId: String = "default",
    /** Driver the user or a runtime validation step selected. Null means "not selected yet". */
    val selectedDriver: VulkanDriverOption? = null,
)

data class DriverCandidate(
    val option: VulkanDriverOption,
    val status: DriverStatus,
    val reason: String,
)

data class VulkanDriverPlan(
    val candidates: List<DriverCandidate>,
    /** Only set when [ConfigRequest.selectedDriver] is an eligible candidate. Never auto-filled. */
    val selected: VulkanDriverOption?,
    val selectionError: String?,
    val environment: List<ConfigEntry>,
    val requiresRuntimeValidation: Boolean,
)

data class BackendConfig(
    val backend: CpuBackend,
    val status: SupportStatus,
    /** True only when the supplied version is one the generator has verified variable names for. */
    val versionVerified: Boolean,
    val environment: List<ConfigEntry>,
    /** Contents of FEX's Config.json, only for FEX. */
    val fexConfigJson: String?,
    val notes: List<String>,
)

data class ResourceLimits(
    val cpuThreadLimit: ConfigEntryValue<Int>,
    val dxvkCompilerThreads: ConfigEntryValue<Int>,
    val shaderCacheMaxBytes: ConfigEntryValue<Long>,
    /** Free RAM the launcher should reach (by releasing app caches) before starting a game. */
    val preLaunchMinAvailableRamBytes: ConfigEntryValue<Long>,
    val targetFps: ConfigEntryValue<Int>,
    /** Recommended render scale (1.0 = native). Applied by the graphics layer in Phase 3/5. */
    val renderScale: ConfigEntryValue<Float>,
    val fullClientModeAdvised: Boolean,
)

data class ConfigEntryValue<T>(val value: T, val provenance: Provenance, val rationale: String)

data class GeneratedConfig(
    val preset: PerformancePreset,
    val selectedBackend: CpuBackend?,
    val box64: BackendConfig?,
    val fexEmu: BackendConfig?,
    val wine: List<ConfigEntry>,
    val dxvkEnvironment: List<ConfigEntry>,
    /** Contents for dxvk.conf; empty when the DXVK version is unknown or unverified. */
    val dxvkConf: List<ConfigEntry>,
    val dxvkRecommendation: String,
    val vulkan: VulkanDriverPlan,
    val limits: ResourceLimits,
    val blockers: List<String>,
    val warnings: List<String>,
) {
    val launchable: Boolean get() = blockers.isEmpty() && selectedBackend != null

    /** Final guest environment for the selected backend, sorted by key for reproducibility. */
    fun environment(): Map<String, String> {
        val all = buildList {
            when (selectedBackend) {
                CpuBackend.BOX64 -> box64?.environment?.let(::addAll)
                CpuBackend.FEX_EMU -> fexEmu?.environment?.let(::addAll)
                null -> Unit
            }
            addAll(wine)
            addAll(dxvkEnvironment)
            addAll(vulkan.environment)
        }
        return all.sortedBy { it.key }.associateTo(LinkedHashMap()) { it.key to it.value }
    }
}
