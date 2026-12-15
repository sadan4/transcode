package zip.sadan.transcode

import kotlinx.serialization.Serializable
import zip.sadan.transcode.preset.PresetBuilder
import zip.sadan.transcode.probe.ProbeResult

/**
 * [args] are the ffmpeg arguments used for encoding. When [builder] is set they are generated from
 * it (see [fromBuilder]); when null the preset is "custom" and [args] are edited directly. A
 * builder whose audio depends on the input ([PresetBuilder.audioPerFile]) is resolved per file by
 * [argsFor].
 */
@Serializable
data class Preset(
    val name: String,
    val args: List<String>,
    val builder: PresetBuilder? = null,
) {
    /**
     * Encoder names given to codec flags (`-c:v`, `-codec:a:1`, `-vcodec`, ...), excluding `copy`,
     * plus the audio encoder of a per-file builder, which [args] leave out.
     */
    fun requiredEncoders(): Set<String> =
        args
            .zipWithNext()
            .filter { [flag, value] -> CODEC_FLAG.matches(flag) && value != "copy" }
            .map { it.second }
            .toSet() + setOfNotNull(builder?.takeIf { it.audioPerFile }?.audio?.encoder)

    /**
     * The args to encode [probe]'s file with; rebuilt from [builder] so saved args can't go stale.
     */
    fun argsFor(probe: ProbeResult): List<String> {
        val b = builder ?: return args
        return b.toArgs(probe.streams.filter { it.codecType == "audio" }.map { it.codecName })
    }

    companion object {
        fun fromBuilder(
            name: String,
            builder: PresetBuilder,
        ) = Preset(name, builder.toArgs(), builder)

        /**
         * Stream-copies everything except the audio tracks at [audioIndices] (`a:N`, counted
         * among the source's audio tracks only).
         */
        fun removeAudio(
            name: String,
            audioIndices: List<Int>,
        ) = Preset(
            name,
            listOf("-map", "0") +
                audioIndices.sorted().distinct().flatMap { listOf("-map", "-0:a:$it") } +
                listOf("-c", "copy"),
        )

        private val CODEC_FLAG = Regex("""-(?:c|codec)(?::[vasdt])?(?::\d+)?|-[vas]codec""")

        val DEFAULT =
            Preset(
                "AV1 (script)",
                listOf("-map", "0", "-c:a", "copy", "-c:s", "copy", "-c:v", "libsvtav1"),
            )
    }
}
