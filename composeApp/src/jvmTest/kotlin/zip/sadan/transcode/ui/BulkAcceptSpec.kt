package zip.sadan.transcode.ui

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import zip.sadan.transcode.Preset
import zip.sadan.transcode.job.Job
import zip.sadan.transcode.job.JobState
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.review.VerifyIssue
import zip.sadan.transcode.review.VerifyReport

class BulkAcceptSpec :
    FunSpec({
        fun job(id: String) =
            Job(
                id = id,
                source = Location(Machine.Local, "/m/$id.mkv"),
                worker = Machine.Local,
                preset = Preset.DEFAULT,
                output = Location(Machine.Local, "/av1/$id.mkv"),
                state = JobState.AwaitingReview,
                createdAt = 0,
            )
        val clean = Result.success(VerifyReport(100, 50, 50.0, emptyList()))
        val larger = Result.success(VerifyReport(100, 150, -50.0, listOf(VerifyIssue.OutputLarger)))
        val failed = Result.failure<VerifyReport>(RuntimeException("probe of output failed: boom"))

        test("problems are the report's issues, or the reason it could not be made") {
            BulkAccept.problems(clean) shouldBe emptyList()
            BulkAccept.problems(larger) shouldBe listOf("output is larger than input")
            BulkAccept.problems(failed) shouldBe listOf("probe of output failed: boom")
        }

        test("jobs with issues, failed or missing reports are left out unless included anyway") {
            val jobs = listOf(job("ok"), job("big"), job("err"), job("loading"))
            val reports = mapOf("ok" to clean, "big" to larger, "err" to failed)
            BulkAccept.toAccept(jobs, reports, emptySet()).map { it.id } shouldBe listOf("ok")
            BulkAccept.toAccept(jobs, reports, setOf("big", "err", "loading")).map {
                it.id
            } shouldBe listOf("ok", "big", "err")
        }
    })
