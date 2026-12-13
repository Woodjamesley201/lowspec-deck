package dev.lowspecdeck.runtime

enum class ArchiveKind(val extension: String) {
    /** Extracted in-process by [TarGzExtractor]. */
    TAR_GZ(".tar.gz"),
    /** Extracted by the guest's own `tar` (needs xz-utils installed in the rootfs); in-process XZ would need a 64 MB+ JVM buffer. */
    TAR_XZ(".tar.xz"),
    ZIP(".zip"),
    /** One file, kept as-is under [AssetSpec.fileName]. */
    SINGLE_FILE(""),
}

/**
 * One downloadable runtime component. Everything that decides whether bytes are trusted lives here:
 * a pinned URL and a pinned SHA-256. Specs are code, so changing a source is a reviewed commit.
 */
data class AssetSpec(
    val id: String,
    val version: String,
    val url: String,
    val sha256: String,
    val archiveBytes: Long,
    /** Upper-bound estimate of disk space after extraction, used for the pre-download storage check. */
    val extractedBytesEstimate: Long,
    val archiveKind: ArchiveKind = ArchiveKind.TAR_GZ,
    /** Target file name for [ArchiveKind.SINGLE_FILE]. */
    val fileName: String? = null,
    val stripComponents: Int = 0,
    /** Paths (relative to the install dir) that must exist after extraction. */
    val requiredPaths: List<String>,
    /** Paths that are ELF binaries: verified as AArch64 and made executable before the install commits. */
    val executablePaths: List<String> = emptyList(),
) {
    init {
        require(id.matches(Regex("[a-z0-9][a-z0-9_-]*"))) { "Invalid asset id '$id'" }
        require(Sha256.isValidHex(sha256)) { "Invalid sha256 for $id" }
        require(archiveKind != ArchiveKind.SINGLE_FILE || (fileName != null && !fileName.contains('/'))) { "SINGLE_FILE needs a plain fileName" }
    }

    val archiveFileName: String
        get() = (if (archiveKind == ArchiveKind.SINGLE_FILE) "$id-$version-$fileName" else "$id-$version${archiveKind.extension}").replace('/', '_')
}

object DefaultAssets {
    /**
     * PRoot for Android (aarch64), from green-green-avk/build-proot-android (MIT; PRoot itself is GPL-2.0+).
     * Pinned to a commit so the URL is immutable. Hash computed from the downloaded file and re-checked
     * against the same commit URL. Release lines of PRoot flags used here (-r, -b, -w, -0, --kill-on-exit,
     * --link2symlink) and variables (PROOT_LOADER, PROOT_TMP_DIR, PROOT_NO_SECCOMP) were confirmed in the binary.
     */
    val PROOT = AssetSpec(
        id = "proot",
        version = "2023-06-23-01f83b8",
        url = "https://github.com/green-green-avk/build-proot-android/raw/01f83b8841358450c78333d1b33ab30d4943bec4/packages/proot-android-aarch64.tar.gz",
        sha256 = "9629eb30cdf86e95c6ba681f8ab89c6fdaa9eca093d5577163513c99af5ca281",
        archiveBytes = 179_448,
        extractedBytesEstimate = 2L * 1024 * 1024,
        stripComponents = 1, // archive root is "root/"
        requiredPaths = listOf("bin/proot", "libexec/proot/loader"),
        executablePaths = listOf("bin/proot", "libexec/proot/loader"),
    )

    /**
     * Ubuntu Base 24.04.5 arm64: Canonical's minimal root filesystem. A glibc distribution is used on purpose,
     * because Box64 and x86-64 Wine builds expect glibc, which Alpine (musl) does not provide.
     * SHA-256 from https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/SHA256SUMS.
     */
    val ROOTFS = AssetSpec(
        id = "rootfs",
        version = "ubuntu-base-24.04.5-arm64",
        url = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz",
        sha256 = "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2",
        archiveBytes = 29_936_675,
        extractedBytesEstimate = 160L * 1024 * 1024,
        requiredPaths = listOf("usr/bin/env", "etc/passwd", "usr/lib/os-release"),
    )

    val ALL = listOf(PROOT, ROOTFS)
}

/**
 * Components for running Windows programs, installed after the base runtime. Experimental: none of this has
 * been run on a physical device by the author.
 */
