package zip.sadan.transcode.fixup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import zip.sadan.transcode.fs.FileEntry
import zip.sadan.transcode.machine.CommandRunner
import zip.sadan.transcode.machine.RemoteCommands

data class FixupFailure(
    val path: String,
    val reason: String,
)

/**
 * [current] is the file being edited, null between files and once [finished]. [skipped] files
 * became the source of an unfinished job after the run was planned; they count as [done].
 */
data class FixupProgress(
    val done: Int = 0,
    val total: Int = 0,
    val current: String? = null,
    val failures: List<FixupFailure> = emptyList(),
    val skipped: List<String> = emptyList(),
    val finished: Boolean = false,
    val cancelled: Boolean = false,
)

/**
 * Rewrites the Matroska track statistics (`NUMBER_OF_BYTES`, `BPS`, ...) of files in place with
 * mkvpropedit, one file at a time, on the machine [runner] reaches.
 */
class StatsFixup(
    private val runner: CommandRunner,
    private val commands: RemoteCommands,
    /** Sources of unfinished jobs, checked before each file: a job queued mid-run wins. */
    private val inUse: () -> Set<String> = { emptySet() },
) {
    private val state = MutableStateFlow(FixupProgress())
    val progress: StateFlow<FixupProgress> = state

    @Volatile private var cancelRequested = false

    /** Never interrupts a file being edited: mkvpropedit killed mid-write could corrupt it. */
    fun cancel() {
        cancelRequested = true
    }

    suspend fun run(files: List<FileEntry>) {
        state.value = FixupProgress(total = files.size)
        for (f in files) {
            if (cancelRequested) break
            if (f.path in inUse()) {
                state.update { it.copy(done = it.done + 1, skipped = it.skipped + f.path) }
                continue
            }
            state.update { it.copy(current = f.path) }
            val failure = fix(f.path)
            state.update {
                it.copy(done = it.done + 1, current = null, failures = it.failures + listOfNotNull(failure))
            }
        }
        state.update { it.copy(current = null, finished = true, cancelled = cancelRequested) }
    }

    /** Null on success; mkvpropedit exits 1 for warnings, which still wrote the tags. */
    private suspend fun fix(path: String): FixupFailure? {
        val r =
            try {
                runner.run(commands.exec(argv(path)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return FixupFailure(path, e.message ?: e.toString())
            }
        if (r.exitCode == 0 || r.exitCode == 1) return null
        return FixupFailure(path, r.stderr.trim().ifEmpty { "exit ${r.exitCode}" })
    }

    companion object {
        fun argv(path: String): List<String> = listOf("mkvpropedit", path, "--add-track-statistics-tags")
    }
}
