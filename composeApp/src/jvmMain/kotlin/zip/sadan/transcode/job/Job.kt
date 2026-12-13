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
    Encoding,
    StagingOut,
    AwaitingReview,
    Accepted,
    Rejected,
    Failed,
    Cancelled,
    Interrupted,
    ;

    val active get() = this in setOf(StagingIn, Encoding, StagingOut)
    val terminal get() = this in setOf(Accepted, Rejected, Failed, Cancelled)
}

@Serializable
data class Job(
    val id: String,
    val source: Location,
    val worker: Machine,
    val preset: Preset,
    /** On the source machine: in an [OutputPlanner.TEMP_DIR] next to the original until review replaces it. */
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
    /** Source file size in bytes; the worker needs twice this free to start. */
    val inputSize: Long = 0,
    /** ffmpeg pid on the worker while a detached encode runs. */
    val encodePid: Long? = null,
    /** Cancel/cleanup couldn't reach the worker yet. */
    val cleanupPending: Boolean = false,
    /** Stage-out issued `mv -n partial final`: if the partial is now gone and the final exists, the move went
     *  through (lets a re-attach after a crash or connection drop adopt its own output). */
    val finalMoveStarted: Boolean = false,
    /** Local worker only: the encode output, kept in the worker job dir for playback until the review ends
     *  (accept, reject or remove deletes the job dir). */
    val reviewCopy: String? = null,
    /** Local worker only: the staged copy of a remote source, kept next to [reviewCopy] for comparison. */
    val reviewInput: String? = null,
    val createdAt: Long,
    val finishedAt: Long? = null,
) {
    fun withLog(lines: List<String>): Job = copy(log = lines.takeLast(MAX_LOG_LINES))

    companion object {
        const val MAX_LOG_LINES = 200
    }
}

data class JobProgress(
    val phase: JobState,
    val fraction: Double?,
    val fps: Double?,
    val speed: Double?,
    val etaSeconds: Long?,
    val reconnecting: Boolean = false,
)
