package dev.lowspecdeck.config

import dev.lowspecdeck.model.BackendConfig
import dev.lowspecdeck.model.BackendSupport
import dev.lowspecdeck.model.BackendVersions
import dev.lowspecdeck.model.ComponentVersion
import dev.lowspecdeck.model.ConfigEntry
import dev.lowspecdeck.model.ConfigEntryValue
import dev.lowspecdeck.model.ConfigRequest
import dev.lowspecdeck.model.CpuBackend
import dev.lowspecdeck.model.DeviceTier
import dev.lowspecdeck.model.DriverCandidate
import dev.lowspecdeck.model.DriverStatus
import dev.lowspecdeck.model.GeneratedConfig
import dev.lowspecdeck.model.GpuVendor
import dev.lowspecdeck.model.PerformancePreset
import dev.lowspecdeck.model.Provenance
import dev.lowspecdeck.model.ResourceLimits
import dev.lowspecdeck.model.SupportStatus
import dev.lowspecdeck.model.VulkanDriverOption
import dev.lowspecdeck.model.VulkanDriverPlan
import dev.lowspecdeck.model.VulkanVersion
import dev.lowspecdeck.model.valueOrNull

/**
 * Produces deterministic, structured configuration from a [ConfigRequest]. Same input, same output:
 * no clock, randomness or device access happens here, which is what makes it unit-testable.
 *
 * Variable policy: a variable is only emitted when its name and value semantics were checked against
 * upstream sources for a specific version ([VERIFIED]). If the installed version is unknown or older than
 * the verified one, the backend gets no generated variables and a note explains why, rather than guessing.
 * Sources checked: Box64 docs/USAGE.md v0.4.4, FEX Config.json.in (release FEX-2612.1),
 * DXVK README.md and dxvk.conf v3.2.1, Mesa envvars documentation, Vulkan loader documentation.
 */
class LowSpecConfigGenerator {

    fun generate(request: ConfigRequest): GeneratedConfig {
        val classification = request.classification
        val profile = request.profile
        val tier = classification.tier
        val blockers = classification.blockers.toMutableList()
        val warnings = classification.warnings.toMutableList()

        val presetFromUser = request.preset != null
        val preset = request.preset ?: defaultPreset(tier)
        if (preset == PerformancePreset.PERFORMANCE && (tier == DeviceTier.LOW_4GB_CLASS || tier == DeviceTier.UNSUPPORTED)) {
            warnings += "The performance preset on a 4 GB-class device raises memory and thermal pressure and may crash games."
        }

        val gameId = sanitizeGameId(request.gameId)
        val limits = limits(request, preset, presetFromUser)

        // CPU translation backend
        val selected = selectBackend(request, warnings)
        if (selected == null) blockers += "No CPU translation backend is usable on this device."

        val box64 = if (classification.box64.status != SupportStatus.UNSUPPORTED) {
            box64Config(classification.box64, preset, tier, request.versions.box64, request.user.verboseLogging)
        } else null
        val fex = if (classification.fexEmu.status != SupportStatus.UNSUPPORTED) {
            fexConfig(classification.fexEmu, preset, tier, request.versions.fexEmu)
        } else null

        // Wine
        val wine = wineEnvironment(request, gameId)

        // DXVK
        val vulkanVersion = profile.vulkan.apiVersion
        val dxvkConf = dxvkConf(request.versions.dxvk, limits)
        val dxvkEnv = dxvkEnvironment(request, dxvkConf.isNotEmpty(), gameId)
        request.versions.dxvk?.let { v ->
            if (v.parts.firstOrNull().let { it != null && it >= 2 } && vulkanVersion != null && vulkanVersion < VulkanVersion(1, 3, 0)) {
                warnings += "System declares Vulkan $vulkanVersion; DXVK $v may need Vulkan 1.3 from the driver actually used. A custom driver can expose a newer version than the system declaration, so this needs runtime validation."
            }
        }

        val plan = vulkanPlan(request, limits)
        plan.selectionError?.let { warnings += it }

        return GeneratedConfig(
            preset = preset,
            selectedBackend = selected,
            box64 = box64,
            fexEmu = fex,
            wine = wine,
            dxvkEnvironment = dxvkEnv,
            dxvkConf = dxvkConf,
            dxvkRecommendation = dxvkRecommendation(vulkanVersion),
            vulkan = plan,
            limits = limits,
            blockers = blockers,
            warnings = warnings.distinct(),
        )
    }

    // ---------------------------------------------------------------- presets and limits

