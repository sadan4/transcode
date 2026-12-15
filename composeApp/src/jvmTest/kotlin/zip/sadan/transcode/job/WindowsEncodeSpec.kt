package zip.sadan.transcode.job

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.delay
import zip.sadan.transcode.machine.Pwsh
import zip.sadan.transcode.machine.WindowsCommands
import java.nio.file.Files
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val PID = Regex("""(?m)^PID:(\d+)\s*$""")

/**
 * The Windows encode protocol under pwsh. Only the detach differs from Windows (pwsh here starts
 * the wrapper as a plain child; Windows uses WMI): the wrapper, pid and exit files, status and
 * signals are the ones Windows runs.
 */
class WindowsEncodeSpec :
    FunSpec({
        val runner = Pwsh.runner()

        fun jobDir() =
            Files
                .createTempDirectory("winenc")
                .resolve($$"it's a $job [1]")
                .also {
                    Files.createDirectories(it)
                }.toString()

        /**
         * A stand-in encoder: its command line holds [dir], as ffmpeg's does via -progress. The
         * script must not end in a lone command, which sh would exec in its place (dropping [dir]).
         */
        fun encoder(
            dir: String,
            script: String,
        ) = listOf("sh", "-c", script, "sh", dir)

        suspend fun status(
            dir: String,
            pid: Long,
        ) = EncodeScripts.parseStatus(runner.run(WindowsCommands.encodeStatus(dir, pid)).stdout)

        suspend fun awaitExit(
            dir: String,
            pid: Long,
        ): EncodeStatus.Exited {
            val start = TimeSource.Monotonic.markNow()
            while (start.elapsedNow() < 20.seconds) {
                val s = status(dir, pid)
                if (s is EncodeStatus.Exited) return s
                delay(200.milliseconds)
            }
            error("encode did not exit")
        }

        context("under pwsh").config(enabled = Pwsh.available, timeout = 120.seconds) {
            test("launch reports the pid; status shows running, then the exit code and stderr") {
                val dir = jobDir()
                val r =
                    runner.run(
                        WindowsCommands.launchEncode(
                            dir,
                            encoder(
                                dir,
                                $$"echo 'frame=7' > \"$1/progress.log\"; echo oops ünï >&2; sleep 3; exit 3",
                            ),
                        ),
                    )
                r.exitCode shouldBe 0
                val pid = PID.find(r.stdout)!!.groupValues[1].toLong()
                val running = status(dir, pid).shouldBeInstanceOf<EncodeStatus.Running>()
                running.progressLines shouldBe listOf("frame=7")
                val done = awaitExit(dir, pid)
                done.code shouldBe 3
                done.stderrLines shouldBe listOf("oops ünï")
            }

            test("the encode outlives the launcher") {
                val dir = jobDir()
                val r =
                    runner.run(
                        WindowsCommands.launchEncode(
                            dir,
                            encoder(dir, $$"sleep 2; echo done > \"$1/out\""),
                        ),
                    )
                val pid = PID.find(r.stdout)!!.groupValues[1].toLong()
                awaitExit(dir, pid).code shouldBe 0
                Files
                    .readString(
                        java.nio.file.Path
                            .of(dir, "out"),
                    ).trim() shouldBe "done"
            }

            test("signal 0 checks liveness; KILL stops it; a dead pid is not signalled") {
                val dir = jobDir()
                val r =
                    runner.run(WindowsCommands.launchEncode(dir, encoder(dir, "sleep 30; true")))
                val pid = PID.find(r.stdout)!!.groupValues[1].toLong()
                runner.run(WindowsCommands.signalEncode(dir, pid, "0")).exitCode shouldBe 0
                runner.run(WindowsCommands.signalEncode(dir, pid, "KILL")).exitCode shouldBe 0
                awaitExit(dir, pid).code shouldNotBe 0
                runner.run(WindowsCommands.signalEncode(dir, pid, "0")).exitCode shouldBe 1
                runner.run(WindowsCommands.signalEncode(dir, pid, "TERM")).exitCode shouldBe 1
            }

            test("a live pid whose command line lacks the job dir is not ours") {
                val dir = jobDir()
                val me = ProcessHandle.current().pid()
                runner.run(WindowsCommands.signalEncode(dir, me, "0")).exitCode shouldBe 1
                status(dir, me).shouldBeInstanceOf<EncodeStatus.Gone>()
            }

            test("the wrapper runs the encoder by the full path the launcher's PATH gives") {
                // WMI starts the wrapper with a different environment than the ssh session's.
                val dir = jobDir()
                val r = runner.run(WindowsCommands.launchEncode(dir, encoder(dir, "exit 0")))
                r.exitCode shouldBe 0
                val first =
                    Files
                        .readAllLines(
                            java.nio.file.Path
                                .of(dir, "encode.ps1"),
                        ).first()
                first.removePrefix("﻿") shouldBe
                    $$"$exe = '$${
                        java.nio.file.Path.of(
                            ProcessBuilder(
                                "sh",
                                "-c",
                                "command -v sh",
                            ).start().inputStream.readBytes().decodeToString().trim(),
                        ).toRealPath()
                    }'"
            }

            test("an encoder reached through a symlink is run by its target") {
                // WinGet puts ffmpeg on PATH as a symlink, which Windows refuses to start from an
                // ssh session ("untrusted mount point").
                val dir = jobDir()
                val sh =
                    ProcessBuilder("sh", "-c", "command -v sh")
                        .start()
                        .inputStream
                        .readBytes()
                        .decodeToString()
                        .trim()
                val target =
                    java.nio.file.Path
                        .of(sh)
                        .toRealPath()
                        .toString()
                val link = Files.createTempDirectory("links").resolve("enc")
                Files.createSymbolicLink(
                    link,
                    java.nio.file.Path
                        .of(target),
                )
                val r =
                    runner.run(
                        WindowsCommands.launchEncode(
                            dir,
                            listOf(link.toString(), "-c", "exit 0; :", "sh", dir),
                        ),
                    )
                r.exitCode shouldBe 0
                Files
                    .readAllLines(
                        java.nio.file.Path
                            .of(dir, "encode.ps1"),
                    ).first()
                    .removePrefix("﻿") shouldBe $$"$exe = '$$target'"
            }

            test("an encoder that cannot start fails the launch quickly, with the reason") {
                val dir = jobDir()
                val start = TimeSource.Monotonic.markNow()
                val r =
                    runner.run(
                        WindowsCommands.launchEncode(dir, listOf("transcode-no-such-ffmpeg", dir)),
                    )
                (start.elapsedNow() < 10.seconds) shouldBe true
                r.exitCode shouldNotBe 0
                r.exitCode shouldNotBe 255
                r.stderr shouldContain "transcode-no-such-ffmpeg"
            }

            test("relaunching in the same dir starts fresh") {
                val dir = jobDir()
                val a = runner.run(WindowsCommands.launchEncode(dir, encoder(dir, "exit 1")))
                awaitExit(dir, PID.find(a.stdout)!!.groupValues[1].toLong()).code shouldBe 1
                val b = runner.run(WindowsCommands.launchEncode(dir, encoder(dir, "sleep 2; true")))
                val pid = PID.find(b.stdout)!!.groupValues[1].toLong()
                status(dir, pid).shouldBeInstanceOf<EncodeStatus.Running>()
                awaitExit(dir, pid).code shouldBe 0
            }
        }
    })
