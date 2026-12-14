package zip.sadan.transcode.job.perf

import kotlinx.serialization.Serializable

@Serializable
data class PerfData(
    val encode: List<EncodeSample> = emptyList(),
    val links: List<LinkSample> = emptyList(),
    val outRatios: List<RatioSample> = emptyList(),
)
