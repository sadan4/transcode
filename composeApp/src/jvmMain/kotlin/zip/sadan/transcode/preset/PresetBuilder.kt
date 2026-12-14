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
    VP9("libvpx-vp9", "VP9 (libvpx)", 0..63, (0..5).map(Int::toString), 32, "2", BitDepth.SOURCE);

    companion object {
        fun ofEncoder(encoder: String): VideoCodec? = entries.firstOrNull {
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

@Serializable
enum class BitDepth(val label: String, val pixFmt: String?) {
    SOURCE("Source", null),
    EIGHT("8-bit", "yuv420p"),
    TEN("10-bit", "yuv420p10le"),
}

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
    VORBIS("Vorbis", setOf("vorbis"));

    fun matches(codecName: String?): Boolean =
        codecName != null &&
            (codecName in codecs || (prefix != null && codecName.startsWith(prefix)))
}

@Serializable
enum class SubtitleMode(val label: String) {
    COPY("Copy"),
    DROP("Drop"),
}

enum class Field {
    QUALITY,
    SPEED,
    FILM_GRAIN,
    MAX_HEIGHT,
    AUDIO_BITRATE,
    AUDIO_FROM,
}

/**
 * Structured preset settings; [toArgs] turns them into the ffmpeg arguments placed between input
 * and output.
 *
 * [audioFrom] limits the audio encode to tracks in those source codecs, copying the rest; null
 * converts every track. ffmpeg can't pick streams by codec, so such a preset needs the file's audio
 * codecs (see [toArgs]).
 */
@Serializable
data class PresetBuilder(
    val video: VideoCodec = VideoCodec.AV1_SVT,
    val quality: Int? = video.defaultQuality,
    val speed: String? = video.defaultSpeed,
    val bitDepth: BitDepth = video.defaultBitDepth,
    val filmGrain: Int? = null,
    val maxHeight: Int? = null,
    val audio: AudioCodec = AudioCodec.COPY,
    val audioBitrateK: Int? = null,
    val stereoDownmix: Boolean = false,
    val audioFrom: Set<AudioSource>? = null,
    val subtitles: SubtitleMode = SubtitleMode.COPY,
    val extraArgs: List<String> = emptyList(),
) {
    /**
     * Switches codec and resets the options whose meaning depends on it to that codec's
     * suggestions.
     */
    fun withVideo(codec: VideoCodec): PresetBuilder =
        copy(
            video = codec,
            quality = codec.defaultQuality,
            speed = codec.defaultSpeed,
            bitDepth = codec.defaultBitDepth,
            filmGrain = filmGrain.takeIf { codec == VideoCodec.AV1_SVT },
        )

    /** True when the audio args depend on the input file's audio codecs. */
    val audioPerFile: Boolean
        get() = audio != AudioCodec.COPY && audioFrom != null

    /**
     * [audioCodecs] are the input's audio track codec names in stream order. They only matter when
     * [audioPerFile]: without them every audio track is copied.
     */
    fun toArgs(audioCodecs: List<String?>? = null): List<String> = buildList {
        // 0:V (capital) skips cover art / attached pictures, which a video encoder would try to
        // re-encode.
        addAll(listOf("-map", "0:V", "-map", "0:a?"))
        if (subtitles == SubtitleMode.COPY) addAll(listOf("-map", "0:s?", "-map", "0:t?"))

        add("-c:v")
        add(video.encoder ?: "copy")
        if (video != VideoCodec.COPY) {
            quality?.let { addAll(listOf("-crf", it.toString())) }
            if (video == VideoCodec.VP9) addAll(listOf("-b:v", "0"))
            speed?.let {
                when (video) {
                    VideoCodec.VP9 -> addAll(listOf("-deadline", "good", "-cpu-used", it))
                    else -> addAll(listOf("-preset", it))
                }
            }
            bitDepth.pixFmt?.let { addAll(listOf("-pix_fmt", it)) }
            if (video == VideoCodec.AV1_SVT)
                filmGrain
                    ?.takeIf { it > 0 }
                    ?.let { addAll(listOf("-svtav1-params", "film-grain=$it")) }
            maxHeight?.let { addAll(listOf("-vf", "scale=-2:'min($it,ih)'")) }
        }

        if (audioPerFile) {
            // Per-track options use output audio indexes; every audio track is mapped, so they
            // match the input's.
            addAll(listOf("-c:a", "copy"))
            audioCodecs.orEmpty().forEachIndexed { i, codec ->
                if (audioFrom!!.none { it.matches(codec) }) return@forEachIndexed
                addAll(listOf("-c:a:$i", audio.encoder))
                audioBitrateK?.let { addAll(listOf("-b:a:$i", "${it}k")) }
                if (stereoDownmix) addAll(listOf("-ac:a:$i", "2"))
            }
        } else {
            addAll(listOf("-c:a", audio.encoder))
            if (audio != AudioCodec.COPY) {
                audioBitrateK?.let { addAll(listOf("-b:a", "${it}k")) }
                if (stereoDownmix) addAll(listOf("-ac", "2"))
            }
        }

        if (subtitles == SubtitleMode.COPY) addAll(listOf("-c:s", "copy")) else add("-sn")
        addAll(extraArgs)
    }

    /** Problems by field; empty when [toArgs] is safe to use. */
    fun validate(): Map<Field, String> = buildMap {
        val range = video.crfRange
        if (range != null && quality != null && quality !in range)
            put(Field.QUALITY, "${range.first}–${range.last}")
        if (video != VideoCodec.COPY && speed != null && speed !in video.speeds)
            put(Field.SPEED, "not a ${video.label} speed")
        if (filmGrain != null) {
            if (video != VideoCodec.AV1_SVT) put(Field.FILM_GRAIN, "SVT-AV1 only")
            else if (filmGrain !in 0..50) put(Field.FILM_GRAIN, "0–50")
        }
        if (maxHeight != null && maxHeight !in 144..8640) put(Field.MAX_HEIGHT, "144–8640")
        if (audio != AudioCodec.COPY && audioBitrateK != null && audioBitrateK !in 32..1536)
            put(Field.AUDIO_BITRATE, "32–1536 kb/s")
        if (audioPerFile && audioFrom!!.isEmpty())
            put(Field.AUDIO_FROM, "pick at least one source codec")
    }
}
