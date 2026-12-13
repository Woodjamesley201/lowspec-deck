package dev.lowspecdeck.config

import dev.lowspecdeck.hardware.BuildInfo
import dev.lowspecdeck.hardware.FakeHardwareSource
import dev.lowspecdeck.hardware.Fixtures
import dev.lowspecdeck.hardware.GpuProbe
import dev.lowspecdeck.hardware.HardwareProfiler
import dev.lowspecdeck.hardware.SystemMemory
import dev.lowspecdeck.hardware.VulkanFeatureInfo
import dev.lowspecdeck.model.BackendVersions
import dev.lowspecdeck.model.ComponentVersion
import dev.lowspecdeck.model.ConfigRequest
import dev.lowspecdeck.model.CpuBackend
import dev.lowspecdeck.model.DeviceTier
import dev.lowspecdeck.model.DriverStatus
import dev.lowspecdeck.model.PerformancePreset
import dev.lowspecdeck.model.Provenance
import dev.lowspecdeck.model.ReadResult
import dev.lowspecdeck.model.RuntimeLayout
import dev.lowspecdeck.model.SupportStatus
import dev.lowspecdeck.model.UserSettings
import dev.lowspecdeck.model.VulkanDriverOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test


class ConfigGeneratorTest {
    private val gen = LowSpecConfigGenerator()
    private val verified = BackendVersions.VERIFIED_AGAINST
    private val gib = 1024L * 1024 * 1024

    private fun request(
        source: FakeHardwareSource = FakeHardwareSource(),
        preset: PerformancePreset? = null,
        versions: BackendVersions = verified,
        user: UserSettings = UserSettings(),
        layout: RuntimeLayout = RuntimeLayout(),
        driver: VulkanDriverOption? = null,
        gameId: String = "default",
    ): ConfigRequest {
        val profile = HardwareProfiler(source).profile()
        return ConfigRequest(profile, DeviceClassifier.classify(profile), preset, versions, layout, user, gameId, driver)
    }

    private fun ram(bytes: Long) = ReadResult.Ok(SystemMemory(bytes, bytes / 2, false, 100_000_000L))

    // ------------------------------------------------------------ classification

    @Test fun tierBoundaries() {
        fun tier(total: Long) = DeviceClassifier.classify(HardwareProfiler(FakeHardwareSource(memory = ram(total))).profile()).tier
        assertEquals(DeviceTier.UNSUPPORTED, tier(2 * gib))
        assertEquals(DeviceTier.LOW_4GB_CLASS, tier((3.7 * gib).toLong()))
        assertEquals(DeviceTier.LOW_6GB_CLASS, tier((5.6 * gib).toLong()))
        assertEquals(DeviceTier.HIGHER, tier(7 * gib))
    }

    @Test fun nonArm64DeviceIsBlockedAndBackendsUnsupported() {
        val c = request(FakeHardwareSource(abis = listOf("x86_64"))).classification
        assertTrue(c.blockers.any { it.contains("ARM64") })
        assertEquals(SupportStatus.UNSUPPORTED, c.box64.status)
        assertEquals(SupportStatus.UNSUPPORTED, c.fexEmu.status)
    }

    @Test fun missingVulkanBlocks_butUnknownVulkanOnlyWarns() {
        val none = request(FakeHardwareSource(vulkan = ReadResult.Ok(VulkanFeatureInfo(null, null, false)))).classification
        assertTrue(none.blockers.any { it.contains("Vulkan") })
        val unknown = request(FakeHardwareSource(vulkan = ReadResult.Failed("x"))).classification
        assertTrue(unknown.blockers.none { it.contains("Vulkan") })
        assertTrue(unknown.warnings.any { it.contains("Vulkan") })
    }

    @Test fun vulkan10IsBelowMinimum() {
        val c = request(FakeHardwareSource(vulkan = ReadResult.Ok(VulkanFeatureInfo(0x400003, 0, false)))).classification
        assertTrue(c.blockers.any { it.contains("below the required 1.1") })
    }

