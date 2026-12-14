package zip.sadan.transcode.job.perf

import kotlinx.serialization.Serializable

/**
 * Measured copy throughput from one machine to another (directed: uplinks and downlinks differ).
 */
@Serializable
data class LinkSample(
    val from: String,
    val to: String,
    val bytesPerSec: Double,
    val samples: Int = 0,
)
