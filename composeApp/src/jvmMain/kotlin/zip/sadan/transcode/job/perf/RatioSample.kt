package zip.sadan.transcode.job.perf

import kotlinx.serialization.Serializable

/** Encode output size / input size for one preset. */
@Serializable data class RatioSample(
    val preset: String,
    val ratio: Double,
    val samples: Int = 0,
)
