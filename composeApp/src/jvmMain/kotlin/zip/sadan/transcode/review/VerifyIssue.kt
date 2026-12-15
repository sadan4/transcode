package zip.sadan.transcode.review

import zip.sadan.transcode.ui.formatDuration

sealed interface VerifyIssue {
    val message: String

    data class DurationMismatch(
        val inputSec: Double,
        val outputSec: Double,
    ) : VerifyIssue {
        override val message
            get() = "duration differs: $inputSec s vs $outputSec s"
    }

    data class StreamCountMismatch(
        val type: String,
        val input: Int,
        val output: Int,
    ) : VerifyIssue {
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

    /** A stretch where [AudioCompare] found the output's level departing from the original's. */
    data class AudioMismatch(
        val region: AudioRegion,
    ) : VerifyIssue {
        override val message
            get() =
                "audio a:${region.track} ${formatDuration(region.startSec)}–${formatDuration(region.endSec)}: ${region.message}"
    }

    /** The audio levels could not be measured, so they are not known to match. */
    data class AudioCheckFailed(
        val reason: String,
    ) : VerifyIssue {
        override val message
            get() = "audio check failed: $reason"
    }
}
