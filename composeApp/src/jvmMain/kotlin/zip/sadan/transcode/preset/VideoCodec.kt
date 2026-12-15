package zip.sadan.transcode.preset

import kotlinx.serialization.Serializable

/**
 * Video encoders the builder can configure. [encoder] is the ffmpeg encoder name, null for stream
 * copy.
 */
@Serializable
enum class VideoCodec(
    val encoder: String?,
    val label: String,
    val crfRange: IntRange?,
    val speeds: List<String>,
    val defaultQuality: Int?,
    val defaultSpeed: String?,
    val defaultBitDepth: BitDepth,
) {
    COPY(null, "Copy (no re-encode)", null, emptyList(), null, null, BitDepth.SOURCE),
    AV1_SVT("libsvtav1", "AV1 (SVT-AV1)", 0..63, (0..13).map(Int::toString), 30, "6", BitDepth.TEN),
    HEVC_X265("libx265", "H.265 / HEVC (x265)", 0..51, X26X_SPEEDS, 22, "medium", BitDepth.SOURCE),
    H264_X264("libx264", "H.264 / AVC (x264)", 0..51, X26X_SPEEDS, 20, "slow", BitDepth.SOURCE),
    VP9("libvpx-vp9", "VP9 (libvpx)", 0..63, (0..5).map(Int::toString), 32, "2", BitDepth.SOURCE),
    ;

    companion object {
        fun ofEncoder(encoder: String): VideoCodec? =
            entries.firstOrNull {
                (it.encoder ?: "copy") == encoder
            }
    }
}

private val X26X_SPEEDS
    get() =
        listOf(
            "ultrafast",
            "superfast",
            "veryfast",
            "faster",
            "fast",
            "medium",
            "slow",
            "slower",
            "veryslow",
        )
