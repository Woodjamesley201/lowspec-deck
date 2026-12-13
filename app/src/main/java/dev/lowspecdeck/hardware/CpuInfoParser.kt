package dev.lowspecdeck.hardware

import dev.lowspecdeck.model.CpuCore
import dev.lowspecdeck.model.InstructionSets

/** Parsed content of /proc/cpuinfo (AArch64 layout). Pure function of the input text. */
data class ParsedCpuInfo(
    val cores: List<CpuCore>,
    val features: Set<String>,
    /** "Hardware" or "model name" line when the kernel prints one. Many Android kernels do not. */
    val modelName: String?,
)

object CpuInfoParser {

    /** (CPU implementer, CPU part) -> name. Only ARM Ltd. (0x41) parts that are documented by Arm. */
    private val armParts = mapOf(
        0xd03 to "Cortex-A53", 0xd04 to "Cortex-A35", 0xd05 to "Cortex-A55",
        0xd07 to "Cortex-A57", 0xd08 to "Cortex-A72", 0xd09 to "Cortex-A73",
        0xd0a to "Cortex-A75", 0xd0b to "Cortex-A76", 0xd0d to "Cortex-A77",
        0xd41 to "Cortex-A78", 0xd44 to "Cortex-X1", 0xd46 to "Cortex-A510",
        0xd47 to "Cortex-A710", 0xd48 to "Cortex-X2", 0xd4d to "Cortex-A715",
        0xd4e to "Cortex-X3",
    )
    private const val IMPLEMENTER_ARM = 0x41

    fun parse(text: String): ParsedCpuInfo {
        val cores = ArrayList<CpuCore>()
        var features: Set<String> = emptySet()
        var modelName: String? = null

        // Blocks are separated by blank lines; the trailing block may carry "Hardware"/"Serial".
        for (block in text.split(Regex("\\r?\\n\\s*\\r?\\n"))) {
            val fields = HashMap<String, String>()
            for (line in block.lineSequence()) {
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                fields[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
            if (fields.isEmpty()) continue

            fields["hardware"]?.takeIf { it.isNotBlank() }?.let { modelName = it }
            fields["model name"]?.takeIf { it.isNotBlank() && modelName == null }?.let { modelName = it }

            val processor = fields["processor"]?.toIntOrNull()
            if (processor != null) {
                val implementer = parseHex(fields["cpu implementer"])
                val part = parseHex(fields["cpu part"])
                val name = if (implementer == IMPLEMENTER_ARM && part != null) armParts[part] else null
                cores += CpuCore(processor, implementer, part, name)
                fields["features"]?.let { line ->
                    // Union across cores: on heterogeneous SoCs a flag may be missing from little cores.
                    features = features + line.split(Regex("\\s+")).filter { it.isNotEmpty() }
                }
            }
        }
        return ParsedCpuInfo(cores.sortedBy { it.index }, features, modelName)
    }

    /**
     * Intersection semantics matter for translators: they must only rely on instructions present on
     * every core. This parser therefore receives per-core feature sets via [parseFeatureSetsPerCore].
     */
    fun parseFeatureSetsPerCore(text: String): List<Set<String>> =
        text.split(Regex("\\r?\\n\\s*\\r?\\n")).mapNotNull { block ->
            val line = block.lineSequence().firstOrNull { it.trimStart().lowercase().startsWith("features") }
                ?: return@mapNotNull null
            val idx = line.indexOf(':')
            if (idx < 0) null else line.substring(idx + 1).trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
        }

    /** Flags are reported as the intersection across all cores. */
    fun instructionSets(perCore: List<Set<String>>): InstructionSets? {
        if (perCore.isEmpty()) return null
        val common = perCore.reduce { a, b -> a intersect b }
        return InstructionSets(
            asimd = "asimd" in common,
            aes = "aes" in common,
            pmull = "pmull" in common,
            sha2 = "sha2" in common,
            crc32 = "crc32" in common,
            lseAtomics = "atomics" in common,
            dotProduct = "asimddp" in common,
            raw = common,
        )
    }

    private fun parseHex(value: String?): Int? {
        val v = value?.trim()?.lowercase() ?: return null
        return v.removePrefix("0x").toIntOrNull(16)
    }
}