    fun defaultPreset(tier: DeviceTier): PerformancePreset = when (tier) {
        DeviceTier.UNSUPPORTED, DeviceTier.LOW_4GB_CLASS -> PerformancePreset.CONSERVATIVE
        DeviceTier.LOW_6GB_CLASS, DeviceTier.HIGHER -> PerformancePreset.BALANCED
    }

    private fun limits(request: ConfigRequest, preset: PerformancePreset, presetFromUser: Boolean): ResourceLimits {
        val cores = request.profile.cpu.coreCount.coerceAtLeast(1)
        val tier = request.classification.tier
        val user = request.user
        val presetProv = if (presetFromUser) Provenance.USER_CONFIGURED else Provenance.INFERRED

        val presetThreads = when (preset) {
            PerformancePreset.CONSERVATIVE -> maxOf(2, cores / 2)
            PerformancePreset.BALANCED -> maxOf(2, cores * 3 / 4)
            PerformancePreset.PERFORMANCE -> cores
        }.coerceIn(1, cores)
        val threads = user.cpuThreadLimit?.let {
            ConfigEntryValue(it.coerceIn(1, cores), Provenance.USER_CONFIGURED, "User thread limit, clamped to 1..$cores detected cores.")
        } ?: ConfigEntryValue(presetThreads, presetProv, "Preset ${preset.name} applied to $cores detected cores. Application-level policy; not an OS-enforced limit.")

        val compilerThreads = if (preset == PerformancePreset.CONSERVATIVE) 1 else (threads.value / 2).coerceIn(1, 4)

        val baseCacheMiB = when (tier) {
            DeviceTier.UNSUPPORTED -> 64L
            DeviceTier.LOW_4GB_CLASS -> 128L
            DeviceTier.LOW_6GB_CLASS -> 256L
            DeviceTier.HIGHER -> 512L
        }
        val cacheMiB = if (preset == PerformancePreset.PERFORMANCE) baseCacheMiB * 2 else baseCacheMiB

        val minFreeGiB = when (tier) {
            DeviceTier.UNSUPPORTED, DeviceTier.LOW_4GB_CLASS -> 1.25
            DeviceTier.LOW_6GB_CLASS -> 2.0
            DeviceTier.HIGHER -> 3.0
        }

        val fps = user.targetFps?.let {
            ConfigEntryValue(it.coerceAtLeast(0), Provenance.USER_CONFIGURED, "User frame cap (0 = uncapped).")
        } ?: ConfigEntryValue(
            when (preset) {
                PerformancePreset.CONSERVATIVE -> 30
                PerformancePreset.BALANCED -> 60
                PerformancePreset.PERFORMANCE -> 0
            },
            presetProv, "Preset default frame cap (0 = uncapped). Enforced by the graphics layer in a later phase.",
        )

        return ResourceLimits(
            cpuThreadLimit = threads,
            dxvkCompilerThreads = ConfigEntryValue(compilerThreads, presetProv, "Limits concurrent shader compilation to reduce RAM spikes and heat."),
            shaderCacheMaxBytes = ConfigEntryValue(cacheMiB * 1024 * 1024, Provenance.INFERRED, "Heuristic by RAM tier ${tier.name}."),
            preLaunchMinAvailableRamBytes = ConfigEntryValue((minFreeGiB * 1024 * 1024 * 1024).toLong(), Provenance.INFERRED, "Heuristic by RAM tier ${tier.name}: release app caches until this much RAM is available."),
            targetFps = fps,
            renderScale = ConfigEntryValue(
                when (preset) {
                    PerformancePreset.CONSERVATIVE -> 0.5f
                    PerformancePreset.BALANCED -> 0.75f
                    PerformancePreset.PERFORMANCE -> 1.0f
                },
                presetProv, "Recommended internal resolution scale; applied by the display layer in a later phase.",
            ),
            fullClientModeAdvised = tier == DeviceTier.HIGHER,
        )
    }

    // ---------------------------------------------------------------- backend selection

    private fun selectBackend(request: ConfigRequest, warnings: MutableList<String>): CpuBackend? {
        val c = request.classification
        fun usable(b: CpuBackend) = when (b) {
            CpuBackend.BOX64 -> c.box64.status != SupportStatus.UNSUPPORTED
            CpuBackend.FEX_EMU -> c.fexEmu.status != SupportStatus.UNSUPPORTED
        }
        request.user.preferredBackend?.let { preferred ->
            if (usable(preferred)) return preferred
            warnings += "Preferred backend $preferred is unsupported on this device; the other backend was considered instead."
        }
        return CpuBackend.values().firstOrNull(::usable)
    }

    // ---------------------------------------------------------------- Box64

