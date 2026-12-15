package zip.sadan.transcode.review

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
}
