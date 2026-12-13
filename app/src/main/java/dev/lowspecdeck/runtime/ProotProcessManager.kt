package dev.lowspecdeck.runtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Seam for tests; production uses [ProcessBuilderLauncher]. */
fun interface ProcessLauncher {
    fun launch(command: ProotCommand): Process
}

class ProcessBuilderLauncher : ProcessLauncher {
    override fun launch(command: ProotCommand): Process {
        val pb = ProcessBuilder(command.argv).redirectErrorStream(true)
        command.workDir?.let { pb.directory(it) }
        // Start from an empty environment: nothing from the Android app process leaks into PRoot.
        pb.environment().clear()
        pb.environment().putAll(command.hostEnv)
        return pb.start()
    }
}

/** One running PRoot (or any) process with merged stdout/stderr as a replaying flow and a size-capped log file. */
class ProotSession internal constructor(
    val id: String,
    private val process: Process,
    scope: CoroutineScope,
    private val logFile: File?,
    private val onFinished: (String) -> Unit,
) {
    private val lines = MutableSharedFlow<String>(replay = 500, extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Complete output lines (stdout and stderr merged). */
    val output: SharedFlow<String> = lines.asSharedFlow()

    private val rawChunks = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Raw text as it arrives, including prompts that never end in a newline (needed for interactive tools). */
    val chunks: SharedFlow<String> = rawChunks.asSharedFlow()

    private val stdinLock = Any()

    /** Writes one line to the process's stdin. Returns false if the process is gone. Never logged. */
    fun writeLine(text: String): Boolean = synchronized(stdinLock) {
        try {
            process.outputStream.write((text + "\n").toByteArray(Charsets.UTF_8))
            process.outputStream.flush()
            true
        } catch (_: IOException) { false }
    }

    private val reader: Job = scope.launch(Dispatchers.IO) {
        var logged = 0L
        val log = logFile?.let { runCatching { it.bufferedWriter() }.getOrNull() }
        val splitter = LineSplitter()
        fun emitLine(line: String) {
            lines.tryEmit(line)
            if (log != null && logged < MAX_LOG_BYTES) { log.appendLine(line); logged += line.length + 1 }
        }
        try {
            val input = process.inputStream.reader(Charsets.UTF_8)
            val buf = CharArray(4096)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                val text = String(buf, 0, n)
                rawChunks.tryEmit(text)
                splitter.feed(text).forEach(::emitLine)
            }
            splitter.flush()?.let(::emitLine)
        } catch (_: IOException) {
            // Stream closed because the process was killed.
        } finally {
            runCatching { log?.close() }
        }
    }

    private val exit: Deferred<Int> = scope.async(Dispatchers.IO) {
        val code = process.waitFor()
        // A grandchild that outlives the main process can keep the pipe open; do not wait for it forever.
        if (withTimeoutOrNull(500) { reader.join() } == null) {
            // Closing a pipe with a blocked reader can itself block, so just abandon the reader;
            // it ends when the straggler closes its end.
            reader.cancel()
        }
        onFinished(id)
        code
    }

    val isAlive: Boolean get() = process.isAlive

    suspend fun awaitExit(): Int = exit.await()

    /** SIGTERM, then SIGKILL after [graceMs]. PRoot's --kill-on-exit takes the guest processes down with it. */
    suspend fun stop(graceMs: Long = 3_000): Int {
        if (process.isAlive) process.destroy()
        val code = withTimeoutOrNull(graceMs) { exit.await() }
        if (code != null) return code
        process.destroyForcibly()
        return exit.await()
    }

    companion object { const val MAX_LOG_BYTES = 2L * 1024 * 1024 }
}

/** Owns every running session so lifecycle code can stop them all. */
class ProotProcessManager(
    private val scope: CoroutineScope,
    private val logsDir: File?,
    private val launcher: ProcessLauncher = ProcessBuilderLauncher(),
) {
    private val counter = AtomicInteger()
    private val live = ConcurrentHashMap<String, ProotSession>()

    val sessions: List<ProotSession> get() = live.values.toList()

    /** @throws IOException when the process cannot be started (missing binary, exec denied, ...). */
    fun start(command: ProotCommand, label: String = "proc"): ProotSession {
        val id = "$label-${counter.incrementAndGet()}"
        val process = launcher.launch(command)
        logsDir?.mkdirs()
        val session = ProotSession(id, process, scope, logsDir?.let { File(it, "$id.log") }) { live.remove(it) }
        live[id] = session
        return session
    }

    /** Stops every session; call from lifecycle teardown. */
    suspend fun stopAll(graceMs: Long = 3_000) {
        for (s in sessions) runCatching { s.stop(graceMs) }
    }
}

data class GuestRunResult(val exitCode: Int, val tail: List<String>) { val ok: Boolean get() = exitCode == 0 }

/**
 * Runs a command to completion, forwarding each output line to [onLine]. The session is stopped if the
 * caller is cancelled or [timeoutMs] elapses (exit code -1 then).
 */
suspend fun ProotProcessManager.runToCompletion(
    command: ProotCommand,
    label: String,
    timeoutMs: Long = 10 * 60_000L,
    onLine: (String) -> Unit = {},
): GuestRunResult = coroutineScope {
    val session = start(command, label)
    val collector = launch { session.output.collect { onLine(it) } }
    try {
        val code = withTimeoutOrNull(timeoutMs) { session.awaitExit() } ?: session.stop().let { -1 }
        kotlinx.coroutines.delay(50) // let the collector drain the last lines
        GuestRunResult(code, session.output.replayCache.takeLast(60))
    } catch (e: kotlinx.coroutines.CancellationException) {
        withContext(NonCancellable) { session.stop() }
        throw e
    } finally {
        collector.cancel()
    }
}
