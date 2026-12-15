package zip.sadan.transcode.review

import java.util.Locale
import kotlin.math.abs

enum class AudioRegionKind {
    /** The output is near silent where the original is not. */
    Dropout,
    Quieter,
    Louder,

    /** The output track ends before the original's. */
    Truncated,

    /** The output track runs on past the original's. */
    Extended,

    /** The original has this track, the output does not. */
    TrackMissing,

    /** The output has a track the original does not. */
    TrackAdded,
}

/** A stretch of [track] where the output's level departs from the original's. */
data class AudioRegion(
    val track: Int,
    val startSec: Double,
    val endSec: Double,
    val kind: AudioRegionKind,
    /** Output minus original, after [TrackComparison.offsetDb]; the largest seen in the region. */
    val diffDb: Double = 0.0,
) {
    val message: String
        get() {
            val by = String.format(Locale.ROOT, "%.0f dB", abs(diffDb))
            return when (kind) {
                AudioRegionKind.Dropout -> "output drops out ($by quieter)"
                AudioRegionKind.Quieter -> "output $by quieter"
                AudioRegionKind.Louder -> "output $by louder"
                AudioRegionKind.Truncated -> "output track ends early"
                AudioRegionKind.Extended -> "output track runs longer"
                AudioRegionKind.TrackMissing -> "track missing from output"
                AudioRegionKind.TrackAdded -> "track not in original"
            }
        }
}

class TrackComparison(
    val track: Int,
    val source: TrackLevels?,
    val output: TrackLevels?,
    /**
     * The median level change over windows where both are audible (a downmix or codec shifting
     * the whole track); not flagged, and taken out before flagging.
     */
    val offsetDb: Double,
    val regions: List<AudioRegion>,
)

class AudioComparison(
    val tracks: List<TrackComparison>,
) {
    val regions: List<AudioRegion>
        get() = tracks.flatMap { it.regions }
}

object AudioCompare {
    /** Windows quieter than this on both sides are ignored (noise floor, fades). */
    const val AUDIBLE_DB = -50.0

    /** An output this quiet where the original is audible is a dropout. */
    const val SILENT_DB = -60.0

    /** A level change bigger than this (after the offset) is flagged. */
    const val THRESHOLD_DB = 6.0

    /** Track lengths may differ by this much (codec padding) before it is flagged. */
    const val LENGTH_TOLERANCE_SEC = 1.0

    /** Flagged windows this close together form one region. */
    private const val MERGE_GAP_WINDOWS = 1

    fun compare(
        source: LevelSeries,
        output: LevelSeries,
    ): AudioComparison =
        AudioComparison(
            (0 until maxOf(source.tracks.size, output.tracks.size)).map { i ->
                compareTrack(i, source.tracks.getOrNull(i), output.tracks.getOrNull(i))
            },
        )

    private fun compareTrack(
        track: Int,
        src: TrackLevels?,
        out: TrackLevels?,
    ): TrackComparison {
        if (src == null || out == null) {
            val present = src ?: out!!
            val kind = if (src == null) AudioRegionKind.TrackAdded else AudioRegionKind.TrackMissing
            return TrackComparison(
                track,
                src,
                out,
                0.0,
                listOf(AudioRegion(track, 0.0, present.durationSec, kind)),
            )
        }
        val n = minOf(src.size, out.size)
        val offset = median((0 until n).filter { audible(src, out, it, both = true) }.map { out.rms[it] - src.rms[it].toDouble() })
        val regions = mutableListOf<AudioRegion>()
        // The last shared window is usually partial (ffmpeg does not pad it), so it is not compared.
        var open: AudioRegion? = null
        var lastFlagged = -1
        for (i in 0 until n - 1) {
            val kind = flag(src, out, i, offset) ?: continue
            val diff = out.rms[i] - src.rms[i] - offset
            val start = i * AudioLevels.WINDOW_SEC
            val end = start + AudioLevels.WINDOW_SEC
            val cur = open
            open =
                if (cur != null && i - lastFlagged <= MERGE_GAP_WINDOWS + 1) {
                    // A dropout fading in or out spans quieter windows too: one region, a dropout.
                    val bigger = abs(diff) > abs(cur.diffDb)
                    val merged =
                        when {
                            AudioRegionKind.Dropout in setOf(kind, cur.kind) -> AudioRegionKind.Dropout
                            bigger -> kind
                            else -> cur.kind
                        }
                    cur.copy(endSec = end, kind = merged, diffDb = if (bigger) diff else cur.diffDb)
                } else {
                    cur?.let(regions::add)
                    AudioRegion(track, start, end, kind, diff)
                }
            lastFlagged = i
        }
        open?.let(regions::add)
        val lengthDiff = out.durationSec - src.durationSec
        if (abs(lengthDiff) > LENGTH_TOLERANCE_SEC) {
            val kind = if (lengthDiff < 0) AudioRegionKind.Truncated else AudioRegionKind.Extended
            regions += AudioRegion(track, minOf(src.durationSec, out.durationSec), maxOf(src.durationSec, out.durationSec), kind)
        }
        return TrackComparison(track, src, out, offset, regions)
    }

    private fun audible(
        src: TrackLevels,
        out: TrackLevels,
        i: Int,
        both: Boolean,
    ): Boolean =
        if (both) {
            src.rms[i] > AUDIBLE_DB && out.rms[i] > AUDIBLE_DB
        } else {
            src.rms[i] > AUDIBLE_DB || out.rms[i] > AUDIBLE_DB
        }

    private fun flag(
        src: TrackLevels,
        out: TrackLevels,
        i: Int,
        offset: Double,
    ): AudioRegionKind? {
        if (!audible(src, out, i, both = false)) return null
        val diff = out.rms[i] - src.rms[i] - offset
        return when {
            abs(diff) <= THRESHOLD_DB -> null
            out.rms[i] <= SILENT_DB -> AudioRegionKind.Dropout
            diff < 0 -> AudioRegionKind.Quieter
            else -> AudioRegionKind.Louder
        }
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val s = values.sorted()
        val mid = s.size / 2
        return if (s.size % 2 == 1) s[mid] else (s[mid - 1] + s[mid]) / 2
    }
}
