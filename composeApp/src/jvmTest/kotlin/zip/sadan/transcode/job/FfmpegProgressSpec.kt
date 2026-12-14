package zip.sadan.transcode.job

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class FfmpegProgressSpec :
    FunSpec({
        fun feedAll(vararg lines: String): List<EncodeProgress?> {
            val parser = FfmpegProgressParser()
            return lines.map { parser.feed(it) }
        }

        test("emits progress on progress=continue and ignores earlier lines") {
            val out =
                feedAll(
                    "frame=10",
                    "fps=24.5",
                    "out_time_us=5000000",
                    "speed=2.0x",
                    "progress=continue",
                )
            out.dropLast(1).all { it == null } shouldBe true
            out.last() shouldBe EncodeProgress(5000, 24.5, 2.0, false)
        }

        test("fraction and eta for the example block") {
            val p = EncodeProgress(5000, 24.5, 2.0, false)
            p.fraction(10.0) shouldBe 0.5
            p.etaSeconds(10.0) shouldBe 2L
        }

        test("progress=end marks done") {
            val parser = FfmpegProgressParser()
            parser.feed("out_time_us=10000000")
            parser.feed("speed=1.0x")
            val p = parser.feed("progress=end")
            p shouldBe EncodeProgress(10000, null, 1.0, true)
            p!!.done shouldBe true
        }

        test("fraction and eta are null without a usable duration") {
            val p = EncodeProgress(5000, 24.5, 2.0, false)
            p.fraction(null) shouldBe null
            p.fraction(0.0) shouldBe null
            p.etaSeconds(null) shouldBe null
        }

        test("speed N/A gives null speed and no eta") {
            val parser = FfmpegProgressParser()
            parser.feed("out_time_us=5000000")
            parser.feed("speed=N/A")
            val p = parser.feed("progress=continue")
            p shouldBe EncodeProgress(5000, null, null, false)
            p!!.etaSeconds(10.0) shouldBe null
        }

        test("out_time_us N/A gives outTimeMs 0") {
            val parser = FfmpegProgressParser()
            parser.feed("out_time_us=N/A")
            parser.feed("progress=continue") shouldBe EncodeProgress(0, null, null, false)
        }

        test("falls back to out_time_ms when out_time_us is absent") {
            val parser = FfmpegProgressParser()
            parser.feed("out_time_ms=2000000")
            parser.feed("progress=continue") shouldBe EncodeProgress(2000, null, null, false)
        }

        test("eta truncates toward zero") {
            EncodeProgress(6100, null, 1.0, false).etaSeconds(10.0) shouldBe 3L
        }

        test("fraction is clamped to 0..1") {
            EncodeProgress(20000, null, null, false).fraction(10.0) shouldBe 1.0
        }

        test("state resets between progress blocks") {
            val parser = FfmpegProgressParser()
            parser.feed("out_time_us=5000000")
            parser.feed("fps=24.5")
            parser.feed("progress=continue")
            parser.feed("progress=continue") shouldBe EncodeProgress(0, null, null, false)
        }

        test("lines without = are ignored") {
            val parser = FfmpegProgressParser()
            parser.feed("garbage line") shouldBe null
            parser.feed("out_time_us=1000000")
            parser.feed("progress=continue") shouldBe EncodeProgress(1000, null, null, false)
        }
    })