    @Test fun fexIsAlwaysExperimental_andBox64IsCandidate() {
        val c = request().classification
        assertEquals(SupportStatus.CANDIDATE, c.box64.status)
        assertEquals(SupportStatus.EXPERIMENTAL, c.fexEmu.status)
    }

    @Test fun fexWithoutLseAtomicsCarriesARiskNote() {
        val c = request(FakeHardwareSource(cpuInfo = ReadResult.Ok(Fixtures.cpuInfo4CoreA53()), processors = 4)).classification
        assertTrue(c.fexEmu.reasons.any { it.contains("LSE") })
    }

    @Test fun targetSdkAbove28OnApi29PlusIsABlocker() {
        val c = request(FakeHardwareSource(api = 33, target = 34)).classification
        assertTrue(c.blockers.any { it.contains("blocks executing files from app data") })
    }

    // ------------------------------------------------------------ determinism & presets

    @Test fun generationIsDeterministic() {
        val r = request()
        val a = gen.generate(r)
        val b = gen.generate(r)
        assertEquals(a, b)
        assertEquals(a.environment().toList(), b.environment().toList())
        assertEquals(a.environment().keys.toList(), a.environment().keys.sorted())
    }

    @Test fun defaultPresetFollowsTier() {
        assertEquals(PerformancePreset.CONSERVATIVE, gen.generate(request(FakeHardwareSource(memory = ram((3.7 * gib).toLong())))).preset)
        assertEquals(PerformancePreset.BALANCED, gen.generate(request()).preset)
    }

    @Test fun box64PresetsDifferAndMatchTable() {
        fun env(p: PerformancePreset) = gen.generate(request(preset = p)).box64!!.environment.associate { it.key to it.value }
        val c = env(PerformancePreset.CONSERVATIVE)
        val p = env(PerformancePreset.PERFORMANCE)
        assertEquals("0", c["BOX64_DYNAREC_BIGBLOCK"])
        assertEquals("2", c["BOX64_DYNAREC_SAFEFLAGS"])
        assertEquals("3", p["BOX64_DYNAREC_BIGBLOCK"])
        assertEquals("0", p["BOX64_DYNAREC_SAFEFLAGS"])
        assertEquals("1", c["BOX64_DYNAREC"])
    }

    @Test fun avxOnlyExposedOnHigherTierOutsideConservative() {
        fun avx(src: FakeHardwareSource, p: PerformancePreset) =
            gen.generate(request(src, preset = p)).box64!!.environment.first { it.key == "BOX64_AVX" }.value
        assertEquals("0", avx(FakeHardwareSource(), PerformancePreset.PERFORMANCE))
        assertEquals("2", avx(FakeHardwareSource(memory = ram(8 * gib)), PerformancePreset.PERFORMANCE))
        assertEquals("0", avx(FakeHardwareSource(memory = ram(8 * gib)), PerformancePreset.CONSERVATIVE))
    }

    @Test fun performancePresetOnFourGigDeviceWarns() {
        val g = gen.generate(request(FakeHardwareSource(memory = ram((3.7 * gib).toLong())), preset = PerformancePreset.PERFORMANCE))
        assertTrue(g.warnings.any { it.contains("4 GB-class") })
    }

    // ------------------------------------------------------------ version gating

    @Test fun unknownOrOldBox64VersionGeneratesNoVariables() {
        val none = gen.generate(request(versions = BackendVersions())).box64!!
        assertFalse(none.versionVerified)
        assertTrue(none.environment.isEmpty())
        val old = gen.generate(request(versions = BackendVersions(box64 = ComponentVersion.parse("0.2.8")))).box64!!
        assertTrue(old.environment.isEmpty())
        assertTrue(old.notes.any { it.contains("older than") })
    }

