package zip.sadan.transcode.machine

import java.io.Reader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

class RunningProcess(val process: Process) {
    /**
     * Reads stdout/stderr lines (split on '\n' and '\r', empties dropped) on IO threads until exit;
     * returns exit code. On coroutine cancellation: closes stdin, destroyForcibly(), rethrows.
     * Stdin stays OPEN until then (watchdog relies on it).
     */
    suspend fun await(onStdout: (String) -> Unit, onStderr: (String) -> Unit): Int =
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
                process.destroyForcibly()
                throw e
            }
        }

    fun closeStdin() {
        try {
            process.outputStream.close()
        } catch (_: java.io.IOException) {}
    }

    fun destroy() {
        process.destroy()
    }

    private fun forEachLine(reader: Reader, sink: (String) -> Unit) {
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