object StackAssets {
    /**
     * Box64 built by this repository's `build-box64.yml` workflow from the upstream tag, on an Ubuntu 24.04
     * arm64 runner so it matches the rootfs glibc. Upstream publishes no arm64 binary release assets.
     */
    val BOX64 = AssetSpec(
        id = "box64",
        version = "0.4.4-lsd1",
        url = "https://github.com/Woodjamesley201/lowspec-deck/releases/download/assets-box64-v0.4.4/box64-v0.4.4-ubuntu24.04-arm64.tar.gz",
        sha256 = "00a255310ceeddd62c35bb66fb13bb637a2092704df28ef16d0d757c523769d2",
        archiveBytes = 10_359_734,
        extractedBytesEstimate = 24L * 1024 * 1024,
        requiredPaths = listOf("usr/local/bin/box64"),
        executablePaths = listOf("usr/local/bin/box64"),
    )

    /** x86-64 helper libraries published by the Box64 project (release v0.4.4); SHA-256 matches the upstream .sha256 asset digest. */
    val X86_LIBS = AssetSpec(
        id = "x86libs",
        version = "box64-bundle-v0.4.4",
        url = "https://github.com/ptitSeb/box64/releases/download/v0.4.4/box64-bundle-x86-libs-v0.4.4.tar.gz",
        sha256 = "1d4a8787a8a92267c1be673ec194c69e3bb33d14c800575d94131084142fcff0",
        archiveBytes = 34_368_070,
        extractedBytesEstimate = 160L * 1024 * 1024,
        requiredPaths = listOf("usr/lib/box64-x86_64-linux-gnu"),
    )

    /** Wine 10.12 staging WoW64 build (the version the Termux xow64 project ships with Box64; Wine 11.23 aborted in ntdll on an SM-X110) (64-bit host binaries, runs 32-bit Windows programs without a 32-bit Linux userspace), by Kron4ek. */
    val WINE = AssetSpec(
        id = "wine",
        version = "10.12-staging-amd64-wow64",
        url = "https://github.com/Kron4ek/Wine-Builds/releases/download/10.12/wine-10.12-staging-amd64-wow64.tar.xz",
        sha256 = "5fa7317032846da79add307dd7364e9aee6a127ada26ed379fa8b342d6c19f95",
        archiveBytes = 71_573_384,
        extractedBytesEstimate = 700L * 1024 * 1024,
        archiveKind = ArchiveKind.TAR_XZ,
        stripComponents = 1,
        requiredPaths = listOf("bin/wine", "bin/wineserver", "lib/wine/x86_64-unix/ntdll.so"),
    )

    /** Windows steamcmd.zip from Valve's CDN (unchanged since 2013; steamcmd.exe updates itself on first run). */
    val STEAMCMD = AssetSpec(
        id = "steamcmd",
        version = "windows-2013-12",
        url = "https://steamcdn-a.akamaihd.net/client/installer/steamcmd.zip",
        sha256 = "7669b170dee42db8ee2273775ed7dfb2d173bdba1b849f70d2c7b379290bce13",
        archiveBytes = 774_825,
        extractedBytesEstimate = 4L * 1024 * 1024,
        archiveKind = ArchiveKind.ZIP,
        requiredPaths = listOf("steamcmd.exe"),
    )

    /** Official Windows Steam installer from Valve's CDN as observed 2026-12-13. Valve may replace it; a hash mismatch then fails the install safely. */
    val STEAM_SETUP = AssetSpec(
        id = "steamsetup",
        version = "2024-05-20",
        url = "https://cdn.cloudflare.steamstatic.com/client/installer/SteamSetup.exe",
        sha256 = "7d3654531c32d941b8cae81c4137fc542172bfa9635f169cb392f245a0a12bcb",
        archiveBytes = 2_380_800,
        extractedBytesEstimate = 3L * 1024 * 1024,
        archiveKind = ArchiveKind.SINGLE_FILE,
        fileName = "SteamSetup.exe",
        requiredPaths = listOf("SteamSetup.exe"),
    )

    /** Order matters: Wine's extraction needs xz-utils from the guest package step. */
    val ALL = listOf(BOX64, X86_LIBS, WINE, STEAMCMD, STEAM_SETUP)
}

