package zip.sadan.transcode

import kotlinx.serialization.Serializable
import zip.sadan.transcode.preset.PresetBuilder

/**
 * [args] are always the ffmpeg arguments used for encoding. When [builder] is set they are generated from it
 * (see [fromBuilder]); when null the preset is "custom" and [args] are edited directly.
 */
@Serializable
data class Preset(val name: String, val args: List<String>, val builder: PresetBuilder? = null) {
    /** Encoder names given to codec flags (`-c:v`, `-codec:a:1`, `-vcodec`, ...), excluding `copy`. */
    fun requiredEncoders(): Set<String> =
        args.zipWithNext()
            .filter { (flag, value) -> CODEC_FLAG.matches(flag) && value != "copy" }
            .map { it.second }
            .toSet()

    companion object {
        fun fromBuilder(name: String, builder: PresetBuilder) = Preset(name, builder.toArgs(), builder)

        private val CODEC_FLAG = Regex("""-(?:c|codec)(?::[vasdt])?(?::\d+)?|-[vas]codec""")

        val DEFAULT = Preset(
            "AV1 (script)",
            listOf("-map", "0", "-c:a", "copy", "-c:s", "copy", "-c:v", "libsvtav1"),
        )
    }
}
