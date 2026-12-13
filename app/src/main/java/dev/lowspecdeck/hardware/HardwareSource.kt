package dev.lowspecdeck.hardware

import dev.lowspecdeck.model.ReadResult

/** Raw, unnormalized facts. Implemented by [AndroidHardwareSource] on device and by fakes in tests. */
interface HardwareSource {
    fun androidApiLevel(): Int
    fun targetSdk(): Int
    fun buildInfo(): BuildInfo
    fun supportedAbis(): List<String>
    fun is64BitProcess(): Boolean
    fun availableProcessors(): Int
    fun kernelRelease(): ReadResult<String>
    fun procCpuInfo(): ReadResult<String>
    fun procMemInfo(): ReadResult<String>
    fun systemMemory(): ReadResult<SystemMemory>
    fun gpuProbe(): ReadResult<GpuProbe>
    fun vulkanFeatures(): ReadResult<VulkanFeatureInfo>
    fun storage(): ReadResult<StorageSnapshot>
}

data class BuildInfo(
    val manufacturer: String,
    val brand: String,
    val model: String,
    val device: String,
    val hardware: String,
    val board: String,
    /** Build.SOC_MANUFACTURER, API 31+ only. */
    val socManufacturer: String?,
    /** Build.SOC_MODEL, API 31+ only. */
    val socModel: String?,
)

data class SystemMemory(
    val totalBytes: Long,
    val availableBytes: Long,
    val lowMemory: Boolean,
    val thresholdBytes: Long,
)

/** Strings reported by the GLES driver on an offscreen EGL context. */
data class GpuProbe(val renderer: String, val vendor: String, val version: String)

/**
 * Values of PackageManager's Vulkan system features.
 * [packedVersion] is null when the device does not declare android.hardware.vulkan.version.
 */
data class VulkanFeatureInfo(
    val packedVersion: Int?,
    val level: Int?,
    val computeDeclared: Boolean,
)

data class StorageSnapshot(val totalBytes: Long, val availableBytes: Long)
