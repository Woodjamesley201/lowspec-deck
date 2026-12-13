package dev.lowspecdeck.runtime

import android.system.Os
import java.io.File

/** Uses android.system.Os, which maps directly to the libc calls and is reliable on every API level we support. */
class AndroidFileOps : FileOps {
    override fun symlink(target: String, link: File) = Os.symlink(target, link.path)
    override fun hardlink(existing: File, link: File) = Os.link(existing.path, link.path)
    override fun chmod(file: File, mode: Int) = Os.chmod(file.path, mode)
}
