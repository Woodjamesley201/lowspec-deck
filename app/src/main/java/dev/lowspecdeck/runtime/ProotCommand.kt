package dev.lowspecdeck.runtime

import java.io.File

/** A fully resolved process launch: host argv plus the host environment (the guest environment is inside argv). */
data class ProotCommand(val argv: List<String>, val hostEnv: Map<String, String>, val workDir: File?)

/** Extra `-b host:guest` mount. Paths containing ':' are rejected because PRoot uses it as the separator. */
data class Bind(val host: File, val guest: String) {
    init {
        require(!host.path.contains(':') && !guest.contains(':')) { "Bind paths must not contain ':'" }
        require(guest.startsWith("/")) { "Guest path must be absolute: $guest" }
    }
}

data class ProotOptions(
    val extraBinds: List<Bind> = emptyList(),
    /** Fake root (uid 0) inside the guest. Needed by apt/dpkg; harmless for games. */
    val fakeRoot: Boolean = true,
    /** Sets PROOT_NO_SECCOMP=1. Only for devices where PRoot's seccomp acceleration crashes; slower. */
    val disableSeccompAcceleration: Boolean = false,
    /** Value for `--kernel-release`, or null to leave the real kernel string. */
    val kernelReleaseOverride: String? = null,
    val guestHome: String = "/root",
    val guestCwd: String = "/root",
)

/**
 * Builds PRoot command lines. Only flags confirmed in the bundled PRoot binary are used:
 * -r/--rootfs, -b/--bind, -w/--cwd, -0/--root-id, --kill-on-exit, --link2symlink, --kernel-release.
 * The guest runs under `env -i` so no Android environment (LD_PRELOAD, ANDROID_*) leaks in; the only
 * guest variables are the baseline below plus the validated ones the caller passes.
 */
class ProotCommandBuilder(private val dirs: RuntimeDirs) {

    private val prootRoot get() = dirs.installDir(DefaultAssets.PROOT.id)
    val prootBinary: File get() = File(prootRoot, "bin/proot")
    val rootfs: File get() = dirs.installDir(DefaultAssets.ROOTFS.id)

    fun build(guestArgv: List<String>, guestEnv: Map<String, String> = emptyMap(), options: ProotOptions = ProotOptions()): ProotCommand {
        require(guestArgv.isNotEmpty()) { "guestArgv must not be empty" }
        for (k in guestEnv.keys) require(ENV_NAME.matches(k)) { "Invalid environment variable name '$k'" }
        for ((k, v) in guestEnv) require('\u0000' !in v && '\u0000' !in k) { "NUL in environment variable $k" }

        val argv = ArrayList<String>()
        argv += prootBinary.path
        if (options.fakeRoot) argv += "-0"
        argv += "--link2symlink"
        argv += "--kill-on-exit"
        options.kernelReleaseOverride?.let { argv += "--kernel-release=$it" }
        argv += listOf("-r", rootfs.path)
        for (b in listOf("/dev", "/proc", "/sys")) argv += listOf("-b", b)
        argv += listOf("-b", "${dirs.userData.path}:$GUEST_USER_DATA")
        for (b in options.extraBinds) argv += listOf("-b", "${b.host.path}:${b.guest}")
        argv += listOf("-w", options.guestCwd)

        argv += "/usr/bin/env"
        argv += "-i"
        val baseline = linkedMapOf(
            "HOME" to options.guestHome,
            "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "TERM" to "xterm-256color",
            "LANG" to "C.UTF-8",
        )
        val merged = LinkedHashMap(baseline).also { it.putAll(guestEnv.toSortedMap()) }
        for ((k, v) in merged) argv += "$k=$v"
        argv += guestArgv

        val host = linkedMapOf(
            "PROOT_LOADER" to File(prootRoot, "libexec/proot/loader").path,
            "PROOT_TMP_DIR" to dirs.tmp.path,
            "PATH" to "/system/bin:/system/xbin",
        )
        if (options.disableSeccompAcceleration) host["PROOT_NO_SECCOMP"] = "1"
        return ProotCommand(argv, host, dirs.root)
    }

    companion object {
        const val GUEST_USER_DATA = "/home/lowspec"
        private val ENV_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
    }
}
