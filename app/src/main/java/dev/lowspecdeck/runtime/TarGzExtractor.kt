package dev.lowspecdeck.runtime

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption

class ExtractionException(message: String, cause: Throwable? = null) : IOException(message, cause)

data class ExtractionReport(val files: Int, val directories: Int, val symlinks: Int, val hardlinks: Int, val skippedSpecial: Int)

/**
 * Safe .tar.gz extraction for unprivileged apps.
 *
 * Safety rules: entry names are normalized and must stay inside the destination; no entry may be
 * written below a path component that is a symlink; setuid/setgid/sticky bits are dropped; device
 * nodes and FIFOs cannot be created without root and are counted and skipped.
 * Permissions are applied as `(mode and 0777)` with owner access forced on (dirs rwx, files rw) so the
 * extractor itself never locks itself out; ownership is not preserved (PRoot fakes root at runtime).
 */
class TarGzExtractor(private val fileOps: FileOps) {

    /** [onBytesRead] reports compressed bytes consumed so far, for progress. */
    fun extract(
        archive: File,
        destination: File,
        stripComponents: Int = 0,
        onBytesRead: (Long) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): ExtractionReport {
        destination.mkdirs()
        val root = destination.toPath().toAbsolutePath().normalize()
        var files = 0; var dirs = 0; var symlinks = 0; var hardlinks = 0; var special = 0

        CountingInputStream(archive.inputStream().buffered(256 * 1024), archive.length(), onBytesRead).use { counted ->
            TarArchiveInputStream(GzipCompressorInputStream(counted)).use { tar ->
                while (true) {
                    if (isCancelled()) throw ExtractionException("Extraction cancelled")
                    val entry: TarArchiveEntry = tar.nextTarEntry ?: break
                    val relative = normalize(entry.name, stripComponents) ?: continue
                    val target = resolveSafely(root, relative)
                    val mode = entry.mode and 0x1FF

                    when {
                        entry.isDirectory -> {
                            if (!target.isDirectory && !target.mkdirs()) throw ExtractionException("Cannot create directory $relative")
                            fileOps.chmod(target, mode or 0x1C0) // u+rwx
                            dirs++
                        }
                        entry.isSymbolicLink -> {
                            prepareParent(target)
                            deleteIfPresent(target)
                            fileOps.symlink(entry.linkName, target)
                            symlinks++
                        }
                        entry.isLink -> {
                            val linkRelative = normalize(entry.linkName, stripComponents)
                                ?: throw ExtractionException("Bad hardlink target '${entry.linkName}'")
                            val source = resolveSafely(root, linkRelative)
                            prepareParent(target)
                            deleteIfPresent(target)
                            try {
                                fileOps.hardlink(source, target)
                            } catch (e: Exception) {
                                // Hardlinks can be refused in app storage; a copy preserves content.
                                source.copyTo(target, overwrite = true)
                            }
                            hardlinks++
                        }
                        entry.isFile -> {
                            prepareParent(target)
                            deleteIfPresent(target)
                            target.outputStream().buffered(128 * 1024).use { out -> tar.copyTo(out) }
                            fileOps.chmod(target, mode or 0x180) // u+rw
                            files++
                        }
                        else -> special++ // char/block devices, FIFOs
                    }
                }
            }
        }
        return ExtractionReport(files, dirs, symlinks, hardlinks, special)
    }

    /** Returns the normalized relative path after stripping, or null for entries that vanish (root, stripped-away). */
    private fun normalize(name: String, strip: Int): String? {
        val parts = ArrayList<String>()
        for (p in name.split('/')) {
            when (p) {
                "", "." -> Unit
                ".." -> throw ExtractionException("Path traversal in archive entry '$name'")
                else -> parts += p
            }
        }
        if (parts.size <= strip) return null
        return parts.drop(strip).joinToString("/")
    }

    private fun resolveSafely(root: java.nio.file.Path, relative: String): File {
        val resolved = root.resolve(relative).normalize()
        if (!resolved.startsWith(root)) throw ExtractionException("Entry escapes destination: '$relative'")
        // Refuse to write through any symlinked ancestor (symlink-then-file attack).
        var cursor = resolved.parent
        while (cursor != null && cursor != root && cursor.startsWith(root)) {
            if (Files.isSymbolicLink(cursor)) throw ExtractionException("Entry '$relative' passes through symlink '${root.relativize(cursor)}'")
            cursor = cursor.parent
        }
        return resolved.toFile()
    }

    private fun prepareParent(target: File) {
        val parent = target.parentFile ?: return
        if (!parent.isDirectory && !parent.mkdirs()) throw ExtractionException("Cannot create ${parent.path}")
    }

    private fun deleteIfPresent(target: File) {
        if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            if (target.isDirectory && !Files.isSymbolicLink(target.toPath())) throw ExtractionException("Cannot replace directory ${target.path} with a file")
            Files.delete(target.toPath())
        }
    }

    /** Gzip may mark/reset and re-read bytes, so the reported value is capped at the file size. */
    private class CountingInputStream(input: InputStream, private val cap: Long, private val onBytes: (Long) -> Unit) : FilterInputStream(input) {
        private var total = 0L
        private var lastReported = 0L
        override fun read(): Int = super.read().also { if (it >= 0) add(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) add(it.toLong()) }
        private fun add(n: Long) {
            total += n
            if (total - lastReported >= 512 * 1024) { lastReported = total; onBytes(minOf(total, cap)) }
        }
        override fun close() { onBytes(minOf(total, cap)); super.close() }
    }
}
