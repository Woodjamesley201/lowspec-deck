package dev.lowspecdeck.hardware

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Build
import android.os.Process
import android.os.StatFs
import dev.lowspecdeck.model.ReadResult
import java.io.File

/** Production [HardwareSource] backed by Android framework APIs. */
class AndroidHardwareSource(context: Context) : HardwareSource {
    private val appContext = context.applicationContext

    override fun androidApiLevel(): Int = Build.VERSION.SDK_INT

    override fun targetSdk(): Int = appContext.applicationInfo.targetSdkVersion

    override fun buildInfo(): BuildInfo {
        val api31 = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        return BuildInfo(
            manufacturer = Build.MANUFACTURER,
            brand = Build.BRAND,
            model = Build.MODEL,
            device = Build.DEVICE,
            hardware = Build.HARDWARE,
            board = Build.BOARD,
            socManufacturer = if (api31) Build.SOC_MANUFACTURER else null,
            socModel = if (api31) Build.SOC_MODEL else null,
        )
    }

    override fun supportedAbis(): List<String> = Build.SUPPORTED_ABIS.toList()

    override fun is64BitProcess(): Boolean = Process.is64Bit()

    override fun availableProcessors(): Int = Runtime.getRuntime().availableProcessors()

    override fun kernelRelease(): ReadResult<String> =
        System.getProperty("os.version")?.takeIf { it.isNotBlank() }?.let { ReadResult.Ok(it) }
            ?: readFile("/proc/version")

    override fun procCpuInfo(): ReadResult<String> = readFile("/proc/cpuinfo")

    override fun procMemInfo(): ReadResult<String> = readFile("/proc/meminfo")

    override fun systemMemory(): ReadResult<SystemMemory> {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return ReadResult.Failed("ActivityManager service unavailable")
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        if (info.totalMem <= 0L) return ReadResult.Failed("ActivityManager reported totalMem=${info.totalMem}")
        return ReadResult.Ok(SystemMemory(info.totalMem, info.availMem, info.lowMemory, info.threshold))
    }

    override fun gpuProbe(): ReadResult<GpuProbe> = EglGpuProbe.probe()

    override fun vulkanFeatures(): ReadResult<VulkanFeatureInfo> {
        val features = appContext.packageManager.systemAvailableFeatures
            ?: return ReadResult.Failed("PackageManager.getSystemAvailableFeatures returned null")
        fun find(name: String) = features.firstOrNull { it.name == name }
        val version = find(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION)
        val level = find(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL)
        val compute = find(PackageManager.FEATURE_VULKAN_HARDWARE_COMPUTE)
        return ReadResult.Ok(
            VulkanFeatureInfo(
                packedVersion = version?.version,
                level = level?.version,
                computeDeclared = compute != null,
            ),
        )
    }

    override fun storage(): ReadResult<StorageSnapshot> = try {
        val stat = StatFs(appContext.filesDir.path)
        ReadResult.Ok(StorageSnapshot(stat.totalBytes, stat.availableBytes))
    } catch (e: IllegalArgumentException) {
        ReadResult.Failed("StatFs failed on filesDir: ${e.message}")
    }

    private fun readFile(path: String): ReadResult<String> = try {
        val text = File(path).readText()
        if (text.isBlank()) ReadResult.Failed("$path is empty") else ReadResult.Ok(text)
    } catch (e: Exception) {
        ReadResult.Failed("Cannot read $path: ${e.javaClass.simpleName}: ${e.message}")
    }
}

/**
 * Creates a 1x1 pbuffer-backed GLES2 context to read GL_RENDERER/GL_VENDOR/GL_VERSION, then
 * releases every EGL object. Must run on a thread that is not already using an EGL context.
 * eglTerminate is intentionally not called: the default display is shared by the whole process.
 */
internal object EglGpuProbe {
    fun probe(): ReadResult<GpuProbe> {
        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return ReadResult.Failed("eglGetDisplay returned EGL_NO_DISPLAY")
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                return ReadResult.Failed("eglInitialize failed (0x${Integer.toHexString(EGL14.eglGetError())})")
            }
            val configAttribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, count, 0) || count[0] < 1) {
                return ReadResult.Failed("No EGL config with GLES2 + pbuffer support")
            }
            val config = configs[0] ?: return ReadResult.Failed("eglChooseConfig returned a null config")
            surface = EGL14.eglCreatePbufferSurface(
                display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
            )
            if (surface == EGL14.EGL_NO_SURFACE) return ReadResult.Failed("eglCreatePbufferSurface failed")
            context = EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
            )
            if (context == EGL14.EGL_NO_CONTEXT) return ReadResult.Failed("eglCreateContext failed")
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return ReadResult.Failed("eglMakeCurrent failed")

            val renderer = GLES20.glGetString(GLES20.GL_RENDERER)
            val vendor = GLES20.glGetString(GLES20.GL_VENDOR)
            val glVersion = GLES20.glGetString(GLES20.GL_VERSION)
            if (renderer.isNullOrBlank()) return ReadResult.Failed("GL_RENDERER was empty")
            return ReadResult.Ok(GpuProbe(renderer, vendor.orEmpty(), glVersion.orEmpty()))
        } catch (e: Exception) {
            return ReadResult.Failed("EGL probe threw ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            }
        }
    }
}
