package dev.lowspecdeck.hardware

import dev.lowspecdeck.model.ReadResult

/** Test double. Defaults describe a plausible 6 GiB Adreno 6xx device; override per test. */
class FakeHardwareSource(
    var api: Int = 30,
    var target: Int = 28,
    var build: BuildInfo = BuildInfo("Acme", "acme", "A1", "a1", "qcom", "bengal", null, null),
    var abis: List<String> = listOf("arm64-v8a", "armeabi-v7a"),
    var is64: Boolean = true,
    var processors: Int = 8,
    var kernel: ReadResult<String> = ReadResult.Ok("4.19.157-perf+"),
    var cpuInfo: ReadResult<String> = ReadResult.Ok(Fixtures.cpuInfo8CoreAtomics()),
    var memInfo: ReadResult<String> = ReadResult.Ok(Fixtures.MEMINFO_6GB),
    var memory: ReadResult<SystemMemory> = ReadResult.Ok(SystemMemory(5_700_000_000L, 2_400_000_000L, false, 200_000_000L)),
    var gpu: ReadResult<GpuProbe> = ReadResult.Ok(GpuProbe("Adreno (TM) 619", "Qualcomm", "OpenGL ES 3.2 V@0502.0")),
    var vulkan: ReadResult<VulkanFeatureInfo> = ReadResult.Ok(VulkanFeatureInfo(0x401000, 1, true)),
    var storage: ReadResult<StorageSnapshot> = ReadResult.Ok(StorageSnapshot(50_000_000_000L, 20_000_000_000L)),
    var throwOnCpuInfo: Boolean = false,
) : HardwareSource {
    override fun androidApiLevel() = api
    override fun targetSdk() = target
    override fun buildInfo() = build
    override fun supportedAbis() = abis
    override fun is64BitProcess() = is64
    override fun availableProcessors() = processors
    override fun kernelRelease() = kernel
    override fun procCpuInfo(): ReadResult<String> = if (throwOnCpuInfo) throw SecurityException("denied") else cpuInfo
    override fun procMemInfo() = memInfo
    override fun systemMemory() = memory
    override fun gpuProbe() = gpu
    override fun vulkanFeatures() = vulkan
    override fun storage() = storage
}

object Fixtures {
    private const val FEATURES_LSE =
        "fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdhp cpuid asimdrdm lrcpc dcpop asimddp"
    private const val FEATURES_NO_LSE = "fp asimd evtstrm aes pmull sha1 sha2 crc32 cpuid"

    /** Synthetic cpuinfo: cores 0-5 Cortex-A55 (0xd05), cores 6-7 Cortex-A75 (0xd0a). */
    fun cpuInfo8CoreAtomics(): String = buildString {
        for (i in 0 until 8) {
            val part = if (i < 6) "0xd05" else "0xd0a"
            append("processor\t: $i\nBogoMIPS\t: 26.00\nFeatures\t: $FEATURES_LSE\n")
            append("CPU implementer\t: 0x41\nCPU architecture: 8\nCPU variant\t: 0x0\nCPU part\t: $part\nCPU revision\t: 0\n\n")
        }
        append("Hardware\t: Acme Platform 6000\n")
    }

    /** Synthetic 4-core Cortex-A53 device without LSE atomics and without a Hardware line. */
    fun cpuInfo4CoreA53(): String = buildString {
        for (i in 0 until 4) {
            append("processor\t: $i\nBogoMIPS\t: 38.40\nFeatures\t: $FEATURES_NO_LSE\n")
            append("CPU implementer\t: 0x41\nCPU architecture: 8\nCPU variant\t: 0x0\nCPU part\t: 0xd03\nCPU revision\t: 4\n\n")
        }
    }

    /** One core is missing "atomics" so the intersection must drop it. */
    fun cpuInfoMixedFeatures(): String =
        "processor\t: 0\nFeatures\t: fp asimd aes atomics\nCPU implementer\t: 0x41\nCPU part\t: 0xd0a\n\n" +
            "processor\t: 1\nFeatures\t: fp asimd aes\nCPU implementer\t: 0x41\nCPU part\t: 0xd05\n\n"

    const val MEMINFO_6GB = "MemTotal:        5700000 kB\nMemFree:          300000 kB\nMemAvailable:    2400000 kB\nSwapTotal:       2097148 kB\nSwapFree:        1500000 kB\n"
    const val MEMINFO_NO_SWAP = "MemTotal:        3700000 kB\nMemAvailable:    1600000 kB\n"
}
