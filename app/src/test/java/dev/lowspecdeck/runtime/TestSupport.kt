package dev.lowspecdeck.runtime

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

/** JVM stand-in for android.system.Os. */
class JvmFileOps : FileOps {
    override fun symlink(target: String, link: File) { Files.createSymbolicLink(link.toPath(), java.nio.file.Paths.get(target)) }
    override fun hardlink(existing: File, link: File) { Files.createLink(link.toPath(), existing.toPath()) }
    override fun chmod(file: File, mode: Int) {
        if (Files.isSymbolicLink(file.toPath())) return
        val perms = mutableSetOf<PosixFilePermission>()
        val all = PosixFilePermission.values() // OWNER_READ..OTHERS_EXECUTE in 0400..0001 order
        for (i in 0 until 9) if (mode and (0x100 shr i) != 0) perms += all[i]
        Files.setPosixFilePermissions(file.toPath(), perms)
    }
}

object Archives {
    sealed interface E {
        data class Dir(val name: String, val mode: Int = 0b111_101_101) : E
        data class FileE(val name: String, val data: ByteArray, val mode: Int = 0b110_100_100) : E
        data class Sym(val name: String, val target: String) : E
        data class Hard(val name: String, val target: String) : E
    }

    fun tarGz(vararg entries: E): ByteArray {
        val bos = ByteArrayOutputStream()
        TarArchiveOutputStream(GzipCompressorOutputStream(bos)).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            for (e in entries) when (e) {
                is E.Dir -> tar.putArchiveEntry(TarArchiveEntry(e.name.trimEnd('/') + "/").also { it.mode = e.mode }).also { tar.closeArchiveEntry() }
                is E.FileE -> {
                    val te = TarArchiveEntry(e.name); te.size = e.data.size.toLong(); te.mode = e.mode
                    tar.putArchiveEntry(te); tar.write(e.data); tar.closeArchiveEntry()
                }
                is E.Sym -> { val te = TarArchiveEntry(e.name, TarArchiveEntry.LF_SYMLINK); te.linkName = e.target; tar.putArchiveEntry(te); tar.closeArchiveEntry() }
                is E.Hard -> { val te = TarArchiveEntry(e.name, TarArchiveEntry.LF_LINK); te.linkName = e.target; tar.putArchiveEntry(te); tar.closeArchiveEntry() }
            }
        }
        return bos.toByteArray()
    }

    /** 64-byte ELF header: 64-bit LE, ET_DYN, given e_machine. */
    fun elf(machine: Int = 183): ByteArray {
        val b = ByteArray(64)
        b[0] = 0x7F; b[1] = 'E'.code.toByte(); b[2] = 'L'.code.toByte(); b[3] = 'F'.code.toByte()
        b[4] = 2; b[5] = 1; b[6] = 1
        b[16] = 3; b[18] = (machine and 0xFF).toByte(); b[19] = (machine shr 8).toByte()
        return b
    }
}

/** Serves one body with optional Range/If-Range support and scripted failures. */
class FileDispatcher(
    val body: ByteArray,
    private val etag: String? = "\"v1\"",
    private val supportRange: Boolean = true,
    private val failFirst: Int = 0,
    private val failCode: Int = 503,
) : Dispatcher() {
    val requests = mutableListOf<RecordedRequest>()
    private var failures = 0

    @Synchronized
    override fun dispatch(request: RecordedRequest): MockResponse {
        requests += request
        if (failures < failFirst) { failures++; return MockResponse().setResponseCode(failCode) }
        val range = request.getHeader("Range")
        val ifRange = request.getHeader("If-Range")
        val r = MockResponse()
        etag?.let { r.setHeader("ETag", it) }
        if (supportRange && range != null && (ifRange == null || ifRange == etag)) {
            val start = range.removePrefix("bytes=").removeSuffix("-").toLong()
            if (start >= body.size) return MockResponse().setResponseCode(416)
            r.setResponseCode(206).setHeader("Content-Range", "bytes $start-${body.size - 1}/${body.size}")
            r.setBody(Buffer().write(body, start.toInt(), body.size - start.toInt()))
            return r
        }
        return r.setResponseCode(200).setBody(Buffer().write(body))
    }
}
