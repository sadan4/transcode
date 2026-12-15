package zip.sadan.transcode.review

import zip.sadan.transcode.probe.ProbeResult
import kotlin.math.abs

object Verify {
    private const val DURATION_TOLERANCE_SEC = 1.0
    private val KNOWN_TYPES = listOf("video", "audio", "subtitle", "attachment", "data")

    fun compare(
        input: ProbeResult,
        output: ProbeResult,
        /** Audio tracks the job drops on purpose. */
        removedAudio: Int = 0,
    ): VerifyReport {
        val inputSize = input.format.sizeBytes ?: 0L
        val outputSize = output.format.sizeBytes ?: 0L
        val saved = if (inputSize == 0L) 0.0 else (1.0 - outputSize.toDouble() / inputSize) * 100.0
        val issues = mutableListOf<VerifyIssue>()

        val inDur = input.format.durationSec?.takeIf { it.isFinite() }
        val outDur = output.format.durationSec?.takeIf { it.isFinite() }
        if (inDur == null || outDur == null) {
            issues += VerifyIssue.MissingDuration
        } else if (abs(inDur - outDur) > DURATION_TOLERANCE_SEC) {
            issues += VerifyIssue.DurationMismatch(inDur, outDur)
        }

        val inCounts =
            input.streams
                .groupingBy { it.codecType ?: "unknown" }
                .eachCount()
                .toMutableMap()
                .apply { computeIfPresent("audio") { _, n -> (n - removedAudio).coerceAtLeast(0) } }
        val outCounts = output.streams.groupingBy { it.codecType ?: "unknown" }.eachCount()
        val types = (inCounts.keys + outCounts.keys).toSet()
        val ordered = KNOWN_TYPES.filter { it in types } + (types - KNOWN_TYPES.toSet()).sorted()
        for (type in ordered) {
            val a = inCounts[type] ?: 0
            val b = outCounts[type] ?: 0
            if (a != b) issues += VerifyIssue.StreamCountMismatch(type, a, b)
        }

        if (outputSize == 0L) issues += VerifyIssue.OutputSizeUnknown
        if (outputSize > inputSize) issues += VerifyIssue.OutputLarger
        return VerifyReport(inputSize, outputSize, saved, issues)
    }
}
