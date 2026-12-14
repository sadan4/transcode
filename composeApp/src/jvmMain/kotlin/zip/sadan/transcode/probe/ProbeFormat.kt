package zip.sadan.transcode.probe

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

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
