package dev.lowspecdeck.runtime

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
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

class InstallerTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var server: MockWebServer
    private lateinit var dirs: RuntimeDirs
    private var freeSpace = Long.MAX_VALUE

    @Before fun up() {
        server = MockWebServer().also { it.start() }
        dirs = RuntimeDirs(File(tmp.root, "runtime"))
    }
    @After fun down() { server.shutdown() }

    private fun installer() = AssetInstaller(
        dirs, ResumableDownloader(OkHttpClient(), RetryPolicy(2, 1, 2), allowInsecureHttp = true),
        TarGzExtractor(JvmFileOps()), JvmFileOps(), clock = { 1234L }, usableSpace = { freeSpace },
    )

    private fun protoArchive(machine: Int = 183, extra: String = "") = Archives.tarGz(
        Archives.E.Dir("root"), Archives.E.Dir("root/bin"),
        Archives.E.FileE("root/bin/proot", Archives.elf(machine) + extra.toByteArray(), 0b110_100_100),
    )

    private fun spec(archive: ByteArray, version: String = "1", required: List<String> = listOf("bin/proot"), exec: List<String> = listOf("bin/proot")) = AssetSpec(
        id = "proot", version = version, url = server.url("/p.tar.gz").toString(), sha256 = Sha256.of(archive),
        archiveBytes = archive.size.toLong(), extractedBytesEstimate = 1000, stripComponents = 1,
        requiredPaths = required, executablePaths = exec,
    )

    @Test fun fullInstallCommitsMarkerAndMakesBinaryExecutable() = runBlocking {
        val a = protoArchive(); server.dispatcher = FileDispatcher(a)
        val stages = mutableSetOf<InstallStage>()
        val r = installer().install(spec(a)) { stages += it.stage }
        assertTrue(r is InstallResult.Installed)
        val bin = File(dirs.installDir("proot"), "bin/proot")
        assertTrue(bin.canExecute())
        assertEquals(1234L, InstallMarker.read(dirs.installDir("proot"))!!.installedAtEpochMs)
        assertTrue(stages.containsAll(listOf(InstallStage.DOWNLOADING, InstallStage.EXTRACTING, InstallStage.VERIFYING, InstallStage.COMMITTING, InstallStage.DONE)))
        assertTrue(dirs.staging.listFiles()!!.isEmpty())
        assertTrue(dirs.downloads.listFiles()!!.isEmpty()) // archive cleaned after commit
    }

    @Test fun secondInstallIsANoOp() = runBlocking {
        val a = protoArchive(); val d = FileDispatcher(a); server.dispatcher = d
        val s = spec(a)
        installer().install(s)
        assertTrue(installer().install(s) is InstallResult.AlreadyInstalled)
        assertEquals(1, d.requests.size)
    }

    @Test fun wrongArchitectureIsRejectedAndNothingIsInstalled() = runBlocking {
        val a = protoArchive(machine = 62); server.dispatcher = FileDispatcher(a)
        try { installer().install(spec(a)); fail() } catch (e: InstallVerificationException) { assertTrue(e.message!!.contains("Incompatible")) }
        assertFalse(dirs.installDir("proot").exists())
        assertTrue(dirs.staging.listFiles()!!.isEmpty())
    }

    @Test fun missingRequiredFileIsRejected() = runBlocking {
        val a = protoArchive(); server.dispatcher = FileDispatcher(a)
        try { installer().install(spec(a, required = listOf("bin/proot", "libexec/loader"), exec = emptyList())); fail() } catch (e: InstallVerificationException) { }
        assertFalse(dirs.installDir("proot").exists())
    }

    @Test fun corruptDownloadNeverReachesExtraction() = runBlocking {
        val a = protoArchive(); server.dispatcher = FileDispatcher(a.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() })
        try { installer().install(spec(a)); fail() } catch (e: ChecksumMismatchException) { }
        assertFalse(dirs.installDir("proot").exists())
        assertTrue(dirs.staging.listFiles()!!.isEmpty())
    }

    @Test fun insufficientStorageFailsBeforeAnyRequest() = runBlocking {
        val a = protoArchive(); val d = FileDispatcher(a); server.dispatcher = d
        freeSpace = 1_000
        try { installer().install(spec(a)); fail() } catch (e: InsufficientStorageException) { assertTrue(e.neededBytes > 1000) }
        assertTrue(d.requests.isEmpty())
    }

    @Test fun upgradeReplacesPreviousVersionAndRemovesOld() = runBlocking {
        val v1 = protoArchive(extra = "v1"); val v2 = protoArchive(extra = "v2")
        server.dispatcher = FileDispatcher(v1); installer().install(spec(v1, "1"))
        server.dispatcher = FileDispatcher(v2); installer().install(spec(v2, "2"))
        assertEquals("2", InstallMarker.read(dirs.installDir("proot"))!!.version)
        assertFalse(dirs.oldDir("proot").exists())
    }

    @Test fun failedUpgradeKeepsWorkingInstall() = runBlocking {
        val v1 = protoArchive(); val bad = protoArchive(machine = 62)
        server.dispatcher = FileDispatcher(v1); installer().install(spec(v1, "1"))
        server.dispatcher = FileDispatcher(bad)
        try { installer().install(spec(bad, "2")); fail() } catch (e: InstallVerificationException) { }
        assertEquals("1", InstallMarker.read(dirs.installDir("proot"))!!.version)
        assertTrue(File(dirs.installDir("proot"), "bin/proot").exists())
    }

    // ---- crash recovery

    private fun fakeInstall(id: String, version: String?, dir: File = dirs.installDir(id)) {
        dir.mkdirs(); File(dir, "payload").writeText(version ?: "none")
        if (version != null) InstallMarker(id, version, "0".repeat(64), 1).writeTo(dir)
    }

    @Test fun recoveryRollsBackWhenNewTreeHasNoMarker() {
        dirs.ensure()
        fakeInstall("proot", "1", dirs.oldDir("proot")); fakeInstall("proot", null)
        val r = installer().recover()
        assertEquals(listOf("proot"), r.rolledBack)
        assertEquals("1", InstallMarker.read(dirs.installDir("proot"))!!.version)
        assertFalse(dirs.oldDir("proot").exists())
    }

    @Test fun recoveryRollsForwardWhenNewTreeIsMarked() {
        dirs.ensure()
        fakeInstall("proot", "1", dirs.oldDir("proot")); fakeInstall("proot", "2")
        val r = installer().recover()
        assertEquals(listOf("proot"), r.rolledForward)
        assertEquals("2", InstallMarker.read(dirs.installDir("proot"))!!.version)
        assertFalse(dirs.oldDir("proot").exists())
    }

    @Test fun recoveryRemovesIncompleteFreshInstallAndStaging() {
        dirs.ensure()
        fakeInstall("rootfs", null); File(dirs.staging, "x/y").mkdirs()
        val r = installer().recover()
        assertEquals(listOf("rootfs"), r.removedIncomplete)
        assertFalse(dirs.installDir("rootfs").exists())
        assertEquals(1, r.clearedStaging)
    }

    @Test fun recoveryKeepsPartialDownloads() {
        dirs.ensure(); val part = File(dirs.downloads, "x.tar.gz.part").also { it.writeText("abc") }
        installer().recover()
        assertTrue(part.exists())
    }

    // ---- bootstrapper

    @Test fun bootstrapperRefusesWhenPreflightFails() = runBlocking {
        val b = RootfsBootstrapper(dirs, installer(), { listOf("Not ARM64") })
        val r = b.bootstrap()
        assertEquals(listOf("Not ARM64"), (r as BootstrapResult.Refused).reasons)
        assertFalse(dirs.installs.exists() && dirs.installs.listFiles()!!.isNotEmpty())
    }

    @Test fun bootstrapperInstallsAllAssetsAndConfiguresGuestIdempotently() = runBlocking {
        val proot = protoArchive()
        val rootfs = Archives.tarGz(
            Archives.E.Dir("usr"), Archives.E.Dir("usr/bin"), Archives.E.Dir("etc"), Archives.E.Dir("usr/lib"),
            Archives.E.FileE("usr/bin/env", Archives.elf()), Archives.E.FileE("etc/passwd", "root:x:0:0".toByteArray()),
            Archives.E.FileE("usr/lib/os-release", "NAME=Ubuntu".toByteArray()),
            Archives.E.Sym("etc/resolv.conf", "../run/dangling"),
        )
        val d = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                FileDispatcher(if (request.path == "/p") proot else rootfs).dispatch(request)
        }
        server.dispatcher = d
        val pSpec = spec(proot).copy(url = server.url("/p").toString())
        val rSpec = AssetSpec("rootfs", "1", server.url("/r").toString(), Sha256.of(rootfs), rootfs.size.toLong(), 1000,
            requiredPaths = listOf("usr/bin/env", "etc/passwd", "usr/lib/os-release"))
        val b = RootfsBootstrapper(dirs, installer(), { emptyList() }, listOf(pSpec, rSpec))
        assertFalse(b.isReady())
        assertTrue(b.bootstrap() is BootstrapResult.Ready)
        assertTrue(b.isReady())
        val root = dirs.installDir("rootfs")
        assertEquals("nameserver 1.1.1.1\nnameserver 8.8.8.8\n", File(root, "etc/resolv.conf").readText())
        assertTrue(File(root, "etc/apt/apt.conf.d/99lowspec").readText().contains("APT::Sandbox::User \"root\""))
        assertTrue(File(root, "home/lowspec").isDirectory)
        assertTrue(b.bootstrap() is BootstrapResult.Ready) // second run: no-op, config rewritten without error
    }
}
