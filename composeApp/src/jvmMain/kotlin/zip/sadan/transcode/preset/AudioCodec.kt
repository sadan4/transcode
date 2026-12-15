package zip.sadan.transcode.preset

import kotlinx.serialization.Serializable

@Serializable
enum class AudioCodec(
    val encoder: String,
    val label: String,
    /** Audio filter that converts the source to a channel layout the encoder accepts. */
    val layoutFilter: String? = null,
) {
    COPY("copy", "Copy (no re-encode)"),

    // libopus rejects side-surround layouts such as 5.1(side), common on Blu-ray TrueHD and FLAC;
    // resampling to these moves side channels to the back ones.
    OPUS("libopus", "Opus", "aformat=channel_layouts=mono|stereo|3.0|quad|5.0|5.1|6.1|7.1"),
    AAC("aac", "AAC"),
    AC3("ac3", "AC3 (Dolby Digital)"),
    ;

    companion object {
        fun ofEncoder(encoder: String): AudioCodec? = entries.firstOrNull { it.encoder == encoder }
    }
}
