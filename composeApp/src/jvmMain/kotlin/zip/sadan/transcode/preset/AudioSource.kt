package zip.sadan.transcode.preset

import kotlinx.serialization.Serializable

/** Source audio codecs (ffprobe `codec_name`s) an audio encode can be limited to. */
@Serializable
enum class AudioSource(
    val label: String,
    /** What the codec is, shown when hovering its chip. */
    val description: String,
    private val codecs: Set<String>,
    private val prefix: String? = null,
) {
    FLAC(
        "FLAC",
        "Free Lossless Audio Codec. Lossless and compressed to roughly half of PCM; common on music rips and some Blu-ray remuxes.",
        setOf("flac"),
    ),
    PCM(
        "PCM",
        "Uncompressed raw audio (WAV, LPCM). Lossless but very large; found on some Blu-rays and in edit masters.",
        emptySet(),
        "pcm_",
    ),
    TRUEHD(
        "TrueHD",
        "Dolby TrueHD. Lossless and large; the main track on many Blu-rays, sometimes carrying Atmos.",
        setOf("truehd", "mlp"),
    ),
    DTS(
        "DTS",
        "DTS family, including lossless DTS-HD MA and lossy DTS core. Common on Blu-rays and DVDs; ffprobe reports every variant as dts.",
        setOf("dts"),
    ),
    ALAC(
        "ALAC",
        "Apple Lossless. Apple's lossless counterpart to FLAC, mostly from iTunes and Apple Music libraries.",
        setOf("alac"),
    ),
    AC3(
        "AC3",
        "Dolby Digital. Lossy, up to 5.1 channels; standard on DVDs, broadcast TV and many Blu-ray secondary tracks.",
        setOf("ac3"),
    ),
    EAC3(
        "E-AC3",
        "Dolby Digital Plus. Lossy successor to AC3 with better efficiency and up to 7.1; standard on streaming services, sometimes with Atmos.",
        setOf("eac3"),
    ),
    AAC(
        "AAC",
        "Advanced Audio Coding. Lossy and widely supported; the default in MP4 files, streaming and web video.",
        setOf("aac"),
    ),
    MP3(
        "MP3",
        "MPEG Layer III. Old lossy codec, mostly stereo; found in older rips and music files.",
        setOf("mp3"),
    ),
    OPUS(
        "Opus",
        "Modern lossy codec with the best quality per bitrate; used in WebM, MKV and web video.",
        setOf("opus"),
    ),
    VORBIS(
        "Vorbis",
        "Ogg Vorbis. Older open lossy codec that Opus replaced; found in older MKV and WebM files.",
        setOf("vorbis"),
    ),
    ;

    fun matches(codecName: String?): Boolean =
        codecName != null &&
            (codecName in codecs || (prefix != null && codecName.startsWith(prefix)))
}
