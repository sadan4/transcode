package zip.sadan.transcode.preset

import kotlinx.serialization.Serializable

@Serializable
enum class SubtitleMode(
    val label: String,
) {
    COPY("Copy"),
    DROP("Drop"),
}
