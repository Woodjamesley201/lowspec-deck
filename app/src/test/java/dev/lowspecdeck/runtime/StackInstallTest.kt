package dev.lowspecdeck.runtime

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class StackInstallTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var server: MockWebServer
    private lateinit var dirs: RuntimeDirs

    @Before fun up() { server = MockWebServer().also { it.start() }; dirs = RuntimeDirs(File(tmp.root, "rt")) }
    @After fun down() { server.shutdown() }

    private fun installer(xz: SuspendArchiveExtractor? = null) = AssetInstaller(
        dirs, ResumableDownloader(OkHttpClient(), RetryPolicy(2, 1, 2), allowInsecureHttp = true),
        TarGzExtractor(JvmFileOps()), JvmFileOps(), usableSpace = { Long.MAX_VALUE }, guestXz = xz,
    )

    private fun zip(vararg e: Pair<String, ByteArray>): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z -> for ((n, d) in e) { z.putNextEntry(ZipEntry(n)); z.write(d); z.closeEntry() } }
        return bos.toByteArray()
    }

    private fun spec(id: String, body: ByteArray, kind: ArchiveKind, required: List<String>, fileName: String? = null, strip: Int = 0) = AssetSpec(
        id = id, version = "1", url = server.url("/f").toString(), sha256 = Sha256.of(body), archiveBytes = body.size.toLong(),
        extractedBytesEstimate = 1000, archiveKind = kind, fileName = fileName, stripComponents = strip, requiredPaths = required,
    )

    @Test fun zipAssetInstalls() = runBlocking {
        val z = zip("steamcmd.exe" to "MZ".toByteArray())
        server.dispatcher = FileDispatcher(z)
        installer().install(spec("steamcmd", z, ArchiveKind.ZIP, listOf("steamcmd.exe")))
        assertEquals("MZ", File(dirs.installDir("steamcmd"), "steamcmd.exe").readText())
    }

    @Test fun zipSlipIsRejected() {
        val z = zip("../evil.exe" to "x".toByteArray())
        server.dispatcher = FileDispatcher(z)
        val r = runCatching { runBlocking { installer().install(spec("steamcmd", z, ArchiveKind.ZIP, listOf("evil.exe"))) } }
        assertTrue(r.exceptionOrNull() is ExtractionException)
        assertTrue(!File(tmp.root, "rt/evil.exe").exists() && !File(dirs.installs, "evil.exe").exists())
    }

    @Test fun singleFileAssetKeepsItsName() = runBlocking {
        val body = "installer-bytes".toByteArray()
        server.dispatcher = FileDispatcher(body)
        installer().install(spec("steamsetup", body, ArchiveKind.SINGLE_FILE, listOf("SteamSetup.exe"), fileName = "SteamSetup.exe"))
        assertEquals("installer-bytes", File(dirs.installDir("steamsetup"), "SteamSetup.exe").readText())
    }

    @Test fun tarXzUsesTheGuestExtractorAndStillValidates() = runBlocking {
        val body = ByteArray(300) { it.toByte() }
        server.dispatcher = FileDispatcher(body)
        var called = false
        val xz = SuspendArchiveExtractor { archive, dest, strip, _ ->
            called = true
            assertEquals(1, strip); assertTrue(archive.name.endsWith(".tar.xz"))
            File(dest, "bin").mkdirs(); File(dest, "bin/wine").writeText("w")
        }
        installer(xz).install(spec("wine", body, ArchiveKind.TAR_XZ, listOf("bin/wine"), strip = 1))
        assertTrue(called)
        assertTrue(File(dirs.installDir("wine"), "bin/wine").isFile)
    }

    @Test fun tarXzWithoutGuestExtractorFailsSafely() {
        val body = ByteArray(10); server.dispatcher = FileDispatcher(body)
        val r = runCatching { runBlocking { installer(null).install(spec("wine", body, ArchiveKind.TAR_XZ, listOf("bin/wine"))) } }
        assertTrue(r.exceptionOrNull() is InstallVerificationException)
        assertTrue(!dirs.installDir("wine").exists())
    }
}
