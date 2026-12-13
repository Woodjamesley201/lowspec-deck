package dev.lowspecdeck.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DownloaderTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var server: MockWebServer
    private val body = ByteArray(300_000) { (it * 31).toByte() }
    private val hash = Sha256.of(body)
    private val fast = RetryPolicy(maxAttempts = 3, initialDelayMs = 5, maxDelayMs = 10)

    @Before fun up() { server = MockWebServer().also { it.start() } }
    @After fun down() { server.shutdown() }

    private fun downloader(retry: RetryPolicy = fast) = ResumableDownloader(OkHttpClient(), retry, allowInsecureHttp = true)
    private fun dest() = File(tmp.root, "a.bin")
    private fun req(sha: String = hash, size: Long? = body.size.toLong()) = DownloadRequest(server.url("/a.bin").toString(), dest(), sha, size)

    @Test fun downloadsAndVerifies() = runBlocking {
        server.dispatcher = FileDispatcher(body)
        val progress = mutableListOf<DownloadProgress>()
        val f = downloader().download(req()) { progress += it }
        assertArrayEquals(body, f.readBytes())
        assertFalse(File(dest().path + ".part").exists())
        assertEquals(body.size.toLong(), progress.last().bytesDownloaded)
    }

    @Test fun checksumMismatchDeletesEverythingAndFails() = runBlocking {
        server.dispatcher = FileDispatcher(body)
        try { downloader().download(req(sha = "0".repeat(64))); fail() } catch (e: ChecksumMismatchException) { assertEquals(hash, e.actual) }
        assertFalse(dest().exists()); assertFalse(File(dest().path + ".part").exists())
    }

    @Test fun resumesWithRangeAndIfRange() = runBlocking {
        val d = FileDispatcher(body); server.dispatcher = d
        File(dest().path + ".part").writeBytes(body.copyOfRange(0, 100_000))
        File(dest().path + ".part.meta").writeText("\"v1\"")
        downloader().download(req())
        assertEquals("bytes=100000-", d.requests.single().getHeader("Range"))
        assertEquals("\"v1\"", d.requests.single().getHeader("If-Range"))
        assertArrayEquals(body, dest().readBytes())
    }

    @Test fun changedRemoteFileRestartsInsteadOfSplicing() = runBlocking {
        server.dispatcher = FileDispatcher(body, etag = "\"v2\"")
        File(dest().path + ".part").writeBytes(ByteArray(100_000) { 7 }) // stale data from an older version
        File(dest().path + ".part.meta").writeText("\"v1\"")
        downloader().download(req())
        assertArrayEquals(body, dest().readBytes())
    }

    @Test fun partialFileWithoutValidatorRestartsFromZero() = runBlocking {
        val d = FileDispatcher(body); server.dispatcher = d
        File(dest().path + ".part").writeBytes(body.copyOfRange(0, 1000))
        downloader().download(req())
        assertNull(d.requests.single().getHeader("Range"))
        assertArrayEquals(body, dest().readBytes())
    }

    @Test fun serverIgnoringRangeIsHandled() = runBlocking {
        server.dispatcher = FileDispatcher(body, supportRange = false)
        File(dest().path + ".part").writeBytes(body.copyOfRange(0, 5000))
        File(dest().path + ".part.meta").writeText("\"v1\"")
        downloader().download(req())
        assertArrayEquals(body, dest().readBytes())
    }

    @Test fun retriesServerErrorsThenSucceeds() = runBlocking {
        val d = FileDispatcher(body, failFirst = 2); server.dispatcher = d
        downloader().download(req())
        assertEquals(3, d.requests.size)
        assertArrayEquals(body, dest().readBytes())
    }

    @Test fun givesUpAfterMaxAttempts() = runBlocking {
        server.dispatcher = FileDispatcher(body, failFirst = 99)
        try { downloader().download(req()); fail() } catch (e: HttpStatusException) { assertEquals(503, e.code) }
        assertEquals(3, (server.dispatcher as FileDispatcher).requests.size)
    }

    @Test fun clientErrorsAreNotRetried() = runBlocking {
        val d = FileDispatcher(body, failFirst = 99, failCode = 404); server.dispatcher = d
        try { downloader().download(req()); fail() } catch (e: HttpStatusException) { assertEquals(404, e.code) }
        assertEquals(1, d.requests.size)
    }

    @Test fun alreadyDownloadedFileMakesNoRequest() = runBlocking {
        val d = FileDispatcher(body); server.dispatcher = d
        dest().writeBytes(body)
        downloader().download(req())
        assertTrue(d.requests.isEmpty())
    }

    @Test fun rejectsPlainHttpByDefault() {
        val strict = ResumableDownloader(OkHttpClient())
        try { runBlocking { strict.download(req()) }; fail() } catch (e: IllegalArgumentException) { assertTrue(e.message!!.contains("https")) }
    }

    @Test fun rejectsMalformedHash() {
        try { runBlocking { downloader().download(req(sha = "abc")) }; fail() } catch (e: IllegalArgumentException) { }
    }

    @Test fun cancellationStopsAndKeepsPartForResume() = runBlocking {
        server.enqueue(MockResponse().setBody(okio.Buffer().write(body)).throttleBody(10_000, 50, java.util.concurrent.TimeUnit.MILLISECONDS).setHeader("ETag", "\"v1\""))
        val job = launch(Dispatchers.IO) { downloader().download(req()) }
        delay(400)
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertFalse(dest().exists())
        val part = File(dest().path + ".part")
        assertTrue(part.exists() && part.length() in 1 until body.size)
    }

    @Test fun oversizedResponseIsRejected() = runBlocking {
        server.dispatcher = FileDispatcher(body)
        try { downloader().download(req(size = 1000)); fail() } catch (e: ChecksumMismatchException) { }
    }
}
