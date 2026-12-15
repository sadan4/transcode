package zip.sadan.transcode.job

import zip.sadan.transcode.machine.Machine

/**
 * Where a waiting Auto job would run now; [finishSec] = estimated seconds until its output is back.
 */
data class AutoPick(
    val machine: Machine,
    val finishSec: Double,
)