    @Test fun fexConfigOnlyForVerifiedVersion_andNeverDisablesTso() {
        val ok = gen.generate(request()).fexEmu!!
        assertTrue(ok.versionVerified)
        assertEquals("{\"Config\":{\"Multiblock\":\"1\",\"TSOEnabled\":\"1\",\"X87ReducedPrecision\":\"0\"}}", ok.fexConfigJson)
        val unknown = gen.generate(request(versions = BackendVersions(box64 = verified.box64))).fexEmu!!
        assertNull(unknown.fexConfigJson)
        for (p in PerformancePreset.values()) {
            assertTrue(gen.generate(request(preset = p)).fexEmu!!.fexConfigJson!!.contains("\"TSOEnabled\":\"1\""))
        }
    }

    @Test fun dxvkConfOnlyForVerifiedVersion() {
        assertTrue(gen.generate(request(versions = BackendVersions(box64 = verified.box64))).dxvkConf.isEmpty())
        val g = gen.generate(request(preset = PerformancePreset.CONSERVATIVE))
        assertEquals(listOf("dxvk.maxFrameRate", "dxvk.numCompilerThreads"), g.dxvkConf.map { it.key })
        assertEquals("30", g.dxvkConf.first { it.key == "dxvk.maxFrameRate" }.value)
        assertTrue(g.environment().containsKey("DXVK_CONFIG_FILE"))
    }

    @Test fun uncappedFpsOmitsFrameRateKey() {
        val g = gen.generate(request(preset = PerformancePreset.PERFORMANCE))
        assertTrue(g.dxvkConf.none { it.key == "dxvk.maxFrameRate" })
    }

    @Test fun dxvkRecommendationFollowsVulkanVersion() {
        val v11 = gen.generate(request()).dxvkRecommendation
        assertTrue(v11.contains("1.10.x"))
        val v13 = gen.generate(request(FakeHardwareSource(vulkan = ReadResult.Ok(VulkanFeatureInfo(0x403000, 1, true))))).dxvkRecommendation
        assertTrue(v13.contains("2.x/3.x"))
    }

    @Test fun dxvk2OnVulkan11WarnsAboutDriverRequirement() {
        assertTrue(gen.generate(request()).warnings.any { it.contains("Vulkan 1.3") })
    }

    // ------------------------------------------------------------ backend selection

    @Test fun defaultsToBox64_userPreferenceHonoured() {
        assertEquals(CpuBackend.BOX64, gen.generate(request()).selectedBackend)
        assertEquals(CpuBackend.FEX_EMU, gen.generate(request(user = UserSettings(preferredBackend = CpuBackend.FEX_EMU))).selectedBackend)
    }

    @Test fun unsupportedPreferenceIsReportedNotSilentlyIgnored() {
        val g = gen.generate(request(FakeHardwareSource(abis = listOf("x86_64")), user = UserSettings(preferredBackend = CpuBackend.FEX_EMU)))
        assertNull(g.selectedBackend)
        assertFalse(g.launchable)
        assertTrue(g.blockers.any { it.contains("No CPU translation backend") })
    }

    @Test fun environmentContainsOnlySelectedBackendVariables() {
        val box = gen.generate(request()).environment()
        assertTrue(box.keys.any { it.startsWith("BOX64_") })
        val fex = gen.generate(request(user = UserSettings(preferredBackend = CpuBackend.FEX_EMU))).environment()
        assertTrue(fex.keys.none { it.startsWith("BOX64_") })
    }

    // ------------------------------------------------------------ limits

    @Test fun threadLimitsScaleWithCoresAndRespectUserOverride() {
        val four = gen.generate(request(FakeHardwareSource(cpuInfo = ReadResult.Ok(Fixtures.cpuInfo4CoreA53()), processors = 4), preset = PerformancePreset.CONSERVATIVE))
        assertEquals(2, four.limits.cpuThreadLimit.value)
        assertEquals(1, four.limits.dxvkCompilerThreads.value)
        val six = gen.generate(request(FakeHardwareSource(cpuInfo = ReadResult.Failed("x"), processors = 6), preset = PerformancePreset.BALANCED))
        assertEquals(4, six.limits.cpuThreadLimit.value)
        val user = gen.generate(request(user = UserSettings(cpuThreadLimit = 99)))
        assertEquals(8, user.limits.cpuThreadLimit.value)
        assertEquals(Provenance.USER_CONFIGURED, user.limits.cpuThreadLimit.provenance)
    }

