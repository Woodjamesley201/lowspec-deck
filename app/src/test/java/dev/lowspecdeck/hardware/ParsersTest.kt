package dev.lowspecdeck.hardware

import dev.lowspecdeck.model.ComponentVersion
import dev.lowspecdeck.model.GpuVendor
import dev.lowspecdeck.model.Provenance
import dev.lowspecdeck.model.SocVendor
import dev.lowspecdeck.model.VulkanVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParsersTest {

    @Test fun cpuInfo_countsCoresAndNamesArmParts() {
        val parsed = CpuInfoParser.parse(Fixtures.cpuInfo8CoreAtomics())
        assertEquals(8, parsed.cores.size)
        assertEquals(6, parsed.cores.count { it.microarchitecture == "Cortex-A55" })
        assertEquals(2, parsed.cores.count { it.microarchitecture == "Cortex-A75" })
        assertEquals("Acme Platform 6000", parsed.modelName)
    }

    @Test fun cpuInfo_withoutHardwareLine_hasNoModel() {
        assertNull(CpuInfoParser.parse(Fixtures.cpuInfo4CoreA53()).modelName)
    }

    @Test fun cpuInfo_unknownImplementerIsNotNamed() {
        val text = "processor : 0\nFeatures : fp asimd\nCPU implementer : 0x51\nCPU part : 0x801\n\n"
        val core = CpuInfoParser.parse(text).cores.single()
        assertEquals(0x51, core.implementer)
        assertNull(core.microarchitecture)
    }

    @Test fun instructionSets_useIntersectionAcrossCores() {
        val sets = CpuInfoParser.instructionSets(CpuInfoParser.parseFeatureSetsPerCore(Fixtures.cpuInfoMixedFeatures()))
        assertNotNull(sets)
        assertTrue(sets!!.asimd)
        assertFalse("atomics is missing on core 1, so it must not be reported", sets.lseAtomics)
    }

    @Test fun instructionSets_emptyInputGivesNull() {
        assertNull(CpuInfoParser.instructionSets(CpuInfoParser.parseFeatureSetsPerCore("garbage")))
    }

    @Test fun memInfo_convertsKbToBytes() {
        val m = MemInfoParser.parse(Fixtures.MEMINFO_6GB)
        assertEquals(5_700_000L * 1024, m.memTotalBytes)
        assertEquals(2_097_148L * 1024, m.swapTotalBytes)
    }

    @Test fun memInfo_missingKeysStayNull() {
        val m = MemInfoParser.parse(Fixtures.MEMINFO_NO_SWAP)
        assertNull(m.swapTotalBytes)
        assertEquals(1_600_000L * 1024, m.memAvailableBytes)
    }

    @Test fun kernelVersion_parsesVendorSuffixes() {
        val k = KernelVersionParser.parse("5.4.147-perf+")!!
        assertEquals(Triple(5, 4, 147), Triple(k.major, k.minor, k.patch))
        assertTrue(k.isAtLeast(4, 19))
        assertFalse(k.isAtLeast(5, 10))
        assertNull(KernelVersionParser.parse("not-a-version"))
    }

    @Test fun vulkanVersion_decodesAndroidPackedValues() {
        assertEquals(VulkanVersion(1, 1, 0), VulkanVersion.fromPacked(0x401000))
        assertEquals(VulkanVersion(1, 0, 3), VulkanVersion.fromPacked(0x400003))
        assertEquals(VulkanVersion(1, 3, 0), VulkanVersion.fromPacked(0x403000))
        assertTrue(VulkanVersion(1, 2, 0) > VulkanVersion(1, 1, 130))
    }

    @Test fun gpu_adreno() {
        val g = GpuClassifier.classify("Adreno (TM) 618", "Qualcomm", "OpenGL ES 3.2")
        assertEquals(GpuVendor.ADRENO, g.vendor)
        assertEquals(618, g.modelNumber)
        assertEquals(Provenance.DETECTED, g.vendorProvenance)
    }

    @Test fun gpu_maliAndXclipseAndPowerVr() {
        assertEquals(GpuVendor.MALI, GpuClassifier.classify("Mali-G52 MC2", "ARM", "").vendor)
        assertEquals(52, GpuClassifier.classify("Mali-G52 MC2", "ARM", "").modelNumber)
        val x = GpuClassifier.classify("Samsung Xclipse 920", "Samsung", "")
        assertEquals(GpuVendor.XCLIPSE, x.vendor)
        assertEquals(920, x.modelNumber)
        assertEquals(GpuVendor.POWERVR, GpuClassifier.classify("PowerVR Rogue GE8320", "Imagination Technologies", "").vendor)
    }

    @Test fun gpu_unknownStaysUnknown() {
        assertEquals(GpuVendor.UNKNOWN, GpuClassifier.classify("llvmpipe (LLVM 15)", "Mesa", "").vendor)
    }

    @Test fun gpu_vendorFallbackIsMarkedInferred() {
        val g = GpuClassifier.classify("Some Renderer", "Qualcomm", "")
        assertEquals(GpuVendor.ADRENO, g.vendor)
        assertEquals(Provenance.INFERRED, g.vendorProvenance)
    }

    @Test fun soc_prefersExplicitManufacturer() {
        val b = BuildInfo("a", "a", "m", "d", "weird", "weird", "MediaTek", "MT6769")
        assertEquals(SocVendor.MEDIATEK to Provenance.DETECTED, SocClassifier.classify(b))
    }

    @Test fun soc_inferredFromBoardNames() {
        fun v(hw: String, board: String) = SocClassifier.classify(BuildInfo("a", "a", "m", "d", hw, board, null, null))
        assertEquals(SocVendor.QUALCOMM to Provenance.INFERRED, v("qcom", "bengal"))
        assertEquals(SocVendor.MEDIATEK to Provenance.INFERRED, v("mt6769z", "k69v1"))
        assertEquals(SocVendor.SAMSUNG_EXYNOS to Provenance.INFERRED, v("exynos850", "exynos850"))
        assertEquals(SocVendor.UNKNOWN, v("zzz", "yyy").first)
    }

    @Test fun componentVersion_parsingAndOrdering() {
        assertEquals(listOf(0, 4, 4), ComponentVersion.parse("v0.4.4")!!.parts)
        assertEquals(listOf(2612, 1), ComponentVersion.parse("FEX-2612.1")!!.parts)
        assertTrue(ComponentVersion.parse("0.4.10")!! > ComponentVersion.parse("0.4.4")!!)
        assertTrue(ComponentVersion.parse("3.2")!! < ComponentVersion.parse("3.2.1")!!)
        assertNull(ComponentVersion.parse("none"))
    }
}
