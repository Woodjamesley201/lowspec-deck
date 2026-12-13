package dev.lowspecdeck.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

enum class InstallStage { CHECKING, DOWNLOADING, EXTRACTING, VERIFYING, COMMITTING, DONE }

data class InstallProgress(val assetId: String, val stage: InstallStage, val bytesDone: Long, val bytesTotal: Long?)

sealed interface InstallResult {
    data class Installed(val marker: InstallMarker) : InstallResult
    data class AlreadyInstalled(val marker: InstallMarker) : InstallResult
}

/** Extraction that has to suspend (it runs a guest process). */
fun interface SuspendArchiveExtractor {
    suspend fun extract(archive: File, destination: File, stripComponents: Int, onProgress: (Long) -> Unit)
}

class InsufficientStorageException(val neededBytes: Long, val availableBytes: Long) :
    IOException("Need about ${neededBytes / (1024 * 1024)} MiB free but only ${availableBytes / (1024 * 1024)} MiB is available")
class InstallVerificationException(message: String) : IOException(message)

data class RecoveryReport(val rolledForward: List<String>, val rolledBack: List<String>, val removedIncomplete: List<String>, val clearedStaging: Int)

/**
 * Downloads, verifies, extracts, validates and atomically commits one [AssetSpec].
 * Failure at any step leaves the previous install (if any) untouched; [recover] repairs a crash mid-commit.
 */