    @Test fun shaderCacheLimitScalesWithTier() {
        val low = gen.generate(request(FakeHardwareSource(memory = ram((3.7 * gib).toLong())), preset = PerformancePreset.BALANCED))
        val mid = gen.generate(request(preset = PerformancePreset.BALANCED))
        assertEquals(128L * 1024 * 1024, low.limits.shaderCacheMaxBytes.value)
        assertEquals(256L * 1024 * 1024, mid.limits.shaderCacheMaxBytes.value)
    }

    @Test fun fullClientOnlyAdvisedOnHigherTier() {
        assertFalse(gen.generate(request()).limits.fullClientModeAdvised)
        assertTrue(gen.generate(request(FakeHardwareSource(memory = ram(8 * gib)))).limits.fullClientModeAdvised)
    }

    @Test fun userFpsOverrideIsProvenanceTagged() {
        val g = gen.generate(request(user = UserSettings(targetFps = 45)))
        assertEquals(45, g.limits.targetFps.value)
        assertEquals(Provenance.USER_CONFIGURED, g.limits.targetFps.provenance)
    }

    // ------------------------------------------------------------ Vulkan driver plan

    private fun turnip(g: dev.lowspecdeck.model.GeneratedConfig) = g.vulkan.candidates.first { it.option == VulkanDriverOption.TURNIP }

    @Test fun turnipIsCandidateOnlyForAdreno6xxAnd7xx() {
        assertEquals(DriverStatus.CANDIDATE, turnip(gen.generate(request())).status)
        fun with(renderer: String, vendor: String) =
            turnip(gen.generate(request(FakeHardwareSource(gpu = ReadResult.Ok(GpuProbe(renderer, vendor, "OpenGL ES 3.2")))))).status
        assertEquals(DriverStatus.CANDIDATE, with("Adreno (TM) 740", "Qualcomm"))
        assertEquals(DriverStatus.NOT_APPLICABLE, with("Adreno (TM) 540", "Qualcomm"))
        assertEquals(DriverStatus.NOT_APPLICABLE, with("Mali-G52 MC2", "ARM"))
        assertEquals(DriverStatus.NOT_APPLICABLE, with("Samsung Xclipse 920", "Samsung"))
        assertEquals(DriverStatus.NOT_APPLICABLE, with("PowerVR Rogue GE8320", "Imagination Technologies"))
        assertEquals(DriverStatus.NOT_APPLICABLE, with("llvmpipe", "Mesa"))
    }

    @Test fun turnipNeverAssumedWhenGpuProbeFails() {
        val g = gen.generate(request(FakeHardwareSource(gpu = ReadResult.Failed("no EGL"))))
        assertEquals(DriverStatus.NOT_APPLICABLE, turnip(g).status)
    }

    @Test fun nothingIsSelectedUnlessRequested() {
        val g = gen.generate(request())
        assertNull(g.vulkan.selected)
        assertTrue(g.vulkan.requiresRuntimeValidation)
        assertTrue(g.vulkan.environment.isEmpty())
        assertTrue(g.environment().keys.none { it.startsWith("MESA_") || it.startsWith("VK_") })
    }

    @Test fun selectingInapplicableDriverIsRejectedWithoutSubstitution() {
        val g = gen.generate(request(FakeHardwareSource(gpu = ReadResult.Ok(GpuProbe("Mali-G52 MC2", "ARM", ""))), driver = VulkanDriverOption.TURNIP))
        assertNull(g.vulkan.selected)
        assertNotNull(g.vulkan.selectionError)
        assertTrue(g.vulkan.environment.isEmpty())
    }

