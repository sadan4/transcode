package zip.sadan.transcode.job

import kotlinx.serialization.Serializable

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
    Interrupted,
    ;

    val active
        get() = this in setOf(StagingIn, Encoding, StagingOut)

    val terminal
        get() = this in setOf(Accepted, Rejected, Failed, Cancelled)
}