class AssetInstaller(
    private val dirs: RuntimeDirs,
    private val downloader: ResumableDownloader,
    private val extractor: TarGzExtractor,
    private val fileOps: FileOps,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Free-space source; overridable for tests. */
    private val usableSpace: () -> Long = { dirs.root.usableSpace },
    /** Needed only for [ArchiveKind.TAR_XZ] assets. */
    private val guestXz: SuspendArchiveExtractor? = null,
) {
    fun installedMarker(spec: AssetSpec): InstallMarker? = InstallMarker.read(dirs.installDir(spec.id))

    fun isInstalled(spec: AssetSpec): Boolean {
        val m = installedMarker(spec) ?: return false
        return m.version == spec.version && m.sha256.equals(spec.sha256, true) &&
            spec.requiredPaths.all { java.nio.file.Files.exists(File(dirs.installDir(spec.id), it).toPath()) }
    }

    suspend fun install(spec: AssetSpec, onProgress: (InstallProgress) -> Unit = {}): InstallResult {
        dirs.ensure()
        fun report(stage: InstallStage, done: Long = 0, total: Long? = null) = onProgress(InstallProgress(spec.id, stage, done, total))

        report(InstallStage.CHECKING)
        if (isInstalled(spec)) return InstallResult.AlreadyInstalled(installedMarker(spec)!!)

        val archive = File(dirs.downloads, spec.archiveFileName)
        val staging = File(dirs.staging, "${spec.id}-${spec.version}")
        try {
            checkStorage(spec, archive)

            downloader.download(DownloadRequest(spec.url, archive, spec.sha256, spec.archiveBytes)) {
                report(InstallStage.DOWNLOADING, it.bytesDownloaded, it.totalBytes ?: spec.archiveBytes)
            }

            val ctx = currentCoroutineContext()
            staging.deleteRecursively()
            report(InstallStage.EXTRACTING, 0, spec.archiveBytes)
            when (spec.archiveKind) {
                ArchiveKind.TAR_GZ -> withContext(Dispatchers.IO) {
                    extractor.extract(archive, staging, spec.stripComponents,
                        onBytesRead = { report(InstallStage.EXTRACTING, it, spec.archiveBytes) },
                        isCancelled = { !ctx.isActive })
                }
                ArchiveKind.ZIP -> withContext(Dispatchers.IO) { ZipExtractor().extract(archive, staging) { !ctx.isActive } }
                ArchiveKind.SINGLE_FILE -> withContext(Dispatchers.IO) {
                    staging.mkdirs()
                    archive.copyTo(File(staging, spec.fileName!!), overwrite = true)
                }
                ArchiveKind.TAR_XZ -> {
                    val x = guestXz ?: throw InstallVerificationException("No guest extractor configured for ${spec.id}")
                    staging.mkdirs()
                    x.extract(archive, staging, spec.stripComponents) { report(InstallStage.EXTRACTING, it, spec.archiveBytes) }
                }
            }

            report(InstallStage.VERIFYING)
            withContext(Dispatchers.IO) { validate(spec, staging) }

            report(InstallStage.COMMITTING)
            val marker = InstallMarker(spec.id, spec.version, spec.sha256.lowercase(), clock())
            withContext(Dispatchers.IO) {
                marker.writeTo(staging)
                commit(spec, staging)
            }
            archive.delete()
            report(InstallStage.DONE)
            return InstallResult.Installed(marker)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { staging.deleteRecursively() }
        }
    }

    fun uninstall(spec: AssetSpec) {
        dirs.installDir(spec.id).deleteRecursively()
        dirs.oldDir(spec.id).deleteRecursively()
    }

    /** Call on every app start before using the runtime. Idempotent. */
    fun recover(): RecoveryReport {
        dirs.ensure()
        val forward = mutableListOf<String>(); val back = mutableListOf<String>(); val removed = mutableListOf<String>()
        val ids = (dirs.installs.listFiles() ?: emptyArray()).map { it.name.removeSuffix(".old") }.distinct()
        for (id in ids) {
            val dir = dirs.installDir(id); val old = dirs.oldDir(id)
            if (dir.isDirectory && InstallMarker.read(dir) != null) {
                if (old.exists()) { old.deleteRecursively(); forward += id }
            } else {
                if (dir.exists()) { dir.deleteRecursively(); removed += id }
                if (old.isDirectory) {
                    if (old.renameTo(dir)) { back += id; removed -= id } else old.deleteRecursively()
                }
            }
        }
        var cleared = 0
        dirs.staging.listFiles()?.forEach { it.deleteRecursively(); cleared++ }
        return RecoveryReport(forward, back, removed, cleared)
    }

    // ------------------------------------------------------------------ internals

    private fun checkStorage(spec: AssetSpec, archive: File) {
        val alreadyDownloaded = File(archive.path + ".part").takeIf { it.isFile }?.length() ?: 0L
        val needed = (spec.archiveBytes - alreadyDownloaded).coerceAtLeast(0) + spec.extractedBytesEstimate + SAFETY_MARGIN_BYTES
        val free = usableSpace()
        if (free < needed) throw InsufficientStorageException(needed, free)
    }

    private fun validate(spec: AssetSpec, dir: File) {
        for (rel in spec.requiredPaths) {
            if (!Files.exists(File(dir, rel).toPath())) throw InstallVerificationException("Missing required file '$rel' in ${spec.id}")
        }
        // Compatibility gate: nothing is made executable until it is proven to be an AArch64 ELF.
        for (rel in spec.executablePaths) {
            val f = File(dir, rel)
            when (val r = ElfInspector.inspect(f)) {
                is ElfInspector.Result.Incompatible -> throw InstallVerificationException("Incompatible binary: ${r.reason}")
                ElfInspector.Result.Aarch64Executable -> fileOps.chmod(f, 0b111_101_101) // 0755
            }
        }
    }

    private fun commit(spec: AssetSpec, staging: File) {
        val target = dirs.installDir(spec.id); val old = dirs.oldDir(spec.id)
        old.deleteRecursively()
        val hadPrevious = target.exists()
        if (hadPrevious && !target.renameTo(old)) throw IOException("Cannot move previous install of ${spec.id} aside")
        try {
            try {
                Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(staging.toPath(), target.toPath())
            }
        } catch (e: Exception) {
            if (hadPrevious) old.renameTo(target)
            throw IOException("Cannot activate new ${spec.id}: ${e.message}", e)
        }
        old.deleteRecursively()
    }

    companion object {
        const val SAFETY_MARGIN_BYTES = 64L * 1024 * 1024
    }
}
