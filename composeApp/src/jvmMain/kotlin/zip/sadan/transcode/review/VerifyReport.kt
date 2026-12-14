package zip.sadan.transcode.review

data class VerifyReport(
    val inputSize: Long,
    val outputSize: Long,
    val savedPercent: Double,
    val issues: List<VerifyIssue>,
)
