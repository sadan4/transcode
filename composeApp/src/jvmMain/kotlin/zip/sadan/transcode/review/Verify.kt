package zip.sadan.transcode.review

import kotlin.math.abs
import zip.sadan.transcode.probe.ProbeResult

sealed interface VerifyIssue {
    val message: String

    data class DurationMismatch(val inputSec: Double, val outputSec: Double) : VerifyIssue {
        override val message
            get() = "duration differs: $inputSec s vs $outputSec s"
    }

    data class StreamCountMismatch(val type: String, val input: Int, val output: Int) :
        VerifyIssue {
        override val message
            get() = "$type streams: $input → $output"
    }

    data object OutputLarger : VerifyIssue {
        override val message
            get() = "output is larger than input"
    }

    data object MissingDuration : VerifyIssue {
        override val message
            get() = "duration unknown"
    }

    data object OutputSizeUnknown : VerifyIssue {
        override val message
            get() = "output size unknown"
    }
}

data class VerifyReport(
    val inputSize: Long,
    val outputSize: Long,
    val savedPercent: Double,
    val issues: List<VerifyIssue>,
)

object Verify {
    private const val DURATION_TOLERANCE_SEC = 1.0
    private val KNOWN_TYPES = listOf("video", "audio", "subtitle", "attachment", "data")

    fun compare(input: ProbeResult, output: ProbeResult): VerifyReport {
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

        val inCounts = input.streams.groupingBy { it.codecType ?: "unknown" }.eachCount()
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
