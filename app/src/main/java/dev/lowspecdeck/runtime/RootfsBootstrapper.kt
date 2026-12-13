package dev.lowspecdeck.runtime

import java.io.File

sealed interface BootstrapResult {
    data class Ready(val installed: List<InstallResult>) : BootstrapResult
    data class Refused(val reasons: List<String>) : BootstrapResult
}

/**
 * Installs PRoot and the root filesystem, then applies the small, idempotent guest configuration.
 *
 * @param preflight returns reasons why this device must not install the runtime (from the Phase 1
 *        classifier: non-ARM64, 32-bit process, exec-from-app-data blocked, under 3 GiB RAM, ...).
 */
class RootfsBootstrapper(
    private val dirs: RuntimeDirs,
    private val installer: AssetInstaller,
    private val preflight: () -> List<String>,
    private val assets: List<AssetSpec> = DefaultAssets.ALL,
) {
    val rootfs: File get() = dirs.installDir(DefaultAssets.ROOTFS.id)

    fun isReady(): Boolean = assets.all(installer::isInstalled)

    suspend fun bootstrap(onProgress: (InstallProgress) -> Unit = {}): BootstrapResult {
        val blockers = preflight()
        if (blockers.isNotEmpty()) return BootstrapResult.Refused(blockers)
        installer.recover()
        val results = assets.map { installer.install(it, onProgress) }
        configureGuest(rootfs)
        return BootstrapResult.Ready(results)
    }

    /**
     * Idempotent guest setup. Every setting is a documented option of the tool it configures:
     *  - /etc/resolv.conf: Android does not provide one inside the guest.
     *  - apt `APT::Sandbox::User "root"`: apt's unprivileged _apt user cannot switch groups under PRoot.
     *  - apt recommends/suggests off and dpkg path-exclude for docs/man/locales: saves storage on 4-6 GB devices.
     */
    internal fun configureGuest(root: File) {
        fun write(rel: String, text: String) {
            val f = File(root, rel)
            f.parentFile?.mkdirs()
            java.nio.file.Files.deleteIfExists(f.toPath()) // resolv.conf may be a dangling symlink in the base image
            f.writeText(text)
        }
        write("etc/resolv.conf", "nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        write("etc/hosts", "127.0.0.1 localhost\n::1 localhost\n")
        write("etc/apt/apt.conf.d/99lowspec", "APT::Sandbox::User \"root\";\nAPT::Install-Recommends \"false\";\nAPT::Install-Suggests \"false\";\n")
        write("etc/dpkg/dpkg.cfg.d/01-lowspec-nodoc", "path-exclude=/usr/share/doc/*\npath-exclude=/usr/share/man/*\npath-exclude=/usr/share/info/*\npath-exclude=/usr/share/locale/*\npath-include=/usr/share/locale/locale.alias\n")
        File(root, "root").mkdirs()
        File(root, "tmp").mkdirs()
        File(root, "home/lowspec").mkdirs() // bind-mount point for dirs.userData
    }
}
