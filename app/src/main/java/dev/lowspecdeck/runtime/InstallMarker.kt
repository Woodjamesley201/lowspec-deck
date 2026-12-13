package dev.lowspecdeck.runtime

import java.io.File
import java.util.Properties

/**
 * Marker written inside a verified install tree before it is moved into place. Its presence in
 * installs/<id>/ proves the tree was fully downloaded, hash-checked, extracted and validated; the directory
 * rename is the commit point, so no separate state file can disagree with the disk.
 */
data class InstallMarker(val id: String, val version: String, val sha256: String, val installedAtEpochMs: Long) {
    fun writeTo(dir: File) {
        val p = Properties()
        p["id"] = id; p["version"] = version; p["sha256"] = sha256; p["installedAt"] = installedAtEpochMs.toString()
        File(dir, FILE_NAME).outputStream().use { p.store(it, "LowSpec Deck install marker") }
    }

    companion object {
        const val FILE_NAME = ".lowspec-install.properties"

        fun read(dir: File): InstallMarker? {
            val f = File(dir, FILE_NAME)
            if (!f.isFile) return null
            return try {
                val p = Properties().also { props -> f.inputStream().use { props.load(it) } }
                InstallMarker(p.getProperty("id") ?: return null, p.getProperty("version") ?: return null,
                    p.getProperty("sha256") ?: return null, p.getProperty("installedAt")?.toLongOrNull() ?: 0L)
            } catch (e: Exception) {
                null
            }
        }
    }
}
