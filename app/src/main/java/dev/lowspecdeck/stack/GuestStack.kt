package dev.lowspecdeck.stack

import dev.lowspecdeck.runtime.Bind
import dev.lowspecdeck.runtime.ProotCommand
import dev.lowspecdeck.runtime.ProotCommandBuilder
import dev.lowspecdeck.runtime.ProotOptions
import dev.lowspecdeck.runtime.RuntimeDirs
import dev.lowspecdeck.runtime.StackAssets
import java.io.File

/**
 * Where the emulation stack appears inside the guest. The components live in their own install directories
 * and are bind-mounted into the rootfs, so a rootfs reinstall never touches them and they are never copied.
 *
 *   box64     -> /usr/local/bin/box64
 *   x86libs   -> /usr/lib/box64-x86_64-linux-gnu
 *   wine      -> /opt/wine
 *   steamsetup-> /opt/installers
 */
class GuestStack(private val dirs: RuntimeDirs, private val builder: ProotCommandBuilder) {

    val winePrefixGuest = "/home/lowspec/prefixes/steam"
    val gamesGuest = "/home/lowspec/games"
    val steamcmdGuest = "/home/lowspec/steamcmd"
    val steamcmdHost: File get() = File(dirs.userData, "steamcmd")
    val gamesHost: File get() = File(dirs.userData, "games")
    val framebufferDirHost: File get() = File(dirs.userData, "xfb")
    val framebufferDirGuest = "/home/lowspec/xfb"

    fun binds(): List<Bind> = buildList {
        val box64 = File(dirs.installDir(StackAssets.BOX64.id), "usr/local/bin/box64")
        if (box64.isFile) add(Bind(box64, "/usr/local/bin/box64"))
        val libs = File(dirs.installDir(StackAssets.X86_LIBS.id), "usr/lib/box64-x86_64-linux-gnu")
        if (libs.isDirectory) add(Bind(libs, "/usr/lib/box64-x86_64-linux-gnu"))
        val wine = dirs.installDir(StackAssets.WINE.id)
        if (File(wine, "bin/wine").isFile) add(Bind(wine, "/opt/wine"))
        val setup = dirs.installDir(StackAssets.STEAM_SETUP.id)
        if (setup.isDirectory) add(Bind(setup, "/opt/installers"))
    }

    fun withBinds(base: ProotOptions): ProotOptions = base.copy(extraBinds = base.extraBinds + binds())

    /** Box64 variables that are about file locations, not tuning. Names are from Box64 USAGE.md v0.4.4. */
    fun locationEnv(): Map<String, String> = linkedMapOf(
        "BOX64_LD_LIBRARY_PATH" to "/opt/wine/lib/wine/x86_64-unix:/opt/wine/lib:/usr/lib/box64-x86_64-linux-gnu",
        "BOX64_PATH" to "/opt/wine/bin",
        // Wine WoW64 is a 64-bit process; Box64's default 32-bit-address mmap placement (MMAP32=1) made
        // Wine's ntdll abort with a granularity assertion on a real device (SM-X110). Experimental fix.
        "BOX64_MMAP32" to "0",
    )

    fun wineArgv(wineArgs: List<String>): List<String> = listOf("/usr/local/bin/box64", "/opt/wine/bin/wine") + wineArgs

    fun isComponentsInstalled(has: (String) -> Boolean): Boolean = listOf(StackAssets.BOX64, StackAssets.X86_LIBS, StackAssets.WINE, StackAssets.STEAMCMD, StackAssets.STEAM_SETUP).all { has(it.id) }

    fun build(argv: List<String>, env: Map<String, String>, options: ProotOptions, cwd: String? = null): ProotCommand =
        builder.build(argv, env, withBinds(if (cwd != null) options.copy(guestCwd = cwd) else options))

    companion object {
        /**
         * Guest packages (Ubuntu 24.04 arm64 names, all checked to exist in noble main/universe).
         * Native arm64 libraries are what Box64 wraps for X11, GL, audio and font access.
         */
        val PACKAGES = listOf(
            "xz-utils", "ca-certificates", "xvfb", "xauth", "xdotool",
            "libx11-6", "libxext6", "libxrender1", "libxcursor1", "libxrandr2", "libxi6", "libxfixes3",
            "libxcomposite1", "libxinerama1", "libxxf86vm1", "libxkbcommon0", "libxcb1", "libxtst6", "libxss1",
            "libfreetype6", "libfontconfig1", "fonts-liberation", "fonts-dejavu-core",
            "libgnutls30t64", "libgl1", "libgl1-mesa-dri", "libglx-mesa0", "libvulkan1", "mesa-vulkan-drivers",
            "libasound2t64", "libpulse0", "libudev1", "libdbus-1-3", "libpng16-16t64", "libjpeg-turbo8",
            "libxml2", "libnss3", "libgbm1", "libglib2.0-0t64",
        )
        const val PACKAGES_MARKER = "var/lib/lowspec-packages.v1"

        fun aptScript(): String = buildString {
            append("set -e\n")
            append("export DEBIAN_FRONTEND=noninteractive\n")
            append("mkdir -p /var/lib/apt/lists/partial /var/cache/apt/archives/partial /tmp\n")
            append("chmod 1777 /tmp\n")
            append("apt-get update\n")
            append("apt-get install -y --no-install-recommends -o Dpkg::Options::=--force-unsafe-io ")
            append(PACKAGES.joinToString(" "))
            append("\n")
            append("command -v Xvfb xdotool xz >/dev/null\n")
            append("echo '${PACKAGES.size} packages' > /$PACKAGES_MARKER\n")
            append("echo packages-ok\n")
        }
    }
}
