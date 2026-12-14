package zip.sadan.transcode.job

import kotlinx.serialization.Serializable
import zip.sadan.transcode.Preset
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine

@Serializable
enum class JobState {
    Queued,
    BlockedLowDisk,
    StagingIn,
    /** Source copied into the worker job dir and probed; waits for an encode slot. */
    Staged,
    Encoding,
    /**
     * ffmpeg exited 0; the output waits in the worker job dir (encodePid kept) for its stage-out.
     * With an error set, an earlier stage-out failed and is retried later.
     */
    Encoded,
    StagingOut,
    AwaitingReview,
    Accepted,
    Rejected,
    Failed,
    Cancelled,
    Interrupted;

    val active
        get() = this in setOf(StagingIn, Encoding, StagingOut)

    val terminal
        get() = this in setOf(Accepted, Rejected, Failed, Cancelled)
}

@Serializable
data class Job(
    val id: String,
    val source: Location,
    /**
     * For an [auto] job still waiting to leave the queue, a placeholder (the source machine) until
     * the scheduler binds it to the machine the [Balancer] picks.
     */
    val worker: Machine,
    val preset: Preset,
    /**
     * On the source machine: in an [OutputPlanner.TEMP_DIR] next to the original until review
     * replaces it.
     */
    val output: Location,
    val state: JobState = JobState.Queued,
    /** Absolute, on the worker. */
    val workerJobDir: String? = null,
    /** Local. */
    val hopDir: String? = null,
    /** On the source machine. */
    val partialOutput: String? = null,
    val error: String? = null,
    /** stderr tail, max [MAX_LOG_LINES]. */
    val log: List<String> = emptyList(),
    val inputDurationSec: Double? = null,
    /** Of the source's first video stream, probed at stage-in. */
    val inputWidth: Int? = null,
    val inputHeight: Int? = null,
    /** ffmpeg args for this input, resolved from [preset] at stage-in (see [Preset.argsFor]). */
    val encodeArgs: List<String>? = null,
    /** Source file size in bytes; the worker needs twice this free to start. */
    val inputSize: Long = 0,
    /** ffmpeg pid on the worker while a detached encode runs. */
    val encodePid: Long? = null,
    /** Cancel/cleanup couldn't reach the worker yet. */
    val cleanupPending: Boolean = false,
    /**
     * Stage-out issued `mv -n partial final`: if the partial is now gone and the final exists, the
     * move went through (lets a re-attach after a crash or connection drop adopt its own output).
     */
    val finalMoveStarted: Boolean = false,
    /**
     * Local worker only: the encode output, kept in the worker job dir for playback until the
     * review ends (accept, reject or remove deletes the job dir).
     */
    val reviewCopy: String? = null,
    /**
     * Local worker only: the staged copy of a remote source, kept next to [reviewCopy] for
     * comparison.
     */
    val reviewInput: String? = null,
    val createdAt: Long,
    val finishedAt: Long? = null,
    /** Wall-clock ms when ffmpeg was launched for the current attempt. */
    val encodeStartedAt: Long? = null,
    /** Wall-clock ms when that encode finished (the job became Encoded). */
    val encodeEndedAt: Long? = null,
    /**
     * The scheduler picks the worker when the job leaves the queue (see [Balancer]); it keeps that
     * worker after.
     */
    val auto: Boolean = false,
    /**
     * Set while a Staged job is moved: it is Queued + cleanupPending on its old worker, and once
     * that cleanup is done the scheduler rebinds it to this worker.
     */
    val pendingWorker: Machine? = null,
) {
    fun withLog(lines: List<String>): Job = copy(log = lines.takeLast(MAX_LOG_LINES))

    companion object {
        const val MAX_LOG_LINES = 200
    }
}

/** One executor run: what a job does next, and which slot it holds while doing it. */
enum class Phase {
    StageIn,
    Encode,
    StageOut,
}

/** The source must be copied to the worker (and the output copied back across machines). */
val Job.needsCopy: Boolean
    get() = source.machine != worker

/**
 * The phase a job that isn't running starts next; null when it has none (finished, failed,
 * mid-phase, ...).
 */
fun Job.nextPhase(): Phase? =
    when (state) {
        JobState.Queued,
        JobState.BlockedLowDisk -> if (needsCopy) Phase.StageIn else Phase.Encode
        JobState.Staged -> Phase.Encode
        JobState.Encoding -> if (encodePid != null) Phase.Encode else null
        JobState.Encoded -> Phase.StageOut
        else -> null
    }

/** Copies between machines hold a transfer slot; encodes and same-machine copies don't. */
fun Job.usesTransferSlot(phase: Phase): Boolean =
    when (phase) {
        Phase.StageIn -> true
        Phase.Encode -> false
        Phase.StageOut -> needsCopy
    }

data class JobProgress(
    val phase: JobState,
    val fraction: Double?,
    val fps: Double?,
    val speed: Double?,
    val etaSeconds: Long?,
    val reconnecting: Boolean = false,
)
