package zip.sadan.transcode.job

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import zip.sadan.transcode.job.perf.EncodeSample
import zip.sadan.transcode.job.perf.Estimator
import zip.sadan.transcode.job.perf.LinkSample
import zip.sadan.transcode.job.perf.PerfData
import zip.sadan.transcode.job.perf.PerfStats
import zip.sadan.transcode.job.perf.Work
import zip.sadan.transcode.machine.Machine
import java.io.File

private val BOX = Machine.Remote("box")
private val NAS = Machine.Remote("nas")

class PerfStatsSpec :
    FunSpec({
        val dir = tempdir()

        fun file() = File(dir, "${System.nanoTime()}.json").toPath()

        test("the first sample is taken as is; later ones move it by ALPHA") {
            val s = PerfStats(file())
            s.encode(BOX, "p", pixelRate = 100.0, byteRate = null)
            s.encode(BOX, "p", pixelRate = 200.0, byteRate = 10.0)
            val e =
                s.data.value.encode
                    .single()
            e.pixelRate shouldBe (100.0 + PerfStats.ALPHA * 100.0 plusOrMinus 1e-9)
            e.byteRate shouldBe 10.0
            e.samples shouldBe 2
        }

        test("samples that aren't positive finite rates are ignored") {
            val s = PerfStats(file())
            s.encode(BOX, "p", pixelRate = 0.0, byteRate = Double.NaN)
            s.transfer(BOX, NAS, -1.0)
            s.outRatio("p", Double.POSITIVE_INFINITY)
            s.data.value shouldBe PerfData()
        }

        test("links are directed and survive a reload") {
            val f = file()
            PerfStats(f).apply {
                transfer(Machine.Local, BOX, 50e6)
                transfer(BOX, Machine.Local, 5e6)
                outRatio("p", 0.4)
            }
            val e = PerfStats(f).estimator()
            e.transferSec(100e6, Machine.Local, BOX) shouldBe 2.0
            e.transferSec(100e6, BOX, Machine.Local) shouldBe 20.0
            e.outRatio("p") shouldBe 0.4
        }

        test("a corrupt file is set aside as .bad and starts empty") {
            val f = file()
            f.toFile().writeText("{not json")
            PerfStats(f).data.value shouldBe PerfData()
            File("$f.bad").exists() shouldBe true
        }

        test("a running copy's rate overrides the stored one until it ends") {
            val s = PerfStats(file())
            s.transfer(Machine.Local, BOX, 100e6)
            s.live("j1", Machine.Local, BOX, 1e6)
            s.estimator().transferSec(1e6, Machine.Local, BOX) shouldBe 1.0
            s.live("j1", Machine.Local, BOX, null)
            s.estimator().transferSec(100e6, Machine.Local, BOX) shouldBe 1.0
        }

        test("reset forgets one machine's encodes and links, or everything") {
            val s = PerfStats(file())
            s.encode(BOX, "p", 1.0, 1.0)
            s.encode(NAS, "p", 1.0, 1.0)
            s.transfer(Machine.Local, BOX, 1.0)
            s.transfer(Machine.Local, NAS, 1.0)
            s.reset(BOX)
            s.data.value.encode
                .map { it.machine } shouldBe listOf(NAS.id)
            s.data.value.links
                .map { it.to } shouldBe listOf(NAS.id)
            s.reset()
            s.data.value shouldBe PerfData()
        }

        test(
            "estimator: unmeasured remote-to-remote goes through Local; unknown links use the default",
        ) {
            val e =
                Estimator(
                    PerfData(
                        links =
                            listOf(
                                LinkSample(BOX.id, Machine.Local.id, 10e6),
                                LinkSample(Machine.Local.id, NAS.id, 20e6),
                            ),
                    ),
                )
            e.transferSec(20e6, BOX, NAS) shouldBe 3.0
            e.transferSec(Estimator.DEFAULT_LINK, Machine.Local, BOX) shouldBe 1.0
            e.transferSec(1e9, BOX, BOX) shouldBe 0.0
        }

        test(
            "estimator: a machine's own rate, else the best measured for the preset, else the default",
        ) {
            val e =
                Estimator(
                    PerfData(
                        encode =
                            listOf(
                                EncodeSample(BOX.id, "p", pixelRate = 10.0, byteRate = 1.0),
                                EncodeSample(NAS.id, "p", pixelRate = 40.0),
                            ),
                    ),
                )
            e.encodeSec(Work(100.0, 0), BOX, "p") shouldBe 10.0
            e.encodeSec(Work(100.0, 0), Machine.Local, "p") shouldBe 2.5
            e.encodeSec(Work(null, 10), BOX, "p") shouldBe 10.0
            e.encodeSec(Work(Estimator.DEFAULT_PIXEL_RATE, 0), BOX, "other") shouldBe 1.0
        }
    })
