package dev.lowspecdeck.ui

import dev.lowspecdeck.config.LowSpecConfigGenerator
import dev.lowspecdeck.model.BackendConfig
import dev.lowspecdeck.model.DeviceClassification
import dev.lowspecdeck.model.Detection
import dev.lowspecdeck.model.GeneratedConfig
import dev.lowspecdeck.model.HardwareProfile

/** Plain-text rendering shared by the UI and logs. Provenance is always shown next to values. */
object ReportFormatter {
    private fun <T> Detection<T>.show(format: (T) -> String = { it.toString() }): String = when (this) {
        is Detection.Available -> "${format(value)}  [${provenance.name.lowercase()}: $source]"
        is Detection.Unavailable -> "unavailable ($reason)"
    }

    private fun mib(bytes: Long) = "${bytes / (1024 * 1024)} MiB"

    fun profileReport(p: HardwareProfile, c: DeviceClassification): String = buildString {
        appendLine("== DEVICE ==")
        appendLine("${p.device.manufacturer} ${p.device.model} (${p.device.device})")
        appendLine("Android API ${p.execution.androidApiLevel}, targetSdk ${p.execution.targetSdk}, 64-bit process: ${p.execution.is64BitProcess}")
        appendLine("Exec from app data: ${p.execution.appDataExecAllowed.show()}")
        appendLine("Kernel: ${p.kernel.show { it.raw }}")
        appendLine("ABIs: ${p.abis.joinToString()}")
        appendLine()
        appendLine("== CPU / SoC ==")
        appendLine("Arch: ${p.cpu.architecture}, cores: ${p.cpu.coreCount}")
        appendLine("Model: ${p.cpu.model.show()}")
        appendLine("Core types: ${if (p.cpu.coreTypes.isEmpty()) "none identified" else p.cpu.coreTypes.entries.joinToString { "${it.key} x${it.value}" }}")
        appendLine("ISA: ${p.cpu.instructionSets.show { s -> "asimd=${s.asimd} aes=${s.aes} crc32=${s.crc32} lse=${s.lseAtomics} dotprod=${s.dotProduct}" }}")
        appendLine("SoC vendor: ${p.soc.vendor.show()}")
        appendLine("SoC model: ${p.soc.model.show()}")
        appendLine()
        appendLine("== MEMORY / STORAGE ==")
        appendLine("RAM: ${p.memory.show { "total ${mib(it.totalBytes)}, available ${mib(it.availableBytes)}, lowMemory=${it.lowMemory}" }}")
        (p.memory as? Detection.Available)?.value?.let { appendLine("Swap/ZRAM (read-only): ${it.swapTotalBytes.show { b -> mib(b) }}") }
        appendLine("App storage: ${p.storage.show { "free ${mib(it.appStorageAvailableBytes)} of ${mib(it.appStorageTotalBytes)}" }}")
        appendLine()
        appendLine("== GPU / VULKAN ==")
        appendLine("GPU: ${p.gpu.identity.show { "${it.vendor} - ${it.renderer} (GL vendor '${it.glVendor}', ${it.glVersion})" }}")
        appendLine("Vulkan: ${p.vulkan.apiVersion?.toString() ?: if (p.vulkan.probeSucceeded) "not declared" else "unknown"}" +
            " level=${p.vulkan.hardwareLevel ?: "n/a"} compute=${p.vulkan.computeSupported ?: "n/a"}  [detected: system feature flags, not runtime-verified]")
        appendLine("Vulkan extensions: ${p.vulkan.extensions.show()}")
        appendLine()
        appendLine("== CLASSIFICATION ==")
        appendLine("Tier: ${c.tier}")
        appendLine("Box64: ${c.box64.status} - ${c.box64.reasons.joinToString(" ")}")
        appendLine("FEX-Emu: ${c.fexEmu.status} - ${c.fexEmu.reasons.joinToString(" ")}")
        c.blockers.forEach { appendLine("BLOCKER: $it") }
        c.warnings.forEach { appendLine("WARNING: $it") }
        appendLine()
        appendLine("== NOT AVAILABLE WITHOUT ROOT ==")
        p.limitations.forEach { appendLine("- $it") }
    }

    fun configReport(g: GeneratedConfig): String = buildString {
        appendLine("== GENERATED CONFIG (preset ${g.preset}) ==")
        appendLine("Launchable: ${g.launchable}, backend: ${g.selectedBackend ?: "none"}")
        g.blockers.forEach { appendLine("BLOCKER: $it") }
        g.warnings.forEach { appendLine("WARNING: $it") }
        appendLine()
        appendLine("-- Resource limits --")
        val l = g.limits
        appendLine("CPU thread limit: ${l.cpuThreadLimit.value} [${l.cpuThreadLimit.provenance.name.lowercase()}]")
        appendLine("DXVK compiler threads: ${l.dxvkCompilerThreads.value}")
        appendLine("Shader cache max: ${mib(l.shaderCacheMaxBytes.value)}")
        appendLine("Free RAM wanted before launch: ${mib(l.preLaunchMinAvailableRamBytes.value)}")
        appendLine("Target FPS: ${if (l.targetFps.value == 0) "uncapped" else l.targetFps.value}, render scale ${l.renderScale.value}")
        appendLine("Full Steam client advised: ${l.fullClientModeAdvised}")
        appendLine()
        appendLine("-- Vulkan drivers (nothing auto-selected) --")
        g.vulkan.candidates.forEach { appendLine("${it.option}: ${it.status} - ${it.reason}") }
        g.vulkan.selectionError?.let { appendLine("ERROR: $it") }
        appendLine("DXVK: ${g.dxvkRecommendation}")
        appendLine()
        g.box64?.let { backend("Box64", it) }
        g.fexEmu?.let { backend("FEX-Emu", it) }
        appendLine("-- Environment for selected backend --")
        append(LowSpecConfigGenerator.toEnvFile(g.environment()))
        if (g.dxvkConf.isNotEmpty()) {
            appendLine()
            appendLine("-- dxvk.conf --")
            append(LowSpecConfigGenerator.toDxvkConfFile(g.dxvkConf))
        }
    }

    private fun StringBuilder.backend(name: String, b: BackendConfig) {
        appendLine("-- $name: ${b.status}, version verified: ${b.versionVerified} --")
        b.notes.forEach { appendLine("note: $it") }
        b.fexConfigJson?.let { appendLine("Config.json: $it") }
        appendLine()
    }
}
