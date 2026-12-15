package zip.sadan.transcode.job

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import zip.sadan.transcode.fs.PosixPath
import zip.sadan.transcode.job.Job.Companion.needsCopy
import zip.sadan.transcode.job.perf.PerfRecorder
import zip.sadan.transcode.machine.AppPaths
import zip.sadan.transcode.machine.Capabilities
import zip.sadan.transcode.machine.Cmd
import zip.sadan.transcode.machine.CommandResult
import zip.sadan.transcode.machine.CommandRunner
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineRegistry
import zip.sadan.transcode.probe.Ffprobe
import zip.sadan.transcode.store.JobStore
import zip.sadan.transcode.store.SettingsStore
import java.io.File
import kotlin.time.Duration.Companion.milliseconds

private val logger = KotlinLogging.logger {}

/**
 * Runs a job's phases: stage in (job dir, probe, copy) -> detached encode on the worker + poll ->
 * stage out + cleanup. Each [execute] runs one of them; the scheduler decides when the next one
 * starts.
 *
 * [runnerFor] runs every command this class runs itself (mkdir, launch, status, kill, test, mv, rm,
 * tail), as written by [MachineRegistry.commands] for the machine's OS. [ffprobe] and [transfer]
 * use [registry] directly. [hopDirFor] must return a path whose last segment is the job id (cleanup
 * refuses to delete anything else), and must match the hop dir the [transfer] uses.
 */
