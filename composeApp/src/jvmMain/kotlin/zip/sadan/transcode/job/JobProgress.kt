package zip.sadan.transcode.job

data class JobProgress(
    val phase: JobState,
    val fraction: Double?,
    val fps: Double?,
    val speed: Double?,
    val etaSeconds: Long?,
    val reconnecting: Boolean = false,
)
