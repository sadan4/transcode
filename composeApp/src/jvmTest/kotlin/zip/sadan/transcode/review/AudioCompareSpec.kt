package zip.sadan.transcode.review

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import zip.sadan.transcode.probe.ProbeFormat
import zip.sadan.transcode.probe.ProbeResult
import zip.sadan.transcode.probe.ProbeStream

private fun track(vararg rms: Float) = TrackLevels(rms, rms.copyOf())

private fun track(
    n: Int,
    level: (Int) -> Float,
) = track(*FloatArray(n, level))

private fun series(vararg tracks: TrackLevels) = LevelSeries(tracks.toList())

class AudioCompareSpec :
    FunSpec({
        val music = track(20) { -20f - (it % 5) }

        test("identical tracks match") {
            val c = AudioCompare.compare(series(music), series(music))
            c.regions.shouldBeEmpty()
            c.tracks.single().offsetDb shouldBe 0.0
        }

        test("a constant gain change is an offset, not a region") {
            val louder = track(20) { music.rms[it] + 3f }
            val c = AudioCompare.compare(series(music), series(louder))
            c.regions.shouldBeEmpty()
            c.tracks.single().offsetDb shouldBe 3.0
        }

        test("a dropout is one region with a one-window gap merged") {
            // Windows 4..6 and 8 silent; 7 audible in between.
            val out = track(20) { if (it in 4..6 || it == 8) AudioLevels.FLOOR_DB else music.rms[it] }
            val r = AudioCompare.compare(series(music), series(out)).regions.single()
            r.kind shouldBe AudioRegionKind.Dropout
            r.startSec shouldBe 2.0
            r.endSec shouldBe 4.5
            r.message shouldBe "output drops out (70 dB quieter)"
        }

        test("a fade into a dropout is one dropout region") {
            val out =
                track(20) {
                    if (it == 4) {
                        music.rms[it] - 12f
                    } else if (it in 5..6) {
                        AudioLevels.FLOOR_DB
                    } else {
                        music.rms[it]
                    }
                }
            val r = AudioCompare.compare(series(music), series(out)).regions.single()
            r.kind shouldBe AudioRegionKind.Dropout
            r.startSec shouldBe 2.0
            r.endSec shouldBe 3.5
        }

        test("quieter and louder stretches are told apart") {
            val out =
                track(20) {
                    if (it in 2..3) {
                        music.rms[it] - 10f
                    } else if (it in 12..13) {
                        music.rms[it] + 10f
                    } else {
                        music.rms[it]
                    }
                }
            AudioCompare
                .compare(series(music), series(out))
                .regions
                .map { it.kind to it.startSec } shouldContainExactly
                listOf(AudioRegionKind.Quieter to 1.0, AudioRegionKind.Louder to 6.0)
        }

        test("near silence on both sides is ignored") {
            val quiet = track(20) { -70f }
            val quieter = track(20) { -85f }
            AudioCompare.compare(series(quiet), series(quieter)).regions.shouldBeEmpty()
        }

        test("the last partial window is not compared") {
            val out = track(20) { if (it == 19) AudioLevels.FLOOR_DB else music.rms[it] }
            AudioCompare.compare(series(music), series(out)).regions.shouldBeEmpty()
        }

        test("a truncated output track is flagged at its tail") {
            val short = track(10) { music.rms[it] }
            val r = AudioCompare.compare(series(music), series(short)).regions.single()
            r.kind shouldBe AudioRegionKind.Truncated
            r.startSec shouldBe 5.0
            r.endSec shouldBe 10.0
        }

        test("a missing track and an extra track") {
            AudioCompare
                .compare(series(music, music), series(music))
                .regions
                .single()
                .kind shouldBe AudioRegionKind.TrackMissing
            val added = AudioCompare.compare(series(music), series(music, music))
            added.tracks.size shouldBe 2
            added.regions.single().kind shouldBe AudioRegionKind.TrackAdded
        }

        test("withoutAudio drops removed tracks from the original so the rest line up") {
            val quiet = track(20) { -40f }
            val probe =
                ProbeResult(
                    ProbeFormat(),
                    listOf(
                        ProbeStream(0, codecType = "video"),
                        ProbeStream(1, codecType = "audio", codecName = "aac"),
                        ProbeStream(2, codecType = "subtitle"),
                        ProbeStream(3, codecType = "audio", codecName = "ac3"),
                    ),
                    "{}",
                )
            val [p, levels] = withoutAudio(probe, series(quiet, music), listOf(0))
            p.streams.map { it.index } shouldBe listOf(0, 2, 3)
            AudioCompare.compare(levels, series(music)).regions.shouldBeEmpty()
            AudioCompare.compare(series(quiet, music), series(music)).regions.shouldNotBeEmpty()
        }
    })