    private fun box64Config(
        support: BackendSupport,
        preset: PerformancePreset,
        tier: DeviceTier,
        version: ComponentVersion?,
        verbose: Boolean,
    ): BackendConfig {
        val notes = mutableListOf<String>()
        notes += "Box64 variables are verified against Box64 ${VERIFIED.box64}."
        val verified = version != null && version >= VERIFIED.box64!!
        if (!verified) {
            notes += if (version == null) "Box64 is not installed or its version is unknown; no variables generated."
            else "Box64 $version is older than the verified ${VERIFIED.box64}; no variables generated."
            return BackendConfig(CpuBackend.BOX64, support.status, false, emptyList(), null, notes)
        }
        val highTier = tier == DeviceTier.HIGHER
        val rows: List<Triple<String, String, String>> = listOf(
            Triple("BOX64_LOG", if (verbose) "1" else "0", "Minimal logging unless verbose logging is requested."),
            Triple("BOX64_NOBANNER", "1", "Suppress the startup banner."),
            Triple("BOX64_DYNAREC", "1", "Use the dynamic recompiler; the interpreter is far slower."),
            Triple(
                "BOX64_DYNAREC_BIGBLOCK",
                when (preset) { PerformancePreset.CONSERVATIVE -> "0"; PerformancePreset.BALANCED -> "1"; PerformancePreset.PERFORMANCE -> "3" },
                "Block size: 0 safest, 3 is documented as useful for Wine programs.",
            ),
            Triple(
                "BOX64_DYNAREC_STRONGMEM",
                when (preset) { PerformancePreset.PERFORMANCE -> "0"; else -> "1" },
                "Memory barriers emulating x86 ordering; protects multithreaded games on weak cores.",
            ),
            Triple("BOX64_DYNAREC_FASTNAN", if (preset == PerformancePreset.CONSERVATIVE) "0" else "1", "Precise NaN handling only in the conservative preset."),
            Triple("BOX64_DYNAREC_FASTROUND", if (preset == PerformancePreset.CONSERVATIVE) "0" else "1", "Precise rounding only in the conservative preset."),
            Triple(
                "BOX64_DYNAREC_SAFEFLAGS",
                when (preset) { PerformancePreset.CONSERVATIVE -> "2"; PerformancePreset.BALANCED -> "1"; PerformancePreset.PERFORMANCE -> "0" },
                "Flag handling on CALL/RET: 2 handles every edge case, 0 is fastest.",
            ),
            Triple(
                "BOX64_DYNAREC_CALLRET",
                when (preset) { PerformancePreset.CONSERVATIVE -> "0"; PerformancePreset.BALANCED -> "1"; PerformancePreset.PERFORMANCE -> "2" },
                "CALL/RET optimization level.",
            ),
            Triple(
                "BOX64_AVX",
                if (preset == PerformancePreset.CONSERVATIVE || !highTier) "0" else "2",
                "AVX is only exposed to games on higher-RAM devices outside the conservative preset.",
            ),
        )
        val entries = rows.map { (k, v, why) -> ConfigEntry(k, v, Provenance.INFERRED, why) }.sortedBy { it.key }
        return BackendConfig(CpuBackend.BOX64, support.status, true, entries, null, notes)
    }

    // ---------------------------------------------------------------- FEX-Emu

    private fun fexConfig(
        support: BackendSupport,
        preset: PerformancePreset,
        tier: DeviceTier,
        version: ComponentVersion?,
    ): BackendConfig {
        val notes = mutableListOf(
            "Experimental in an Android PRoot environment. Config keys are verified against FEX ${VERIFIED.fexEmu}.",
            "FEX reads Config.json from its config directory (default under the user's home); Phase 2 verifies placement.",
        )
        val verified = version != null && version >= VERIFIED.fexEmu!!
        if (!verified) {
            notes += if (version == null) "FEX-Emu is not installed or its version is unknown; no configuration generated."
            else "FEX-Emu $version is older than the verified ${VERIFIED.fexEmu}; no configuration generated."
            return BackendConfig(CpuBackend.FEX_EMU, support.status, false, emptyList(), null, notes)
        }
        val entries = listOf(
            ConfigEntry("Multiblock", if (preset == PerformancePreset.CONSERVATIVE) "0" else "1", Provenance.INFERRED,
                "Multiblock compilation can cause long JIT times and stutter (per FEX's own description); disabled in the conservative preset."),
            ConfigEntry("TSOEnabled", "1", Provenance.INFERRED,
                "FEX documents that disabling TSO is highly likely to break multithreaded applications; always left on."),
            ConfigEntry("X87ReducedPrecision",
                if (preset == PerformancePreset.PERFORMANCE && tier == DeviceTier.HIGHER) "1" else "0",
                Provenance.INFERRED, "Reduced x87 precision can cause rendering bugs; only in the performance preset on higher-RAM devices."),
        ).sortedBy { it.key }
        val json = buildString {
            append("{\"Config\":{")
            append(entries.joinToString(",") { "\"${jsonEscape(it.key)}\":\"${jsonEscape(it.value)}\"" })
            append("}}")
        }
        return BackendConfig(CpuBackend.FEX_EMU, support.status, true, emptyList(), json, notes)
    }

