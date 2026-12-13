package dev.lowspecdeck.hardware

import dev.lowspecdeck.model.CpuArchitecture
import dev.lowspecdeck.model.Detection
import dev.lowspecdeck.model.GpuVendor
import dev.lowspecdeck.model.Provenance
import dev.lowspecdeck.model.ReadResult
import dev.lowspecdeck.model.SocVendor
import dev.lowspecdeck.model.VulkanVersion
import dev.lowspecdeck.model.valueOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareProfilerTest {

    private fun profile(source: FakeHardwareSource = FakeHardwareSource()) = HardwareProfiler(source).profile()

    @Test fun normalizesATypicalDevice() {
        val p = profile()
        assertEquals(CpuArchitecture.ARM64, p.cpu.architecture)
        assertEquals(8, p.cpu.coreCount)
        assertEquals(mapOf("Cortex-A55" to 6, "Cortex-A75" to 2), p.cpu.coreTypes)
        assertTrue(p.cpu.instructionSets.valueOrNull!!.lseAtomics)
        assertEquals(GpuVendor.ADRENO, p.gpu.vendor)
        assertEquals(VulkanVersion(1, 1, 0), p.vulkan.apiVersion)
        assertEquals(4, p.kernel.valueOrNull!!.major)
        assertEquals(5_700_000_000L, p.memory.valueOrNull!!.totalBytes)
        assertEquals(2_097_148L * 1024, p.memory.valueOrNull!!.swapTotalBytes.valueOrNull)
        assertEquals(SocVendor.QUALCOMM, p.soc.vendor.valueOrNull)
    }

    @Test fun socModelFromBuildFieldIsDetected_boardFallbackIsInferred() {
        val withModel = profile(FakeHardwareSource(build = BuildInfo("a", "a", "m", "d", "qcom", "b", "QTI", "SM6115")))
        val m = withModel.soc.model as Detection.Available
        assertEquals("SM6115", m.value)
        assertEquals(Provenance.DETECTED, m.provenance)

        val fallback = profile().soc.model as Detection.Available
        assertEquals(Provenance.INFERRED, fallback.provenance)
    }

    @Test fun vulkanExtensionsAreExplicitlyUnavailableInPhase1() {
        assertTrue(profile().vulkan.extensions is Detection.Unavailable)
    }

    @Test fun missingVulkanFeatureMeansNoVersion_notAFailure() {
        val p = profile(FakeHardwareSource(vulkan = ReadResult.Ok(VulkanFeatureInfo(null, null, false))))
        assertTrue(p.vulkan.probeSucceeded)
        assertNull(p.vulkan.apiVersion)
    }

    @Test fun vulkanProbeFailureIsNotTreatedAsNoVulkan() {
        val p = profile(FakeHardwareSource(vulkan = ReadResult.Failed("boom")))
        assertTrue(!p.vulkan.probeSucceeded)
        assertTrue(p.limitations.any { it.contains("Vulkan support could not be determined") })
    }

    @Test fun cpuInfoReadFailureDegradesGracefully() {
        val p = profile(FakeHardwareSource(cpuInfo = ReadResult.Failed("EACCES")))
        assertEquals(CpuArchitecture.ARM64, p.cpu.architecture)
        assertTrue(p.cpu.instructionSets is Detection.Unavailable)
        assertTrue(p.cpu.coreTypes.isEmpty())
        assertEquals(8, p.cpu.coreCount)
        assertTrue(p.limitations.any { it.contains("EACCES") })
    }

    @Test fun exceptionsFromTheSourceAreContained() {
        val p = profile(FakeHardwareSource(throwOnCpuInfo = true))
        assertTrue(p.cpu.model is Detection.Unavailable)
        assertTrue(p.limitations.any { it.contains("SecurityException") })
    }

    @Test fun memoryFallsBackToProcMeminfoWhenActivityManagerFails() {
        val p = profile(FakeHardwareSource(memory = ReadResult.Failed("no service")))
        val m = p.memory as Detection.Available
        assertEquals(5_700_000L * 1024, m.value.totalBytes)
        assertTrue(m.source.contains("/proc/meminfo"))
    }

    @Test fun memoryUnavailableWhenBothSourcesFail() {
        val p = profile(FakeHardwareSource(memory = ReadResult.Failed("x"), memInfo = ReadResult.Failed("y")))
        assertTrue(p.memory is Detection.Unavailable)
    }

    @Test fun gpuProbeFailureYieldsUnknownVendor() {
        val p = profile(FakeHardwareSource(gpu = ReadResult.Failed("no EGL")))
        assertEquals(GpuVendor.UNKNOWN, p.gpu.vendor)
    }

    @Test fun coreCountUsesLargerOfRuntimeAndCpuInfo() {
        val p = profile(FakeHardwareSource(processors = 4))
        assertEquals(8, p.cpu.coreCount)
    }

    @Test fun execFromAppDataInference() {
        assertEquals(true, profile(FakeHardwareSource(api = 33, target = 28)).execution.appDataExecAllowed.valueOrNull)
        assertEquals(false, profile(FakeHardwareSource(api = 33, target = 34)).execution.appDataExecAllowed.valueOrNull)
        assertEquals(true, profile(FakeHardwareSource(api = 28, target = 34)).execution.appDataExecAllowed.valueOrNull)
    }

    @Test fun armv7DeviceIsNotArm64() {
        val p = profile(FakeHardwareSource(abis = listOf("armeabi-v7a")))
        assertEquals(CpuArchitecture.ARM32, p.cpu.architecture)
    }

    @Test fun staticLimitationsAlwaysPresent() {
        val p = profile()
        assertNotNull(p.limitations.firstOrNull { it.contains("GPU utilization") })
    }
}
