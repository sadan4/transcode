package zip.sadan.transcode.job

/**
 * [finishSec] = estimated seconds after [atMs] (wall clock) until the last of [jobs] unfinished
 * jobs is back for review; null when none could be estimated. [unestimated] jobs (no online machine
 * can run them) are not counted in it.
 */
data class QueueEta(
    val atMs: Long,
    val finishSec: Double?,
    val jobs: Int,
    val unestimated: Int,
)
