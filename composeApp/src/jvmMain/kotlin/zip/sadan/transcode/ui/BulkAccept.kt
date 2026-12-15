package zip.sadan.transcode.ui

import zip.sadan.transcode.job.Job
import zip.sadan.transcode.review.VerifyReport

/** Which of the jobs chosen for a bulk accept are accepted, given their verification reports. */
internal object BulkAccept {
    /**
     * What keeps a job out of a bulk accept unless the user includes it anyway; empty when it
     * verified clean.
     */
    fun problems(report: Result<VerifyReport>): List<String> =
        report.fold(
            { r -> r.issues.map { it.message } },
            { e -> listOf(e.message ?: e.toString()) },
        )

    /**
     * Clean jobs, plus jobs with problems the user ticked in [includeAnyway]; never a job whose
     * report is missing.
     */
    fun toAccept(
        chosen: List<Job>,
        reports: Map<String, Result<VerifyReport>>,
        includeAnyway: Set<String>,
    ): List<Job> =
        chosen.filter { job ->
            reports[job.id]?.let { problems(it).isEmpty() || job.id in includeAnyway } == true
        }
}