    // ---------------------------------------------------------------- Wine / DXVK

    private fun wineEnvironment(request: ConfigRequest, gameId: String): List<ConfigEntry> {
        val out = mutableListOf(
            ConfigEntry("WINEPREFIX", "${request.layout.prefixesDir.trimEnd('/')}/$gameId", Provenance.INFERRED, "Per-game prefix derived from the runtime layout."),
            ConfigEntry("WINEARCH", "win64", Provenance.INFERRED, "64-bit prefix; 32-bit games run through WoW64 in a win64 prefix."),
            ConfigEntry("WINEDEBUG", if (request.user.verboseLogging) "err+all" else "-all", Provenance.INFERRED, "Debug channel output is expensive; only errors when verbose logging is requested."),
        )
        if (request.versions.dxvk != null) {
            out += ConfigEntry("WINEDLLOVERRIDES", "d3d10core,d3d11,d3d9,dxgi=n,b", Provenance.INFERRED, "Prefer DXVK's native DLLs over Wine's built-ins once DXVK is installed in the prefix.")
        }
        return out.sortedBy { it.key }
    }

    private fun dxvkConf(version: ComponentVersion?, limits: ResourceLimits): List<ConfigEntry> {
        if (version == null || version < VERIFIED.dxvk!!) return emptyList()
        val out = mutableListOf(
            ConfigEntry("dxvk.numCompilerThreads", limits.dxvkCompilerThreads.value.toString(), Provenance.INFERRED, limits.dxvkCompilerThreads.rationale),
        )
        if (limits.targetFps.value > 0) {
            out += ConfigEntry("dxvk.maxFrameRate", limits.targetFps.value.toString(), limits.targetFps.provenance, limits.targetFps.rationale)
        }
        return out.sortedBy { it.key }
    }

    private fun dxvkEnvironment(request: ConfigRequest, hasConf: Boolean, gameId: String): List<ConfigEntry> {
        val out = mutableListOf(
            ConfigEntry("DXVK_LOG_LEVEL", if (request.user.verboseLogging) "info" else "error", Provenance.INFERRED, "Log level (none|error|warn|info|debug)."),
        )
        if (hasConf) {
            out += ConfigEntry("DXVK_CONFIG_FILE", "${request.layout.configDir.trimEnd('/')}/dxvk-$gameId.conf", Provenance.INFERRED, "Points DXVK at the generated dxvk.conf.")
        }
        return out.sortedBy { it.key }
    }

    private fun dxvkRecommendation(vulkan: VulkanVersion?): String = when {
        vulkan == null -> "Vulkan support not established; DXVK cannot be recommended until Phase 3 validates a driver."
        vulkan >= VulkanVersion(1, 3, 0) -> "System declares Vulkan $vulkan: current DXVK 2.x/3.x lines are candidates (still needs driver validation)."
        else -> "System declares Vulkan $vulkan, below 1.3: the DXVK 1.10.x line is the candidate for Vulkan 1.1/1.2 hardware. Upstream DXVK 2.x lists Vulkan 1.3 as a requirement; confirm against the release notes of the exact build, and note a custom driver may expose a newer version."
    }

    // ---------------------------------------------------------------- Vulkan driver plan

