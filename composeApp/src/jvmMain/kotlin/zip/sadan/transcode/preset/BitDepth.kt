package zip.sadan.transcode.preset

import kotlinx.serialization.Serializable

@Serializable
enum class BitDepth(
    val label: String,
    val pixFmt: String?,
) {
    SOURCE("Source", null),
    EIGHT("8-bit", "yuv420p"),
    TEN("10-bit", "yuv420p10le"),
}