    @Test fun selectedTurnipEmitsMesaCacheAndIcdOnlyWhenPathKnown() {
        val withIcd = gen.generate(request(driver = VulkanDriverOption.TURNIP, layout = RuntimeLayout(vulkanIcdJson = "/opt/turnip/icd.json")))
        val env = withIcd.environment()
        assertEquals("/opt/turnip/icd.json", env["VK_ICD_FILENAMES"])
        assertEquals("256M", env["MESA_SHADER_CACHE_MAX_SIZE"])
        assertEquals("/home/lowspec/.cache/shaders", env["MESA_SHADER_CACHE_DIR"])
        val noIcd = gen.generate(request(driver = VulkanDriverOption.TURNIP)).environment()
        assertFalse(noIcd.containsKey("VK_ICD_FILENAMES"))
    }

    // ------------------------------------------------------------ Wine & helpers

    @Test fun winePrefixIsPerGameAndSanitized() {
        assertEquals("/home/lowspec/prefixes/game-1", gen.generate(request(gameId = "game-1")).environment()["WINEPREFIX"])
        assertEquals("/home/lowspec/prefixes/default", gen.generate(request(gameId = "..")).environment()["WINEPREFIX"])
        assertEquals("/home/lowspec/prefixes/.._etc_passwd", gen.generate(request(gameId = "../etc/passwd")).environment()["WINEPREFIX"])
        assertFalse(gen.generate(request(gameId = "a/../../b")).environment()["WINEPREFIX"]!!.contains("/../"))
    }

    @Test fun dllOverridesOnlyWhenDxvkKnown() {
        assertTrue(gen.generate(request()).environment().containsKey("WINEDLLOVERRIDES"))
        assertFalse(gen.generate(request(versions = BackendVersions(box64 = verified.box64))).environment().containsKey("WINEDLLOVERRIDES"))
    }

    @Test fun verboseLoggingChangesLogVariables() {
        val env = gen.generate(request(user = UserSettings(verboseLogging = true))).environment()
        assertEquals("err+all", env["WINEDEBUG"])
        assertEquals("1", env["BOX64_LOG"])
        assertEquals("info", env["DXVK_LOG_LEVEL"])
        val quiet = gen.generate(request()).environment()
        assertEquals("-all", quiet["WINEDEBUG"])
        assertEquals("0", quiet["BOX64_LOG"])
    }

    @Test fun envFileQuotingIsShellSafe() {
        assertEquals("A='it'\\''s'\nB='x'\n", LowSpecConfigGenerator.toEnvFile(mapOf("B" to "x", "A" to "it's")))
    }

    @Test fun blockersPropagateToLaunchability() {
        val g = gen.generate(request(FakeHardwareSource(memory = ram(2 * gib))))
        assertFalse(g.launchable)
        assertTrue(g.blockers.any { it.contains("3 GiB") })
        assertTrue(gen.generate(request()).launchable)
    }

    @Test fun fourGigMaliDeviceEndToEnd() {
        val src = FakeHardwareSource(
            build = BuildInfo("Acme", "acme", "B2", "b2", "mt6769z", "k69v1", null, null),
            cpuInfo = ReadResult.Ok(Fixtures.cpuInfo4CoreA53()), processors = 4,
            memory = ram((3.7 * gib).toLong()),
            gpu = ReadResult.Ok(GpuProbe("Mali-G52 MC2", "ARM", "OpenGL ES 3.2")),
        )
        val g = gen.generate(request(src))
        assertEquals(PerformancePreset.CONSERVATIVE, g.preset)
        assertEquals(2, g.limits.cpuThreadLimit.value)
        assertTrue(g.launchable)
        assertEquals(DriverStatus.NOT_APPLICABLE, turnip(g).status)
        assertEquals(DriverStatus.UNVERIFIED, g.vulkan.candidates.first { it.option == VulkanDriverOption.VORTEK }.status)
    }
}
