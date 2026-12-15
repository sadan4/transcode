package zip.sadan.transcode.job.perf

/**
 * Source work of one job: [pixelSeconds] = width × height × duration when the source could be
 * probed.
 */
data class Work(
    val pixelSeconds: Double?,
    val bytes: Long,
)
