package zip.sadan.transcode.review

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import zip.sadan.transcode.probe.ProbeFormat
import zip.sadan.transcode.probe.ProbeParser
import zip.sadan.transcode.probe.ProbeResult
import zip.sadan.transcode.probe.ProbeStream

class VerifySpec :
    FunSpec({
        val input =
            ProbeParser.parse(
                VerifySpec::class.java.getResource("/probe-h264-aac.json")!!.readText(),
            )

        fun ProbeResult.withFormat(f: ProbeFormat) = copy(format = f)

        test("fixture against itself has no issues") {
            val r = Verify.compare(input, input)
            r.issues.shouldBeEmpty()
            r.savedPercent shouldBe 0.0
            r.inputSize shouldBe input.format.sizeBytes
        }
        test("missing audio stream is a count mismatch") {
            val out = input.copy(streams = input.streams.filter { it.codecType != "audio" })
            Verify
                .compare(input, out)
                .issues
                .shouldContainExactly(VerifyIssue.StreamCountMismatch("audio", 1, 0))
        }
        test("duration differing by more than a second") {
            val out = input.withFormat(input.format.copy(duration = "5.0"))
            val issue = Verify.compare(input, out).issues.single() as VerifyIssue.DurationMismatch
            issue.outputSec shouldBe 5.0
            issue.message shouldBe "duration differs: ${issue.inputSec} s vs 5.0 s"
        }
        test("larger output") {
            val size = input.format.sizeBytes!!
            val r =
                Verify.compare(
                    input,
                    input.withFormat(input.format.copy(size = (size * 2).toString())),
                )
            r.issues.shouldContainExactly(VerifyIssue.OutputLarger)
            r.savedPercent shouldBe -100.0
        }
        test("smaller output saves percent") {
            val r =
                Verify.compare(
                    input.withFormat(input.format.copy(size = "1000")),
                    input.withFormat(input.format.copy(size = "250")),
                )
            r.savedPercent shouldBe 75.0
        }
        test("missing duration suppresses the mismatch check") {
            val out = input.withFormat(input.format.copy(duration = null))
            Verify.compare(input, out).issues.shouldContainExactly(VerifyIssue.MissingDuration)
        }
        test("zero input size gives 0 saved") {
            val zero = input.withFormat(input.format.copy(size = null))
            Verify.compare(zero, zero).savedPercent shouldBe 0.0
        }
        test("union of types, canonical order then alphabetical") {
            val a =
                input.copy(
                    streams =
                        listOf(
                            ProbeStream(0, "zeta"),
                            ProbeStream(1, "alpha"),
                            ProbeStream(2, "video"),
                        ),
                )
            val b =
                input.copy(streams = listOf(ProbeStream(0, "subtitle"), ProbeStream(1, "audio")))
            Verify.compare(a, b).issues.map {
                (it as VerifyIssue.StreamCountMismatch).type
            } shouldBe listOf("video", "audio", "subtitle", "alpha", "zeta")
        }
        test("unknown or zero output size is flagged") {
            val r = Verify.compare(input, input.withFormat(input.format.copy(size = null)))
            r.issues.contains(VerifyIssue.OutputSizeUnknown) shouldBe true
            r.savedPercent shouldBe 100.0
            Verify
                .compare(input, input.withFormat(input.format.copy(size = "0")))
                .issues
                .contains(VerifyIssue.OutputSizeUnknown) shouldBe true
        }
        test("NaN duration counts as missing") {
            val out = input.withFormat(input.format.copy(duration = "NaN"))
            Verify.compare(input, out).issues.shouldContainExactly(VerifyIssue.MissingDuration)
            Verify.compare(out, input).issues.shouldContainExactly(VerifyIssue.MissingDuration)
        }

        test("audio tracks removed on purpose are not a count mismatch") {
            val out = input.copy(streams = input.streams.filter { it.codecType != "audio" })
            Verify.compare(input, out, removedAudio = 1).issues.shouldBeEmpty()
        }
        test("a removed track still in the output is a count mismatch") {
            Verify
                .compare(input, input, removedAudio = 1)
                .issues
                .shouldContainExactly(VerifyIssue.StreamCountMismatch("audio", 0, 1))
        }
    })
