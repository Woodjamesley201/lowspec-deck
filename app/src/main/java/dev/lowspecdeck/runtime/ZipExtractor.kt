package dev.lowspecdeck.runtime

import java.io.File
import java.util.zip.ZipFile

/** Minimal zip extraction with the same path-escape rule as [TarGzExtractor]. Used for steamcmd.zip. */
class ZipExtractor {
    fun extract(archive: File, destination: File, isCancelled: () -> Boolean = { false }): Int {
        destination.mkdirs()
        val root = destination.toPath().toAbsolutePath().normalize()
        var files = 0
        ZipFile(archive).use { zip ->
            for (entry in zip.entries()) {
                if (isCancelled()) throw kotlinx.coroutines.CancellationException("Extraction cancelled")
                val target = root.resolve(entry.name).normalize()
                if (!target.startsWith(root)) throw ExtractionException("Archive entry escapes destination: ${entry.name}")
                if (entry.isDirectory) { target.toFile().mkdirs(); continue }
                target.parent?.toFile()?.mkdirs()
                zip.getInputStream(entry).use { input -> target.toFile().outputStream().use { input.copyTo(it) } }
                files++
            }
        }
        return files
    }
}