class JobRunner(
    private val registry: MachineRegistry,
    private val settings: SettingsStore,
    private val store: JobStore,
    private val capabilities: (Machine) -> Capabilities?,
    private val hopDirFor: (jobId: String) -> String = {
        AppPaths.localCacheDir
            .resolve("hop")
            .resolve(it)
            .toString()
    },
    private val runnerFor: (Machine) -> CommandRunner = registry::runner,
    private val ffprobe: Ffprobe = Ffprobe(registry, settings),
    private val transfer: Transfer =
        Transfer(
            registry,
            { Capabilities.rsyncUsable(capabilities(Machine.Local), capabilities(it)) },
            hopDirFor,
        ),
    private val pollIntervalMs: Long = 2_000,
    private val maxBackoffMs: Long = 30_000,
    /** First wait between stage-out attempts; doubles, capped at [maxBackoffMs]. */
    private val stageOutRetryMs: Long = 2_000,
    private val now: () -> Long = System::currentTimeMillis,
    /**
     * Gets encode speeds, copy rates and output/input size ratios, for the Auto worker's estimates.
     */
    private val perf: PerfRecorder = PerfRecorder.None,
) : JobExecutor {
    /** Monotonic clock for copy rates; replaceable in tests. */
    internal var monoMs: () -> Long = { System.nanoTime() / 1_000_000 }

    /** Every file copy goes through here; replaceable so tests can make transfers fail or hang. */
    internal var copy:
        suspend (
            jobId: String,
            from: Location,
            to: Location,
            move: Boolean,
            onProgress: (Double?) -> Unit,
        ) -> Unit =
        { id, from, to, move, p ->
            transfer.copy(id, from, to, move, p)
        }

    /** Ends the pipeline with `Failed(message)`. */
    private class Failure(
        message: String,
        val log: List<String> = emptyList(),
    ) : Exception(message)

    /** A check on a machine gave no usable answer (e.g. `test -e` exited neither 0 nor 1). */
    private class CheckFailed(
        message: String,
    ) : Exception(message)

    /** The machine could not be reached (runner threw, or ssh exited 255). */
    private class Unreachable(
        val machine: Machine,
        detail: String,
    ) : Exception("${label(machine)} unreachable: $detail")

    /**
     * Stage-out cannot finish until something outside the app changes (e.g. the user moves a file
     * away): keep the encode at once, with [message] as the job's error, rather than retrying
     * within this run.
     */
    private class Blocked(
        message: String,
    ) : Exception(message)

    /**
     * Launch failed and the worker could not be cleaned up: the job ends Failed with
     * cleanupPending, nothing deleted.
     */
    private class LaunchAbandoned(
        message: String,
        val pid: Long?,
    ) : Exception(message)

    /** The latest persisted version of the job, read by the cancellation and failure handlers. */
    private inner class Tracker(
        var job: Job,
    ) {
        fun save(next: Job): Job {
            store.upsert(next)
            job = next
            return next
        }
    }

    override suspend fun execute(
        job: Job,
        onProgress: (JobProgress) -> Unit,
        userCancelled: () -> Boolean,
    ): Job {
        val phase =
            requireNotNull(job.nextPhase()) { "job ${job.id} in ${job.state} has no phase to run" }
        val t = Tracker(job)
        // In stage-out, `out.<ext>` may be the only copy of the encode: nothing but a user cancel
        // may delete it, so no
        // exception reaches [fail].
        val encoded = phase == Phase.StageOut
        return try {
            when (phase) {
                Phase.StageIn -> {
                    prepare(t, onProgress)
                    t.save(t.job.copy(state = JobState.Staged))
                }

                Phase.Encode -> {
                    when (job.state) {
                        JobState.Encoding -> {
                            Unit // re-attach
                        }

                        JobState.Staged -> {
                            val staged =
                                stagedInput(
                                    job.workerJobDir ?: throw Failure("no worker job dir"),
                                    job,
                                )!!
                            if (!exists(job.worker, staged)) {
                                throw Failure("staged input missing: $staged")
                            }
                            launch(t, staged)
                        }

                        else -> {
                            prepare(t, onProgress)
                            launch(t, job.source.path)
                        }
                    }
                    poll(t, onProgress)
                    t.save(t.job.copy(state = JobState.Encoded, encodeEndedAt = now()))
                }

                Phase.StageOut -> {
                    stageOut(t, onProgress)
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { onCancelled(t, userCancelled()) }
            throw e
        } catch (e: LaunchAbandoned) {
            logger.warn(e) { "job ${t.job.id}: launch abandoned, pid ${e.pid}" }
            withContext(NonCancellable) {
                t.save(
                    t.job.copy(
                        state = JobState.Failed,
                        error = e.message,
                        finishedAt = now(),
                        encodePid = e.pid,
                        cleanupPending = true,
                    ),
                )
            }
        } catch (e: Exception) {
            logger.warn(e) { "job ${t.job.id} (${t.job.source}) failed after encoded=$encoded" }
            when {
                encoded -> {
                    keepForRetry(t, "stage out failed (encode kept, will retry): ${e.message ?: e}")
                }

                e is Failure -> {
                    fail(t, e.message.orEmpty(), e.log)
                }

                else -> {
                    fail(t, e.message ?: e.toString(), emptyList())
                }
            }
        }
    }

    /**
     * Job dir, probe, and (when the source is on another machine) the copy to the worker. Leaves it
     * StagingIn.
     */
    private suspend fun prepare(
        t: Tracker,
        onProgress: (JobProgress) -> Unit,
    ) {
        val job = t.job
        require(job.id.isNotBlank() && '/' !in job.id && job.id != "." && job.id != "..") {
            "invalid job id: ${job.id}"
        }
        val worker = job.worker
        val caps = capabilities(worker) ?: throw Failure("${label(worker)} offline")
        val tempDir =
            caps.resolve(
                settings.settings.value
                    .machineSettings(worker)
                    .tempDir,
            )
        val jobDir = PosixPath.join(tempDir, job.id)
        val usesHop =
            job.source.machine != worker &&
                job.source.machine is Machine.Remote &&
                worker is Machine.Remote
        t.save(
            job.copy(
                state = JobState.StagingIn,
                workerJobDir = jobDir,
                hopDir = if (usesHop) hopDirFor(job.id) else null,
                partialOutput = null,
                error = null,
                log = emptyList(),
                inputDurationSec = null,
                encodeArgs = null,
                encodePid = null,
                cleanupPending = false,
                finishedAt = null,
                encodeStartedAt = null,
                encodeEndedAt = null,
                finalMoveStarted = false,
                reviewCopy = null,
                reviewInput = null,
            ),
        )
        onProgress(phase(JobState.StagingIn))

        val mkdir = runOn(worker, cmds(worker).mkdirs(jobDir))
        if (!mkdir.ok) throw Failure("cannot create $jobDir: ${mkdir.stderr.trim()}")

        val probe =
            ffprobe.probe(job.source).getOrElse { throw Failure("probe failed: ${it.message}") }
        val video = probe.mainVideo
        t.save(
            t.job.copy(
                inputDurationSec = probe.format.durationSec,
                encodeArgs = job.preset.argsFor(probe),
                inputWidth = video?.width,
                inputHeight = video?.height,
            ),
        )

        val staged = stagedInput(jobDir, job) ?: return
        try {
            measuredCopy(job.id, job.source, Location(worker, staged), job.inputSize) {
                onProgress(phase(JobState.StagingIn, it))
            }
        } catch (e: TransferException) {
            throw Failure("stage in failed: ${e.message}")
        }
    }

    /**
     * [copy] across machines, reporting its rate to [perf]: while it runs (from [LIVE_AFTER_MS] on)
     * and when done (if it took at least [SAMPLE_MIN_MS]; a quicker one is mostly connection
     * setup). [bytes] <= 0 = size unknown.
     */
    private suspend fun measuredCopy(
        jobId: String,
        from: Location,
        to: Location,
        bytes: Long,
        onProgress: (Double?) -> Unit,
    ) {
        val start = monoMs()
        val key = "$jobId:${from.machine.id}>${to.machine.id}"
        try {
            copy(jobId, from, to, false) { f ->
                onProgress(f)
                val elapsed = monoMs() - start
                if (f != null && f > 0 && bytes > 0 && elapsed >= LIVE_AFTER_MS) {
                    perf.live(key, from.machine, to.machine, f * bytes * 1000.0 / elapsed)
                }
            }
            val elapsed = monoMs() - start
            if (bytes > 0 && elapsed >= SAMPLE_MIN_MS) {
                perf.transfer(from.machine, to.machine, bytes * 1000.0 / elapsed)
            }
        } finally {
            perf.live(key, from.machine, to.machine, null)
        }
    }

    /**
     * ffmpeg's final speed is encoded time / wall time since it started, so it holds across
     * re-attaches too.
     */
    private fun recordEncode(
        job: Job,
        speed: Double?,
    ) {
        if (speed == null || !(speed > 0.0)) return
        val w = job.inputWidth
        val h = job.inputHeight
        val pixelRate = if (w != null && h != null) w.toDouble() * h * speed else null
        val byteRate =
            job.inputDurationSec
                ?.takeIf { it > 0 && job.inputSize > 0 }
                ?.let { job.inputSize * speed / it }
        perf.encode(job.worker, job.preset.name, pixelRate, byteRate)
    }

    /** Size of [path] on [machine]; null when it can't be read. */
    private suspend fun sizeOf(
        machine: Machine,
        path: String,
    ): Long? =
        try {
            val r = runOn(machine, cmds(machine).fileSize(path))
            if (r.ok) r.stdout.trim().toLongOrNull() else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug(e) { "size of $path on ${machine.id} unreadable" }
            null
        }

    /** Starts ffmpeg on [input]: leaves the job in Encoding with its pid persisted. */
    private suspend fun launch(
        t: Tracker,
        input: String,
    ) {
        val job = t.job
        val worker = job.worker
        val jobDir = job.workerJobDir ?: throw Failure("no worker job dir")
        t.save(job.copy(state = JobState.Encoding, encodeStartedAt = now(), encodeEndedAt = null))
        val argv =
            EncodeScripts.ffmpegArgv(
                ffmpeg =
                    settings.settings.value
                        .machineSettings(worker)
                        .ffmpeg,
                input = input,
                args = job.encodeArgs ?: job.preset.args,
                output = workerOutput(jobDir, job),
                progressFile = PosixPath.join(jobDir, "progress.log"),
            )
        // Not cancellable: once ffmpeg is started its pid must be persisted, or a cancel could
        // orphan it.
        withContext(NonCancellable) {
            val r =
                try {
                    runOn(worker, cmds(worker).launchEncode(jobDir, argv))
                } catch (e: Unreachable) {
                    abortLaunch(worker, jobDir, e.message.orEmpty())
                }
            val pid =
                PID
                    .find(r.stdout)
                    ?.groupValues
                    ?.get(1)
                    ?.toLongOrNull()
                    ?: abortLaunch(worker, jobDir, r.stderr.trim().ifEmpty { "exit ${r.exitCode}" })
            t.save(t.job.copy(encodePid = pid))
        }
    }

    /**
     * The launch reported failure, but ffmpeg may have started anyway (e.g. the connection dropped
     * after the launch ran, or the pid file appeared late). Kills an encode recorded in
     * `ffmpeg.pid` (only if it is ours), then fails the job so [fail] removes the job dir. If the
     * worker can't be reached the job dir is left alone and the job ends cleanupPending (with the
     * pid, when known), so a later [cleanupInterrupted] finishes the job.
     */
    private suspend fun abortLaunch(
        worker: Machine,
        jobDir: String,
        detail: String,
    ): Nothing {
        val message = "could not start ffmpeg: $detail"
        var pid: Long? = null
        try {
            pid = readPidFile(worker, jobDir)
            pid?.let { if (signal(worker, jobDir, it, "KILL")) waitDead(worker, jobDir, it, 1_000) }
        } catch (e: Unreachable) {
            throw LaunchAbandoned(message, pid)
        }
        throw Failure(message)
    }

    /** The pid the encode wrapper wrote into [jobDir], or null when there is none. */
    private suspend fun readPidFile(
        worker: Machine,
        jobDir: String,
    ): Long? {
        val r = runOn(worker, cmds(worker).readText(PosixPath.join(jobDir, "ffmpeg.pid")))
        return if (r.ok) r.stdout.trim().toLongOrNull() else null
    }

    /** Polls until ffmpeg exits 0; throws [Failure] for a non-zero exit or a vanished process. */
    private suspend fun poll(
        t: Tracker,
        onProgress: (JobProgress) -> Unit,
    ) {
        val job = t.job
        val jobDir = job.workerJobDir ?: throw Failure("no worker job dir to re-attach to")
        val pid = job.encodePid ?: throw Failure("no encode pid to re-attach to")
        val duration = job.inputDurationSec
        var last = phase(JobState.Encoding)
        var backoff = pollIntervalMs
        while (true) {
            val status =
                try {
                    EncodeScripts.parseStatus(
                        runOn(job.worker, cmds(job.worker).encodeStatus(jobDir, pid)).stdout,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.debug(e) { "job ${job.id}: status poll of pid $pid failed" }
                    null
                }
            if (status == null) {
                onProgress(last.copy(reconnecting = true))
                backoff = (backoff * 2).coerceAtMost(maxBackoffMs)
                delay(backoff.milliseconds)
                continue
            }
            backoff = pollIntervalMs
            val parser = FfmpegProgressParser()
            status.progressLines.mapNotNull(parser::feed).lastOrNull()?.let { p ->
                last =
                    JobProgress(
                        JobState.Encoding,
                        p.fraction(duration),
                        p.fps,
                        p.speed,
                        p.etaSeconds(duration),
                    )
            }
            if (status.stderrLines != t.job.log) t.save(t.job.withLog(status.stderrLines))
            onProgress(last)
            when (status) {
                is EncodeStatus.Running -> {
                    delay(pollIntervalMs.milliseconds)
                }

                is EncodeStatus.Exited -> {
                    if (status.code == 0) {
                        return recordEncode(t.job, last.speed)
                    } else {
                        throw Failure(
                            "ffmpeg exited ${status.code}",
                            stderrTail(job.worker, jobDir),
                        )
                    }
                }

                is EncodeStatus.Gone -> {
                    throw Failure("encode process disappeared (worker rebooted?)")
                }
            }
        }
    }

    /**
     * Copy the output next to the final path, move it into place without overwriting, clean up.
     *
     * The worker job dir (with `out.<ext>`) and `encodePid` stay until AwaitingReview: a
     * same-machine stage-out copies rather than moves, and no error may reach [cleanup] while the
     * worker output is the only copy. Errors are retried with backoff; after [STAGE_OUT_ATTEMPTS],
     * or at once for [Blocked], the job is persisted as `Encoded` (with its pid and an error) and
     * returned, so a later [execute] stages out again.
     */
    private suspend fun stageOut(
        t: Tracker,
        onProgress: (JobProgress) -> Unit,
    ): Job {
        val job = t.job
        val partial = partialPath(job.output.path)
        t.save(job.copy(state = JobState.StagingOut, partialOutput = partial))
        onProgress(phase(JobState.StagingOut))
        var backoff = stageOutRetryMs
        var attempt = 1
        while (true) {
            try {
                return stageOutAttempt(t, partial, onProgress)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Blocked) {
                logger.info { "job ${t.job.id}: stage out blocked: ${e.message}" }
                return keepForRetry(t, e.message)
            } catch (e: Exception) {
                logger.warn(e) {
                    "job ${t.job.id}: stage out attempt $attempt of $STAGE_OUT_ATTEMPTS failed"
                }
                if (attempt >= STAGE_OUT_ATTEMPTS) {
                    return keepForRetry(
                        t,
                        "stage out failed (encode kept, will retry): ${e.message ?: e}",
                    )
                }
                onProgress(phase(JobState.StagingOut).copy(reconnecting = true))
                delay(backoff.milliseconds)
                backoff = (backoff * 2).coerceAtMost(maxBackoffMs)
                attempt++
            }
        }
    }

    private suspend fun stageOutAttempt(
        t: Tracker,
        partial: String,
        onProgress: (JobProgress) -> Unit,
    ): Job {
        val job = t.job
        val source = job.source.machine
        val final = job.output.path
        if (job.finalMoveStarted) {
            // An earlier attempt (or run) issued the final mv: a vanished partial means it went
            // through.
            if (!exists(source, partial) && exists(source, final)) {
                return withContext(NonCancellable) { finishMoved(t) }
            }
            t.save(t.job.copy(finalMoveStarted = false))
        }
        if (exists(source, final)) throw Blocked(outputExists(final))
        removePartial(source, partial)
        val out = Location(job.worker, workerOutput(job.workerJobDir!!, job))
        val outSize = sizeOf(job.worker, out.path)
        if (outSize != null && job.inputSize > 0) {
            perf.outRatio(job.preset.name, outSize.toDouble() / job.inputSize)
        }
        if (job.needsCopy) {
            measuredCopy(job.id, out, Location(source, partial), outSize ?: 0) {
                onProgress(phase(JobState.StagingOut, it))
            }
        } else {
            copy(job.id, out, Location(source, partial), false) {
                onProgress(phase(JobState.StagingOut, it))
            }
        }
        // Not cancellable: from the mv on, the job must end AwaitingReview (or kept for a skipped
        // move).
        return withContext(NonCancellable) {
            t.save(t.job.copy(finalMoveStarted = true))
            val mv = runOn(source, cmds(source).move(partial, final, overwrite = false))
            if (exists(source, partial)) {
                // mv -n skipped: the final path appeared after the check above (or the move failed
                // outright).
                // Clear the flag first: a crash with it still set and the partial gone would adopt
                // the file that
                // blocked the move as our output.
                t.save(t.job.copy(finalMoveStarted = false))
                removePartial(source, partial)
                throw Blocked(
                    if (exists(source, final)) {
                        outputExists(final)
                    } else {
                        "final move failed: ${mv.stderr.trim().ifEmpty { "exit ${mv.exitCode}" }} — retrying automatically"
                    },
                )
            }
            if (!exists(source, final)) {
                throw CheckFailed("move failed: ${mv.stderr.trim().ifEmpty { "output missing" }}")
            }
            finishMoved(t)
        }
    }

    /**
     * The output is at its final path: persist AwaitingReview (cleanupPending) first, then clean
     * up. A local worker keeps its job dir, so review plays the output ([Job.reviewCopy]) and
     * staged input ([Job.reviewInput]) locally.
     */
    private suspend fun finishMoved(t: Tracker): Job {
        val keep = t.job.worker == Machine.Local
        t.save(
            t.job.copy(
                state = JobState.AwaitingReview,
                finishedAt = now(),
                encodePid = null,
                partialOutput = null,
                finalMoveStarted = false,
                error = null,
                cleanupPending = true,
                reviewCopy = if (keep) workerOutput(t.job.workerJobDir!!, t.job) else null,
                reviewInput = if (keep) stagedInput(t.job.workerJobDir!!, t.job) else null,
            ),
        )
        val problem = cleanup(t.job, keepJobDir = keep)
        return t.save(
            t.job.copy(
                cleanupPending = problem != null,
                error = problem?.let { "$CLEANUP_PENDING $it" },
            ),
        )
    }

    /**
     * Stage-out couldn't finish: back to `Encoded` with the pid and the job dir kept, so a later
     * run stages out again. The partial is removed unless a final mv may have taken it (then it
     * must stay as evidence).
     */
    private suspend fun keepForRetry(
        t: Tracker,
        error: String?,
    ): Job =
        withContext(NonCancellable) {
            val job = t.job
            val gone =
                !job.finalMoveStarted &&
                    job.partialOutput?.let { removePartial(job.source.machine, it) } != false
            t.save(
                job.copy(
                    state = JobState.Encoded,
                    partialOutput = if (gone) null else job.partialOutput,
                    error = error,
                ),
            )
        }

    /**
     * `rm -f -- partial` on the source, best effort; true when it is gone. The worker output still
     * exists, so deleting the partial never loses the encode.
     */
    private suspend fun removePartial(
        source: Machine,
        partial: String,
    ): Boolean =
        try {
            runOn(source, cmds(source).remove(partial)).ok
        } catch (e: Unreachable) {
            false
        }

    private suspend fun fail(
        t: Tracker,
        message: String,
        log: List<String>,
    ): Job =
        withContext(NonCancellable) {
            val problem = cleanup(t.job)
            t.save(
                t.job
                    .copy(
                        state = JobState.Failed,
                        error = message,
                        finishedAt = now(),
                        encodePid = null,
                        partialOutput = if (problem == null) null else t.job.partialOutput,
                        cleanupPending = problem != null,
                    ).withLog(log),
            )
        }

    /** Runs in NonCancellable. */
    private suspend fun onCancelled(
        t: Tracker,
        userCancelled: Boolean,
    ) {
        val job = t.job
        if (job.state == JobState.AwaitingReview || job.state.terminal) return
        if (!userCancelled) {
            if (job.state == JobState.Staged || job.state == JobState.Encoded) {
                t.save(job) // resting between phases: the next phase starts later
                return
            }
            if (job.state == JobState.Encoding && job.encodePid != null) {
                t.save(job) // keep encoding detached; re-attached on next launch
                return
            }
            if (job.state == JobState.StagingOut && job.encodePid != null) {
                // The encode is done and stays in the job dir; it is staged out again later.
                keepForRetry(t, job.error)
                return
            }
            cleanup(job)
            t.save(
                job.copy(
                    state = JobState.Queued,
                    workerJobDir = null,
                    hopDir = null,
                    partialOutput = null,
                    error = null,
                    log = emptyList(),
                    inputDurationSec = null,
                    encodePid = null,
                    cleanupPending = false,
                    finishedAt = null,
                    encodeStartedAt = null,
                    encodeEndedAt = null,
                    finalMoveStarted = false,
                ),
            )
            return
        }
        val killProblem =
            job.encodePid?.let { pid -> job.workerJobDir?.let { stopEncode(job.worker, it, pid) } }
        if (killProblem != null) {
            t.save(
                job.copy(
                    state = JobState.Cancelled,
                    cleanupPending = true,
                    error = "cleanup pending: $killProblem",
                    finishedAt = now(),
                ),
            )
            return
        }
        val problem = cleanup(job)
        t.save(
            job.copy(
                state = JobState.Cancelled,
                finishedAt = now(),
                encodePid = null,
                partialOutput = if (problem == null) null else job.partialOutput,
                cleanupPending = problem != null,
                error = problem?.let { "cleanup pending: $it" },
            ),
        )
    }

    override suspend fun cleanupInterrupted(job: Job): Unit =
        withContext(NonCancellable) {
            val dir = job.workerJobDir
            val killProblem =
                if (dir == null) {
                    null
                } else {
                    try {
                        // No saved pid: an encode may still have started (a launch that reported
                        // failure); its wrapper wrote one.
                        val pid = job.encodePid ?: readPidFile(job.worker, dir)
                        if (pid != null && signal(job.worker, dir, pid, "KILL")) {
                            waitDead(job.worker, dir, pid, 1_000)
                        }
                        null
                    } catch (e: Unreachable) {
                        offline(e.machine)
                    }
                }
            val problem = killProblem ?: cleanup(job)
            // Re-read: a job the user removed meanwhile is not re-added, and a state change made
            // meanwhile (an Accept of
            // an AwaitingReview job) is kept; only the cleanup fields are written.
            val current = store.get(job.id) ?: return@withContext
            if (problem == null) {
                store.upsert(
                    current.copy(
                        cleanupPending = false,
                        encodePid = null,
                        partialOutput = null,
                        reviewCopy = null,
                        reviewInput = null,
                        error = current.error?.takeUnless { it.startsWith(CLEANUP_PENDING) },
                    ),
                )
            } else {
                store.upsert(
                    current.copy(cleanupPending = true, error = "$CLEANUP_PENDING $problem"),
                )
            }
        }

    /**
     * TERM, up to 5 s for it to die, then KILL. Returns a problem description if the worker is
     * unreachable.
     */
    private suspend fun stopEncode(
        worker: Machine,
        jobDir: String,
        pid: Long,
    ): String? =
        try {
            if (signal(worker, jobDir, pid, "TERM") && !waitDead(worker, jobDir, pid, 5_000)) {
                signal(worker, jobDir, pid, "KILL")
                waitDead(worker, jobDir, pid, 1_000)
            }
            null
        } catch (e: Unreachable) {
            offline(e.machine)
        }

    private suspend fun waitDead(
        machine: Machine,
        jobDir: String,
        pid: Long,
        timeoutMs: Long,
    ): Boolean {
        val deadline = now() + timeoutMs
        while (signal(machine, jobDir, pid, "0")) {
            if (now() >= deadline) return false
            delay(KILL_POLL_MS.milliseconds)
        }
        return true
    }

    /**
     * Signals [pid] only if it is alive and its command line contains [jobDir]; true if it was
     * signalled.
     */
    private suspend fun signal(
        machine: Machine,
        jobDir: String,
        pid: Long,
        sig: String,
    ): Boolean = runOn(machine, cmds(machine).signalEncode(jobDir, pid, sig)).ok

    /**
     * Removes the worker job dir (unless [keepJobDir]), the local hop dir and the partial output
     * (best effort, all attempted). Returns null when everything is gone, else a description of the
     * first problem.
     */
    private suspend fun cleanup(
        job: Job,
        keepJobDir: Boolean = false,
    ): String? {
        val problems = mutableListOf<String>()
        if (!keepJobDir) {
            job.workerJobDir?.let { dir ->
                removeOn(job.worker, dir, job.id, recursive = true)?.let(problems::add)
            }
        }
        job.hopDir?.let { dir ->
            if (PosixPath.name(dir) == job.id) {
                val ok =
                    withContext(Dispatchers.IO) {
                        File(dir).let { it.deleteRecursively() || !it.exists() }
                    }
                if (!ok) problems += "local: cannot remove $dir"
            }
        }
        job.partialOutput?.let { p ->
            val problem = removeOn(job.source.machine, p, null, recursive = false)
            if (problem == null) removeEmptyTempDir(job.source.machine, p)
            problem?.let(problems::add)
        }
        return problems.firstOrNull()
    }

    /**
     * `rmdir` of [path]'s [OutputPlanner.TEMP_DIR], best effort: it stays while other encodes use
     * it.
     */
    private suspend fun removeEmptyTempDir(
        machine: Machine,
        path: String,
    ) {
        if (!OutputPlanner.inTempDir(path)) return
        try {
            runOn(machine, cmds(machine).removeEmptyDir(PosixPath.parent(path)))
        } catch (e: Unreachable) {
            // Harmless leftover.
        }
    }

    /**
     * `rm -rf -- dir` (only if its name is [requiredName]) or `rm -f -- file`; one retry, since the
     * encode wrapper may still be writing its exit code into a dir being removed.
     */
    private suspend fun removeOn(
        machine: Machine,
        path: String,
        requiredName: String?,
        recursive: Boolean,
    ): String? {
        if (
            !PosixPath.isAbsolute(path) ||
            (requiredName != null && PosixPath.name(path) != requiredName)
        ) {
            return null
        }
        val args = if (recursive) cmds(machine).removeTree(path) else cmds(machine).remove(path)
        return try {
            var r = runOn(machine, args)
            if (!r.ok) {
                delay(KILL_POLL_MS.milliseconds)
                r = runOn(machine, args)
            }
            if (r.ok) null else "${label(machine)}: ${r.stderr.trim()}"
        } catch (e: Unreachable) {
            offline(e.machine)
        }
    }

    private suspend fun exists(
        machine: Machine,
        path: String,
    ): Boolean {
        val r = runOn(machine, cmds(machine).exists(path))
        return when (r.exitCode) {
            0 -> true
            1 -> false
            else -> throw CheckFailed("cannot check $path on ${label(machine)}: ${r.stderr.trim()}")
        }
    }

    private suspend fun stderrTail(
        worker: Machine,
        jobDir: String,
    ): List<String> =
        try {
            runOn(
                worker,
                cmds(worker).tailLines(PosixPath.join(jobDir, "stderr.log"), Job.MAX_LOG_LINES),
            ).stdout
                .lines()
                .dropLastWhile { it.isEmpty() }
        } catch (e: Unreachable) {
            emptyList()
        }

    private fun cmds(machine: Machine) = registry.commands(machine)

    private suspend fun runOn(
        machine: Machine,
        cmd: Cmd,
    ): CommandResult {
        val r =
            try {
                runnerFor(machine).run(cmd)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.debug(e) { "${machine.id} unreachable" }
                throw Unreachable(machine, e.message ?: e.toString())
            }
        if (machine is Machine.Remote && r.exitCode == SSH_FAILURE) {
            throw Unreachable(machine, r.stderr.trim())
        }
        return r
    }

    companion object {
        private const val SSH_FAILURE = 255
        private const val LIVE_AFTER_MS = 10_000L
        private const val SAMPLE_MIN_MS = 5_000L
        private const val STAGE_OUT_ATTEMPTS = 5
        private const val KILL_POLL_MS = 200L
        private const val CLEANUP_PENDING = "cleanup pending:"
        private val PID = Regex("""(?m)^PID:(\d+)\s*$""")

        private fun label(m: Machine): String =
            when (m) {
                Machine.Local -> "local"
                is Machine.Remote -> m.alias
            }

        private fun offline(m: Machine) = "${label(m)} offline"

        private fun outputExists(final: String) = "output exists: $final — move or delete it; retrying automatically"

        private fun phase(
            state: JobState,
            fraction: Double? = null,
        ) = JobProgress(state, fraction, null, null, null)

        /** ".ext" of [path], or "" when it has none. */
        private fun dotExt(path: String): String = PosixPath.extension(path).let { if (it.isEmpty()) "" else ".$it" }

        private fun workerOutput(
            jobDir: String,
            job: Job,
        ) = PosixPath.join(jobDir, "out" + dotExt(job.output.path))

        /**
         * Where stage-in copies the source on the worker; null when the worker reads the source in
         * place.
         */
        private fun stagedInput(
            jobDir: String,
            job: Job,
        ) = if (job.source.machine == job.worker) {
            null
        } else {
            PosixPath.join(jobDir, "in" + dotExt(job.source.path))
        }

        /** `<dir>/.<stem>.partial.<ext>` next to [final]. */
        fun partialPath(final: String): String {
            val name = PosixPath.name(final)
            val dot = name.lastIndexOf('.')
            val stem = if (dot > 0) name.substring(0, dot) else name
            val ext = if (dot > 0) name.substring(dot) else ""
            return PosixPath.join(PosixPath.parent(final), ".$stem.partial$ext")
        }
    }
}
