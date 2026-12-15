package zip.sadan.transcode.job

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import zip.sadan.transcode.machine.CommandRunner.Companion.run
import zip.sadan.transcode.machine.LocalRunner
import java.io.File

class EncodeScriptsSpec :
    FunSpec({
        val root = tempdir()

        fun freshDir() =
            File(
                root,
                java.util.UUID
                    .randomUUID()
                    .toString(),
            ).apply { mkdirs() }

        test("ffmpegArgv is the exact list") {
            EncodeScripts.ffmpegArgv(
                "/bin/ffmpeg",
                "/in/a b.mkv",
                listOf("-map", "0", "-c:v", "libx264"),
                "/out/o.mkv",
                "/j/progress.log",
            ) shouldBe
                listOf(
                    "/bin/ffmpeg",
                    "-nostdin",
                    "-hide_banner",
                    "-y",
                    "-i",
                    "/in/a b.mkv",
                    "-map",
                    "0",
                    "-c:v",
                    "libx264",
                    "-progress",
                    "/j/progress.log",
                    "-nostats",
                    "/out/o.mkv",
                )
        }

        test("parseStatus reads running with progress lines") {
            val s = EncodeScripts.parseStatus("frame=1\nprogress=continue\nSTATUS:RUNNING")
            s shouldBe EncodeStatus.Running(listOf("frame=1", "progress=continue"))
        }

        test("parseStatus reads exit code and gone") {
            EncodeScripts
                .parseStatus("STATUS:EXIT:3")
                .shouldBeInstanceOf<EncodeStatus.Exited>()
                .code shouldBe 3
            EncodeScripts.parseStatus("STATUS:GONE").shouldBeInstanceOf<EncodeStatus.Gone>()
        }

        test("parseStatus: last STATUS line wins, blank lines dropped") {
            EncodeScripts.parseStatus("STATUS:RUNNING\nfps=2\n\nSTATUS:EXIT:0\n") shouldBe
                EncodeStatus.Exited(0, listOf("fps=2"))
        }

        test("parseStatus rejects output without a status line") {
            runCatching { EncodeScripts.parseStatus("fps=2\n") }
                .exceptionOrNull()
                .shouldBeInstanceOf<IllegalArgumentException>()
            runCatching { EncodeScripts.parseStatus("STATUS:EXIT:\n") }
                .exceptionOrNull()
                .shouldBeInstanceOf<IllegalArgumentException>()
        }

        test("launch detaches: the launcher returns while the wrapped command keeps running") {
            val dir = freshDir()
            val jobDir = File(dir, $$"it's a $job").apply { mkdirs() }.path
            val keep = File(jobDir, "keep").apply { writeText("") }.path
            val runner = LocalRunner()
            val started = System.nanoTime()
            // The command line must contain the job dir: status and signals only trust pids that
            // do.
            val r =
                runner.run(
                    listOf(
                        "sh",
                        "-c",
                        EncodeScripts.launchScript(jobDir, listOf("tail", "-f", keep)),
                    ),
                )
            val pid =
                r.stdout
                    .trim()
                    .removePrefix("PID:")
                    .toLong()
            try {
                r.exitCode shouldBe 0
                r.stdout.trim() shouldStartWith "PID:"
                ((System.nanoTime() - started) / 1_000_000 < 10_000) shouldBe true
                runner.run(listOf("kill", "-0", pid.toString())).exitCode shouldBe 0
                File(jobDir, "ffmpeg.pid").readText().trim() shouldBe pid.toString()

                val running =
                    runner.run(listOf("sh", "-c", EncodeScripts.statusScript(jobDir, pid)))
                EncodeScripts.parseStatus(running.stdout).shouldBeInstanceOf<EncodeStatus.Running>()
                runner
                    .run(listOf("sh", "-c", EncodeScripts.signalScript(jobDir, pid, "0")))
                    .exitCode shouldBe 0

                runner
                    .run(listOf("sh", "-c", EncodeScripts.signalScript(jobDir, pid, "TERM")))
                    .exitCode shouldBe 0
                val deadline = System.currentTimeMillis() + 5_000
                while (
                    !File(jobDir, "exit.code").exists() && System.currentTimeMillis() < deadline
                ) {
                    Thread.sleep(50)
                }
                val exited = runner.run(listOf("sh", "-c", EncodeScripts.statusScript(jobDir, pid)))
                EncodeScripts
                    .parseStatus(exited.stdout)
                    .shouldBeInstanceOf<EncodeStatus.Exited>()
                    .code shouldBe 143
                runner
                    .run(listOf("sh", "-c", EncodeScripts.signalScript(jobDir, pid, "0")))
                    .exitCode shouldBe 1
            } finally {
                ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
            }
        }

        test("a live pid whose command line lacks the job dir is GONE and never signalled") {
            val dir = freshDir()
            val stranger = ProcessBuilder("sleep", "30").start()
            try {
                val r =
                    LocalRunner()
                        .run(
                            listOf(
                                "sh",
                                "-c",
                                EncodeScripts.statusScript(dir.path, stranger.pid()),
                            ),
                        )
                EncodeScripts.parseStatus(r.stdout).shouldBeInstanceOf<EncodeStatus.Gone>()
                for (sig in listOf("0", "TERM", "KILL")) {
                    LocalRunner()
                        .run(
                            listOf(
                                "sh",
                                "-c",
                                EncodeScripts.signalScript(dir.path, stranger.pid(), sig),
                            ),
                        ).exitCode shouldBe 1
                }
                stranger.isAlive shouldBe true
            } finally {
                stranger.destroyForcibly()
            }
        }

        test("signalScript accepts only 0, TERM and KILL") {
            runCatching { EncodeScripts.signalScript("/j", 1, "HUP; rm -rf /") }
                .exceptionOrNull()
                .shouldBeInstanceOf<IllegalArgumentException>()
        }

        test("statusScript prints the progress tail and GONE for a dead pid without exit.code") {
            val dir = freshDir()
            File(dir, "progress.log")
                .writeText((1..50).joinToString("\n") { "frame=$it" } + "\nprogress=continue")
            val p = ProcessBuilder("true").start().also { it.waitFor() }
            val r =
                LocalRunner().run(listOf("sh", "-c", EncodeScripts.statusScript(dir.path, p.pid())))
            val s = EncodeScripts.parseStatus(r.stdout)
            s.shouldBeInstanceOf<EncodeStatus.Gone>()
            s.progressLines.size shouldBe 40
            s.progressLines.last() shouldBe "progress=continue"
        }

        test("statusScript returns the stderr tail separately from progress") {
            val dir = freshDir()
            File(dir, "progress.log").writeText("frame=1\nprogress=continue\n")
            File(dir, "stderr.log").writeText((1..250).joinToString("\n") { "warn $it" } + "\n")
            File(dir, "exit.code").writeText("0\n")
            val r = LocalRunner().run(listOf("sh", "-c", EncodeScripts.statusScript(dir.path, 1)))
            val s = EncodeScripts.parseStatus(r.stdout)
            s.shouldBeInstanceOf<EncodeStatus.Exited>()
            s.progressLines shouldBe listOf("frame=1", "progress=continue")
            s.stderrLines.size shouldBe Job.MAX_LOG_LINES
            s.stderrLines.first() shouldBe "warn 51"
            s.stderrLines.last() shouldBe "warn 250"
        }

        test("launch fails when the command cannot start") {
            val dir = freshDir()
            val r =
                LocalRunner()
                    .run(
                        listOf(
                            "sh",
                            "-c",
                            EncodeScripts.launchScript(
                                File(dir, "missing").path,
                                listOf("sleep", "1"),
                            ),
                        ),
                    )
            (r.exitCode != 0) shouldBe true
        }
    })
