package zip.sadan.transcode.machine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.future.await

/** Starts [cmd]; its stdin line (if any) is written and flushed, and stdin is left open. */
internal fun startProcess(cmd: Cmd): RunningProcess {
    val running = RunningProcess(ProcessBuilder(cmd.argv).start())
    cmd.stdin?.let { line ->
        try {
            running.process.outputStream.apply {
                write((line + "\n").toByteArray(Charsets.UTF_8))
                flush()
            }
        } catch (_: java.io.IOException) {
            // The process exited before reading; its exit code and stderr tell why.
        }
    }
    return running
}

internal suspend fun runToCompletion(cmd: Cmd): CommandResult =
    coroutineScope {
        val running = startProcess(cmd)
        running.closeStdin()
        val process = running.process
        val out = async(Dispatchers.IO) { process.inputStream.bufferedReader().use { it.readText() } }
        val err = async(Dispatchers.IO) { process.errorStream.bufferedReader().use { it.readText() } }
        try {
            val stdout = out.await()
            val stderr = err.await()
            CommandResult(process.onExit().await().exitValue(), stdout, stderr)
        } catch (e: CancellationException) {
            running.kill()
            throw e
        }
    }
