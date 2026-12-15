package zip.sadan.transcode.machine

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeEmpty
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import zip.sadan.transcode.machine.CommandRunner.Companion.run
import zip.sadan.transcode.machine.CommandRunner.Companion.start
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val sshHost: String? = System.getenv("TRANSCODE_SSH_TEST_HOST")
private val windowsHost: String? = System.getenv("TRANSCODE_SSH_WINDOWS_TEST_HOST")

class RunnerSpec :
    FunSpec({
        test("buildArgv quotes only the remote args that need it") {
            val argv = SshRunner.buildArgv("h", Path.of("/c"), listOf("ls", "-l", "a b", ""))
            argv.takeLast(3) shouldBe listOf("h", "--", "ls -l 'a b' ''")
        }

        test("buildArgv quotes a first word that sh would take as an assignment") {
            SshRunner.buildArgv("h", Path.of("/c"), listOf("A=1", "B=2")).last() shouldBe
                "'A=1' B=2"
        }

        test("minimal quoting survives real sh") {
            val xs =
                listOf(
                    "printf",
                    "%s|",
                    "a b",
                    "it's",
                    $$"$HOME",
                    "",
                    "x=1",
                    "~",
                    "*",
                    "-EncodedCommand",
                    "QUJD+/==",
                )
            val p = ProcessBuilder("sh", "-c", ShellQuote.joinMinimal(xs)).start()
            p.inputStream.readBytes().toString(Charsets.UTF_8) shouldBe
                xs.drop(2).joinToString("") { "$it|" }
        }

        test("run writes stdin as one line, then closes it") {
            val r =
                LocalRunner()
                    .run(Cmd(listOf("sh", "-c", $$"read l; printf '<%s>' \"$l\"; cat"), "hi"))
            r.stdout shouldBe "<hi>"
            r.exitCode shouldBe 0
        }

        test("start writes stdin as one line and leaves it open") {
            runBlocking {
                val out = mutableListOf<String>()
                val p =
                    LocalRunner()
                        .start(
                            Cmd(
                                listOf("sh", "-c", $$"read l; echo \"got:$l\"; cat; echo eof"),
                                "hi",
                            ),
                        )
                val job = launch(Dispatchers.Default) { p.await({ out += it }, {}) }
                delay(500.milliseconds)
                p.process.isAlive shouldBe true
                p.closeStdin()
                job.join()
                out shouldBe listOf("got:hi", "eof")
            }
        }

        test("buildArgv carries the mandatory ssh options") {
            val argv = SshRunner.buildArgv("h", Path.of("/c"), listOf("true"))
            argv shouldContain "ControlPath=/c/%C"
            argv shouldContain "BatchMode=yes"
            argv.first() shouldBe "ssh"
        }

        test("local run captures stdout") {
            LocalRunner().run(listOf("printf", "%s", "x y")).stdout shouldBe "x y"
        }

        test("local run captures exit code and stderr") {
            val r = LocalRunner().run(listOf("sh", "-c", "echo e >&2; exit 3"))
            r.exitCode shouldBe 3
            r.stderr.trim() shouldBe "e"
        }

        test("local run does not deadlock on large output on both streams") {
            val r =
                LocalRunner()
                    .run(
                        listOf(
                            "sh",
                            "-c",
                            "head -c 300000 /dev/zero | tr '\\0' a; head -c 300000 /dev/zero | tr '\\0' b >&2",
                        ),
                    )
            r.stdout.length shouldBe 300000
            r.stderr.length shouldBe 300000
        }

        test("await delivers split lines and the exit code") {
            runBlocking {
                val out = mutableListOf<String>()
                val err = mutableListOf<String>()
                val p =
                    LocalRunner().start(listOf("sh", "-c", "printf 'a\\rb\\n\\nc\\n'; echo e >&2"))
                p.await({ out += it }, { err += it }) shouldBe 0
                out shouldBe listOf("a", "b", "c")
                err shouldBe listOf("e")
            }
        }

        test("cancelling await kills the process") {
            runBlocking {
                val p = LocalRunner().start(listOf("sleep", "30"))
                val job = launch(Dispatchers.Default) { p.await({}, {}) }
                delay(300.milliseconds)
                job.cancelAndJoin()
                val start = TimeSource.Monotonic.markNow()
                while (p.process.isAlive && start.elapsedNow() < 2.seconds) delay(20.milliseconds)
                p.process.isAlive shouldBe false
            }
        }

        // scp's ssh child inherits its stderr; killing only scp left the reader blocked forever.
        test("cancelling await returns and kills a child that holds the pipes").config(
            timeout = 10.seconds,
        ) {
            runBlocking {
                val p = LocalRunner().start(listOf("sh", "-c", "sleep 30 & wait"))
                delay(300.milliseconds)
                val children = p.process.descendants().toList()
                children.isEmpty() shouldBe false
                val job = launch(Dispatchers.Default) { p.await({}, {}) }
                delay(300.milliseconds)
                job.cancelAndJoin()
                val start = TimeSource.Monotonic.markNow()
                while (children.any { it.isAlive } && start.elapsedNow() < 2.seconds) {
                    delay(
                        20.milliseconds,
                    )
                }
                children.none { it.isAlive } shouldBe true
            }
        }

        test("unknown ssh host fails fast with stderr").config(timeout = 20.seconds) {
            val dir = Files.createTempDirectory("transcode-ctl")
            val r = SshRunner("transcode-no-such-host.invalid", dir).run(listOf("true"))
            r.exitCode shouldBeGreaterThan 0
            r.stderr.shouldNotBeEmpty()
        }

        test("PowerShell over ssh round-trips hostile text and exit codes").config(
            enabledIf = { windowsHost != null },
        ) {
            val dir = Files.createTempDirectory("transcode-ctl")
            val hostile = $$"it's $x `y` \"q\" % ^ & | < > ünï"
            val r =
                SshRunner(windowsHost!!, dir)
                    .run(
                        PowerShell.cmd("[Console]::Out.Write(${PsQuote.literal(hostile)}); exit 7"),
                    )
            r.stdout shouldBe hostile
            r.exitCode shouldBe 7
        }

        test("ssh round-trips hostile quoting").config(enabledIf = { sshHost != null }) {
            val dir = Files.createTempDirectory("transcode-ctl")
            val r = SshRunner(sshHost!!, dir).run(listOf("printf", "%s", $$"it's $x"))
            r.stdout shouldBe $$"it's $x"
        }
    })
