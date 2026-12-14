package zip.sadan.transcode.preset

import kotlinx.serialization.Serializable

@Serializable
enum class AudioCodec(val encoder: String, val label: String) {
    COPY("copy", "Copy (no re-encode)"),
    OPUS("libopus", "Opus"),
    AAC("aac", "AAC"),
    AC3("ac3", "AC3 (Dolby Digital)");

    companion object {
        fun ofEncoder(encoder: String): AudioCodec? = entries.firstOrNull { it.encoder == encoder }
    }
}
