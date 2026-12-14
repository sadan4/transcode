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
