package zip.sadan.transcode.preset

/**
 * Groups of source video codecs that behave alike when re-encoded. [rank] orders compression
 * efficiency.
 */
enum class SourceFamily(
    val label: String,
    val rank: Int,
) {
    INTERMEDIATE("ProRes/DNxHD/lossless", -1),
    LEGACY("MPEG-2/MPEG-4/VC-1", 0),
    H264("H.264", 1),
    VP9("VP9", 2),
    HEVC("H.265", 2),
    AV1("AV1", 3),
    OTHER("Other", -2),
}
