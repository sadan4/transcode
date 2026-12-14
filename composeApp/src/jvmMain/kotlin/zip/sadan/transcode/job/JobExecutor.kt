package zip.sadan.transcode.job

interface JobExecutor {
    /**
     * Runs the one phase `job.nextPhase()` names (throws [IllegalArgumentException] when it is
     * null):
     * - [Phase.StageIn]: job dir, probe, copy the source to the worker. Returns Staged | Failed.
     * - [Phase.Encode]: launch ffmpeg (from Queued or Staged) or re-attach (Encoding with
     *   encodePid), then poll until it exits. Returns Encoded (encodePid kept) | Failed.
     * - [Phase.StageOut]: copy the output next to its final path and move it in. Returns
     *   AwaitingReview, or Encoded with an error when stage-out could not finish (errors kept
     *   recurring, or a file blocks the output path): the finished encode stays on the worker and a
     *   later call retries. Failed is cleanupPending when the worker couldn't be cleaned up. On
     *   coroutine cancellation it persists the outcome and rethrows; a cancel that isn't the user's
     *   leaves a Staged or Encoded job as it was.
     */
    suspend fun execute(
        job: Job,
        onProgress: (JobProgress) -> Unit,
        userCancelled: () -> Boolean,
    ): Job

    suspend fun cleanupInterrupted(job: Job)
}
