package dev.lowspecdeck.runtime

enum class ArchiveKind { TAR_GZ }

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
    val stripComponents: Int = 0,
    /** Paths (relative to the install dir) that must exist after extraction. */
    val requiredPaths: List<String>,
    /** Paths that are ELF binaries: verified as AArch64 and made executable before the install commits. */
    val executablePaths: List<String> = emptyList(),
) {
    init {
        require(id.matches(Regex("[a-z0-9][a-z0-9_-]*"))) { "Invalid asset id '$id'" }
        require(Sha256.isValidHex(sha256)) { "Invalid sha256 for $id" }
    }

    val archiveFileName: String get() = "$id-$version.tar.gz".replace('/', '_')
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
