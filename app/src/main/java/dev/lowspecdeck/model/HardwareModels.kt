package dev.lowspecdeck.model

enum class CpuArchitecture { ARM64, ARM32, X86_64, X86, UNKNOWN }

enum class GpuVendor { ADRENO, MALI, XCLIPSE, POWERVR, UNKNOWN }

enum class SocVendor { QUALCOMM, MEDIATEK, SAMSUNG_EXYNOS, GOOGLE_TENSOR, UNISOC, HISILICON, UNKNOWN }

data class KernelVersion(val major: Int, val minor: Int, val patch: Int, val raw: String) {
    fun isAtLeast(maj: Int, min: Int): Boolean = major > maj || (major == maj && minor >= min)
}

/** Vulkan API version as packed by Android: (major shl 22) or (minor shl 12) or patch. */
data class VulkanVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<VulkanVersion> {
    override fun compareTo(other: VulkanVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        fun fromPacked(packed: Int): VulkanVersion =
            VulkanVersion((packed ushr 22) and 0x7F, (packed ushr 12) and 0x3FF, packed and 0xFFF)
    }
}

data class DeviceIdentity(
    val manufacturer: String,
    val brand: String,
    val model: String,
    val device: String,
    val buildHardware: String,
    val buildBoard: String,
)

data class CpuCore(
    val index: Int,
    val implementer: Int?,
    val part: Int?,
    /** Marketing name such as "Cortex-A55" when the implementer/part pair is in the lookup table. */
    val microarchitecture: String?,
)

/**
 * Instruction-set flags taken from the "Features" line of /proc/cpuinfo (AArch64 spelling).
 * These describe the CPU, not what a translation layer will do with it.
 */
data class InstructionSets(
    val asimd: Boolean,
    val aes: Boolean,
    val pmull: Boolean,
    val sha2: Boolean,
    val crc32: Boolean,
    /** ARMv8.1 Large System Extensions (cpuinfo flag "atomics"). */
    val lseAtomics: Boolean,
    /** ARMv8.2 dot product (cpuinfo flag "asimddp"). */
    val dotProduct: Boolean,
    val raw: Set<String>,
)

data class CpuProfile(
    val architecture: CpuArchitecture,
    val primaryAbi: String,
    val coreCount: Int,
    val model: Detection<String>,
    /** Core counts per microarchitecture name, e.g. {"Cortex-A55"=4, "Cortex-A76"=2}. */
    val coreTypes: Map<String, Int>,
    val instructionSets: Detection<InstructionSets>,
)

data class SocProfile(
    val vendor: Detection<SocVendor>,
    val model: Detection<String>,
)

data class MemoryProfile(
    val totalBytes: Long,
    val availableBytes: Long,
    /** True when Android currently reports the system as low on memory. */
    val lowMemory: Boolean,
    val lowMemoryThresholdBytes: Long,
    /** Swap/ZRAM size as seen in /proc/meminfo. Read-only; this app never changes it. */
    val swapTotalBytes: Detection<Long>,
)

data class GpuIdentity(
    val vendor: GpuVendor,
    val renderer: String,
    val glVendor: String,
    val glVersion: String,
    /** Product number when parseable (Adreno 618 -> 618, Xclipse 920 -> 920). */
    val modelNumber: Int?,
    /** Marketing family from the renderer string, e.g. "Mali-G52 MC2" or "Adreno (TM) 618". */
    val family: String,
    val vendorProvenance: Provenance,
)

data class GpuProfile(val identity: Detection<GpuIdentity>) {
    val vendor: GpuVendor get() = identity.valueOrNull?.vendor ?: GpuVendor.UNKNOWN
}

data class VulkanProfile(
    /** False when the system feature list could not be read, so "no Vulkan" must not be concluded. */
    val probeSucceeded: Boolean,
    /** Null when the device does not declare android.hardware.vulkan.version (or the probe failed). */
    val apiVersion: VulkanVersion?,
    val hardwareLevel: Int?,
    val computeSupported: Boolean?,
    /**
     * Device extensions need vkEnumerateDeviceExtensionProperties, which is only reachable from
     * native code. That arrives with the JNI layer in Phase 3, so this is Unavailable in Phase 1.
     */
    val extensions: Detection<Set<String>>,
)

data class StorageProfile(val appStorageTotalBytes: Long, val appStorageAvailableBytes: Long)

/** What this process is allowed to execute from its own data directory. */
data class ExecutionEnvironment(
    val androidApiLevel: Int,
    val targetSdk: Int,
    val is64BitProcess: Boolean,
    /**
     * Android 10+ blocks execve() from the app data directory for apps with targetSdk >= 29.
     * This value is inferred from API level and targetSdk, not from an actual exec attempt.
     */
    val appDataExecAllowed: Detection<Boolean>,
)

data class HardwareProfile(
    val device: DeviceIdentity,
    val execution: ExecutionEnvironment,
    val kernel: Detection<KernelVersion>,
    val abis: List<String>,
    val cpu: CpuProfile,
    val soc: SocProfile,
    val memory: Detection<MemoryProfile>,
    val gpu: GpuProfile,
    val vulkan: VulkanProfile,
    val storage: Detection<StorageProfile>,
    /** Metrics the platform does not expose to an unrooted app, with the alternative used. */
    val limitations: List<String>,
)
