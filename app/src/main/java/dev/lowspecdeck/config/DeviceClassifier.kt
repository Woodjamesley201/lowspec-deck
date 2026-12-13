package dev.lowspecdeck.config

import dev.lowspecdeck.model.BackendSupport
import dev.lowspecdeck.model.CpuArchitecture
import dev.lowspecdeck.model.DeviceClassification
import dev.lowspecdeck.model.DeviceTier
import dev.lowspecdeck.model.HardwareProfile
import dev.lowspecdeck.model.SupportStatus
import dev.lowspecdeck.model.VulkanVersion
import dev.lowspecdeck.model.valueOrNull

/**
 * Turns a [HardwareProfile] into a capability verdict. Pure and deterministic.
 *
 * RAM thresholds apply to the figure Android reports (ActivityManager.totalMem), which is lower than the
 * marketing size because the kernel, modem and GPU carve out memory. A "4 GB" phone typically reports
 * roughly 3.5 to 3.9 GiB and a "6 GB" phone roughly 5.3 to 5.8 GiB; the cut-offs sit between those bands.
 * They are generic heuristics, not device-specific rules.
 */
object DeviceClassifier {
    private const val GIB = 1024L * 1024L * 1024L
    const val MIN_SUPPORTED_RAM_BYTES = 3 * GIB
    const val LOW_4GB_CEILING_BYTES = (4.75 * GIB).toLong()
    const val LOW_6GB_CEILING_BYTES = (6.5 * GIB).toLong()
    val MIN_VULKAN = VulkanVersion(1, 1, 0)

    fun classify(profile: HardwareProfile): DeviceClassification {
        val blockers = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val notes = mutableListOf<String>()

        // CPU architecture / process bitness
        val arm64 = profile.cpu.architecture == CpuArchitecture.ARM64
        if (!arm64) blockers += "CPU ABI is '${profile.cpu.primaryAbi}'. Box64 and FEX-Emu builds used here target ARM64 only."
        if (!profile.execution.is64BitProcess) blockers += "The app is running as a 32-bit process; a 64-bit process is required."

        // Executing downloaded runtimes from app storage
        if (profile.execution.appDataExecAllowed.valueOrNull == false) {
            blockers += "Android ${profile.execution.androidApiLevel} blocks executing files from app data for targetSdk ${profile.execution.targetSdk}."
        }

        // RAM tier
        val tier = when (val m = profile.memory) {
            is dev.lowspecdeck.model.Detection.Available -> {
                val total = m.value.totalBytes
                when {
                    total < MIN_SUPPORTED_RAM_BYTES -> DeviceTier.UNSUPPORTED
                    total < LOW_4GB_CEILING_BYTES -> DeviceTier.LOW_4GB_CLASS
                    total < LOW_6GB_CEILING_BYTES -> DeviceTier.LOW_6GB_CLASS
                    else -> DeviceTier.HIGHER
                }
            }
            is dev.lowspecdeck.model.Detection.Unavailable -> {
                warnings += "RAM could not be measured (${m.reason}); assuming the most conservative usable tier."
                DeviceTier.LOW_4GB_CLASS
            }
        }
        if (tier == DeviceTier.UNSUPPORTED) {
            blockers += "Less than 3 GiB of RAM is visible to Android; Windows game emulation is not viable."
        }
        notes += "Tier $tier from reported total RAM."

        // Vulkan
        val vk = profile.vulkan
        when {
            !vk.probeSucceeded -> warnings += "Vulkan support could not be determined; the graphics pipeline will need a native probe (Phase 3)."
            vk.apiVersion == null -> blockers += "Device does not declare android.hardware.vulkan.version, so Vulkan hardware support is absent."
            vk.apiVersion < MIN_VULKAN -> blockers += "Vulkan ${vk.apiVersion} is below the required 1.1."
            else -> notes += "Vulkan ${vk.apiVersion} declared by the system (not runtime-verified)."
        }

        // Storage
        profile.storage.valueOrNull?.let {
            if (it.appStorageAvailableBytes < 4 * GIB) {
                warnings += "Only ${it.appStorageAvailableBytes / (1024 * 1024)} MiB free in app storage; a root filesystem, Wine and a game prefix typically need several GiB."
            }
        }

        // Low memory warning right now
        profile.memory.valueOrNull?.let {
            if (it.lowMemory) warnings += "Android currently reports low memory; close other apps before launching."
        }

        return DeviceClassification(
            tier = tier,
            box64 = box64Support(profile, arm64),
            fexEmu = fexSupport(profile, arm64),
            blockers = blockers,
            warnings = warnings,
            notes = notes,
        )
    }

    private fun box64Support(profile: HardwareProfile, arm64: Boolean): BackendSupport {
        if (!arm64 || !profile.execution.is64BitProcess) {
            return BackendSupport(SupportStatus.UNSUPPORTED, listOf("Requires a 64-bit ARM process."))
        }
        val reasons = mutableListOf("ARM64 process; Box64's ARM64 dynarec applies.")
        val sets = profile.cpu.instructionSets.valueOrNull
        if (sets == null) reasons += "Instruction sets unknown; not blocking."
        else if (!sets.asimd) reasons += "AdvSIMD (asimd) missing from /proc/cpuinfo; unusual for ARM64 and worth verifying."
        return BackendSupport(SupportStatus.CANDIDATE, reasons)
    }

    private fun fexSupport(profile: HardwareProfile, arm64: Boolean): BackendSupport {
        if (!arm64 || !profile.execution.is64BitProcess) {
            return BackendSupport(SupportStatus.UNSUPPORTED, listOf("Requires a 64-bit ARM process."))
        }
        val reasons = mutableListOf(
            "FEX-Emu inside an Android PRoot environment is experimental here: its kernel and address-space requirements cannot be confirmed without a runtime test (Phase 2).",
        )
        val sets = profile.cpu.instructionSets.valueOrNull
        if (sets != null && !sets.lseAtomics) {
            reasons += "CPU does not advertise ARMv8.1 LSE atomics ('atomics'); this is noted as a risk factor for FEX-Emu and is unverified until a runtime test."
        }
        return BackendSupport(SupportStatus.EXPERIMENTAL, reasons)
    }
}
