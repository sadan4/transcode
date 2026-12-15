package zip.sadan.transcode.review

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import zip.sadan.transcode.fs.PosixPath
import zip.sadan.transcode.job.Job
import zip.sadan.transcode.job.JobState
import zip.sadan.transcode.job.OutputPlanner
import zip.sadan.transcode.machine.CommandResult
import zip.sadan.transcode.machine.CommandRunner
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineRegistry
import zip.sadan.transcode.probe.Ffprobe
import zip.sadan.transcode.probe.ProbeResult
import zip.sadan.transcode.store.JobStore
import zip.sadan.transcode.store.SettingsStore
import java.io.File
import java.util.concurrent.ConcurrentHashMap

private val logger = KotlinLogging.logger {}

/** The only place an original is deleted. */
class ReviewActions(
    private val store: JobStore,
    private val registry: MachineRegistry,
    private val ffprobe: Ffprobe,
    private val player: Player,
    private val settings: SettingsStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val runner: (Machine) -> CommandRunner = registry::runner,
    /**
     * Removes a replaced job from the queue when
     * [zip.sadan.transcode.store.Settings.removeReplaced] is on.
     */
    private val removeJob: (String) -> Unit = store::remove,
    private val audio: AudioLevelAnalyzer = AudioLevelAnalyzer(registry, settings),
) {
    private val reports = ConcurrentHashMap<String, VerifyReport>()
    private val timelines = ConcurrentHashMap<String, AudioTimeline>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    /**
     * Probe comparison of original and output, plus the audio level comparison of
     * [audioTimeline] when [includeAudio] (by default [zip.sadan.transcode.store.Settings.verifyAudio]).
     * An audio check that fails is an issue, never a pass. [onAudioProgress] gets 0..1.
     */
    suspend fun report(
        job: Job,
        includeAudio: Boolean = settings.settings.value.verifyAudio,
        onAudioProgress: (Double) -> Unit = {},
    ): Result<VerifyReport> {
        val base =
            reports[job.id] ?: run {
                val input =
                    ffprobe.probe(job.source).getOrElse {
                        return Result.failure(
                            RuntimeException("probe of original failed: ${it.message}", it),
                        )
                    }
                val output =
                    ffprobe.probe(job.output).getOrElse {
                        return Result.failure(RuntimeException("probe of output failed: ${it.message}", it))
                    }
                Verify.compare(input, output, job.removedAudio.size).also { reports[job.id] = it }
            }
        if (!includeAudio) return Result.success(base)
        val audioIssues =
            audioTimeline(job, onAudioProgress).fold(
                { t -> t.comparison.regions.map(VerifyIssue::AudioMismatch) },
                { e -> listOf(VerifyIssue.AudioCheckFailed(e.message ?: e.toString())) },
            )
        return Result.success(base.copy(issues = base.issues + audioIssues))
    }

    /**
     * Measures the audio levels of every track of the original and the output (the local copies
     * when the job kept them) side by side, and compares them. [onProgress] gets 0..1.
     */
    suspend fun audioTimeline(
        job: Job,
        onProgress: (Double) -> Unit = {},
    ): Result<AudioTimeline> {
        timelines[job.id]?.let {
            return Result.success(it)
        }
        return try {
            val source = preferLocal(job.reviewInput, job.source)
            val output = preferLocal(job.reviewCopy, job.output)
            val progress = DoubleArray(2)
            val (src, out) =
                coroutineScope {
                    listOf(source, output)
                        .mapIndexed { i, loc ->
                            async {
                                val probe =
                                    ffprobe.probe(loc).getOrElse {
                                        fail("probe of ${if (i == 0) "original" else "output"} failed: ${it.message}")
                                    }
                                val levels =
                                    audio.levels(
                                        loc,
                                        probe.streams.count { it.codecType == "audio" },
                                        probe.format.durationSec,
                                    ) { p ->
                                        synchronized(progress) {
                                            progress[i] = p
                                            onProgress(progress.average())
                                        }
                                    }
                                probe to levels
                            }
                        }.map { it.await() }
                }
            val [srcProbe, srcLevels] = withoutAudio(src.first, src.second, job.removedAudio)
            val timeline = AudioTimeline(srcProbe, out.first, AudioCompare.compare(srcLevels, out.second))
            timelines[job.id] = timeline
            Result.success(timeline)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "job ${job.id}: audio timeline failed" }
            Result.failure(e)
        }
    }

    private suspend fun preferLocal(
        localCopy: String?,
        fallback: Location,
    ): Location =
        localCopy
            ?.takeIf { withContext(Dispatchers.IO) { File(it).isFile } }
            ?.let { Location(Machine.Local, it) }
            ?: fallback

    /**
     * Accepts by moving the output to [replaceTarget] (the original's folder and name). The
     * original is deleted only once the output is in place; with the same extension the move itself
     * overwrites it. Once the original may be gone the state change is recorded, whatever happens
     * to the caller.
     */
    suspend fun replace(job: Job): Result<Job> =
        doReplace(job).onSuccess {
            if (settings.settings.value.removeReplaced) removeJob(it.id)
        }

    private suspend fun doReplace(job: Job): Result<Job> =
        guarded(job.id) { current ->
            if (current.source == current.output) {
                fail("source and output are the same file; nothing changed")
            }
            if (current.source.machine != current.output.machine) {
                fail("output and original are on different machines; nothing changed")
            }
            val target = replaceTarget(current)
            val run = runner(current.source.machine)
            val commands = registry.commands(current.source.machine)
            requireOutput(current)
            // A retry after the move went through but the delete failed: the output already sits at
            // the target.
            val alreadyMoved = current.output == target
            if (!alreadyMoved && target != current.source) {
                val exists = run.run(commands.exists(target.path))
                when {
                    exists.ok -> {
                        fail("${target.path} already exists; nothing changed")
                    }

                    exists.exitCode != 1 -> {
                        fail(
                            "could not check ${target.path} (${exists.errorText()}); nothing changed",
                        )
                    }
                }
            }
            withContext(NonCancellable) {
                if (!alreadyMoved) {
                    // Same path: `mv -f` replaces the original in one rename. New path: `-n` never
                    // overwrites a file that appeared since the check.
                    val mv =
                        run.run(
                            commands.move(
                                current.output.path,
                                target.path,
                                overwrite = target == current.source,
                            ),
                        )
                    val moved =
                        run.run(commands.nonEmptyFile(target.path)).ok &&
                            run.run(commands.exists(current.output.path)).exitCode == 1
                    if (!moved) {
                        fail(
                            "could not move output to ${target.path} (${mv.errorText()}); output left at ${current.output.path}",
                        )
                    }
                }
                if (target != current.source) {
                    val rm = run.run(commands.remove(current.source.path))
                    if (!rm.ok) {
                        // The output has moved: record where, so the job still points at it and a
                        // retry only deletes.
                        store.get(current.id)?.let { store.upsert(it.copy(output = target)) }
                        dropTempDir(current)
                        fail(
                            "output moved to ${target.path}, but could not delete original: ${rm.errorText()}",
                        )
                    }
                }
                dropTempDir(current)
                finish(current, JobState.Accepted, output = target)
            }
        }

    suspend fun reject(job: Job): Result<Job> =
        guarded(job.id) { current ->
            if (current.source == current.output) {
                fail("source and output are the same file; nothing deleted")
            }
            val original =
                runner(current.source.machine)
                    .run(registry.commands(current.source.machine).exists(current.source.path))
            when {
                original.exitCode == 1 -> {
                    fail("original is gone — not deleting the output")
                }

                !original.ok -> {
                    fail(
                        "could not verify original (${original.stderr.trim().ifEmpty { "exit ${original.exitCode}" }}); output kept",
                    )
                }
            }
            withContext(NonCancellable) {
                val rm =
                    runner(current.output.machine)
                        .run(registry.commands(current.output.machine).remove(current.output.path))
                if (!rm.ok) fail("could not delete output: ${rm.errorText()}")
                dropTempDir(current)
                finish(current, JobState.Rejected)
            }
        }

    suspend fun onFinished(job: Job) {
        try {
            if (!settings.settings.value.autoAccept) return
            val report = report(job).getOrNull() ?: return
            if (report.issues.isEmpty()) replace(job)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "job ${job.id}: auto-accept failed; left for manual review" }
            // The job stays AwaitingReview for manual review.
        }
    }

    /** `test -s` on the output; fails when it is missing, empty or cannot be checked. */
    private suspend fun requireOutput(current: Job) {
        val outputOk =
            runner(current.output.machine)
                .run(registry.commands(current.output.machine).nonEmptyFile(current.output.path))
        when {
            outputOk.exitCode == 1 -> {
                fail("output is missing or empty: ${current.output.path}; original kept")
            }

            !outputOk.ok -> {
                fail("could not verify output (${outputOk.errorText()}); original kept")
            }
        }
    }

    /**
     * Removes the output's [OutputPlanner.TEMP_DIR] once empty; `rmdir` leaves it when other
     * encodes are in it. Best effort.
     */
    private suspend fun dropTempDir(current: Job) {
        if (!OutputPlanner.inTempDir(current.output.path)) return
        try {
            runner(current.output.machine)
                .run(
                    registry
                        .commands(current.output.machine)
                        .removeEmptyDir(PosixPath.parent(current.output.path)),
                )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug(e) { "job ${current.id}: cannot remove empty temp dir" }
            // A leftover empty dir is harmless.
        }
    }

    private fun CommandResult.errorText(): String = stderr.trim().ifEmpty { "exit $exitCode" }

    private fun finish(
        current: Job,
        state: JobState,
        output: Location = current.output,
    ): Job {
        player.clearCache(current.id)
        reports.remove(current.id)
        timelines.remove(current.id)
        val leftover = dropReviewCopy(current)
        // Re-read: the job may have been removed meanwhile, and a stale copy would bring it back.
        val latest = store.get(current.id) ?: return current.copy(state = state, output = output)
        val done =
            latest.copy(
                state = state,
                output = output,
                finishedAt = clock(),
                reviewCopy = null,
                reviewInput = null,
                // The scheduler retries cleanupPending jobs, which removes the job dir.
                cleanupPending = latest.cleanupPending || leftover != null,
                error =
                    leftover?.let { "cleanup pending: local: cannot remove $it" } ?: latest.error,
            )
        store.upsert(done)
        return done
    }

    /**
     * Deletes the local worker job dir holding [Job.reviewCopy] and [Job.reviewInput]; returns the
     * dir if it is still there.
     */
    private fun dropReviewCopy(job: Job): String? {
        val dir = job.workerJobDir ?: return null
        if (job.reviewCopy == null || job.worker != Machine.Local || PosixPath.name(dir) != job.id) {
            return null
        }
        val f = File(dir)
        return if (f.deleteRecursively() || !f.exists()) null else dir
    }

    private fun fail(message: String): Nothing = throw ReviewException(message)

    /**
     * Serialises actions per job and re-reads the stored job, so a stale copy or a double click
     * cannot act twice.
     */
    private suspend fun guarded(
        id: String,
        block: suspend (Job) -> Job,
    ): Result<Job> =
        locks
            .computeIfAbsent(id) { Mutex() }
            .withLock {
                try {
                    val current = store.get(id) ?: fail("job no longer exists")
                    if (current.state != JobState.AwaitingReview) {
                        fail("job is ${current.state}, not AwaitingReview")
                    }
                    Result.success(block(current))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn(e) { "job $id: review action failed" }
                    Result.failure(e)
                }
            }

    companion object {
        /**
         * Where [replace] puts the output: the original's folder and name, with the output's
         * extension.
         */
        fun replaceTarget(job: Job): Location = Location(job.source.machine, OutputPlanner.targetFor(job.source.path, job.output.path))
    }
}

/** [AudioCompare] of the original and the output, with the probes of the files measured. */
class AudioTimeline(
    val source: ProbeResult,
    val output: ProbeResult,
    val comparison: AudioComparison,
)

/**
 * [probe] and [levels] of an original without the audio tracks at [removed] (`a:N`), so the rest
 * line up by index with an output that dropped them.
 */
internal fun withoutAudio(
    probe: ProbeResult,
    levels: LevelSeries,
    removed: Collection<Int>,
): Pair<ProbeResult, LevelSeries> {
    if (removed.isEmpty()) return probe to levels
    var audio = 0
    val streams = probe.streams.filterNot { it.codecType == "audio" && audio++ in removed }
    val tracks = levels.tracks.filterIndexed { i, _ -> i !in removed }
    return probe.copy(streams = streams) to LevelSeries(tracks)
}
