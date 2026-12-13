package dev.lowspecdeck.hardware

import dev.lowspecdeck.model.CpuArchitecture
import dev.lowspecdeck.model.CpuProfile
import dev.lowspecdeck.model.Detection
import dev.lowspecdeck.model.DeviceIdentity
import dev.lowspecdeck.model.ExecutionEnvironment
import dev.lowspecdeck.model.GpuProfile
import dev.lowspecdeck.model.HardwareProfile
import dev.lowspecdeck.model.MemoryProfile
import dev.lowspecdeck.model.Provenance
import dev.lowspecdeck.model.ReadResult
import dev.lowspecdeck.model.SocProfile
import dev.lowspecdeck.model.SocVendor
import dev.lowspecdeck.model.StorageProfile
import dev.lowspecdeck.model.VulkanProfile
import dev.lowspecdeck.model.VulkanVersion

/**
 * Collects raw facts from a [HardwareSource] and normalizes them into a [HardwareProfile].
 *
 * Detection only: this class never decides presets or generates configuration (see
 * [dev.lowspecdeck.config.LowSpecConfigGenerator]). Every read failure becomes
 * [Detection.Unavailable] with a reason, and nothing is ever fabricated.
 */
class HardwareProfiler(private val source: HardwareSource) {

    fun profile(): HardwareProfile {
        val limitations = mutableListOf<String>()
        val build = source.buildInfo()
        val abis = source.supportedAbis()

        val cpuInfoText = guard("/proc/cpuinfo") { source.procCpuInfo() }
        val memInfoText = guard("/proc/meminfo") { source.procMemInfo() }

        return HardwareProfile(
            device = DeviceIdentity(build.manufacturer, build.brand, build.model, build.device, build.hardware, build.board),
            execution = executionEnvironment(),
            kernel = kernel(),
            abis = abis,
            cpu = cpu(abis, cpuInfoText, limitations),
            soc = soc(build),
            memory = memory(memInfoText),
            gpu = GpuProfile(gpu()),
            vulkan = vulkan(limitations),
            storage = storage(),
            limitations = limitations + STATIC_LIMITATIONS,
        )
    }

    private fun executionEnvironment(): ExecutionEnvironment {
        val api = source.androidApiLevel()
        val target = source.targetSdk()
        val allowed = Detection.Available(
            value = api < 29 || target <= 28,
            provenance = Provenance.INFERRED,
            source = "Android API level and targetSdk (Android 10+ blocks execve from app data for targetSdk >= 29); not verified by an exec attempt",
        )
        return ExecutionEnvironment(api, target, source.is64BitProcess(), allowed)
    }

    private fun kernel(): Detection<dev.lowspecdeck.model.KernelVersion> =
        when (val r = guard("os.version") { source.kernelRelease() }) {
            is ReadResult.Failed -> Detection.Unavailable(r.reason)
            is ReadResult.Ok -> KernelVersionParser.parse(r.value)
                ?.let { Detection.Available(it, Provenance.DETECTED, "uname release via os.version") }
                ?: Detection.Unavailable("Unparseable kernel release: '${r.value}'")
        }

    private fun cpu(abis: List<String>, cpuInfo: ReadResult<String>, limitations: MutableList<String>): CpuProfile {
        val primaryAbi = abis.firstOrNull() ?: "unknown"
        val architecture = when (primaryAbi) {
            "arm64-v8a" -> CpuArchitecture.ARM64
            "armeabi-v7a", "armeabi" -> CpuArchitecture.ARM32
            "x86_64" -> CpuArchitecture.X86_64
            "x86" -> CpuArchitecture.X86
            else -> CpuArchitecture.UNKNOWN
        }
        val available = source.availableProcessors().coerceAtLeast(1)

        if (cpuInfo is ReadResult.Failed) {
            limitations += "CPU model, microarchitecture and instruction sets unavailable: ${cpuInfo.reason}. " +
                "Backend suitability is judged from the ABI only."
            return CpuProfile(
                architecture, primaryAbi, available,
                Detection.Unavailable(cpuInfo.reason), emptyMap(), Detection.Unavailable(cpuInfo.reason),
            )
        }
        val text = (cpuInfo as ReadResult.Ok).value
        val parsed = CpuInfoParser.parse(text)
        val coreTypes = parsed.cores.mapNotNull { it.microarchitecture }.groupingBy { it }.eachCount()
        val unnamed = parsed.cores.count { it.microarchitecture == null }
        if (unnamed > 0) {
            limitations += "$unnamed core(s) have an implementer/part ID not in the lookup table (only Arm Ltd. cores are named); they are counted but not named."
        }
        val sets = CpuInfoParser.instructionSets(CpuInfoParser.parseFeatureSetsPerCore(text))
        val model: Detection<String> = parsed.modelName
            ?.let { Detection.Available(it, Provenance.DETECTED, "/proc/cpuinfo") }
            ?: Detection.Unavailable("This kernel does not print a CPU/Hardware name in /proc/cpuinfo")
        return CpuProfile(
            architecture = architecture,
            primaryAbi = primaryAbi,
            coreCount = maxOf(available, parsed.cores.size),
            model = model,
            coreTypes = coreTypes,
            instructionSets = sets?.let { Detection.Available(it, Provenance.DETECTED, "/proc/cpuinfo Features (intersection of all cores)") }
                ?: Detection.Unavailable("No 'Features' line in /proc/cpuinfo"),
        )
    }

