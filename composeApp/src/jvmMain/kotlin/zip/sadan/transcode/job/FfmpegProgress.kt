package zip.sadan.transcode.job

data class EncodeProgress(
    val outTimeMs: Long,
    val fps: Double?,
    val speed: Double?,
    val done: Boolean,
) {
    /**
     * Fraction of [durationSec] encoded, clamped to 0..1. Null when the duration is unknown or not
     * positive.
     */
    fun fraction(durationSec: Double?): Double? {
        if (durationSec == null || !(durationSec > 0.0)) return null
        return ((outTimeMs / 1000.0) / durationSec).coerceIn(0.0, 1.0)
    }

    /**
     * Remaining encode time in whole seconds, truncated toward zero. Null when fraction or speed is
     * unknown.
     */
    fun etaSeconds(durationSec: Double?): Long? {
        if (durationSec == null || fraction(durationSec) == null) return null
        val s = speed ?: return null
        if (!(s > 0.0)) return null
        val remainingSec = (durationSec - outTimeMs / 1000.0).coerceAtLeast(0.0)
        return (remainingSec / s).toLong()
    }
}

/**
 * Parses `ffmpeg -progress pipe:1` key=value output. Accumulates keys until a `progress=` line,
 * which emits an [EncodeProgress] and resets the accumulated state. All other lines return null.
 */
class FfmpegProgressParser {
    private var outTimeUs: Long? = null
    private var outTimeMsRaw: Long? = null
    private var fps: Double? = null
    private var speed: Double? = null

    fun feed(line: String): EncodeProgress? {
        val eq = line.indexOf('=')
        if (eq < 0) return null
        val key = line.substring(0, eq).trim()
        val value = line.substring(eq + 1).trim()
        when (key) {
            "out_time_us" -> outTimeUs = value.toLongOrNull()
            "out_time_ms" -> outTimeMsRaw = value.toLongOrNull()
            "fps" -> fps = value.toDoubleOrNull()
            "speed" -> speed = value.removeSuffix("x").toDoubleOrNull()
            "progress" -> {
                val progress =
                    EncodeProgress(
                        outTimeMs = (outTimeUs ?: outTimeMsRaw ?: 0L) / 1000L,
                        fps = fps,
                        speed = speed,
                        done = value == "end",
                    )
                reset()
                return progress
            }
        }
        return null
    }

    private fun reset() {
        outTimeUs = null
        outTimeMsRaw = null
        fps = null
        speed = null
    }
}
