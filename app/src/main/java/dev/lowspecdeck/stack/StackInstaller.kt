package dev.lowspecdeck.stack

import dev.lowspecdeck.runtime.AssetInstaller
import dev.lowspecdeck.runtime.AssetSpec
import dev.lowspecdeck.runtime.ExtractionException
import dev.lowspecdeck.runtime.InstallProgress
import dev.lowspecdeck.runtime.ProotCommandBuilder
import dev.lowspecdeck.runtime.ProotOptions
import dev.lowspecdeck.runtime.ProotProcessManager
import dev.lowspecdeck.runtime.RuntimeDirs
import dev.lowspecdeck.runtime.StackAssets
import dev.lowspecdeck.runtime.SuspendArchiveExtractor
import dev.lowspecdeck.runtime.runToCompletion
import java.io.File
import java.io.IOException

class StackInstallException(message: String, val tail: List<String> = emptyList()) : IOException(message)

/** Runs `tar -xJf` inside the guest because the base image has no xz and in-process XZ needs a very large JVM buffer. */
class GuestTarXzExtractor(
    private val dirs: RuntimeDirs,
    private val manager: ProotProcessManager,
    private val builder: ProotCommandBuilder,
    private val options: () -> ProotOptions,
) : SuspendArchiveExtractor {
    override suspend fun extract(archive: File, destination: File, stripComponents: Int, onProgress: (Long) -> Unit) {
        if (!File(builder.rootfs, "usr/bin/xz").exists()) {
            throw ExtractionException("xz is not installed in the guest yet; install the guest packages first")
        }
        destination.mkdirs()
        val opts = options().copy(extraBinds = listOf(
            dev.lowspecdeck.runtime.Bind(archive.parentFile!!, "/mnt/dl"),
            dev.lowspecdeck.runtime.Bind(destination, "/mnt/out"),
        ))
        val cmd = builder.build(
            listOf("/usr/bin/tar", "-xJf", "/mnt/dl/${archive.name}", "-C", "/mnt/out", "--strip-components=$stripComponents", "--no-same-owner"),
            options = opts,
        )
        val r = manager.runToCompletion(cmd, "untar-${destination.name}", timeoutMs = 30 * 60_000L)
        if (!r.ok) throw ExtractionException("Guest tar failed (exit ${r.exitCode}): ${r.tail.takeLast(5).joinToString(" | ")}")
    }
}

/**
 * Installs the emulation stack after the base runtime, in the only order that works:
 * box64 and x86 libs, then guest packages (provides xz), then Wine, then Steam downloads, then the Wine prefix.
 */
class StackInstaller(
    private val dirs: RuntimeDirs,
    private val installer: AssetInstaller,
    private val manager: ProotProcessManager,
    private val builder: ProotCommandBuilder,
    private val stack: GuestStack,
    private val options: () -> ProotOptions,
    /** Guest environment with the generated Box64/Wine settings. */
    private val wineEnv: () -> Map<String, String>,
) {
    fun packagesInstalled(): Boolean = File(builder.rootfs, GuestStack.PACKAGES_MARKER).isFile
    fun prefixReady(): Boolean = File(dirs.userData, "prefixes/steam/system.reg").isFile
    fun assetsInstalled(): Boolean = StackAssets.ALL.all(installer::isInstalled)
    fun isReady(): Boolean = assetsInstalled() && packagesInstalled() && prefixReady()

    suspend fun install(onStatus: (String) -> Unit, onProgress: (InstallProgress) -> Unit, onLog: (String) -> Unit) {
        suspend fun asset(spec: AssetSpec) { onStatus("Installing ${spec.id}"); installer.install(spec, onProgress) }

        asset(StackAssets.BOX64)
        asset(StackAssets.X86_LIBS)

        if (!packagesInstalled()) {
            onStatus("Installing guest packages (apt, several minutes)")
            val cmd = builder.build(listOf("/bin/sh", "-c", GuestStack.aptScript()), options = options())
            val r = manager.runToCompletion(cmd, "apt", timeoutMs = 45 * 60_000L, onLine = onLog)
            if (!r.ok) throw StackInstallException("Guest package install failed (exit ${r.exitCode})", r.tail)
        }

        asset(StackAssets.WINE)
        asset(StackAssets.STEAMCMD)
        // steamcmd.exe updates itself in its own directory, so it runs from writable user data, not the read-only install.
        val src = File(dirs.installDir(StackAssets.STEAMCMD.id), "steamcmd.exe")
        val dst = File(stack.steamcmdHost, "steamcmd.exe")
        if (!dst.isFile) { dst.parentFile?.mkdirs(); src.copyTo(dst, overwrite = true) }
        asset(StackAssets.STEAM_SETUP)

        if (!prefixReady()) {
            onStatus("Creating the Wine prefix (this can take several minutes on a phone)")
            File(dirs.userData, "prefixes/steam").deleteRecursively() // discard any partial prefix from a failed run
            File(dirs.userData, "prefixes").mkdirs()
            val env = wineEnv() + stack.locationEnv() + mapOf("WINEPREFIX" to stack.winePrefixGuest, "WINEDLLOVERRIDES" to "mscoree,mshtml=")
            val cmd = stack.build(stack.wineArgv(listOf("wineboot", "--init")), env, options())
            val r = manager.runToCompletion(cmd, "wineboot", timeoutMs = 20 * 60_000L, onLine = onLog)
            if (!prefixReady()) throw StackInstallException("Wine prefix was not created (exit ${r.exitCode})", r.tail)
        }
        onStatus("Ready")
    }
}
