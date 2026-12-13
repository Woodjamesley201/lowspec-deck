package dev.lowspecdeck.stack

import dev.lowspecdeck.runtime.ArchiveKind
import dev.lowspecdeck.runtime.Bind
import dev.lowspecdeck.runtime.ProotCommandBuilder
import dev.lowspecdeck.runtime.ProotOptions
import dev.lowspecdeck.runtime.RuntimeDirs
import dev.lowspecdeck.runtime.StackAssets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StackTest {
    @get:Rule val tmp = TemporaryFolder()
    private val dirs get() = RuntimeDirs(File(tmp.root, "rt"))

    @Test fun stackAssetsAreWellFormed() {
        // Constructing the objects validates id and SHA-256 format; also pin the expected hashes of upstream-verified files.
        assertEquals(5, StackAssets.ALL.size)
        assertEquals("5fa7317032846da79add307dd7364e9aee6a127ada26ed379fa8b342d6c19f95", StackAssets.WINE.sha256)
        assertEquals(ArchiveKind.TAR_XZ, StackAssets.WINE.archiveKind)
        assertEquals(ArchiveKind.ZIP, StackAssets.STEAMCMD.archiveKind)
        assertTrue(StackAssets.ALL.all { it.url.startsWith("https://") })
        assertEquals("steamsetup-2024-05-20-SteamSetup.exe", StackAssets.STEAM_SETUP.archiveFileName)
        assertEquals("wine-10.12-staging-amd64-wow64.tar.xz", StackAssets.WINE.archiveFileName)
    }

    @Test fun bindsOnlyIncludeInstalledComponents() {
        val d = dirs; d.ensure()
        val stack = GuestStack(d, ProotCommandBuilder(d))
        assertTrue(stack.binds().isEmpty())
        File(d.installDir("wine"), "bin").mkdirs(); File(d.installDir("wine"), "bin/wine").writeText("x")
        File(d.installDir("box64"), "usr/local/bin").mkdirs(); File(d.installDir("box64"), "usr/local/bin/box64").writeText("x")
        val guest = stack.binds().map { it.guest }
        assertEquals(listOf("/usr/local/bin/box64", "/opt/wine"), guest)
    }

    @Test fun prootCommandCarriesExtraBindsBeforeWorkdir() {
        val d = dirs
        val cmd = ProotCommandBuilder(d).build(listOf("/bin/true"), options = ProotOptions(extraBinds = listOf(Bind(File("/a/b"), "/opt/b"))))
        val i = cmd.argv.indexOf("/a/b:/opt/b")
        assertTrue(i > 0 && cmd.argv[i - 1] == "-b")
        assertTrue(i < cmd.argv.indexOf("-w"))
        assertThrows(IllegalArgumentException::class.java) { Bind(File("/a:b"), "/x") }
    }

    @Test fun wineCommandUsesBox64AndLocationVariables() {
        val d = dirs; val stack = GuestStack(d, ProotCommandBuilder(d))
        assertEquals(listOf("/usr/local/bin/box64", "/opt/wine/bin/wine", "wineboot", "--init"), stack.wineArgv(listOf("wineboot", "--init")))
        assertTrue(stack.locationEnv()["BOX64_LD_LIBRARY_PATH"]!!.contains("/opt/wine/lib/wine/x86_64-unix"))
        val cmd = stack.build(stack.wineArgv(listOf("x.exe")), mapOf("DISPLAY" to ":0"), ProotOptions(), "/home/lowspec/games/1")
        assertTrue(cmd.argv.containsAll(listOf("DISPLAY=:0", "/usr/local/bin/box64")))
        assertEquals("/home/lowspec/games/1", cmd.argv[cmd.argv.indexOf("-w") + 1])
    }

    @Test fun aptScriptInstallsEveryPackageAndWritesMarkerLast() {
        val s = GuestStack.aptScript()
        assertTrue(s.startsWith("set -e"))
        GuestStack.PACKAGES.forEach { assertTrue(it, s.contains(" $it") ) }
        assertTrue(s.indexOf("apt-get install") < s.indexOf("lowspec-packages.v1"))
        assertTrue("xz-utils" in GuestStack.PACKAGES && "xvfb" in GuestStack.PACKAGES && "xdotool" in GuestStack.PACKAGES)
        assertEquals(GuestStack.PACKAGES.size, GuestStack.PACKAGES.toSet().size)
        assertFalse(GuestStack.PACKAGES.any { it.any(Char::isWhitespace) })
    }
}
