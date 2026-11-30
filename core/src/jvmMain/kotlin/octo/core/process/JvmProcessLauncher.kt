package octo.core.process

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream

class JvmProcessLauncher(
    /** The environment children start from; tests pass a sealed-off map instead of the real one. */
    private val baseEnv: Map<String, String> = System.getenv(),
) : ProcessLauncher {
    private val windows = System.getProperty("os.name").lowercase().contains("windows")

    override suspend fun which(command: String): String? =
        withContext(Dispatchers.IO) {
            val candidates =
                if (command.contains(File.separatorChar) || command.contains('/')) {
                    listOf(File(command))
                } else {
                    val extensions =
                        if (windows) {
                            listOf("") + (baseEnv["PATHEXT"] ?: ".EXE;.CMD;.BAT").split(';')
                        } else {
                            listOf("")
                        }
                    (baseEnv["PATH"] ?: "")
                        .split(File.pathSeparatorChar)
                        .filter { it.isNotBlank() }
                        .flatMap { dir -> extensions.map { ext -> File(dir, command + ext) } }
                }
            candidates.firstOrNull { it.isFile && it.canExecute() }?.absolutePath
        }

    override suspend fun launch(spec: ProcessSpec): RunningProcess =
        withContext(Dispatchers.IO) {
            val builder = ProcessBuilder(listOf(spec.command) + spec.args)
            spec.workingDir?.let { builder.directory(File(it)) }
            builder.environment().apply {
                clear()
                putAll(baseEnv)
                putAll(spec.env)
            }
            JvmRunningProcess(builder.start())
        }
}

private class JvmRunningProcess(
    private val process: Process,
) : RunningProcess {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val out = pump(process.inputStream)
    private val err = pump(process.errorStream)
    private val writer = process.outputStream.bufferedWriter()
    private val writeLock = Mutex()

    override val pid: Long = process.pid()

    override val stdout: Flow<String> = out.receiveAsFlow()
    override val stderr: Flow<String> = err.receiveAsFlow()

    init {
        // A background child that inherited the pipes keeps them open after the process exits, and
        // cancelling cannot interrupt the blocking read, so the output ends by closing what the
        // readers feed. Tied to the exit itself: agent sessions wait for the output to end before
        // they ask for the exit code.
        process.onExit().thenRun {
            scope.launch {
                delay(STREAM_DRAIN_MS)
                out.close()
                err.close()
                scope.cancel()
            }
        }
    }

    // Reading starts at spawn so nothing is lost before a collector subscribes.
    private fun pump(stream: InputStream): Channel<String> {
        val channel = Channel<String>(Channel.UNLIMITED)
        scope.launch {
            try {
                stream.bufferedReader().useLines { lines -> lines.forEach { channel.trySend(it) } }
            } catch (_: IOException) {
                // The stream closes when the process is killed; EOF is the only outcome that matters.
            } finally {
                channel.close()
            }
        }
        return channel
    }

    override suspend fun writeLine(line: String) {
        writeLock.withLock {
            withContext(Dispatchers.IO) {
                // LF on every OS: on Windows a CRLF ends up inside git's --stdin values.
                writer.write(line)
                writer.write("\n")
                writer.flush()
            }
        }
    }

    override suspend fun closeStdin() {
        writeLock.withLock {
            withContext(Dispatchers.IO) {
                try {
                    writer.close()
                } catch (_: IOException) {
                    // Already closed because the process exited.
                }
            }
        }
    }

    override suspend fun awaitExit(): Int = process.onExit().await().exitValue()

    override fun kill() {
        // Taken now: once the root exits its children are re-parented and no longer its descendants.
        val tree = process.descendants().toList()
        tree.forEach { it.destroy() }
        process.destroy()
        scope.launch {
            delay(KILL_GRACE_MS)
            tree.forEach { it.destroyForcibly() }
            process.destroyForcibly()
        }
    }

    private companion object {
        const val KILL_GRACE_MS = 3_000L
        const val STREAM_DRAIN_MS = 5_000L
    }
}
