package zip.sadan.transcode.probe

import java.math.BigDecimal
import java.math.RoundingMode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class ProbeFormat(
    val filename: String? = null,
    @SerialName("format_name") val formatName: String? = null,
    @SerialName("format_long_name") val formatLongName: String? = null,
    val duration: String? = null,
    val size: String? = null,
    @SerialName("bit_rate") val bitRate: String? = null,
    val tags: Map<String, String> = emptyMap(),
) {
    val durationSec: Double?
        get() = duration?.toDoubleOrNull()

    val sizeBytes: Long?
        get() = size?.toLongOrNull()
}

@Serializable
data class ProbeStream(
    val index: Int,
    @SerialName("codec_type") val codecType: String? = null,
    @SerialName("codec_name") val codecName: String? = null,
    val profile: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    @SerialName("avg_frame_rate") val avgFrameRate: String? = null,
    @SerialName("pix_fmt") val pixFmt: String? = null,
    @SerialName("color_transfer") val colorTransfer: String? = null,
    @SerialName("color_primaries") val colorPrimaries: String? = null,
    @SerialName("bit_rate") val bitRate: String? = null,
    val channels: Int? = null,
    @SerialName("channel_layout") val channelLayout: String? = null,
    val tags: Map<String, String> = emptyMap(),
    @SerialName("codec_long_name") val codecLongName: String? = null,
    val level: Int? = null,
    @SerialName("sample_aspect_ratio") val sampleAspectRatio: String? = null,
    @SerialName("display_aspect_ratio") val displayAspectRatio: String? = null,
    @SerialName("color_range") val colorRange: String? = null,
    @SerialName("color_space") val colorSpace: String? = null,
    @SerialName("field_order") val fieldOrder: String? = null,
    @SerialName("bits_per_raw_sample") val bitsPerRawSample: String? = null,
    @SerialName("sample_rate") val sampleRate: String? = null,
    val disposition: Map<String, Int> = emptyMap(),
    @SerialName("side_data_list") val sideData: List<ProbeSideData> = emptyList(),
    val duration: String? = null,
) {
    val fps: Double?
        get() {
            val parts = avgFrameRate?.split('/') ?: return null
            val num = parts.getOrNull(0)?.toDoubleOrNull() ?: return null
            val den = if (parts.size > 1) parts[1].toDoubleOrNull() ?: return null else 1.0
            return if (den == 0.0 || num == 0.0) null else num / den
        }

    val language: String?
        get() = tag("language")

    val title: String?
        get() = tag("title")

    /** Looks up a tag ignoring case, since Matroska writers disagree on `title` vs `TITLE`. */
    fun tag(name: String): String? =
        tags.entries
            .firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value
            ?.takeIf { it.isNotBlank() }

    fun summary(): String {
        val letter =
            when (codecType) {
                "video" -> "V"
                "audio" -> "A"
                "subtitle" -> "S"
                "data" -> "D"
                "attachment" -> "T"
                else -> "?"
            }
        val parts = mutableListOf("$letter$index", codecName, profile)
        when (codecType) {
            "video" -> {
                if (width != null && height != null) parts += "${width}x$height"
                parts += fps?.let { formatFps(it) + "fps" }
                parts += pixFmt
                if (colorTransfer == "smpte2084" || colorTransfer == "arib-std-b67")
                    parts += "HDR($colorTransfer)"
            }
            "audio" -> {
                parts += channels?.let { "${it}ch" }
                parts += channelLayout
                parts += language
            }
            else -> parts += language
        }
        return parts.filter { !it.isNullOrEmpty() }.joinToString(" ")
    }

    private fun formatFps(v: Double): String =
        BigDecimal(v).setScale(3, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
}

@Serializable data class ProbeSideData(@SerialName("side_data_type") val type: String? = null)

@Serializable
data class ProbeChapter(
    @SerialName("start_time") val startTime: String? = null,
    @SerialName("end_time") val endTime: String? = null,
    val tags: Map<String, String> = emptyMap(),
)

data class ProbeResult(
    val format: ProbeFormat,
    val streams: List<ProbeStream>,
    val rawJson: String,
    val chapters: List<ProbeChapter> = emptyList(),
) {
    /** The first video stream with a size, cover art aside. */
    val mainVideo: ProbeStream?
        get() = streams.firstOrNull {
            it.codecType == "video" &&
                it.width != null &&
                it.height != null &&
                it.disposition["attached_pic"] != 1
        }
}

@Serializable
private data class ProbeDocument(
    val format: ProbeFormat = ProbeFormat(),
    val streams: List<ProbeStream> = emptyList(),
    val chapters: List<ProbeChapter> = emptyList(),
)

object ProbeParser {
    private val json = Json { ignoreUnknownKeys = true }

    fun parse(json: String): ProbeResult {
        val doc = this.json.decodeFromString<ProbeDocument>(json)
        return ProbeResult(doc.format, doc.streams, json, doc.chapters)
    }
}
