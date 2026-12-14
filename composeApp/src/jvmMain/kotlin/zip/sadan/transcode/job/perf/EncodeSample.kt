package zip.sadan.transcode.job.perf

import kotlinx.serialization.Serializable

/**
 * Measured encode throughput of one machine for one preset: [pixelRate] in pixel-seconds of source
 * per wall second (width × height × ffmpeg's realtime speed), [byteRate] in source bytes per wall
 * second.
 */
@Serializable
data class EncodeSample(
    val machine: String,
    val preset: String,
    val pixelRate: Double? = null,
    val byteRate: Double? = null,
    val samples: Int = 0,
)
