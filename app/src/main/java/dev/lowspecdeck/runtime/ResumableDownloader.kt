package dev.lowspecdeck.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.coroutines.coroutineContext

data class DownloadRequest(
    val url: String,
    val destination: File,
    /** Lowercase or uppercase hex SHA-256 of the finished file. Mandatory: unverified downloads are not supported. */
    val sha256: String,
    val expectedSize: Long? = null,
)

data class DownloadProgress(val bytesDownloaded: Long, val totalBytes: Long?, val attempt: Int)

data class RetryPolicy(val maxAttempts: Int = 4, val initialDelayMs: Long = 1_000, val maxDelayMs: Long = 15_000)

open class DownloadException(message: String, cause: Throwable? = null) : IOException(message, cause)
class ChecksumMismatchException(val expected: String, val actual: String) :
    DownloadException("SHA-256 mismatch: expected $expected but got $actual")
class HttpStatusException(val code: Int, val retryable: Boolean) : DownloadException("HTTP $code")

/**
 * Sequential, resumable HTTPS downloader.
 *
 * - Resumes from `<dest>.part` with a Range request. If the server answers 200 instead of 206 the
 *   download restarts from zero; a saved strong ETag (or Last-Modified) is sent as If-Range so a changed file is never spliced.
 * - Retries I/O errors, HTTP 408/429 and 5xx with exponential backoff. Other 4xx and checksum errors are fatal.
 * - The final file only appears (atomic rename) after its SHA-256 matches.
 * - Parallel chunked download is deliberately not implemented: on the target phones a single stream
 *   already saturates typical connections, and parallel writers raise RAM and I/O pressure.
 * - Plain http:// is rejected unless [allowInsecureHttp] is set (tests only).
 */
class ResumableDownloader(
    private val client: OkHttpClient,
    private val retry: RetryPolicy = RetryPolicy(),
    private val allowInsecureHttp: Boolean = false,
) {
    suspend fun download(request: DownloadRequest, onProgress: (DownloadProgress) -> Unit = {}): File {
        require(Sha256.isValidHex(request.sha256)) { "sha256 must be 64 hex characters" }
        require(request.url.startsWith("https://") || (allowInsecureHttp && request.url.startsWith("http://"))) {
            "Only https:// URLs are allowed: ${request.url}"
        }
        val expected = request.sha256.lowercase()
        val dest = request.destination
        dest.parentFile?.mkdirs()

        if (dest.isFile && withContext(Dispatchers.IO) { Sha256.of(dest) } == expected) {
            onProgress(DownloadProgress(dest.length(), dest.length(), 0))
            return dest
        }

        val part = File(dest.path + ".part")
        val meta = File(dest.path + ".part.meta")
        var attempt = 0
        var delayMs = retry.initialDelayMs
        while (true) {
            attempt++
            try {
                transfer(request, part, meta, attempt, onProgress)
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: ChecksumMismatchException) {
                throw e
            } catch (e: HttpStatusException) {
                if (!e.retryable || attempt >= retry.maxAttempts) throw e
            } catch (e: IOException) {
                if (attempt >= retry.maxAttempts) throw DownloadException("Download failed after $attempt attempts: ${e.message}", e)
            }
            delay(delayMs)
            delayMs = (delayMs * 2).coerceAtMost(retry.maxDelayMs)
        }

        val actual = withContext(Dispatchers.IO) { Sha256.of(part) }
        if (actual != expected) {
            withContext(NonCancellable + Dispatchers.IO) { part.delete(); meta.delete() }
            throw ChecksumMismatchException(expected, actual)
        }
        withContext(Dispatchers.IO) {
            try {
                Files.move(part.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(part.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            meta.delete()
        }
        return dest
    }

    private suspend fun transfer(
        request: DownloadRequest,
        part: File,
        meta: File,
        attempt: Int,
        onProgress: (DownloadProgress) -> Unit,
    ) = withContext(Dispatchers.IO) {
        var existing = if (part.isFile) part.length() else 0L
        val size = request.expectedSize
        if (size != null && existing > size) { part.delete(); meta.delete(); existing = 0L }
        if (size != null && existing == size) return@withContext // complete; checksum decides

        val builder = Request.Builder().url(request.url)
        if (existing > 0) {
            val validator = if (meta.isFile) meta.readText().trim() else ""
            if (validator.isNotEmpty()) {
                builder.header("Range", "bytes=$existing-").header("If-Range", validator)
            } else {
                // Without a validator we cannot prove the remote file is unchanged; start over.
                part.delete(); existing = 0L
            }
        }
        client.newCall(builder.build()).execute().use { response ->
            val code = response.code
            if (code == 416) {
                part.delete(); meta.delete()
                throw HttpStatusException(416, retryable = true)
            }
            if (code != 200 && code != 206) {
                throw HttpStatusException(code, retryable = code == 408 || code == 429 || code in 500..599)
            }
            val body = response.body ?: throw DownloadException("Empty response body")
            val resume: Boolean
            if (code == 206) {
                val range = response.header("Content-Range").orEmpty()
                if (existing == 0L || !range.startsWith("bytes $existing-")) {
                    part.delete(); meta.delete()
                    throw HttpStatusException(206, retryable = true)
                }
                resume = true
            } else {
                resume = false
                existing = 0L
            }
            // If-Range accepts a strong ETag or a Last-Modified date as the validator (RFC 9110).
            val validator = response.header("ETag")?.takeIf { !it.startsWith("W/") } ?: response.header("Last-Modified")
            if (validator != null) meta.writeText(validator) else meta.delete()

            val total = size ?: body.contentLength().takeIf { it >= 0 }?.let { it + existing }
            var done = existing
            var lastReport = 0L
            FileOutputStream(part, resume).use { out ->
                body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (size != null && done > size) throw ChecksumMismatchException("size<=$size", "size>=$done")
                        if (done - lastReport >= 256 * 1024) { lastReport = done; onProgress(DownloadProgress(done, total, attempt)) }
                    }
                    out.fd.sync()
                }
            }
            onProgress(DownloadProgress(done, total, attempt))
            if (total != null && done < total) throw DownloadException("Connection closed early: $done of $total bytes")
        }
    }
}
