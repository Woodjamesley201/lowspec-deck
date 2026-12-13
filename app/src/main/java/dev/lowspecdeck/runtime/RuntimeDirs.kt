package dev.lowspecdeck.runtime

import java.io.File

/**
 * Every path the runtime owns, all under one root (the app's private filesDir/runtime).
 *
 *  downloads/   archives and *.part files (kept so downloads can resume)
 *  staging/     extraction in progress; wiped by recovery
 *  installs/    committed installs, one directory per asset id (proot, rootfs, ...)
 *  userdata/    bound into the guest as /home/lowspec; survives rootfs reinstalls
 *  logs/ tmp/   session logs and PROOT_TMP_DIR
 */
class RuntimeDirs(val root: File) {
    val downloads = File(root, "downloads")
    val staging = File(root, "staging")
    val installs = File(root, "installs")
    val userData = File(root, "userdata")
    val logs = File(root, "logs")
    val tmp = File(root, "tmp")

    fun installDir(assetId: String) = File(installs, assetId)
    fun oldDir(assetId: String) = File(installs, "$assetId.old")

    fun ensure() {
        for (d in listOf(downloads, staging, installs, userData, logs, tmp)) {
            if (!d.isDirectory && !d.mkdirs()) throw java.io.IOException("Cannot create ${d.path}")
        }
    }
}