    private fun vulkanPlan(request: ConfigRequest, limits: ResourceLimits): VulkanDriverPlan {
        val gpu = request.profile.gpu.identity.valueOrNull
        val vulkan = request.profile.vulkan
        val vulkanOk = vulkan.apiVersion != null && vulkan.apiVersion >= VulkanVersion(1, 1, 0)
        val candidates = mutableListOf<DriverCandidate>()

        val turnip = when {
            gpu == null -> DriverCandidate(VulkanDriverOption.TURNIP, DriverStatus.NOT_APPLICABLE, "GPU could not be identified; Turnip is never assumed.")
            gpu.vendor != GpuVendor.ADRENO -> DriverCandidate(VulkanDriverOption.TURNIP, DriverStatus.NOT_APPLICABLE, "Turnip supports Qualcomm Adreno only; it is not applicable to ${gpu.vendor}.")
            gpu.modelNumber == null -> DriverCandidate(VulkanDriverOption.TURNIP, DriverStatus.UNVERIFIED, "Adreno detected but the model number could not be parsed from '${gpu.renderer}'.")
            gpu.modelNumber in 600..799 -> DriverCandidate(VulkanDriverOption.TURNIP, DriverStatus.CANDIDATE, "Adreno ${gpu.modelNumber} is in the 6xx/7xx range this generator offers Turnip for. Some low-end models and kernel/KGSL combinations may still fail; validate in Phase 3.")
            else -> DriverCandidate(VulkanDriverOption.TURNIP, DriverStatus.NOT_APPLICABLE, "Adreno ${gpu.modelNumber} is outside the 6xx/7xx range this generator offers Turnip for.")
        }
        candidates += turnip

        val vkReason = if (vulkanOk) "Vulkan ${vulkan.apiVersion} declared by the system." else "No usable Vulkan 1.1+ declaration."
        candidates += DriverCandidate(
            VulkanDriverOption.VORTEK,
            if (vulkanOk) DriverStatus.UNVERIFIED else DriverStatus.NOT_APPLICABLE,
            "Vendor-driver Vulkan forwarding. $vkReason Design, licensing and behavior per GPU are investigated in Phase 3.",
        )
        candidates += DriverCandidate(
            VulkanDriverOption.ZINK,
            if (vulkanOk) DriverStatus.UNVERIFIED else DriverStatus.NOT_APPLICABLE,
            "OpenGL on top of Vulkan. $vkReason Requires a working Vulkan driver underneath; investigated in Phase 3.",
        )
        candidates += DriverCandidate(
            VulkanDriverOption.VIRGL,
            DriverStatus.UNVERIFIED,
            "OpenGL ES based fallback without Vulkan; expected to be slowest. Investigated in Phase 3.",
        )

        val chosen = request.selectedDriver
        var selected: VulkanDriverOption? = null
        var error: String? = null
        if (chosen != null) {
            val c = candidates.first { it.option == chosen }
            if (c.status == DriverStatus.NOT_APPLICABLE) error = "Driver $chosen is not applicable: ${c.reason} No driver was selected and none was substituted."
            else selected = chosen
        }

        val env = mutableListOf<ConfigEntry>()
        if (selected != null) {
            val mesa = selected == VulkanDriverOption.TURNIP || selected == VulkanDriverOption.ZINK || selected == VulkanDriverOption.VIRGL
            if (mesa) {
                env += ConfigEntry("MESA_SHADER_CACHE_DIR", request.layout.shaderCacheDir, Provenance.INFERRED, "Mesa on-disk shader cache location.")
                env += ConfigEntry("MESA_SHADER_CACHE_MAX_SIZE", "${limits.shaderCacheMaxBytes.value / (1024 * 1024)}M", Provenance.INFERRED, limits.shaderCacheMaxBytes.rationale)
            }
            val vulkanIcd = selected == VulkanDriverOption.TURNIP || selected == VulkanDriverOption.VORTEK
            val icd = request.layout.vulkanIcdJson
            if (vulkanIcd && icd != null) {
                env += ConfigEntry("VK_ICD_FILENAMES", icd, Provenance.USER_CONFIGURED, "Vulkan loader ICD manifest for the selected driver (VK_DRIVER_FILES supersedes this on newer loaders).")
            }
        }
        return VulkanDriverPlan(candidates, selected, error, env.sortedBy { it.key }, requiresRuntimeValidation = true)
    }

    // ---------------------------------------------------------------- helpers

    companion object {
        val VERIFIED: BackendVersions = BackendVersions.VERIFIED_AGAINST

        fun sanitizeGameId(raw: String): String {
            val cleaned = raw.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(64)
            return if (cleaned.trim('.').isEmpty()) "default" else cleaned
        }

        /** POSIX-safe single-quoted `KEY='value'` lines, sorted by key. */
        fun toEnvFile(env: Map<String, String>): String =
            env.toSortedMap().entries.joinToString("\n", postfix = "\n") { (k, v) -> "$k='${v.replace("'", "'\\''")}'" }

        fun toDxvkConfFile(entries: List<ConfigEntry>): String =
            entries.sortedBy { it.key }.joinToString("\n", postfix = if (entries.isEmpty()) "" else "\n") { "${it.key} = ${it.value}" }

        private fun jsonEscape(s: String): String = buildString {
            for (ch in s) when {
                ch == '"' -> append("\\\"")
                ch == '\\' -> append("\\\\")
                ch < ' ' -> append("\\u%04x".format(ch.code))
                else -> append(ch)
            }
        }
    }
}
