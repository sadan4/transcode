package zip.sadan.transcode.preset

import kotlinx.serialization.Serializable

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
    fun toArgs(audioCodecs: List<String?>? = null): List<String> =
        buildList {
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
                if (video == VideoCodec.AV1_SVT) {
                    filmGrain
                        ?.takeIf { it > 0 }
                        ?.let { addAll(listOf("-svtav1-params", "film-grain=$it")) }
                }
                maxHeight?.let { addAll(listOf("-vf", "scale=-2:'min($it,ih)'")) }
                addAll(clearStatistics("s:v"))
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
                    audio.layoutFilter?.let { addAll(listOf("-filter:a:$i", it)) }
                    addAll(clearStatistics("s:a:$i"))
                }
            } else {
                addAll(listOf("-c:a", audio.encoder))
                if (audio != AudioCodec.COPY) {
                    audioBitrateK?.let { addAll(listOf("-b:a", "${it}k")) }
                    if (stereoDownmix) addAll(listOf("-ac", "2"))
                    audio.layoutFilter?.let { addAll(listOf("-filter:a", it)) }
                    addAll(clearStatistics("s:a"))
                }
            }

            if (subtitles == SubtitleMode.COPY) addAll(listOf("-c:s", "copy")) else add("-sn")
            addAll(extraArgs)
        }

    companion object {
        /**
         * mkvmerge's per-track statistics tags, with and without the `-eng` suffix ffprobe adds
         * for their language. ffmpeg copies them to re-encoded streams unchanged, so the output
         * would claim the source's byte count and bitrate. The plain `DURATION` is left alone:
         * ffmpeg's Matroska muxer writes a fresh one.
         */
        private val STATISTICS_TAGS =
            listOf(
                "BPS",
                "NUMBER_OF_BYTES",
                "NUMBER_OF_FRAMES",
                "_STATISTICS_TAGS",
                "_STATISTICS_WRITING_APP",
                "_STATISTICS_WRITING_DATE_UTC",
            ).flatMap { listOf(it, "$it-eng") } + "DURATION-eng"

        /** Removes [STATISTICS_TAGS] from the output streams matching [specifier] (`s:v`, `s:a:1`). */
        fun clearStatistics(specifier: String): List<String> = STATISTICS_TAGS.flatMap { listOf("-metadata:$specifier", "$it=") }
    }

    /** Problems by field; empty when [toArgs] is safe to use. */
    fun validate(): Map<Field, String> =
        buildMap {
            val range = video.crfRange
            if (range != null && quality != null && quality !in range) {
                put(Field.QUALITY, "${range.first}–${range.last}")
            }
            if (video != VideoCodec.COPY && speed != null && speed !in video.speeds) {
                put(Field.SPEED, "not a ${video.label} speed")
            }
            if (filmGrain != null) {
                if (video != VideoCodec.AV1_SVT) {
                    put(Field.FILM_GRAIN, "SVT-AV1 only")
                } else if (filmGrain !in 0..50) {
                    put(Field.FILM_GRAIN, "0–50")
                }
            }
            if (maxHeight != null && maxHeight !in 144..8640) put(Field.MAX_HEIGHT, "144–8640")
            if (audio != AudioCodec.COPY && audioBitrateK != null && audioBitrateK !in 32..1536) {
                put(Field.AUDIO_BITRATE, "32–1536 kb/s")
            }
            if (audioPerFile && audioFrom!!.isEmpty()) {
                put(Field.AUDIO_FROM, "pick at least one source codec")
            }
        }
}
