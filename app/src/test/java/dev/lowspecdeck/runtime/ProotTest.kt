package dev.lowspecdeck.runtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProotTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun down() { scope.cancel() }

    private fun dirs() = RuntimeDirs(File(tmp.root, "rt")).also { it.ensure() }

    // ---- command builder

    @Test fun commandContainsOnlyConfirmedFlagsInOrder() {
        val d = dirs(); val b = ProotCommandBuilder(d)
        val c = b.build(listOf("/usr/bin/true"), mapOf("WINEPREFIX" to "/home/lowspec/prefixes/x"))
        val a = c.argv
        assertEquals(b.prootBinary.path, a[0])
        assertEquals(listOf("-0", "--link2symlink", "--kill-on-exit"), a.subList(1, 4))
        assertTrue(a.containsAll(listOf("-r", b.rootfs.path, "-w", "/root")))
        assertTrue(a.contains("${d.userData.path}:/home/lowspec"))
        val envIdx = a.indexOf("/usr/bin/env")
        assertEquals("-i", a[envIdx + 1])
        assertTrue(a.contains("WINEPREFIX=/home/lowspec/prefixes/x"))
        assertEquals("/usr/bin/true", a.last())
        assertEquals(File(d.installDir("proot"), "libexec/proot/loader").path, c.hostEnv["PROOT_LOADER"])
        assertEquals(d.tmp.path, c.hostEnv["PROOT_TMP_DIR"])
        assertFalse(c.hostEnv.containsKey("PROOT_NO_SECCOMP"))
    }

    @Test fun seccompAndKernelReleaseOptions() {
        val b = ProotCommandBuilder(dirs())
        val c = b.build(listOf("true"), options = ProotOptions(fakeRoot = false, disableSeccompAcceleration = true, kernelReleaseOverride = "6.2.0"))
        assertEquals("1", c.hostEnv["PROOT_NO_SECCOMP"])
        assertFalse(c.argv.contains("-0"))
        assertTrue(c.argv.contains("--kernel-release=6.2.0"))
    }

    @Test fun invalidEnvironmentNamesAreRejected() {
        val b = ProotCommandBuilder(dirs())
        for (bad in listOf("A B", "1X", "A=B", "", "A;rm")) {
            try { b.build(listOf("true"), mapOf(bad to "v")); fail("accepted '$bad'") } catch (e: IllegalArgumentException) { }
        }
    }

    @Test fun guestEnvironmentIsDeterministic() {
        val b = ProotCommandBuilder(dirs())
        val a1 = b.build(listOf("x"), linkedMapOf("Z" to "1", "A" to "2")).argv
        val a2 = b.build(listOf("x"), linkedMapOf("A" to "2", "Z" to "1")).argv
        assertEquals(a1, a2)
    }

    @Test fun phase1GeneratedEnvironmentPlugsIn() {
        val b = ProotCommandBuilder(dirs())
        val env = mapOf("BOX64_DYNAREC" to "1", "WINEDEBUG" to "-all")
        assertTrue(b.build(listOf("true"), env).argv.containsAll(listOf("BOX64_DYNAREC=1", "WINEDEBUG=-all")))
    }

    // ---- process manager (real processes via sh)

    private fun sh(script: String, env: Map<String, String> = emptyMap()) = ProotCommand(listOf("/bin/sh", "-c", script), env, null)

    @Test fun capturesOutputAndExitCode() = runBlocking {
        val m = ProotProcessManager(scope, File(tmp.root, "logs"))
        val s = m.start(sh("echo one; echo two 1>&2; exit 3"), "t")
        assertEquals(3, s.awaitExit())
        repeat(100) { if (s.output.replayCache.size < 2) kotlinx.coroutines.delay(20) } // reader may lag the exit by a few ms
        assertEquals(listOf("one", "two"), s.output.replayCache.sorted().let { it })
        assertTrue(File(tmp.root, "logs/t-1.log").readText().contains("one"))
        assertTrue(m.sessions.isEmpty())
    }

    @Test fun hostEnvironmentIsExactlyWhatWasPassed() = runBlocking {
        val m = ProotProcessManager(scope, null)
        val s = m.start(sh("echo \"X=\$X HOME=\${HOME-unset}\"", mapOf("X" to "1", "PATH" to "/usr/bin:/bin")), "e")
        s.awaitExit()
        repeat(100) { if (s.output.replayCache.isEmpty()) kotlinx.coroutines.delay(20) }
        assertEquals("X=1 HOME=unset", s.output.replayCache.single())
    }

    @Test fun stopTerminatesLongRunningProcess() = runBlocking {
        val m = ProotProcessManager(scope, null)
        val s = m.start(sh("sleep 60", mapOf("PATH" to "/usr/bin:/bin")), "sleep")
        assertTrue(s.isAlive)
        val code = withTimeout(10_000) { s.stop(graceMs = 2000) }
        assertFalse(s.isAlive)
        assertTrue(code != 0)
    }

    @Test fun stopEscalatesToKillForProcessesIgnoringSigterm() = runBlocking {
        val m = ProotProcessManager(scope, null)
        val s = m.start(sh("trap '' TERM; while true; do sleep 1; done", mapOf("PATH" to "/usr/bin:/bin")), "stubborn")
        Thread.sleep(300)
        withTimeout(15_000) { s.stop(graceMs = 500) }
        assertFalse(s.isAlive)
    }

    @Test fun stopAllStopsEverything() = runBlocking {
        val m = ProotProcessManager(scope, null)
        val a = m.start(sh("sleep 60", mapOf("PATH" to "/usr/bin:/bin")), "a")
        val b = m.start(sh("sleep 60", mapOf("PATH" to "/usr/bin:/bin")), "b")
        withTimeout(15_000) { m.stopAll(1000) }
        assertFalse(a.isAlive); assertFalse(b.isAlive)
    }

    @Test fun missingBinaryThrowsIOException() {
        val m = ProotProcessManager(scope, null)
        try { m.start(ProotCommand(listOf("/definitely/not/here"), emptyMap(), null)); fail() } catch (e: java.io.IOException) { }
    }

    // ---- self-test evaluation

    @Test fun selfTestEvaluation() {
        assertTrue(RuntimeSelfTest.evaluate(listOf("aarch64", "Ubuntu 24.04.5 LTS"), 0).passed)
        assertFalse(RuntimeSelfTest.evaluate(listOf("x86_64", "Ubuntu 24.04.5 LTS"), 0).passed)
        assertFalse(RuntimeSelfTest.evaluate(listOf("aarch64", "Ubuntu"), 1).passed)
        assertFalse(RuntimeSelfTest.evaluate(emptyList(), null).passed)
    }
}
