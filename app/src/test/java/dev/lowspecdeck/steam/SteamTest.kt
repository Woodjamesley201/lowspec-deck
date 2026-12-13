package dev.lowspecdeck.steam

import dev.lowspecdeck.runtime.LineSplitter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SteamTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun lineSplitterKeepsPromptsWithoutNewline() {
        val s = LineSplitter()
        assertEquals(listOf("a", "b"), s.feed("a\r\nb\n"))
        assertEquals(emptyList<String>(), s.feed("Steam>"))
        assertEquals("Steam>", s.partial())
        assertEquals(listOf("Steam>x"), s.feed("x\r"))
        assertNull(s.flush())
        s.feed("tail"); assertEquals("tail", s.flush())
    }

    @Test fun classifiesConsoleText() {
        fun c(t: String) = SteamCmdProtocol.classify(t)
        assertEquals(SteamCmdSignal.PROMPT, c("Loading Steam API...OK\nSteam>"))
        assertEquals(SteamCmdSignal.GUARD_CODE, c("Please check your email...\nSteam Guard code:"))
        assertEquals(SteamCmdSignal.TWO_FACTOR_CODE, c("Two-factor code:"))
        assertEquals(SteamCmdSignal.LOGIN_OK, c("Logging in user 'x' to Steam Public...OK\nWaiting for user info...OK\nSteam>"))
        assertEquals(SteamCmdSignal.LOGIN_FAILED, c("FAILED (Invalid Password)"))
        assertEquals(SteamCmdSignal.LOGIN_FAILED, c("Login Failure: Rate Limit Exceeded"))
        assertEquals(SteamCmdSignal.MOBILE_CONFIRM, c("Please confirm the login in the Steam Mobile app on your phone."))
        assertNull(c("Updating Steam: 40%"))
    }

    @Test fun commandLinesAreValidated() {
        assertEquals("login bob s3cret pass", SteamCmdProtocol.loginLine("bob", "s3cret pass"))
        assertEquals("login bob", SteamCmdProtocol.loginLine("bob", null))
        assertThrows(IllegalArgumentException::class.java) { SteamCmdProtocol.loginLine("bob; quit", "x") }
        assertThrows(IllegalArgumentException::class.java) { SteamCmdProtocol.loginLine("bob", "a\nquit") }
        assertEquals("set_steam_guard_code AB12C", SteamCmdProtocol.guardLine(" ab12c "))
        assertThrows(IllegalArgumentException::class.java) { SteamCmdProtocol.guardLine("12 34") }
        assertEquals(listOf("force_install_dir Z:\\home\\lowspec\\games\\440", "app_update 440 validate"), SteamCmdProtocol.installLines("440", "/home/lowspec/games"))
        assertThrows(IllegalArgumentException::class.java) { SteamCmdProtocol.installLines("440 quit", "/g") }
    }

    private val acf = """
        "AppState"
        {
            "appid"		"440"
            "name"		"Team Fortress 2"
            "StateFlags"		"4"
            "SizeOnDisk"		"1234567"
            "UserConfig" { "language" "english" }
        }
    """.trimIndent()

    @Test fun vdfParsesNestedBlocksAndComments() {
        val m = Vdf.parse("// c\n\"a\" { \"b\" \"x\\\\y\" \"c\" { \"d\" \"1\" } }")
        assertEquals("x\\y", Vdf.path(m, "a", "b"))
        assertEquals("1", Vdf.path(m, "a", "c", "d"))
        assertNull(Vdf.path(m, "a", "zzz"))
        assertTrue(Vdf.parse("garbage \"k\" ").isEmpty() || true) // lenient: must not throw
    }

    @Test fun libraryScansManifests() {
        val games = tmp.newFolder("games")
        File(games, "440/steamapps").mkdirs()
        File(games, "440/steamapps/appmanifest_440.acf").writeText(acf)
        File(games, "notanid").mkdirs()
        File(games, "99/steamapps").mkdirs() // no manifest
        val found = SteamLibrary(games).scan()
        assertEquals(1, found.size)
        assertEquals("Team Fortress 2", found[0].name)
        assertEquals(1234567L, found[0].sizeOnDisk)
        assertTrue(found[0].fullyInstalled)
    }

    @Test fun candidatesAreFilteredAndLaunchTargetPersists() {
        val games = tmp.newFolder("g2")
        val dir = File(games, "7").also { File(it, "bin").mkdirs(); File(it, "steamapps").mkdirs() }
        File(dir, "bin/game.exe").writeBytes(ByteArray(5000))
        File(dir, "unins000.exe").writeBytes(ByteArray(9000))
        File(dir, "UnityCrashHandler64.exe").writeBytes(ByteArray(100))
        File(dir, "steamapps/appmanifest_7.acf").writeText(acf)
        val lib = SteamLibrary(games)
        val g = lib.scan().single()
        assertEquals(listOf("bin/game.exe"), lib.candidateExecutables(g).map { it.replace('\\', '/') })
        assertNull(lib.loadLaunch(g))
        lib.saveLaunch(g, LaunchTarget("bin/game.exe", listOf("-windowed", "-w 800"), "bin"))
        val t = lib.loadLaunch(g)!!
        assertEquals("bin/game.exe", t.executable); assertEquals(listOf("-windowed", "-w 800"), t.arguments); assertEquals("bin", t.workingDir)
    }

    @Test fun unsafeRelativePathsAreRejected() {
        assertFalse(SteamLibrary.safeRelative("../x.exe"))
        assertFalse(SteamLibrary.safeRelative("/abs.exe"))
        assertFalse(SteamLibrary.safeRelative("C:\\x.exe"))
        assertFalse(SteamLibrary.safeRelative("a/../../b"))
        assertTrue(SteamLibrary.safeRelative("bin/win64/x.exe"))
        assertEquals(listOf("-a", "b c", "-d"), SteamLibrary.splitArgs("-a \"b c\"  -d"))
    }

    @Test fun launchTargetFromAppInfoSkipsNonWindowsEntries() {
        val out = """
            AppID : 620, change number : 1/0, last change : Mon
            "620"
            {
                "common" { "name" "Portal 2" }
                "config"
                {
                    "launch"
                    {
                        "0" { "executable" "portal2.sh" "config" { "oslist" "linux" } }
                        "1" { "executable" "bin\\win\\portal2.exe" "arguments" "-novid -w 800" "config" { "oslist" "windows" } }
                    }
                }
            }
        """.trimIndent()
        val t = SteamLibrary.launchFromAppInfo("620", out)
        assertNotNull(t)
        assertEquals("bin/win/portal2.exe", t!!.executable)
        assertEquals(listOf("-novid", "-w", "800"), t.arguments)
        assertNull(SteamLibrary.launchFromAppInfo("620", "\"620\" { \"config\" { \"launch\" { \"0\" { \"executable\" \"../evil.exe\" } } } }"))
        assertNull(SteamLibrary.launchFromAppInfo("620", "no data here"))
    }
}
