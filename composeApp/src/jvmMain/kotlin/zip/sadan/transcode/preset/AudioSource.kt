package zip.sadan.transcode.preset

import kotlinx.serialization.Serializable

/** Source audio codecs (ffprobe `codec_name`s) an audio encode can be limited to. */
@Serializable
enum class AudioSource(
    val label: String,
    private val codecs: Set<String>,
    private val prefix: String? = null,
) {
    FLAC("FLAC", setOf("flac")),
    PCM("PCM", emptySet(), "pcm_"),
    TRUEHD("TrueHD", setOf("truehd", "mlp")),
    DTS("DTS", setOf("dts")),
    ALAC("ALAC", setOf("alac")),
    AC3("AC3", setOf("ac3")),
    EAC3("E-AC3", setOf("eac3")),
    AAC("AAC", setOf("aac")),
    MP3("MP3", setOf("mp3")),
    OPUS("Opus", setOf("opus")),
    VORBIS("Vorbis", setOf("vorbis")),
    ;

    fun matches(codecName: String?): Boolean =
        codecName != null &&
            (codecName in codecs || (prefix != null && codecName.startsWith(prefix)))
}
