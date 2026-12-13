package dev.lowspecdeck.steam

import java.io.File
import java.util.Properties

data class InstalledGame(
    val appId: String,
    val name: String,
    val dir: File,
    val sizeOnDisk: Long?,
    /** Steam's StateFlags; 4 means fully installed. */
    val stateFlags: Int?,
) { val fullyInstalled: Boolean get() = stateFlags == 4 }

data class LaunchTarget(val executable: String, val arguments: List<String>, val workingDir: String?)

/**
 * Finds games installed by SteamCMD under games/<appId>/ (one force_install_dir per app) and stores which
 * executable to run. Reading a manifest only tells us what is installed; it grants no access to any content,
 * licence or cloud save.
 */
class SteamLibrary(private val gamesDir: File) {

    fun scan(): List<InstalledGame> {
        val dirs = gamesDir.listFiles { f -> f.isDirectory && f.name.all(Char::isDigit) } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val manifest = File(dir, "steamapps/appmanifest_${dir.name}.acf")
            if (!manifest.isFile) return@mapNotNull null
            parseManifest(dir.name, dir, runCatching { manifest.readText() }.getOrNull() ?: return@mapNotNull null)
        }.sortedBy { it.name.lowercase() }
    }

    fun parseManifest(appId: String, dir: File, text: String): InstalledGame? {
        val root = Vdf.parse(text)
        val state = (root["AppState"] as? Map<*, *>) ?: return null
        return InstalledGame(
            appId = appId,
            name = (state["name"] as? String)?.takeIf { it.isNotBlank() } ?: "App $appId",
            dir = dir,
            sizeOnDisk = (state["SizeOnDisk"] as? String)?.toLongOrNull(),
            stateFlags = (state["StateFlags"] as? String)?.toIntOrNull(),
        )
    }

    /** Executables the user can choose from, largest first, with obvious installers and crash reporters removed. */
    fun candidateExecutables(game: InstalledGame, maxDepth: Int = 3): List<String> {
        val out = ArrayList<Pair<String, Long>>()
        fun walk(d: File, depth: Int) {
            for (f in d.listFiles() ?: return) {
                if (f.isDirectory) { if (depth < maxDepth && f.name != "steamapps") walk(f, depth + 1) }
                else if (f.name.endsWith(".exe", ignoreCase = true) && !EXCLUDED.containsMatchIn(f.name)) {
                    out += f.relativeTo(game.dir).path to f.length()
                }
            }
        }
        walk(game.dir, 0)
        return out.sortedByDescending { it.second }.map { it.first }
    }

    fun saveLaunch(game: InstalledGame, target: LaunchTarget) {
        val p = Properties()
        p["exe"] = target.executable
        p["args"] = target.arguments.joinToString("\u001f")
        target.workingDir?.let { p["cwd"] = it }
        File(game.dir, LAUNCH_FILE).outputStream().use { p.store(it, "LowSpec Deck launch target") }
    }

    fun loadLaunch(game: InstalledGame): LaunchTarget? {
        val f = File(game.dir, LAUNCH_FILE)
        if (!f.isFile) return null
        val p = Properties().also { props -> f.inputStream().use { props.load(it) } }
        val exe = p.getProperty("exe") ?: return null
        if (!safeRelative(exe)) return null
        return LaunchTarget(exe, p.getProperty("args", "").split('\u001f').filter { it.isNotEmpty() }, p.getProperty("cwd")?.takeIf(::safeRelative))
    }

    companion object {
        const val LAUNCH_FILE = ".lowspec-launch.properties"
        private val EXCLUDED = Regex("(unins|crash|redist|vcredist|vc_redist|dxsetup|dotnet|setup|installer|helper|launcher_updater)", RegexOption.IGNORE_CASE)

        /** Relative path that cannot leave the game directory. */
        fun safeRelative(p: String) = p.isNotBlank() && !p.startsWith("/") && !p.startsWith("\\") && p.split('/', '\\').none { it == ".." } && !p.contains(':')

        /** Splits a launch-option string on spaces, honouring double quotes. */
        fun splitArgs(s: String): List<String> {
            val out = ArrayList<String>(); val cur = StringBuilder(); var q = false
            for (c in s) when {
                c == '"' -> q = !q
                c == ' ' && !q -> { if (cur.isNotEmpty()) { out += cur.toString(); cur.setLength(0) } }
                else -> cur.append(c)
            }
            if (cur.isNotEmpty()) out += cur.toString()
            return out
        }

        /**
         * Picks the first Windows launch entry from SteamCMD `app_info_print` text. Entries whose oslist excludes
         * Windows are skipped; if none qualifies the game has no Windows build (or the output was not understood).
         */
        fun launchFromAppInfo(appId: String, output: String): LaunchTarget? {
            val root = Vdf.parseFirstBlock(output)
            val app = (root[appId] as? Map<*, *>) ?: (root.values.firstOrNull { it is Map<*, *> } as? Map<*, *>) ?: return null
            @Suppress("UNCHECKED_CAST")
            val launch = Vdf.path(app as Map<String, Any>, "config", "launch") as? Map<*, *> ?: return null
            for ((_, v) in launch.entries.sortedBy { (it.key as? String)?.toIntOrNull() ?: Int.MAX_VALUE }) {
                val e = v as? Map<*, *> ?: continue
                val exe = (e["executable"] as? String)?.replace('\\', '/') ?: continue
                val os = ((e["config"] as? Map<*, *>)?.get("oslist") as? String)?.lowercase()
                if (os != null && "windows" !in os) continue
                if (!safeRelative(exe)) continue
                return LaunchTarget(exe, splitArgs((e["arguments"] as? String).orEmpty()), (e["workingdir"] as? String)?.replace('\\', '/')?.takeIf(::safeRelative))
            }
            return null
        }
    }
}
