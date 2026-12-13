package zip.sadan.transcode.machine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.future.await

internal fun startProcess(argv: List<String>): RunningProcess =
    RunningProcess(ProcessBuilder(argv).start())

internal suspend fun runToCompletion(argv: List<String>): CommandResult = coroutineScope {
    val running = startProcess(argv)
    running.closeStdin()
    val process = running.process
    val out = async(Dispatchers.IO) { process.inputStream.bufferedReader().use { it.readText() } }
    val err = async(Dispatchers.IO) { process.errorStream.bufferedReader().use { it.readText() } }
    try {
        val stdout = out.await()
        val stderr = err.await()
        CommandResult(process.onExit().await().exitValue(), stdout, stderr)
    } catch (e: CancellationException) {
        process.destroyForcibly()
        throw e
    }
}
