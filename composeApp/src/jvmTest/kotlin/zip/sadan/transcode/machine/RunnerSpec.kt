package zip.sadan.transcode.machine

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeEmpty
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

private val sshHost: String? = System.getenv("TRANSCODE_SSH_TEST_HOST")

class RunnerSpec :
    FunSpec({
        test("buildArgv quotes the remote command after --") {
            val argv = SshRunner.buildArgv("h", Path.of("/c"), listOf("ls", "a b"))
            argv.takeLast(3) shouldBe listOf("h", "--", "'ls' 'a b'")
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
                delay(300)
                job.cancelAndJoin()
                val start = TimeSource.Monotonic.markNow()
                while (p.process.isAlive && start.elapsedNow() < 2.seconds) delay(20)
                p.process.isAlive shouldBe false
            }
        }

        test("unknown ssh host fails fast with stderr").config(timeout = 20.seconds) {
            val dir = Files.createTempDirectory("transcode-ctl")
            val r = SshRunner("transcode-no-such-host.invalid", dir).run(listOf("true"))
            r.exitCode shouldBeGreaterThan 0
            r.stderr.shouldNotBeEmpty()
        }

        test("ssh round-trips hostile quoting").config(enabledIf = { sshHost != null }) {
            val dir = Files.createTempDirectory("transcode-ctl")
            val r = SshRunner(sshHost!!, dir).run(listOf("printf", "%s", "it's \$x"))
            r.stdout shouldBe "it's \$x"
        }
    })
