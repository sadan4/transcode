package zip.sadan.transcode.machine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import java.io.Reader

class RunningProcess(
    val process: Process,
) {
    /**
     * Reads stdout/stderr lines (split on '\n' and '\r', empties dropped) on IO threads until exit;
     * returns exit code. On coroutine cancellation: closes stdin, [kill]s, rethrows. Stdin stays
     * OPEN until then (watchdog relies on it).
     */
    suspend fun await(
        onStdout: (String) -> Unit,
        onStderr: (String) -> Unit,
    ): Int =
        coroutineScope {
            val readers =
                listOf(
                    launch(Dispatchers.IO) {
                        process.inputStream.bufferedReader().use { forEachLine(it, onStdout) }
                    },
                    launch(Dispatchers.IO) {
                        process.errorStream.bufferedReader().use { forEachLine(it, onStderr) }
                    },
                )
            try {
                readers.joinAll()
                process.onExit().await().exitValue()
            } catch (e: CancellationException) {
                closeStdin()
                kill()
                throw e
            }
        }

    fun closeStdin() {
        try {
            process.outputStream.close()
        } catch (_: java.io.IOException) {
        }
    }

    /**
     * destroyForcibly() on the process and every descendant. A child holding the inherited pipes
     * (scp's ssh) would otherwise keep the readers, and so the cancel, blocked. ssh's
     * ControlPersist master daemonizes, so it is not a descendant and survives.
     */
    fun kill() {
        val descendants = process.descendants().toList()
        process.destroyForcibly()
        descendants.forEach { it.destroyForcibly() }
    }

    fun destroy() {
        process.destroy()
    }

    private fun forEachLine(
        reader: Reader,
        sink: (String) -> Unit,
    ) {
        val line = StringBuilder()

        fun flush() {
            if (line.isNotEmpty()) {
                sink(line.toString())
                line.setLength(0)
            }
        }
        while (true) {
            val c = reader.read()
            if (c < 0) break
            if (c == '\n'.code || c == '\r'.code) flush() else line.append(c.toChar())
        }
        flush()
    }
}