    private fun soc(build: BuildInfo): SocProfile {
        val (vendor, provenance) = SocClassifier.classify(build)
        val vendorDetection: Detection<SocVendor> = if (vendor == SocVendor.UNKNOWN) {
            Detection.Unavailable("Could not map Build.SOC_MANUFACTURER='${build.socManufacturer}', HARDWARE='${build.hardware}', BOARD='${build.board}' to a known SoC vendor")
        } else {
            Detection.Available(vendor, provenance, if (provenance == Provenance.DETECTED) "Build.SOC_MANUFACTURER" else "Build.HARDWARE/BOARD naming rules")
        }
        val model: Detection<String> = build.socModel?.takeIf { it.isNotBlank() && !it.equals("unknown", true) }
            ?.let { Detection.Available(it, Provenance.DETECTED, "Build.SOC_MODEL") }
            ?: build.hardware.takeIf { it.isNotBlank() && !it.equals("unknown", true) }
                ?.let { Detection.Available(it, Provenance.INFERRED, "Build.HARDWARE (platform codename, not a marketing name)") }
            ?: Detection.Unavailable("No SoC model exposed (Build.SOC_MODEL needs API 31+)")
        return SocProfile(vendorDetection, model)
    }

    private fun memory(memInfo: ReadResult<String>): Detection<MemoryProfile> {
        val parsed = (memInfo as? ReadResult.Ok)?.let { MemInfoParser.parse(it.value) }
        val swap: Detection<Long> = parsed?.swapTotalBytes
            ?.let { Detection.Available(it, Provenance.DETECTED, "/proc/meminfo SwapTotal (includes ZRAM; read-only)") }
            ?: Detection.Unavailable((memInfo as? ReadResult.Failed)?.reason ?: "SwapTotal missing")

        return when (val am = guard("ActivityManager") { source.systemMemory() }) {
            is ReadResult.Ok -> Detection.Available(
                MemoryProfile(am.value.totalBytes, am.value.availableBytes, am.value.lowMemory, am.value.thresholdBytes, swap),
                Provenance.DETECTED, "ActivityManager.getMemoryInfo",
            )
            is ReadResult.Failed -> {
                val total = parsed?.memTotalBytes
                val avail = parsed?.memAvailableBytes
                if (total != null && avail != null) {
                    Detection.Available(
                        MemoryProfile(total, avail, lowMemory = false, lowMemoryThresholdBytes = 0L, swapTotalBytes = swap),
                        Provenance.DETECTED, "/proc/meminfo (ActivityManager failed: ${am.reason})",
                    )
                } else {
                    Detection.Unavailable("ActivityManager: ${am.reason}; /proc/meminfo: ${(memInfo as? ReadResult.Failed)?.reason ?: "MemTotal/MemAvailable missing"}")
                }
            }
        }
    }

    private fun gpu() = when (val r = guard("EGL") { source.gpuProbe() }) {
        is ReadResult.Failed -> Detection.Unavailable(r.reason)
        is ReadResult.Ok -> {
            val id = GpuClassifier.classify(r.value.renderer, r.value.vendor, r.value.version)
            Detection.Available(id, id.vendorProvenance, "GLES20.glGetString on an offscreen EGL context")
        }
    }

    private fun vulkan(limitations: MutableList<String>): VulkanProfile {
        val extensions = Detection.Unavailable(
            "Vulkan device extensions require vkEnumerateDeviceExtensionProperties (native code); added with the JNI layer in Phase 3",
        )
        return when (val r = guard("PackageManager") { source.vulkanFeatures() }) {
            is ReadResult.Failed -> {
                limitations += "Vulkan support could not be determined: ${r.reason}"
                VulkanProfile(false, null, null, null, extensions)
            }
            is ReadResult.Ok -> VulkanProfile(
                probeSucceeded = true,
                apiVersion = r.value.packedVersion?.let(VulkanVersion::fromPacked),
                hardwareLevel = r.value.level,
                computeSupported = r.value.computeDeclared,
                extensions = extensions,
            )
        }
    }

    private fun storage(): Detection<StorageProfile> = when (val r = guard("StatFs") { source.storage() }) {
        is ReadResult.Failed -> Detection.Unavailable(r.reason)
        is ReadResult.Ok -> Detection.Available(
            StorageProfile(r.value.totalBytes, r.value.availableBytes), Provenance.DETECTED, "StatFs on filesDir",
        )
    }

    /** Converts unexpected exceptions from a source into [ReadResult.Failed] so profiling never crashes. */
    private inline fun <T> guard(label: String, block: () -> ReadResult<T>): ReadResult<T> =
        try {
            block()
        } catch (e: Exception) {
            ReadResult.Failed("$label threw ${e.javaClass.simpleName}: ${e.message}")
        }

    companion object {
        val STATIC_LIMITATIONS = listOf(
            "GPU utilization, GPU clocks and GPU temperature are not exposed to unrooted apps; they are never reported.",
            "Per-core CPU frequency/governor reads are blocked on many Android versions; only static CPU facts are used.",
            "Vulkan driver version and device extensions are not available from Java APIs; native probing arrives in Phase 3.",
            "ZRAM/swap size is visible read-only; an unrooted app cannot change it.",
        )
    }
}
