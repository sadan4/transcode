package zip.sadan.transcode.review

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import zip.sadan.transcode.fs.PosixPath
import zip.sadan.transcode.job.Job
import zip.sadan.transcode.job.JobState
import zip.sadan.transcode.machine.CommandRunner
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineRegistry
import zip.sadan.transcode.probe.Ffprobe
import zip.sadan.transcode.store.JobStore
import zip.sadan.transcode.store.SettingsStore

/** The only place an original is deleted. */
class ReviewActions(
    private val store: JobStore,
    private val registry: MachineRegistry,
    private val ffprobe: Ffprobe,
    private val player: Player,
    private val settings: SettingsStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val runner: (Machine) -> CommandRunner = registry::runner,
) {
    private val reports = ConcurrentHashMap<String, VerifyReport>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    suspend fun report(job: Job): Result<VerifyReport> {
        reports[job.id]?.let { return Result.success(it) }
        val input = ffprobe.probe(job.source).getOrElse { return Result.failure(RuntimeException("probe of original failed: ${it.message}", it)) }
        val output = ffprobe.probe(job.output).getOrElse { return Result.failure(RuntimeException("probe of output failed: ${it.message}", it)) }
        val report = Verify.compare(input, output)
        reports[job.id] = report
        return Result.success(report)
    }

    suspend fun accept(job: Job): Result<Job> = guarded(job.id) { current ->
        if (current.source == current.output) fail("source and output are the same file; nothing deleted")
        // `test` has no `--` terminator (it would be an operand); paths are absolute, so none can look like an option.
        val outputOk = runner(current.output.machine).run(listOf("test", "-s", current.output.path))
        when {
            outputOk.exitCode == 1 -> fail("output is missing or empty: ${current.output.path}; original kept")
            !outputOk.ok -> fail("could not verify output (${outputOk.stderr.trim().ifEmpty { "exit ${outputOk.exitCode}" }}); original kept")
        }
        // Once the delete may have happened the state change must be recorded, whatever happens to the caller.
        withContext(NonCancellable) {
            val rm = runner(current.source.machine).run(listOf("rm", "-f", "--", current.source.path))
            if (!rm.ok) fail("could not delete original: ${rm.stderr.trim().ifEmpty { "exit ${rm.exitCode}" }}")
            finish(current, JobState.Accepted)
        }
    }

    suspend fun reject(job: Job): Result<Job> = guarded(job.id) { current ->
        if (current.source == current.output) fail("source and output are the same file; nothing deleted")
        val original = runner(current.source.machine).run(listOf("test", "-e", current.source.path))
        when {
            original.exitCode == 1 -> fail("original is gone — not deleting the output")
            !original.ok -> fail("could not verify original (${original.stderr.trim().ifEmpty { "exit ${original.exitCode}" }}); output kept")
        }
        withContext(NonCancellable) {
            val rm = runner(current.output.machine).run(listOf("rm", "-f", "--", current.output.path))
            if (!rm.ok) fail("could not delete output: ${rm.stderr.trim().ifEmpty { "exit ${rm.exitCode}" }}")
            finish(current, JobState.Rejected)
        }
    }

    suspend fun onFinished(job: Job) {
        try {
            if (!settings.settings.value.autoAccept) return
            val report = report(job).getOrNull() ?: return
            if (report.issues.isEmpty()) accept(job)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The job stays AwaitingReview for manual review.
        }
    }

    private fun finish(current: Job, state: JobState): Job {
        player.clearCache(current.id)
        reports.remove(current.id)
        val leftover = dropReviewCopy(current)
        // Re-read: the job may have been removed meanwhile, and a stale copy would bring it back.
        val latest = store.get(current.id) ?: return current.copy(state = state)
        val done = latest.copy(
            state = state, finishedAt = clock(), reviewCopy = null, reviewInput = null,
            // The scheduler retries cleanupPending jobs, which removes the job dir.
            cleanupPending = latest.cleanupPending || leftover != null,
            error = leftover?.let { "cleanup pending: local: cannot remove $it" } ?: latest.error,
        )
        store.upsert(done)
        return done
    }

    /** Deletes the local worker job dir holding [Job.reviewCopy] and [Job.reviewInput]; returns the dir if it is still there. */
    private fun dropReviewCopy(job: Job): String? {
        val dir = job.workerJobDir ?: return null
        if (job.reviewCopy == null || job.worker != Machine.Local || PosixPath.name(dir) != job.id) return null
        val f = File(dir)
        return if (f.deleteRecursively() || !f.exists()) null else dir
    }

    private fun fail(message: String): Nothing = throw ReviewException(message)

    /** Serialises actions per job and re-reads the stored job, so a stale copy or a double click cannot act twice. */
    private suspend fun guarded(id: String, block: suspend (Job) -> Job): Result<Job> =
        locks.computeIfAbsent(id) { Mutex() }.withLock {
            try {
                val current = store.get(id) ?: fail("job no longer exists")
                if (current.state != JobState.AwaitingReview) fail("job is ${current.state}, not AwaitingReview")
                Result.success(block(current))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
}

class ReviewException(message: String) : Exception(message)
