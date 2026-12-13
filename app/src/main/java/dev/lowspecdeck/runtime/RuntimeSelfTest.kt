package dev.lowspecdeck.runtime

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.coroutineScope
import java.io.IOException

data class SelfTestResult(val passed: Boolean, val summary: String, val output: List<String>, val exitCode: Int?)

/** Starts the real guest and checks that it reports AArch64 and Ubuntu. Needs a device; not unit-testable. */
class RuntimeSelfTest(private val manager: ProotProcessManager, private val builder: ProotCommandBuilder) {

    suspend fun run(options: ProotOptions = ProotOptions(), timeoutMs: Long = 60_000): SelfTestResult {
        val command = builder.build(listOf("/bin/sh", "-c", "uname -m; . /etc/os-release; echo \"\$PRETTY_NAME\""), options = options)
        val session = try {
            manager.start(command, "selftest")
        } catch (e: IOException) {
            return SelfTestResult(false, "Could not start PRoot: ${e.message}", emptyList(), null)
        }
        val collected = mutableListOf<String>()
        var exit: Int? = null
        coroutineScope {
            val collector = launch { session.output.collect { collected += it } }
            exit = withTimeoutOrNull(timeoutMs) { session.awaitExit() }
            if (exit == null) exit = session.stop()
            collector.cancel()
        }
        return evaluate(collected, exit)
    }

    companion object {
        fun evaluate(lines: List<String>, exitCode: Int?): SelfTestResult {
            val arch = lines.firstOrNull()?.trim()
            val ok = exitCode == 0 && arch == "aarch64" && lines.any { it.contains("Ubuntu") }
            val summary = when {
                ok -> "Guest runs: aarch64, ${lines.last()}"
                exitCode != 0 -> "Guest exited with code $exitCode (see output; if PRoot crashes immediately, try disabling seccomp acceleration)"
                else -> "Unexpected guest output (arch='$arch')"
            }
            return SelfTestResult(ok, summary, lines, exitCode)
        }
    }
}
