package dev.lowspecdeck.display

import dev.lowspecdeck.runtime.ProotCommand
import dev.lowspecdeck.runtime.ProotProcessManager
import dev.lowspecdeck.runtime.ProotSession
import dev.lowspecdeck.runtime.RuntimeDirs
import dev.lowspecdeck.stack.GuestStack
import kotlinx.coroutines.delay
import java.io.File
import java.io.IOException

data class DisplayConfig(val width: Int = 1280, val height: Int = 720) {
    init { require(width in 640..3840 && height in 480..2160) }
}

/**
 * Runs Xvfb :0 inside the guest and exposes its framebuffer file. Xvfb is a software-only X server, so
 * rendering is CPU-bound (Mesa llvmpipe for OpenGL); there is no GPU acceleration on this path. It is the
 * display used until a hardware-accelerated path is validated.
 */
class DisplayServer(
    private val dirs: RuntimeDirs,
    private val stack: GuestStack,
    private val manager: ProotProcessManager,
    private val rootfs: () -> File,
    private val buildCommand: (List<String>, Map<String, String>) -> ProotCommand,
) {
    private var xvfb: ProotSession? = null
    private var input: ProotSession? = null
    val isRunning: Boolean get() = xvfb?.isAlive == true

    val framebufferFile: File get() = File(stack.framebufferDirHost, "Xvfb_screen0")

    suspend fun start(config: DisplayConfig = DisplayConfig()) {
        if (isRunning) return
        stack.framebufferDirHost.mkdirs()
        framebufferFile.delete()
        File(rootfs(), "tmp/.X11-unix/X0").delete()
        val script = "mkdir -p /tmp/.X11-unix && chmod 1777 /tmp/.X11-unix && rm -f /tmp/.X0-lock && " +
            "exec Xvfb :0 -screen 0 ${config.width}x${config.height}x24 -fbdir ${stack.framebufferDirGuest} -nolisten tcp -ac -extension MIT-SHM"
        val session = manager.start(buildCommand(listOf("/bin/sh", "-c", script), emptyMap()), "xvfb")
        xvfb = session
        // Wait until the X socket and the framebuffer file exist, or the server dies.
        val socket = File(rootfs(), "tmp/.X11-unix/X0")
        var waited = 0
        while (waited < 30_000) {
            if (!session.isAlive) {
                val tail = session.output.replayCache.takeLast(8).joinToString(" | ")
                xvfb = null
                throw IOException("Xvfb exited during start: $tail")
            }
            if (socket.exists() && framebufferFile.length() > 100) { startInput(); return }
            delay(250); waited += 250
        }
        stop()
        throw IOException("Xvfb did not become ready within 30 s")
    }

    private fun startInput() {
        // One long-lived shell turns lines from stdin into xdotool calls: avoids launching PRoot per input event.
        val loop = "while IFS= read -r l; do eval \"xdotool \$l\"; done"
        input = manager.start(buildCommand(listOf("/bin/sh", "-c", loop), mapOf("DISPLAY" to ":0")), "xinput")
    }

    fun send(line: String?): Boolean = line != null && input?.writeLine(line) == true

    suspend fun stop() {
        runCatching { input?.stop(1000) }
        runCatching { xvfb?.stop(2000) }
        input = null; xvfb = null
    }
}
