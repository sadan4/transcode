package zip.sadan.transcode.job

/**
 * [output] is where the encode is written; [target] is where review's replace moves it, over or
 * next to [input].
 */
data class PlannedOutput(
    val input: String,
    val output: String,
    val target: String,
    val conflict: String?,
)
