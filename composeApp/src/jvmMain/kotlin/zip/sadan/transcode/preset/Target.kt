package zip.sadan.transcode.preset

import zip.sadan.transcode.Preset

/**
 * The parts of a preset the guide reasons about. Null fields are unknown (a custom preset the guide
 * can't read).
 */
data class Target(
    val video: VideoCodec?,
    val bitDepth: BitDepth = BitDepth.SOURCE,
    val audio: AudioCodec? = null,
    val downmix: Boolean = false,
    val subtitles: SubtitleMode? = null,
    /** Source codecs the audio encode is limited to; null means every track. */
    val audioFrom: Set<AudioSource>? = null,
) {
    /** Whether the audio track [a] is re-encoded rather than copied. */
    fun converts(a: AudioFact): Boolean =
        audio != null &&
            audio != AudioCodec.COPY &&
            (audioFrom == null || audioFrom.any { it.matches(a.codec) })

    companion object {
        private val VIDEO_FLAGS = setOf("-c:v", "-codec:v", "-vcodec")
        private val AUDIO_FLAGS = setOf("-c:a", "-codec:a", "-acodec")
        private val SUB_FLAGS = setOf("-c:s", "-codec:s", "-scodec")

        fun of(preset: Preset): Target {
            preset.builder?.let { b ->
                return Target(
                    b.video,
                    b.bitDepth,
                    b.audio,
                    b.stereoDownmix,
                    b.subtitles,
                    b.audioFrom,
                )
            }
            val args = preset.args
            fun last(flags: Set<String>): String? =
                args.zipWithNext().lastOrNull { it.first in flags }?.second
            val pixFmt = last(setOf("-pix_fmt"))
            return Target(
                video = last(VIDEO_FLAGS)?.let(VideoCodec::ofEncoder),
                bitDepth =
                    when {
                        pixFmt == null -> BitDepth.SOURCE
                        pixFmt.contains("10") || pixFmt.contains("12") -> BitDepth.TEN
                        else -> BitDepth.EIGHT
                    },
                audio = last(AUDIO_FLAGS)?.let(AudioCodec::ofEncoder),
                downmix = last(setOf("-ac")) == "2",
                subtitles =
                    when {
                        "-sn" in args -> SubtitleMode.DROP
                        last(SUB_FLAGS) == "copy" -> SubtitleMode.COPY
                        else -> null
                    },
            )
        }
    }
}
