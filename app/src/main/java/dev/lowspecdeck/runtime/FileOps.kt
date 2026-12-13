package dev.lowspecdeck.runtime

import java.io.File

/** Filesystem operations the extractor needs; split out because Android and the JVM differ. */
interface FileOps {
    fun symlink(target: String, link: File)
    fun hardlink(existing: File, link: File)
    fun chmod(file: File, mode: Int)
}
