package zip.sadan.transcode.review

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import zip.sadan.transcode.Preset
import zip.sadan.transcode.job.Job
import zip.sadan.transcode.job.JobState
import zip.sadan.transcode.job.Transfer
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineRegistry
import zip.sadan.transcode.probe.Ffprobe
import zip.sadan.transcode.store.JobStore
import zip.sadan.transcode.store.SettingsStore
import java.nio.file.Files

private fun ffmpeg(vararg args: String) {
    val p =
        ProcessBuilder(listOf("ffmpeg", "-hide_banner", "-loglevel", "error", "-y") + args)
            .redirectErrorStream(true)
            .start()
    val out = p.inputStream.bufferedReader().readText()
    check(p.waitFor() == 0) { "ffmpeg failed: $out" }
}

class AudioLevelsSpec :
    FunSpec({
        test("argv maps one output stream per track") {
            val argv = AudioLevels.argv("ffmpeg", "/m/a b.mkv", 2)
            argv.take(8) shouldContainExactly
                listOf("ffmpeg", "-hide_banner", "-nostdin", "-nostats", "-loglevel", "level+info", "-i", "/m/a b.mkv")
            argv.takeLast(7) shouldContainExactly listOf("-map", "[o0]", "-map", "[o1]", "-f", "null", "-")
            val graph = argv[argv.indexOf("-filter_complex") + 1]
            graph.split(";").size shouldBe 2
            graph shouldContain "[0:a:1]aformat="
            graph shouldContain "ametadata@t1=print[o1]"
        }

        test("argv needs a track") {
            shouldThrow<IllegalArgumentException> { AudioLevels.argv("ffmpeg", "x", 0) }
        }

        test("parser splits tracks by filter name and clamps silence") {
            val p = AudioLevels.Parser(2)
            listOf(
                "[info] Input #0, matroska,webm, from 'x.mkv':",
                "[ametadata@t0 @ 0x1] [info] frame:0    pts:0       pts_time:0",
                "[ametadata@t0 @ 0x1] [info] lavfi.astats.Overall.Peak_level=-17.7",
                "[ametadata@t0 @ 0x1] [info] lavfi.astats.Overall.RMS_level=-21.1",
                "[ametadata@t1 @ 0x2] [info] frame:0    pts:0       pts_time:0",
                "[ametadata@t1 @ 0x2] [info] lavfi.astats.Overall.Peak_level=-inf",
                "[ametadata@t1 @ 0x2] [info] lavfi.astats.Overall.RMS_level=-inf",
                "[ametadata@t0 @ 0x1] [info] frame:1    pts:24000   pts_time:0.5",
                "[ametadata@t0 @ 0x1] [info] lavfi.astats.Overall.RMS_level=-120.0",
                "[ametadata@t0 @ 0x1] [info] lavfi.astats.Overall.Peak_level=nan",
            ).forEach(p::accept)
            val r = p.result()
            r.tracks.size shouldBe 2
            r.tracks[0].rms.toList() shouldContainExactly listOf(-21.1f, AudioLevels.FLOOR_DB)
            r.tracks[0].peak.toList() shouldContainExactly listOf(-17.7f, AudioLevels.FLOOR_DB)
            r.tracks[1].rms.toList() shouldContainExactly listOf(AudioLevels.FLOOR_DB)
            p.progressSec shouldBe 1.0
            p.errorText shouldBe ""
        }

        test("parser keeps error lines") {
            val p = AudioLevels.Parser(1)
            p.accept("[error] Error opening input file nope.mkv.")
            p.accept("[fatal] Error opening input files: No such file or directory")
            p.accept("[info] noise")
            p.errorText shouldBe "Error opening input file nope.mkv.; Error opening input files: No such file or directory"
            p.result().tracks[0].size shouldBe 0
        }

        context("with ffmpeg") {
            val dir = Files.createTempDirectory("audio-levels-spec")
            val registry = MachineRegistry(dir.resolve("control"))
            val settings = SettingsStore(dir.resolve("settings.json"))
            val source = dir.resolve("src.mkv").toString()
            val output = dir.resolve("out.mkv").toString()
            // Two 4 s tracks; the output mutes track 1 from 1 s to 2 s and is 3 dB louder on track 0.
            ffmpeg(
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:duration=4",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=220:duration=4",
                "-map",
                "0",
                "-map",
                "1",
                "-c:a",
                "flac",
                source,
            )
            ffmpeg(
                "-i",
                source,
                "-filter_complex",
                "[0:a:0]volume=3dB[a0];[0:a:1]volume=enable='between(t,1,2)':volume=0[a1]",
                "-map",
                "[a0]",
                "-map",
                "[a1]",
                "-c:a",
                "aac",
                "-ac:a:1",
                "2",
                output,
            )
            afterSpec { dir.toFile().deleteRecursively() }

            test("measures every track") {
                val progress = mutableListOf<Double>()
                val levels =
                    AudioLevelAnalyzer(registry, settings)
                        .levels(Location(Machine.Local, source), 2, 4.0) { progress += it }
                levels.tracks.size shouldBe 2
                levels.tracks.forEach { t ->
                    t.durationSec shouldBe (4.0 plusOrMinus 0.6)
                    // A full-scale-1/8 sine: RMS about -21 dBFS.
                    t.rms[2] shouldBe (-21f plusOrMinus 1f)
                }
                progress.last() shouldBe (1.0 plusOrMinus 0.15)
            }

            test("missing file fails with ffmpeg's error") {
                val e =
                    shouldThrow<ReviewException> {
                        AudioLevelAnalyzer(registry, settings).levels(Location(Machine.Local, "$dir/nope.mkv"), 1, null)
                    }
                e.message!! shouldContain "nope.mkv"
            }

            test("audio timeline finds the muted second") {
                val store = JobStore(dir.resolve("jobs.json"))
                val actions =
                    ReviewActions(
                        store,
                        registry,
                        Ffprobe(registry, settings),
                        Player(registry, Transfer(registry, { false }, { "$dir/hop/$it" }), launch = {}),
                        settings,
                    )
                val job =
                    Job(
                        id = "j1",
                        source = Location(Machine.Local, source),
                        worker = Machine.Local,
                        preset = Preset.DEFAULT,
                        output = Location(Machine.Local, output),
                        state = JobState.AwaitingReview,
                        createdAt = 1,
                    )
                val t = actions.audioTimeline(job).getOrThrow()
                val c = t.comparison
                c.tracks.size shouldBe 2
                c.tracks[0].offsetDb shouldBe (3.0 plusOrMinus 0.5)
                c.tracks[0].regions.shouldBeEmpty()
                val r = c.tracks[1].regions.single()
                r.kind shouldBe AudioRegionKind.Dropout
                r.startSec shouldBe (1.0 plusOrMinus 0.5)
                r.endSec shouldBe (2.0 plusOrMinus 0.5)
                actions.audioTimeline(job).getOrThrow() shouldBe t

                actions
                    .report(job)
                    .getOrThrow()
                    .issues
                    .filterIsInstance<VerifyIssue.AudioMismatch>()
                    .shouldBeEmpty()
                settings.update { it.copy(verifyAudio = true) }
                val audioIssues =
                    actions
                        .report(job)
                        .getOrThrow()
                        .issues
                        .filterIsInstance<VerifyIssue.AudioMismatch>()
                audioIssues.single().region shouldBe r
                audioIssues.single().message shouldStartWith "audio a:1 0:00:0"
                audioIssues.single().message shouldEndWith ": ${r.message}"
                actions
                    .report(job, includeAudio = false)
                    .getOrThrow()
                    .issues
                    .filterIsInstance<VerifyIssue.AudioMismatch>()
                    .shouldBeEmpty()
            }
        }
    })
